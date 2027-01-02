(ns isaac.agent.llm.api.ollama
  (:require
    [clojure.string :as str]
    [isaac.agent.llm.api.protocol :as api]
    [isaac.agent.llm.followup :as followup]
    [isaac.agent.llm.http :as llm-http]
    [isaac.agent.llm.prompt.builder :as prompt]
    [isaac.foundation.logger :as log]))

;; region ----- Effort Translation -----

(defn- effort->think [effort think-mode]
  (case (or think-mode :bool)
    :bool   (when (some? effort) (pos? effort))
    :levels (cond
              (or (nil? effort) (zero? effort)) nil
              (<= 1 effort 3)                   "low"
              (<= 4 effort 6)                   "medium"
              :else                             "high")))

;; endregion ^^^^^ Effort Translation ^^^^^

;; region ----- Public API -----

(def ^:private default-headers {"Content-Type" "application/json"})

(def ^:private default-timeout 300000)

(defn- http-opts [cfg]
  (cond-> {:timeout (or (:timeout cfg) default-timeout)}
    (:session-key cfg)            (assoc :session-key (:session-key cfg))
    (:simulate-provider cfg)      (assoc :simulate-provider (:simulate-provider cfg))
    (:stream-idle-timeout-ms cfg) (assoc :stream-idle-timeout-ms (:stream-idle-timeout-ms cfg))
    (:retry-after-ms cfg)         (assoc :retry-after-ms (:retry-after-ms cfg))))

(defn- parse-tool-calls [tool-calls]
  (mapv (fn [tool-call]
          {:id        (or (:id tool-call) (str (java.util.UUID/randomUUID)))
           :name      (get-in tool-call [:function :name])
           :arguments (or (get-in tool-call [:function :arguments]) {})})
        (or tool-calls [])))

(defn- stop-reason [wire tool-calls]
  (cond
    (seq tool-calls) :tool-use
    (= "stop" wire) :end-turn
    (= "length" wire) :max-tokens
    :else :other))

(defn- normalize-response [response]
  (if (:error response)
    (api/normalize-error response)
    (let [tool-calls (parse-tool-calls (get-in response [:message :tool_calls]))]
      {:content     (let [content (get-in response [:message :content])]
                       (if (vector? content) (apply str content) (or content "")))
       :model       (:model response)
       :tool-calls  tool-calls
       :stop-reason (stop-reason (or (:wire-stop-reason response) (:done_reason response)) tool-calls)
       :usage       {:prompt-tokens (or (:prompt_eval_count response) 0)
                     :output-tokens (or (:eval_count response) 0)}})))

(def ^:private wire-fields
  "Top-level fields Ollama's native /api/chat accepts. Isaac's own keys —
   :session-key, :provider, :root, :context-window, :stateful — must not reach
   the wire; :session-key is session metadata leaving the machine (isaac-uxe1).

   :max-tokens is absent because it is not a top-level Ollama field: its
   equivalent is options.num_predict."
  #{:model :messages :tools :stream :think :format :options :keep_alive})

(defn- wire-body
  "Project the request onto the fields Ollama actually accepts. The context
   window goes along as options.num_ctx: left out, Ollama loads the model with
   its own small default and silently drops what doesn't fit (isaac-lrqo)."
  [request cfg]
  (let [window (:context-window cfg)]
    (cond-> (select-keys request wire-fields)
      window (update :options #(merge {:num_ctx window} %)))))

;; [url model] of models that refused to think. Ollama answers 400 when a model
;; without the capability is asked to, and nothing else tells them apart.
(defonce ^:private cannot-think* (atom #{}))

(defn- thinking-refused? [response]
  (and (:error response)
       (str/includes? (str (:message response) " " (:body response)) "does not support thinking")))

(defn- post-thinking-if-able
  "Posts `body` with `post!`. A model that refuses to think is asked again
   without it, and never asked to think after that (isaac-b8pc)."
  [url {:keys [model think] :as body} post!]
  (let [key     [url model]
        unasked (dissoc body :think)]
    (if (and think (contains? @cannot-think* key))
      (post! unasked)
      (let [response (post! body)]
        (if (and think (thinking-refused? response))
          (do (swap! cannot-think* conj key)
              (log/info :ollama/thinking-unsupported :model model)
              (post! unasked))
          response)))))

(defn chat
  "Send a chat request to Ollama. Returns the parsed response or error map."
  [request provider-name cfg]
  (let [url   (str (or (:base-url cfg) "http://localhost:11434") "/api/chat")
        think (effort->think (:effort request) (:think-mode cfg))
        body  (cond-> (-> request (wire-body cfg) (assoc :stream false))
                (some? think) (assoc :think think))]
    (normalize-response
      (post-thinking-if-able url body #(llm-http/post-json! url default-headers % (http-opts cfg))))))

(defn- fold-chunk
  "Accumulate one NDJSON chunk into the response being built. Ollama spreads a
   reply across chunks: text arrives as deltas, a tool call arrives whole in a
   chunk of its own, and the counts land on the last one. Keeping only the last
   chunk — which is what the reader returns — drops every tool call the model
   made (isaac-ncrz)."
  [acc chunk]
  (cond-> acc
    (seq (get-in chunk [:message :content]))
    (update-in [:message :content] str (get-in chunk [:message :content]))

    (seq (get-in chunk [:message :tool_calls]))
    (update-in [:message :tool_calls] (fnil into []) (get-in chunk [:message :tool_calls]))

    (seq (get-in chunk [:message :thinking]))
    (update-in [:message :thinking] str (get-in chunk [:message :thinking]))

    ;; the closing chunk carries the model, stop reason and token counts
    (:done chunk)
    (merge (dissoc chunk :message))))

(defn chat-stream
  "Send a streaming chat request to Ollama. Calls on-chunk for each chunk.
   Returns the whole response, folded from every chunk, or an error map."
  [request on-chunk provider-name cfg]
  (let [url    (str (or (:base-url cfg) "http://localhost:11434") "/api/chat")
        think  (effort->think (:effort request) (:think-mode cfg))
        body   (cond-> (-> request (wire-body cfg) (assoc :stream true))
                 (some? think) (assoc :think think))
        folded (atom {:message {:content ""}})
        on-part (fn [chunk]
                  (swap! folded fold-chunk chunk)
                  (when-let [text (get-in chunk [:message :content])]
                    (on-chunk {:text-delta text}))
                  (when-let [reasoning (or (:thinking chunk)
                                           (get-in chunk [:message :thinking]))]
                    (on-chunk {:reasoning-delta reasoning})))
        final  (post-thinking-if-able
                 url body
                 #(llm-http/post-ndjson-stream! url default-headers % on-part (http-opts cfg)))]
    (normalize-response
      (cond
        (:error final) final
        (not (:done final)) {:error :stream-ended-early :message "stream ended before completion marker"}
        :else (merge @folded (select-keys final [:model :done_reason :wire-stop-reason
                                           :prompt_eval_count :eval_count]))))))

;; endregion ^^^^^ Public API ^^^^^

;; region ----- Tool Call Loop -----

(defn followup-messages
  "Build the next iteration's :messages vector for Ollama's /api/chat.
   Assistant message carries the raw tool_calls; tool responses are role=tool."
  [request response tool-calls tool-results]
  (let [messages (followup/raw-tool-call-followup-messages
    request
    {:role       "assistant"
     :content    (:content response)
     :tool_calls (mapv (fn [tool-call]
                         {:id       (:id tool-call)
                          :type     "function"
                          :function {:name (:name tool-call) :arguments (:arguments tool-call)}})
                       tool-calls)}
    tool-calls
    tool-results)]
    (mapv (fn [message]
            (if (and (= "user" (:role message))
                     (= "image_url" (get-in message [:content 0 :type])))
              {:role "user" :content "" :images [(second (str/split (get-in message [:content 0 :image_url :url]) #"," 2))]}
              message)) messages)))

(deftype OllamaAPI [provider-name cfg]
  api/Api
  (chat [_ req] (chat req provider-name cfg))
  (chat-stream [_ req on-chunk] (chat-stream req on-chunk provider-name cfg))
  (followup-messages [_ req resp tcs trs] (followup-messages req resp tcs trs))
  (config [_] cfg)
  (display-name [_] provider-name)
  (format-tools [_ tools] (when (seq tools) (mapv api/wrapped-function-tool tools)))
  (build-prompt [_ opts]
    (let [built (prompt/build (assoc opts :attachment-format :ollama))]
      (update built :messages
              (fn [messages]
                (mapv (fn [message]
                        (let [content (:content message)]
                          (if (and (= "user" (:role message)) (vector? content)
                                   (some #(= "ollama_image" (:type %)) content))
                            (assoc message
                              :content (str/join "\n" (keep #(when (= "text" (:type %)) (:text %)) content))
                              :images (mapv :data (filter #(= "ollama_image" (:type %)) content)))
                            message))) messages))))))

(defn make [name cfg]
  (->OllamaAPI name cfg))

;; endregion ^^^^^ Tool Call Loop ^^^^^

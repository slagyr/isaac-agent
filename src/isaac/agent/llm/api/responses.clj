(ns isaac.agent.llm.api.responses
  "OpenAI Responses API adapter — oauth-device providers (chatgpt).
   Uses /responses endpoint with OAuth Bearer auth."
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [isaac.agent.effort :as effort]
    [isaac.agent.llm.api.protocol :as api]
    [isaac.agent.llm.api.openai.shared :as shared]
    [isaac.agent.llm.followup :as followup]
    [isaac.agent.llm.http :as llm-http]
    [isaac.agent.llm.prompt.builder :as prompt]
    [isaac.foundation.logger :as log]))

(defn- parse-arguments [arguments]
  (try
    {:arguments (if (str/blank? arguments) {} (json/parse-string arguments true))}
    (catch Exception e
      {:arguments {} :arguments-error (.getMessage e)})))

(defn- ->responses-output [content]
  (cond
    (string? content) content
    (nil? content)    ""
    (and (vector? content) (every? #(= "input_image" (:type %)) content)) content
    :else             (json/generate-string content)))

(defn- ->responses-input-content
  "Prompt blocks are provider-neutral; the Responses API names input text `input_text`."
  [content]
  (if (vector? content)
    (mapv #(cond-> % (= "text" (:type %)) (assoc :type "input_text")) content)
    content))

(defn- sanitize-responses-message [{:keys [call_id content output role tool_call_id tool_calls type]}]
  (cond
    (= "function_call_output" type)
    {:type    "function_call_output"
     :call_id call_id
     :output  (->responses-output output)}

    (= "tool" role)
    {:type    "function_call_output"
     :call_id tool_call_id
     :output  (if (followup/image? content)
                [{:type "input_image" :image_url (followup/image-url content)}]
                (->responses-output content))}

    (and (= "assistant" role) (seq tool_calls))
    (into (if (and (string? content) (not (str/blank? content))) [{:role role :content content}] [])
          (map (fn [tc]
                 {:type      "function_call"
                  :call_id   (or (:id tc) (get-in tc [:function :id]))
                  :name      (or (:name tc) (get-in tc [:function :name]))
                  :arguments (or (when (string? (:arguments tc)) (:arguments tc))
                                 (get-in tc [:function :arguments])
                                 "{}")}))
          tool_calls)

    :else
    {:role role :content (->responses-input-content content)}))

(defn- truthy-stateful? [v]
  (cond
    (true? v)  true
    (false? v) false
    (nil? v)   false
    (string? v) (contains? #{"true" "1" "yes"} (str/lower-case v))
    :else      (boolean v)))

(defn- responses-request-base [model input store?]
  {:model model
   :input input
   :store (boolean store?)})

(defn- stateful-request? [{:keys [stateful]} provider-cfg]
  (truthy-stateful? (if (nil? stateful) (get provider-cfg :stateful) stateful)))

(defn- chained-request?
  "True when this request rides a stored :response-id chain: the server holds
   the history and only the new tool outputs go over the wire. The Responses
   API bills such a chain cumulatively, so its usage is a running sum and says
   nothing about the size of the prompt just sent (isaac-dgod)."
  [request provider-cfg]
  (and (stateful-request? request provider-cfg)
       (not (str/blank? (str (:previous-response-id request))))))

(defn- ->responses-request
  ([request] (->responses-request request nil))
  ([{:keys [model messages system tools previous-response-id] :as request} provider-cfg]
   (let [store?       (stateful-request? request provider-cfg)
         prev-id      previous-response-id
         chained?     (chained-request? request provider-cfg)
         all-messages (cond->> messages
                         system (into [{:role "system" :content system}]))
         instructions (->> all-messages
                           (filter #(= "system" (:role %)))
                           (map :content)
                           (remove str/blank?)
                           (str/join "

"))
         input        (if chained?
                        (->> all-messages
                             (remove #(= "system" (:role %)))
                             reverse
                             (take-while #(not= "assistant" (:role %)))
                             reverse
                             (filter #(or (= "tool" (:role %))
                                          (= "function_call_output" (:type %))))
                             (mapcat #(let [r (sanitize-responses-message %)]
                                        (if (vector? r) r [r])))
                             vec)
                        (->> all-messages
                             (remove #(= "system" (:role %)))
                             (mapcat #(let [r (sanitize-responses-message %)]
                                        (if (vector? r) r [r])))
                             vec))]
     (cond-> (responses-request-base model input store?)
       (seq tools)                       (assoc :tools tools)
       (and (not chained?) (not (str/blank? instructions))) (assoc :instructions instructions)
       chained?                          (assoc :previous_response_id (str prev-id))))))

(defn- ->codex-responses-request [request provider-cfg]
  (let [base  (->responses-request request provider-cfg)
        ;; xAI rejects instructions together with previous_response_id, even
        ;; when the value is "". Codex still wants the key on an unchained call.
        base  (if (or (contains? base :instructions)
                      (contains? base :previous_response_id))
                base
                (assoc base :instructions ""))
        level (effort/effort->string (:effort request))]
    (if level
      (assoc base :reasoning {:effort level :summary "auto"})
      base)))

(defn- process-responses-sse-event [data accumulated]
  (case (:type data)
    "response.output_text.delta"
    (update accumulated :content str (:delta data))

    "response.output_item.added"
    (let [item (:item data)]
      (if (= "function_call" (:type item))
        (update accumulated :tool-calls conj {:id        (:id item)
                                              :name      (:name item)
                                              :arguments {}
                                              :raw-args  ""})
        accumulated))

    "response.output_item.done"
    (let [item (:item data)]
      (if (= "function_call" (:type item))
        (update accumulated :tool-calls
                (fn [calls]
                  (mapv (fn [call]
                          (if (= (:id call) (:id item))
                            (-> call
                                (assoc :name (:name item))
                                (merge (parse-arguments (:arguments item)))
                                (dissoc :raw-args))
                            call)) calls)))
        accumulated))

    "response.function_call_arguments.delta"
    (update accumulated :tool-calls
            (fn [tool-calls]
              (mapv (fn [tool-call]
                      (if (= (:id tool-call) (:item_id data))
                        (update tool-call :raw-args str (:delta data))
                        tool-call))
                    tool-calls)))

    "response.function_call_arguments.done"
    (update accumulated :tool-calls
            (fn [tool-calls]
              (mapv (fn [tool-call]
                      (if (= (:id tool-call) (:item_id data))
                        (-> tool-call
                            (merge (parse-arguments (or (:arguments data) (:raw-args tool-call))))
                            (dissoc :raw-args))
                        tool-call))
                    tool-calls)))

    ("response.failed" "error")
    (let [failure (or (get-in data [:response :error]) (:error data))]
      (assoc accumulated :stream-error
             {:error   (if (contains? #{401 403} (or (:status failure) (:status data)))
                         :auth-failed :api-error)
              :status  (or (:status failure) (:status data))
              :code    (or (:code failure) (:code data))
              :message (or (:message failure) "responses stream failed")
              :body    failure
              :retry-after (or (:retry-after failure) (:retry-after data))}))

    "response.completed"
    (let [response (:response data)
          accumulated (update accumulated :tool-calls
                              (fn [calls]
                                (mapv (fn [call]
                                        (if (contains? call :raw-args)
                                          (-> call (merge (parse-arguments (:raw-args call))) (dissoc :raw-args))
                                          call)) calls)))]
      (cond-> accumulated
        true              (assoc :completed? true)
        response          (assoc :response response)
        (:id response)    (assoc :response-id (:id response))
        (:model response) (assoc :model (:model response))
        (:usage response) (assoc :usage (:usage response))))

    "response.created"
    (let [response (:response data)]
      (cond-> accumulated
        (:id response) (assoc :response-id (:id response))))

    accumulated))

(defn- chat-stream-with-responses-api [provider-name config base-url _headers request on-delta]
  (let [url     (str base-url "/responses")
        body    (assoc (->codex-responses-request
                         (cond-> request
                           (and (nil? (:stateful request))
                                (contains? config :stateful))
                           (assoc :stateful (:stateful config)))
                         config)
                       :stream true)
        initial {:role "assistant" :content "" :model nil :usage {} :response nil :tool-calls []}
        send!   (fn []
                  (llm-http/post-sse! url (shared/auth-headers provider-name config) body
                                      (fn [chunk]
                                        (cond
                                          (= "response.output_text.delta" (:type chunk))
                                          (on-delta {:text-delta (:delta chunk)})
                                          (= "response.reasoning_summary_text.delta" (:type chunk))
                                          (on-delta {:reasoning-delta (:delta chunk)})))
                                      process-responses-sse-event initial (shared/llm-http-opts config)))
        result  (shared/with-oauth-refresh-retry provider-name config send!)]
    (cond
      (:error result)
      (api/normalize-error result)

      (:stream-error result)
      (api/normalize-error (:stream-error result))

      (not (:completed? result))
      {:error :stream-ended-early :message "stream ended before completion marker"}

      :else
      (let [tool-calls  (:tool-calls result)
            response    (:response result)
            response-id (or (:response-id result) (:id response))]
        (log/debug :responses/reasoning
                   :model             (:model result)
                   :effort            (get-in response [:reasoning :effort])
                   :summary           (get-in response [:reasoning :summary])
                   :reasoning-tokens  (get-in response [:usage :output_tokens_details :reasoning_tokens])
                   :cached-tokens     (get-in response [:usage :input_tokens_details :cached_tokens]))
        (cond-> {:content       (:content result)
                 :model         (:model result)
                 :provider-data response
                 :tool-calls    tool-calls
                 :stop-reason   (cond
                                  (seq tool-calls) :tool-use
                                  (= "completed" (:status response)) :end-turn
                                  (= "incomplete:max_output_tokens" (:status response)) :max-tokens
                                  (= "incomplete:content_filter" (:status response)) :refused
                                  (= "incomplete:max_output_tokens" (:wire-stop-reason response)) :max-tokens
                                  (= "incomplete:content_filter" (:wire-stop-reason response)) :refused
                                  (= "max_output_tokens" (get-in response [:incomplete_details :reason])) :max-tokens
                                  (= "content_filter" (get-in response [:incomplete_details :reason])) :refused
                                  (= "cancelled" (:status response)) :cancelled
                                  :else :other)
                 :usage         (assoc (shared/parse-usage (:usage result))
                                       :prompt-scope (if (chained-request? request config)
                                                       :unknown
                                                       :request))
                 :_headers      (shared/auth-headers provider-name config)}
          response-id (assoc :response-id response-id))))))

(defn chat
  "Send a Responses API request (streams internally; returns accumulated response)."
  [request provider-name cfg]
  (let [base-url (shared/provider-base-url cfg)
        auth-err (shared/missing-auth-error provider-name cfg)]
    (if auth-err
      auth-err
      (chat-stream-with-responses-api provider-name cfg base-url (shared/auth-headers provider-name cfg) request (fn [_] nil)))))

(defn chat-stream
  "Send a streaming Responses API request via SSE."
  [request on-chunk provider-name cfg]
  (let [base-url (shared/provider-base-url cfg)
        auth-err (shared/missing-auth-error provider-name cfg)]
    (if auth-err
      auth-err
      (chat-stream-with-responses-api provider-name cfg base-url (shared/auth-headers provider-name cfg) request on-chunk))))

(deftype ResponsesAPI [provider-name cfg]
  api/Api
  (chat [_ req] (chat req provider-name cfg))
  (chat-stream [_ req on-chunk] (chat-stream req on-chunk provider-name cfg))
  (followup-messages [_ req resp tcs trs]
    (let [messages (shared/followup-messages req resp tcs trs)
          images   (into {} (keep (fn [[tc result]]
                                    (when (followup/image? result)
                                      [(:id tc) result]))
                                  (map vector tcs trs)))
          appended (subvec messages (count (:messages req)))
          outputs  (take (inc (count trs)) appended)]
      (into (vec (:messages req))
            (mapv (fn [message]
                    (if-let [image (get images (:tool_call_id message))]
                      (assoc message :content [{:type "input_image" :image_url (followup/image-url image)}])
                      message)) outputs))))
  (config [_] cfg)
  (display-name [_] provider-name)
  (format-tools [this tools] (when (seq tools) (mapv api/flat-function-tool tools)))
  (build-prompt [this opts]
    (let [raw-tools (:tools opts)
          base      (prompt/build (-> opts
                                      (assoc :filter-fn prompt/filter-messages-openai :attachment-format :responses)
                                      (dissoc :tools)))]
      (cond-> base
        (seq raw-tools) (assoc :tools (api/format-tools this raw-tools))))))

(defn make [name cfg]
  (->ResponsesAPI name cfg))

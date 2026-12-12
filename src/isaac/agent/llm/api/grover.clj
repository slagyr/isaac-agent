(ns isaac.agent.llm.api.grover
  "Built-in test Api stub. Grover tries his best but isn't very sharp.
   Default mode: echoes the last user message content.
   Scripted mode: consumes pre-queued responses in order."
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [isaac.agent.bridge.cancellation :as bridge]
    [isaac.agent.llm.api.protocol :as api]
    [isaac.agent.llm.followup :as followup]
    [isaac.agent.llm.prompt.builder :as prompt]
    [isaac.agent.llm.tool-loop :as tool-loop]))

;; region ----- Response Queue -----

(defonce ^:private queue (atom []))
(defonce ^:private system-one-answers* (atom nil))
(defn queue-system-one! [answers] (reset! system-one-answers* answers))
(defonce ^:private next-responses-stream* (atom nil))
(defonce ^:private delay-enabled* (atom false))
(defonce ^:private next-reply-ms* (atom nil))
(defonce ^:private delay-started* (atom nil))
(defonce ^:private delay-release* (atom nil))
(defonce ^:private delay-complete* (atom nil))
(defonce ^:private last-request* (atom nil))
(defonce ^:private requests* (atom []))
(defonce ^:private last-provider-request* (atom nil))
(defonce ^:private provider-requests* (atom []))
(defonce ^:private wait-gates* (atom {}))
(defonce ^:private drive-own-loop?* (atom false))
(defonce ^:private raw-response* (atom nil))
(defonce ^:private wire-stop-reason* (atom nil))

(defn set-next-responses-stream! [events]
  (reset! next-responses-stream* events))

(defn enqueue! [responses]
  (swap! queue into responses))

(defn reset-queue! []
  (doseq [release (vals @wait-gates*)]
    (deliver release true))
  (reset! queue [])
  (reset! next-responses-stream* nil)
  (reset! delay-enabled* false)
  (reset! next-reply-ms* nil)
  (reset! delay-started* nil)
  (reset! delay-release* nil)
  (reset! delay-complete* nil)
  (reset! last-request* nil)
  (reset! requests* [])
  (reset! last-provider-request* nil)
  (reset! provider-requests* [])
  (reset! raw-response* nil)
  (reset! wire-stop-reason* nil)
  (reset! wait-gates* {}))

(defn set-raw-response! [response]
  (reset! raw-response* response))

(defn set-wire-stop-reason! [reason]
  (reset! wire-stop-reason* reason))

(defn enable-delay! []
  (reset! delay-started* (promise))
  (reset! delay-enabled* true))

(defn disable-delay! []
  (reset! delay-enabled* false))

(defn hold-next-reply-ms! [ms]
  (reset! next-reply-ms* (if (string? ms) (parse-long ms) ms)))

(defn set-delay-ms! [delay-ms]
  (reset! delay-enabled* (pos? delay-ms)))

(defn last-request []
  @last-request*)

(defn requests
  "All chat requests Grover has seen since the last reset, in order."
  []
  @requests*)

(defn last-provider-request []
  @last-provider-request*)

(defn provider-requests []
  @provider-requests*)

(defn clear-provider-requests! []
  (reset! last-provider-request* nil)
  (reset! provider-requests* []))

(defn waiting? [session-key]
  (contains? @wait-gates* session-key))

(defn release-wait! [session-key]
  (some-> (get @wait-gates* session-key) (deliver true)))

(defn- dequeue! []
  (or (when-let [raw @raw-response*]
        (reset! raw-response* nil)
        (with-meta raw {::raw-response true}))
      (let [[responses _] (swap-vals! queue #(if (seq %) (subvec % 1) %))]
        (cond-> (first responses)
          @wire-stop-reason* (assoc :wire-stop-reason (deref wire-stop-reason*))
          @wire-stop-reason* (#(do (reset! wire-stop-reason* nil) %))))))

(defn- await-promise [atom*]
  (let [p @atom*]
    (when p @p)))

(defn delay-enabled? [] @delay-enabled*)
(defn delay-started?
  "True once a turn has entered the delay (await-delay-start returns at once before that)."
  []
  (boolean (some-> @delay-started* realized?)))

(defn await-delay-start    [] (await-promise delay-started*))
(defn release-delay!       [] (some-> @delay-release* (deliver true)))
(defn await-delay-complete [] (await-promise delay-complete*))

(defn- maybe-delay! [session-key]
  (when @delay-enabled*
    (let [started  (or @delay-started* (promise))
          release  (promise)
          complete (promise)]
      (reset! delay-started* started)
      (reset! delay-release* release)
      (reset! delay-complete* complete)
      (deliver started true)
      (or (when (nil? session-key)
            @release)
          (loop []
            (cond
              (realized? release)
              @release

              (bridge/cancelled? session-key)
              :cancelled

              :else
              (let [result (deref release 1 ::timeout)]
                (if (= ::timeout result)
                  (recur)
                  result)))))
      (deliver complete true)
      (when (bridge/cancelled? session-key)
        {:error :cancelled}))))

(defn- maybe-wait! [session-key]
  (let [release (promise)]
    (swap! wait-gates* assoc session-key release)
    (try
      (loop []
        (cond
          (realized? release)
          @release

          (bridge/cancelled? session-key)
          :cancelled

          :else
          (let [result (deref release 1 ::timeout)]
            (if (= ::timeout result)
              (recur)
              result))))
      (finally
        (swap! wait-gates* dissoc session-key)))
    (when (bridge/cancelled? session-key)
      {:error :cancelled})))

;; endregion ^^^^^ Response Queue ^^^^^

;; region ----- Response Building -----

(def ^:private token-counts {:prompt_eval_count 25 :eval_count 12})

(defn- echo-response [messages model]
  (let [last-user (->> messages
                       (filter #(= "user" (:role %)))
                       last
                       :content)]
    (merge {:model   model
            :message {:role "assistant" :content (or last-user "...")}
            :done    true
            :done_reason "stop"}
           token-counts)))

(defn- scripted-response [scripted model]
  (let [resp-model     (or (not-empty (:model scripted)) model)
        input-tokens   (or (get-in scripted [:usage :input_tokens]) (:prompt_eval_count scripted) (:prompt_tokens scripted) (:input_tokens scripted) (:usage.input_tokens scripted) (:prompt_eval_count token-counts))
        output-tokens  (or (get-in scripted [:usage :output_tokens]) (:eval_count scripted) (:completion_tokens scripted) (:output_tokens scripted) (:usage.output_tokens scripted) (:eval_count token-counts))
        token-overrides {:prompt_eval_count input-tokens
                         :eval_count        output-tokens}
        metadata       (cond-> {}
                         (= "cut-off" (:type scripted)) (assoc :cut-off? true)
                         (= "stream-dropped" (:type scripted)) (assoc :stream-dropped? true)
                         (:status scripted) (assoc :status (long (:status scripted)))
                         (:retry-after scripted) (assoc :retry-after (long (:retry-after scripted)))
                         (:reasoning scripted) (assoc :reasoning (:reasoning scripted))
                         (:usage scripted)     (assoc :usage (:usage scripted))
                         (:wire-stop-reason scripted) (assoc :wire-stop-reason (:wire-stop-reason scripted)))]
    (cond
      (= "exception" (:type scripted))
      (throw (Exception. (or (:content scripted) "grover exception")))

      (= "connection-reset" (:type scripted))
      {:error :connection-lost :message (or (:content scripted) "Connection reset")}

      (= "stream-failed" (:type scripted))
      {:stream-failed? true :message (or (:content scripted) "stream failed") :code (:code scripted)}

      (= "unavailable" (:type scripted))
      (cond-> {:unavailable? true
              :retry-after-ms (long (or (:retry-after-ms scripted) 0))}
        (:reason scripted) (assoc :reason (keyword (:reason scripted))))

      (= "http-error" (:type scripted))
      (api/normalize-error
        (cond-> {:error :api-error
                 :status (long (or (:status scripted) 500))
                 :message (or (:message scripted) (:content scripted) "http error")}
          (:retry-after scripted) (assoc :retry-after (long (:retry-after scripted)))
          (:code scripted) (assoc :body {:error {:code (:code scripted)}})))

      (= "error" (:type scripted))
      (api/normalize-error {:error (if (str/includes? (str/lower-case (or (:content scripted) "")) "context")
                                     :context-overflow
                                     :llm-error)
                            :message (:content scripted)})

      (= "reasoning" (:type scripted))
      (let [summary (:content scripted)]
        (if-let [next (dequeue!)]
          (assoc (scripted-response next model) :reasoning {:summary summary})
          (cond-> (merge {:model       resp-model
                          :message     {:role "assistant" :content ""}
                          :reasoning   {:summary summary}
                          :done        true
                          :done_reason "stop"}
                         metadata
                         token-counts
                         token-overrides)
            (:id scripted) (assoc :response-id (:id scripted)
                                  :response {:id (:id scripted)}))))

      (or (seq (:tool_calls scripted)) (:tool_call scripted))
      (let [calls (if (seq (:tool_calls scripted))
                    (:tool_calls scripted)
                    [{:function {:name      (:tool_call scripted)
                                 :arguments (:arguments scripted)}}])]
        (cond-> (merge {:model   resp-model
                        :message {:role       "assistant"
                                  :content    (or (:content scripted) "")
                                  :tool_calls calls}
                        :done    true
                        :done_reason "stop"}
                       metadata
                       token-counts
                       token-overrides)
          (:id scripted) (assoc :response-id (:id scripted)
                                :response {:id (:id scripted)})))

      :else
      (cond-> (merge {:model   resp-model
                      :message {:role "assistant" :content (:content scripted)}
                      :done    true
                      :done_reason "stop"}
                      metadata
                       token-counts
                       token-overrides)
        (:id scripted) (assoc :response-id (:id scripted)
                              :response {:id (:id scripted)})))))

(defn- context-window-error [request cfg]
  (let [enforce?       (:enforce-context-window cfg)
        context-window (:context-window cfg)]
    (when (and enforce? (empty? @queue) context-window (> (api/estimate-tokens request) context-window))
      {:error :llm-error :message "context length exceeded" :model (:model request)})))

(defn- compaction-request? [body]
  (str/includes? (str body) "produce a faithful, thorough summary of the conversation"))

(defn- provider-response [body provider-config]
  (or (context-window-error body provider-config)
      (let [model    (:model body)
            scripted (dequeue!)]
        (if scripted
          (scripted-response scripted model)
          (echo-response (or (:messages body) (:input body)) model)))))

(defn- capture-provider-request! [provider url headers body]
  (let [request {:provider provider
                 :url      url
                 :headers  headers
                 :body     body}]
    (reset! last-provider-request* request)
    (swap! provider-requests* conj request)))

(defn- chat-completions-json [response]
  {:choices [{:message {:role    "assistant"
                        :content (get-in response [:message :content])
                        :tool_calls (get-in response [:message :tool_calls])}
              :finish_reason (or (:wire-stop-reason response)
                                 (if (seq (get-in response [:message :tool_calls])) "tool_calls" "stop"))}]
   :model   (:model response)
   :usage   (merge {:prompt_tokens (:prompt_eval_count response)
                    :completion_tokens (:eval_count response)}
                   (:usage response))})

(defn- messages-json [response]
  (let [tool-call (first (get-in response [:message :tool_calls]))
        text      (get-in response [:message :content])
        blocks    (mapv (fn [chunk] {:type "text" :text chunk})
                        (if (vector? text) text [(or text "")]))
        content   (cond-> blocks
                    tool-call (conj {:type  "tool_use"
                                     :id    (or (:id tool-call) "tc_grover")
                                     :name  (get-in tool-call [:function :name])
                                     :input (get-in tool-call [:function :arguments])}))]
    {:content     content
     :model       (:model response)
     :stop_reason (or (:wire-stop-reason response) (if tool-call "tool_use" "end_turn"))
     :usage       (merge {:input_tokens  (:prompt_eval_count response)
                          :output_tokens (:eval_count response)}
                         (:usage response))}))

(defn- responses-json [response]
  (let [wire (or (:wire-stop-reason response) "completed")
        [status reason] (str/split wire #":" 2)]
    {:output [{:type    "message"
             :role    "assistant"
             :content [{:type "output_text" :text (get-in response [:message :content])}]}]
     :model  (:model response)
     :status status
     :incomplete_details (when reason {:reason reason})
     :wire-stop-reason (:wire-stop-reason response)
     :usage  (merge {:input_tokens (:prompt_eval_count response)
                     :output_tokens (:eval_count response)}
                    (:usage response))
     :reasoning (:reasoning response)}))

(defn- function-call-item [response]
  (let [tool-call (first (get-in response [:message :tool_calls]))]
    {:id   (or (:id tool-call) "fc_grover")
     :type "function_call"
     :name (get-in tool-call [:function :name])}))

(defn- function-call-arguments [response]
  (let [tool-call (first (get-in response [:message :tool_calls]))
        args      (get-in tool-call [:function :arguments])]
    (if (string? args) args (json/generate-string args))))

(defn- embed-vectors [body]
  (let [input (or (:input body) [])
        texts (cond
                (string? input) [input]
                (sequential? input) (mapv str input)
                :else [])
        vectors (mapv (fn [text]
                        (let [s (or text "")]
                          (if (zero? (count s))
                            [0 0 0 0]
                            [(count s)
                             (long (reduce + 0 (map int s)))
                             (int (first s))
                             (int (last s))])))
                      texts)]
    vectors))

(defn- ollama-embed-json [body]
  {:embeddings (embed-vectors body)
   :model      (:model body)})

(defn- embeddings-json [body]
  {:data  (mapv (fn [idx vector]
                  {:index idx :embedding vector})
                (range)
                (embed-vectors body))
   :model (:model body)})

(defn- system-one-response [body]
  (let [questions (:questions body)
        invalid (some (fn [[name question]]
                        (when-not (#{"choice" "noul" "score"} (:type question)) name)) questions)]
    (if invalid
      {:error :api-error :status 400
       :message (str "question \"" (clojure.core/name invalid) "\": type must be choice, noul, or score")}
      (let [queued (or (first (swap-vals! system-one-answers* (constantly nil))) {})]
        {:answers
         (into {} (map (fn [[name {:keys [type criteria]}]]
                         [name (case type
                                 "noul" {:type "noul" :noul (or (get-in queued [name :noul]) 0)}
                                 "choice" (when-let [{:keys [choice probability]} (get queued name)]
                                            (let [others (remove #(= (clojure.core/name %) choice) (keys criteria))
                                                  remainder (/ (- 1 probability) (max 1 (count others)))]
                                              {:type "choice" :choice choice
                                               :probabilities (assoc (zipmap (map clojure.core/name others) (repeat remainder))
                                                                     choice probability)
                                               :confidence probability}))
                                 "score" (get queued name))])
                       questions))}))))

(defn post-json!
  [provider url headers body]
  (capture-provider-request! provider url headers body)
  (cond
    (str/ends-with? url "/v1/systemone") (system-one-response body)
    (str/ends-with? url "/api/embed") (ollama-embed-json body)
    (str/ends-with? url "/embeddings") (embeddings-json body)
    :else
    (let [response (provider-response body nil)]
      (if (or (:error response) (:unavailable? response))
        response
        (cond
          (str/ends-with? url "/responses") (responses-json response)
          (str/ends-with? url "/messages")  (messages-json response)
          (str/ends-with? url "/api/chat")  response
          :else                             (chat-completions-json response))))))

(defn- content-chunks [content]
  (cond
    (vector? content) content
    (seq content)     (str/split content #"(?<=\s)")
    :else             [""]))

(defn- chat-completions-tool-call-events
  "Stream each scripted tool call the way the Chat Completions wire does: an
   opening fragment carrying the index, id and function name, then the
   arguments split across a second fragment. A harness that hands the call over
   whole cannot catch an adapter that drops fragments (isaac-zg3t)."
  [response]
  (->> (get-in response [:message :tool_calls])
       (map-indexed
         (fn [index tool-call]
           (let [args  (let [raw (get-in tool-call [:function :arguments])]
                         (if (string? raw) raw (json/generate-string raw)))
                 split (quot (count args) 2)]
             [{:choices [{:delta {:tool_calls [{:index    index
                                                :id       (or (:id tool-call) (str "call_grover_" index))
                                                :type     "function"
                                                :function {:name      (get-in tool-call [:function :name])
                                                           :arguments (subs args 0 split)}}]}}]}
              {:choices [{:delta {:tool_calls [{:index    index
                                                :function {:arguments (subs args split)}}]}}]}])))
       (apply concat)))

(defn take-next-responses-stream! []
  (let [[events _] (swap-vals! next-responses-stream* (constantly nil))]
    events))

(defn- reduce-provider-events [events on-chunk process-event initial]
  (reduce (fn [acc evt]
            (on-chunk evt)
            (process-event evt acc))
          initial
          events))

(defn post-sse!
  [provider url headers body on-chunk process-event initial]
  (capture-provider-request! provider url headers body)
  (let [stream   (when (str/ends-with? url "/responses") (take-next-responses-stream!))
        response (when-not stream (provider-response body nil))]
    (if stream
      (reduce-provider-events
        (map (fn [event]
               (if (= "response.completed" (:type event))
                 (update event :response #(merge {:model (:model body) :status "completed"} %))
                 event)) stream)
        on-chunk process-event initial)
      (if (:error response)
      response
      (if (:stream-failed? response)
        (let [event {:type "response.failed"
                     :response {:error (cond-> {:message (or (:message response) "stream failed")}
                                         (seq (:code response)) (assoc :code (:code response)))}}]
          (on-chunk event)
          (process-event event initial))
      (if (:stream-dropped? response)
        (let [event {:type "response.output_text.delta" :delta (get-in response [:message :content])}]
          (on-chunk event)
          (if-let [status (:status response)]
            (cond-> {:error :api-error :status status :message "stream HTTP error"}
              (:retry-after response) (assoc :retry-after (:retry-after response)))
            (process-event event initial)))
        (if (str/ends-with? url "/responses")
        (let [tool-call-item (function-call-item response)
              events (if-let [_tool-call (first (get-in response [:message :tool_calls]))]
                       [{:type "response.output_item.added"
                         :item tool-call-item}
                        {:type    "response.function_call_arguments.delta"
                         :item_id (:id tool-call-item)
                         :delta   (function-call-arguments response)}
                        {:type    "response.function_call_arguments.done"
                         :item_id (:id tool-call-item)}
                         {:type     "response.completed"
                          :response (cond-> {:model (:model response)
                                             :status (or (:wire-stop-reason response) "completed")
                                             :usage (merge {:input_tokens  (:prompt_eval_count response)
                                                            :output_tokens (:eval_count response)}
                                                           (:usage response))}
                                      (:response-id response) (assoc :id (:response-id response))
                                      (:reasoning response) (assoc :reasoning (:reasoning response)))}]
                       (concat (map (fn [chunk]
                                      {:type "response.output_text.delta"
                                       :delta chunk})
                                    (content-chunks (get-in response [:message :content])))
                                [{:type     "response.completed"
                                  :response (cond-> {:model (:model response)
                                                     :status (or (:wire-stop-reason response) "completed")
                                                     :usage (merge {:input_tokens  (:prompt_eval_count response)
                                                                    :output_tokens (:eval_count response)}
                                                                   (:usage response))}
                                              (:response-id response) (assoc :id (:response-id response))
                                              (:reasoning response) (assoc :reasoning (:reasoning response)))}]))]
          (reduce-provider-events (if (:cut-off? response) (butlast events) events) on-chunk process-event initial))
        (if (str/ends-with? url "/messages")
          (let [tool-call (first (get-in response [:message :tool_calls]))
                events (concat (map (fn [chunk]
                                      {:type "content_block_delta" :delta {:text chunk}})
                                    (content-chunks (get-in response [:message :content])))
                               (when tool-call
                                 [{:type "content_block_start"
                                   :content_block {:type "tool_use"
                                                   :id (or (:id tool-call) "tc_grover")
                                                   :name (get-in tool-call [:function :name])
                                                   :input (get-in tool-call [:function :arguments])}}])
                               [{:type "message_start"
                                 :message {:model (:model response) :usage (:usage (messages-json response))}}
                                {:type "message_delta"
                                 :stop_reason (or (:wire-stop-reason response) "end_turn")
                                 :usage {:output_tokens (:eval_count response)}}
                                {:type "message_stop"}])]
            (reduce-provider-events (if (:cut-off? response) (butlast events) events) on-chunk process-event initial))
          (let [tool-calls (get-in response [:message :tool_calls])
                events     (concat (when-let [summary (get-in response [:reasoning :summary])]
                                     ;; GLM streams its thinking beside the
                                     ;; answer as delta.reasoning_content
                                     ;; (isaac-zg3t)
                                     [{:choices [{:delta {:reasoning_content summary}}]}])
                                   (map (fn [chunk]
                                          {:model   (:model response)
                                           :choices [{:delta {:content chunk}}]})
                                        (content-chunks (get-in response [:message :content])))
                                   (chat-completions-tool-call-events response)
                                   [{:usage   (merge {:prompt_tokens (:prompt_eval_count response)
                                                     :completion_tokens (:eval_count response)}
                                                    (:usage response))
                                     :choices [{:delta {}
                                                :finish_reason (or (:wire-stop-reason response)
                                                                   (if (seq tool-calls) "tool_calls" "stop"))}]}])]
            (reduce-provider-events (if (:cut-off? response) (butlast events) events) on-chunk process-event initial))))))))))

;; endregion ^^^^^ Response Building ^^^^^

;; region ----- Public API (matches ollama interface) -----

(defn- boolean-option [value default]
  (cond
    (nil? value)     default
    (boolean? value) value
    (string? value)  (not (#{"false" "0" "no" "off"} (str/lower-case value)))
    :else            (boolean value)))

(defn- stream-supports-tool-calls? [cfg]
  (boolean-option (:stream-supports-tool-calls cfg) true))

(defn- normalized-stop-reason [provider-name wire tool-calls]
  (cond
    (seq tool-calls) :tool-use
    (str/includes? provider-name "anthropic")
    (case wire
      "end_turn" :end-turn
      "max_tokens" :max-tokens
      "refusal" :refused
      :other)
    (str/includes? provider-name "chatgpt")
    (case wire
      "completed" :end-turn
      "incomplete:max_output_tokens" :max-tokens
      "incomplete:content_filter" :refused
      :other)
    :else
    (case wire
      "stop" :end-turn
      "length" :max-tokens
      "content_filter" :refused
      :other)))

(defn- normalize-response [response provider-name]
  (cond
    (:error response)
    (api/normalize-error response)

    (:unavailable? response)
    response

    :else
    (let [wire-tool-calls (get-in response [:message :tool_calls])
          tool-calls      (mapv (fn [tool-call]
                                  (let [arguments (get-in tool-call [:function :arguments])]
                                    (merge {:id   (or (:id tool-call) (str (java.util.UUID/randomUUID)))
                                            :name (get-in tool-call [:function :name])}
                                           (if (string? arguments)
                                             (try
                                               {:arguments (json/parse-string arguments true)}
                                               (catch Exception e
                                                 {:arguments {} :arguments-error (.getMessage e)}))
                                             {:arguments (or arguments {})}))))
                                (or wire-tool-calls []))
          usage           (:usage response)
          cache-read      (or (:cache_read_input_tokens usage)
                              (get-in usage [:input_tokens_details :cached_tokens])
                              (get-in usage [:prompt_tokens_details :cached_tokens]))
          cache-write     (:cache_creation_input_tokens usage)
          reasoning-tokens (get-in usage [:output_tokens_details :reasoning_tokens])
          anthropic?      (str/includes? provider-name "anthropic")
          raw-prompt      (or (:input_tokens usage) (:prompt_tokens usage) (:prompt_eval_count response) 0)
          prompt-tokens   (if anthropic?
                            (+ raw-prompt (or cache-read 0) (or cache-write 0))
                            raw-prompt)
          wire-stop       (or (:wire-stop-reason response) (:done_reason response)
                              (if anthropic? (:stop_reason response) "stop"))]
      (cond-> {:content     (or (get-in response [:message :content]) "")
               :model       (:model response)
               :tool-calls  tool-calls
               :stop-reason (normalized-stop-reason provider-name wire-stop tool-calls)
               :usage       (cond-> {:prompt-tokens prompt-tokens
                                     :output-tokens (or (:output_tokens usage) (:eval_count response) 0)}
                              (some? cache-read) (assoc :cache-read-tokens cache-read)
                              (some? cache-write) (assoc :cache-write-tokens cache-write)
                              (some? reasoning-tokens) (assoc :reasoning-tokens reasoning-tokens))}
        (:reasoning response) (assoc :reasoning (:reasoning response))
        (and @drive-own-loop?* (get-in response [:usage :gauge_prompt_tokens]))
        (assoc :gauge-prompt-tokens (get-in response [:usage :gauge_prompt_tokens]))
        (:response-id response) (assoc :response-id (:response-id response))))))

(defn record-request!
  "Remember a Clojure chat request. GroverAPI/chat records itself; simulated
   provider HTTP (responses, messages) does not, so dispatch notes those."
  [request]
  (reset! last-request* request)
  (swap! requests* conj request)
  request)

(defn chat
  "Synchronous chat. Returns a response map instantly."
  [request provider-name cfg]
  (record-request! request)
  (let [session-key  (:session-key cfg)
        hold-ms      (let [[old _] (swap-vals! next-reply-ms* (constantly nil))] old)
        _            (when hold-ms (Thread/sleep (long hold-ms)))
        delayed?     @delay-enabled*
        delay-error  (when delayed? (maybe-delay! session-key))
        window-error (when-not (compaction-request? request)
                       (context-window-error request cfg))]
    (or delay-error
        window-error
        (when (compaction-request? request)
          (let [scripted (when (seq @queue) (dequeue!))]
            (normalize-response (scripted-response (or scripted {:type "text" :content "Compacted conversation."})
                                                   (:model request))
                                provider-name)))
        (let [model    (:model request)
              scripted (dequeue!)]
          (if scripted
            (or (when (:wait scripted)
                  (maybe-wait! session-key))
                (if (::raw-response (meta scripted))
                  scripted
                  (normalize-response (scripted-response scripted model) provider-name)))
            (normalize-response (echo-response (:messages request) model) provider-name))))))

(defn chat-stream
  "Streaming chat. Calls on-chunk with synthetic chunks, returns final."
  [request on-chunk provider-name cfg]
  (let [response (chat request provider-name cfg)]
    (if (or (:error response) (:unavailable? response))
      response
      (let [supports-tool-calls? (stream-supports-tool-calls? cfg)
            content              (:content response)
            words                (cond
                                   (vector? content) content
                                   (string? content) (str/split content #"(?<=\s)")
                                   :else             nil)]
        (if-not words
          response
          (do
            (when-let [summary (get-in response [:reasoning :summary])]
              (on-chunk {:reasoning-delta summary}))
            (doseq [word words]
              (on-chunk {:text-delta word}))
            (cond-> (assoc response :content (if (vector? content) (apply str content) content))
              (not supports-tool-calls?) (assoc :tool-calls []))))))))

(defn followup-messages
  "Build the next iteration's :messages vector for the Grover test provider.
   Mirrors Ollama's wire shape (raw tool_calls on assistant, role=tool replies)."
  [request response tool-calls tool-results]
  (followup/raw-tool-call-followup-messages
    request
    {:role       "assistant"
     :content    (:content response)
     :tool_calls (mapv (fn [tool-call]
                         {:id       (:id tool-call)
                          :type     "function"
                          :function {:name (:name tool-call) :arguments (:arguments tool-call)}})
                       tool-calls)}
    tool-calls
    tool-results))

(defn grover-loop-driver
  "Fake provider-driven loop for Grover. Consumes the drive's tool-fn and
   hooks identically to Isaac's default loop — the test double Claude Code
   will replace (isaac-1sdl)."
  [chat-fn followup-fn request tool-fn opts]
  (let [gauge* (atom nil)
        capture-gauge (fn [req]
                        (let [response (chat-fn req)]
                          (when (and (nil? @gauge*) (:gauge-prompt-tokens response))
                            (reset! gauge* (:gauge-prompt-tokens response)))
                          response))]
    (cond-> (tool-loop/-run-default capture-gauge followup-fn request tool-fn opts)
      @gauge* (assoc :gauge-prompt-tokens @gauge*))))

(defn drive-own-tool-loop!
  "Fixture toggle: Grover declares :drives-tool-loop? and installs the fake
   provider-driven driver."
  []
  (reset! drive-own-loop?* true)
  (tool-loop/install-provider-driver! grover-loop-driver))

(defn clear-own-tool-loop!
  "Clear the fixture toggle. Does not live in reset-queue! because
   responses-queued calls reset-queue! mid-scenario."
  []
  (reset! drive-own-loop?* false)
  (tool-loop/clear-provider-driver!))

(deftype GroverAPI [provider-name cfg]
  api/Api
  (chat [_ req] (chat req provider-name cfg))
  (chat-stream [_ req on-chunk] (chat-stream req on-chunk provider-name cfg))
  (followup-messages [_ req resp tcs trs] (followup-messages req resp tcs trs))
  (config [_] (cond-> cfg @drive-own-loop?* (assoc :drives-tool-loop? true)))
  (display-name [_] provider-name)
  (format-tools [_ tools] (when (seq tools) (mapv api/wrapped-function-tool tools)))
  (build-prompt [_ opts]
    (let [target (some-> provider-name (str/split #":") second)]
      (prompt/build (assoc opts :attachment-format
                           (get {"anthropic" :anthropic "chatgpt" :responses "openai" :openai
                                 "ollama" :ollama} target :openai)
                           :filter-fn (if (= target "anthropic") prompt/filter-messages-anthropic
                                        (if (#{"chatgpt" "openai"} target) prompt/filter-messages-openai
                                          prompt/filter-messages)))))))

(defn make [name cfg]
  (->GroverAPI name cfg))

(defonce ^:private test-registration-enabled* (atom false))

(defn register-test-api!
  "Install the Grover mock LLM API for specs and local dev."
  []
  (api/register! :grover make))

(defn register-test-provider!
  "Register the Grover provider template used by test configs."
  []
  ((requiring-resolve 'isaac.agent.llm.providers/register!)
   "grover" {:api "grover" :auth "none"}))

(defn test-registration-enabled? []
  @test-registration-enabled*)

(defn disable-test-registration! []
  (reset! test-registration-enabled* false))

(defn install-test-fixture!
  "Enable and install the Grover mock API for specs/features.
   Always starts with the default (non-driven) loop so a prior scenario's
   drive-own-tool-loop! cannot leak into the next JVM-shared example."
  []
  (clear-own-tool-loop!)
  (reset! test-registration-enabled* true)
  (register-test-api!)
  (register-test-provider!))

;; endregion ^^^^^ Public API ^^^^^

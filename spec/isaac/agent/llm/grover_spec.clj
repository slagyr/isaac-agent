(ns isaac.agent.llm.grover-spec
  (:require
    [c3kit.apron.schema :as schema]
    [isaac.agent.bridge.cancellation :as bridge]
    [isaac.agent.llm.api.grover :as sut]
    [isaac.agent.llm.api.protocol :as api]
    [isaac.agent.spec-helper :as helper]
    [speclj.core :refer [after before context describe it should should-be-nil should-not should-not-throw should-throw should=]]))

(describe "Grover"

  (before (sut/reset-queue!))

  (it "drops a Responses stream after a partial delta without completing"
    (sut/enqueue! [{:type "stream-dropped" :content "Who's th"}])
    (let [events (atom [])
          result (sut/post-sse! "chatgpt" "https://example.com/responses" {} {} #(swap! events conj %)
                                (fn [event acc] (conj acc event)) [])]
      (should= [{:type "response.output_text.delta" :delta "Who's th"}] @events)
      (should= @events result)))

  (it "reports the HTTP wall after sending a partial Responses delta"
    (sut/enqueue! [{:type "stream-dropped" :content "Who's th" :status 429 :retry-after 60}])
    (let [events (atom [])
          result (sut/post-sse! "chatgpt" "https://example.com/responses" {} {} #(swap! events conj %)
                                (fn [event acc] (conj acc event)) [])]
      (should= [{:type "response.output_text.delta" :delta "Who's th"}] @events)
      (should= 429 (:status result))
      (should= 60 (:retry-after result))))

  (it "emits a Responses response.failed event for a queued stream-failed"
    (sut/enqueue! [{:type "stream-failed" :content "Our servers are currently overloaded. Please try again later."}])
    (let [events (atom [])
          result (sut/post-sse! "chatgpt" "https://example.com/responses" {} {} #(swap! events conj %)
                                (fn [event acc] (conj acc event)) [])]
      (should= [{:type "response.failed"
                 :response {:error {:message "Our servers are currently overloaded. Please try again later."}}}]
               @events)
      (should= @events result)))

  (it "includes the scripted code in a Responses failure event"
    (sut/enqueue! [{:type "stream-failed" :content "broken" :code "server_error"}])
    (let [events (sut/post-sse! "chatgpt" "https://example.com/responses" {} {} identity
                                (fn [event acc] (conj acc event)) [])]
      (should= "server_error" (get-in (first events) [:response :error :code]))))

  (it "returns the transport's :connection-lost result for a queued connection-reset"
    (sut/enqueue! [{:type "connection-reset" :content "Connection reset"}])
    (let [result (sut/post-sse! "chatgpt" "https://example.com/responses" {} {} identity (fn [_ a] a) nil)]
      (should= :connection-lost (:error result))
      (should= "Connection reset" (:message result))))

  ;; region ----- Echo Mode -----

  (describe "echo mode"

    (it "echoes the last user message"
      (let [resp (sut/chat {:model    "echo"
                            :messages [{:role "user" :content "Hello Grover"}]}
                           "grover" {})]
        (should= "Hello Grover" (:content resp))))

    (it "records every chat request in order and forgets them on reset"
      (sut/chat {:model "echo" :messages [{:role "user" :content "first"}]} "grover" {})
      (sut/chat {:model "echo" :messages [{:role "user" :content "second"}]} "grover" {})
      (should= ["first" "second"]
               (mapv #(get-in % [:messages 0 :content]) (sut/requests)))
      (should= "second" (get-in (sut/last-request) [:messages 0 :content]))
      (sut/reset-queue!)
      (should= [] (sut/requests))
      (should-be-nil (sut/last-request)))

    (it "echoes the last user message when multiple"
      (let [resp (sut/chat {:model    "echo"
                            :messages [{:role "user" :content "First"}
                                       {:role "assistant" :content "Reply"}
                                       {:role "user" :content "Second"}]}
                           "grover" {})]
        (should= "Second" (:content resp))))

    (it "returns '...' when no user messages"
      (let [resp (sut/chat {:model    "echo"
                            :messages [{:role "system" :content "You are helpful"}]}
                           "grover" {})]
        (should= "..." (:content resp))))

    (it "returns the model from the request"
      (let [resp (sut/chat {:model    "test-model"
                            :messages [{:role "user" :content "Hi"}]}
                           "grover" {})]
        (should= "test-model" (:model resp))))

    (it "returns a context length error when the prompt exceeds the configured context window"
      (let [resp (sut/chat {:model    "echo"
                            :messages [{:role "user" :content (apply str (repeat 240 "x"))}]}
                           "grover"
                           {:context-window 20 :enforce-context-window true})]
        (should= :llm-error (:error resp))
        (should= "context length exceeded" (:message resp))))

    (it "returns cancelled when a delayed response is interrupted"
      (let [turn   (bridge/begin-turn! "grover-cancel")
             _      (sut/enable-delay!)
             result (future (sut/chat {:model    "echo"
                                      :messages [{:role "user" :content "Hi"}]}
                                     "grover"
                                     {:session-key "grover-cancel"}))]
        (sut/await-delay-start)
        (bridge/cancel! "grover-cancel")
        (sut/release-delay!)
        (should= :cancelled (:error @result))
        (bridge/end-turn! "grover-cancel" turn)))

    (it "reports the delay started only once a turn has entered it"
      (sut/enable-delay!)
      (should (sut/delay-enabled?))
      (should-not (sut/delay-started?))
      (let [turn   (bridge/begin-turn! "grover-started")
            result (future (sut/chat {:model "echo" :messages [{:role "user" :content "Hi"}]}
                                     "grover"
                                     {:session-key "grover-started"}))]
        (try
          (helper/await-condition sut/delay-started? 10000)
          (should (sut/delay-started?))
          (should-not (realized? result))
          (finally
            (sut/release-delay!)
            (deref result 10000 nil)
            (bridge/end-turn! "grover-started" turn)))))

    (it "includes token counts"
      (let [resp (sut/chat {:model    "echo"
                            :messages [{:role "user" :content "Hi"}]}
                           "grover" {})]
        (should= 25 (get-in resp [:usage :prompt-tokens]))
        (should= 12 (get-in resp [:usage :output-tokens]))))

    (it "marks response as done"
      (let [resp (sut/chat {:model    "echo"
                            :messages [{:role "user" :content "Hi"}]}
                           "grover" {})]
        (should= :end-turn (:stop-reason resp)))))

  ;; endregion ^^^^^ Echo Mode ^^^^^

  ;; region ----- Scripted Mode -----

  (describe "scripted mode"

    (it "returns queued content response"
      (sut/enqueue! [{:content "Scripted answer"}])
      (let [resp (sut/chat {:model    "echo"
                            :messages [{:role "user" :content "Ignored"}]}
                           "grover" {})]
        (should= "Scripted answer" (:content resp))))

    (it "preserves a declared prompt gauge separately from measured usage in a driven loop"
      (sut/drive-own-tool-loop!)
      (try
        (sut/enqueue! [{:type "text" :content "Done"
                        :usage {:input_tokens 85 :gauge_prompt_tokens 20}}])
        (let [response (sut/chat {:model "echo" :messages []} "grover" {})]
          (should= 85 (get-in response [:usage :prompt-tokens]))
          (should= 20 (:gauge-prompt-tokens response)))
        (finally (sut/clear-own-tool-loop!))))

    (it "consumes queue in order"
      (sut/enqueue! [{:content "First"} {:content "Second"}])
      (should= "First" (:content (sut/chat {:model "echo" :messages []} "grover" {})))
      (should= "Second" (:content (sut/chat {:model "echo" :messages []} "grover" {}))))

    (it "falls back to echo when queue is empty"
      (sut/enqueue! [{:content "Only one"}])
      (sut/chat {:model "echo" :messages []} "grover" {})
      (let [resp (sut/chat {:model    "echo"
                            :messages [{:role "user" :content "Echo me"}]}
                           "grover" {})]
        (should= "Echo me" (:content resp))))

    (it "throws exception for exception type"
      (sut/enqueue! [{:type "exception" :content "something broke"}])
      (should-throw Exception "something broke"
        (sut/chat {:model "echo" :messages [{:role "user" :content "boom"}]} "grover" {})))

    (it "returns scripted tool call"
      (sut/enqueue! [{:tool_call "read_file" :arguments {:path "README"}}])
      (let [resp (sut/chat {:model "echo" :messages [{:role "user" :content "Read it"}]} "grover" {})]
        (should= "read_file" (get-in resp [:tool-calls 0 :name]))
        (should= {:path "README"} (get-in resp [:tool-calls 0 :arguments]))
        (should= "" (:content resp))))

    (it "returns multiple scripted tool calls in one response"
      (sut/enqueue! [{:type "tool_calls"
                      :tool_calls [{:function {:name "read" :arguments {:filePath "a"}}}
                                   {:function {:name "read" :arguments {:filePath "b"}}}]}])
      (let [resp (sut/chat {:model "echo" :messages [{:role "user" :content "go"}]} "grover" {})]
        (should= 2 (count (:tool-calls resp)))
        (should= "read" (get-in resp [:tool-calls 0 :name]))
        (should= "read" (get-in resp [:tool-calls 1 :name]))))

    (it "waits for release when a scripted response is marked wait"
      (sut/enqueue! [{:type "text" :content "Scripted answer" :wait true}])
      (let [response (future (sut/chat {:model "echo" :messages [{:role "user" :content "Ignored"}]}
                                       "grover"
                                       {:session-key "wait-session"}))]
        (helper/await-condition #(sut/waiting? "wait-session"))
        (sut/release-wait! "wait-session")
        (should= "Scripted answer" (:content @response))))

    (it "reset releases every waiting response before forgetting its gates"
      (sut/enqueue! [{:type "text" :content "Old answer" :wait true}
                     {:type "text" :content "Older answer" :wait true}])
      (let [first-response  (future (sut/chat {:model "echo" :messages [{:role "user" :content "Old prompt"}]}
                                              "grover"
                                              {:session-key "old-session"}))
            second-response (future (sut/chat {:model "echo" :messages [{:role "user" :content "Older prompt"}]}
                                              "grover"
                                              {:session-key "older-session"}))]
        (helper/await-condition #(and (sut/waiting? "old-session")
                                      (sut/waiting? "older-session")))
        (sut/reset-queue!)
        (should= #{"Old answer" "Older answer"}
                 (set (map #(:content (deref % 1000 ::timeout))
                           [first-response second-response])))
        (should-not (sut/waiting? "old-session"))
        (should-not (sut/waiting? "older-session")))))

  ;; endregion ^^^^^ Scripted Mode ^^^^^

  ;; region ----- Streaming -----

  (describe "chat-stream"

    (it "calls on-chunk for each word"
      (let [chunks (atom [])
            resp   (sut/chat-stream
                     {:model "echo" :messages [{:role "user" :content "Hello world"}]}
                     (fn [c] (swap! chunks conj c))
                     "grover" {})]
        (should (> (count @chunks) 1))
        (should= "Hello world" (:content resp))))

    (it "final chunk has done true"
      (let [chunks (atom [])
            _      (sut/chat-stream
                     {:model "echo" :messages [{:role "user" :content "Hi"}]}
                     (fn [c] (swap! chunks conj c))
                     "grover" {})]
        (should-not (contains? (last @chunks) :done))))

    (it "streams scripted chunk vectors and returns concatenated final content"
      (sut/enqueue! [{:content ["Once " "upon " "a " "time..."]}])
      (let [chunks      (atom [])
            resp        (sut/chat-stream
                         {:model "echo" :messages [{:role "user" :content "Ignored"}]}
                         (fn [c] (swap! chunks conj c))
                         "grover" {})
            chunk-texts (mapv :text-delta @chunks)]
        (should= ["Once " "upon " "a " "time..."] chunk-texts)
        (should= "Once upon a time..." (:content resp))
        (should-not (contains? (last @chunks) :done))))

    (it "strips tool calls from streamed final chunk when disabled"
      (sut/enqueue! [{:tool_call "exec" :arguments {:command "echo hi"}}])
      (let [chunks (atom [])
            resp   (sut/chat-stream
                    {:model "echo" :messages [{:role "user" :content "Run echo hi"}]}
                    (fn [c] (swap! chunks conj c))
                    "grover"
                    {:stream-supports-tool-calls false})]
        (should-be-nil (get-in resp [:message :tool_calls]))
        (should-be-nil (get-in (last @chunks) [:message :tool_calls]))))

    (it "accepts string false for stream-supports-tool-calls"
      (sut/enqueue! [{:tool_call "exec" :arguments {:command "echo hi"}}])
      (let [resp (sut/chat-stream
                   {:model "echo" :messages [{:role "user" :content "Run echo hi"}]}
                   (fn [_] nil)
                   "grover"
                   {:stream-supports-tool-calls "false"})]
        (should-be-nil (get-in resp [:message :tool_calls]))))

    (it "returns a scripted http-error without streaming chunks"
      (sut/enqueue! [{:type "http-error" :status 400 :message "maximum prompt length is 200 but the request contains 250"}])
      (let [chunks (atom [])
            resp   (sut/chat-stream
                     {:model "echo" :messages [{:role "user" :content "go"}]}
                     (fn [c] (swap! chunks conj c))
                     "grover" {})]
        (should= [] @chunks)
        (should= :context-overflow (:error resp))
        (should= 400 (:status resp))
        (should= "maximum prompt length is 200 but the request contains 250" (:message resp))))

    (it "returns a scripted http-error from simulated JSON posts instead of wrapping it as success"
      (sut/enqueue! [{:type "http-error" :status 400 :message "model: tinfoil-sonnet is not a valid model id"}])
      (let [resp (sut/post-json! "anthropic"
                                 "https://api.anthropic.com/v1/messages"
                                 {"content-type" "application/json"}
                                 {:model "tinfoil-sonnet" :messages []})]
        (should= :api-error (:error resp))
        (should= 400 (:status resp))
        (should= "model: tinfoil-sonnet is not a valid model id" (:message resp))
        (should-be-nil (:content resp))
        (should-be-nil (:choices resp))))

  ;; endregion ^^^^^ Streaming ^^^^^

  ;; region ----- Tool Call Loop -----

  (describe "followup-messages"

    (it "appends assistant tool_calls and role=tool replies"
      (let [response     {:message {:content    ""
                                    :tool_calls [{:id "tc1" :type "function" :function {:name "read" :arguments {}}}]}}
            request      {:messages [{:role "user" :content "Go"}]}
            tool-calls   [{:id "tc1" :name "read" :arguments {}}]
            tool-results ["file contents"]
            messages     (sut/followup-messages request response tool-calls tool-results)]
        (should= 3 (count messages))
        (should= "assistant" (:role (nth messages 1)))
        (should= [{:id "tc1" :type "function" :function {:name "read" :arguments {}}}]
                 (:tool_calls (nth messages 1)))
        (should= {:role "tool" :content "file contents"} (nth messages 2)))))

  ;; endregion ^^^^^ Tool Call Loop ^^^^^

  (describe "schema conformance"

    (it "echo chat returns a value conforming to provider/response"
      (let [result (sut/chat {:model "echo" :messages [{:role "user" :content "Hello"}]} "grover" {})]
        (should-not (api/error? result))
        (should-not-throw (api/validate-response result))))

    (it "scripted chat returns a value conforming to provider/response"
      (sut/enqueue! [{:type "text" :content "Done" :model "echo"}])
      (let [result (sut/chat {:model "echo" :messages [{:role "user" :content "Hi"}]} "grover" {})]
        (should-not (api/error? result))
        (should-not-throw (api/validate-response result))))

    (it "scripted error chat returns a value conforming to provider/error-response"
      (sut/enqueue! [{:type "error" :content "boom"}])
      (let [result (sut/chat {:model "echo" :messages [{:role "user" :content "Hi"}]} "grover" {})]
        (should (api/error? result))
        (should-not-throw (schema/conform! api/error-response result))))

    (it "chat-stream returns a value conforming to provider/response"
      (sut/enqueue! [{:type "text" :content "Hello world" :model "echo"}])
      (let [result (sut/chat-stream {:model "echo" :messages []} identity "grover" {})]
        (should-not (api/error? result))
        (should-not-throw (api/validate-response result)))))

  )

  (context "drive-own-tool-loop fixture"

    (after (sut/clear-own-tool-loop!))

    (it "sets :drives-tool-loop? on GroverAPI config"
      (let [p (sut/make "grover" {})]
        (should-not (:drives-tool-loop? (api/config p)))
        (sut/drive-own-tool-loop!)
        (should (:drives-tool-loop? (api/config p)))))

    (it "leaves the flag set when reset-queue! runs"
      (sut/drive-own-tool-loop!)
      (sut/reset-queue!)
      (should (:drives-tool-loop? (api/config (sut/make "grover" {})))))

    (it "clears the flag so the next scenario is not driven"
      (sut/drive-own-tool-loop!)
      (sut/clear-own-tool-loop!)
      (should-not (:drives-tool-loop? (api/config (sut/make "grover" {})))))

    (it "propagates a declared gauge out of a provider-driven turn"
      (sut/enqueue! [{:type "text" :content "Done"
                      :usage {:input_tokens 85 :gauge_prompt_tokens 20}}])
      (sut/drive-own-tool-loop!)
      (let [result (sut/grover-loop-driver
                     #(sut/chat % "grover" {})
                     (fn [_ _ _ _] [])
                     {:model "echo" :messages [{:role "user" :content "hi"}]}
                     (fn [_ _] "ok") {})]
        (should= 85 (get-in result [:response :usage :prompt-tokens]))
        (should= 20 (:gauge-prompt-tokens result))))

    (it "install-test-fixture! clears a leftover driven-loop flag so later scenarios are not driven"
      (sut/drive-own-tool-loop!)
      (should (:drives-tool-loop? (api/config (sut/make "grover" {}))))
      (sut/install-test-fixture!)
      (should-not (:drives-tool-loop? (api/config (sut/make "grover" {})))))

    )

  )

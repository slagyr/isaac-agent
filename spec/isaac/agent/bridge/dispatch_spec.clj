(ns isaac.agent.bridge.dispatch-spec
  (:require
    [isaac.agent.bridge.dispatch :as sut]
    [isaac.agent.llm.api.responses :as responses]
    [isaac.agent.llm.api.protocol :as api]
    [isaac.agent.llm.auth.store :as auth-store]
    [isaac.agent.llm.http :as llm-http]
    [isaac.agent.llm.provider :as llm-provider]
    [isaac.agent.quota :as quota]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer [describe it redefs-around should= should]]))

(describe "dispatcher answers"
  (it "reads a direct model choice ahead of a legacy target"
    (should= {:model "scholar" :reason nil}
             (sut/parse-answer "{\"model\":\"scholar\",\"target\":{\"model\":\"sprint\"}}")))
  (it "reads a fenced JSON choice"
    (should= {:model "scholar" :reason "deep"}
             (sut/parse-answer "```json\n{\"target\":{\"model\":\"scholar\"},\"reason\":\"deep\"}\n```")))
  (it "reads the first object surrounded by prose"
    (should= {:model "sprint" :reason nil}
             (sut/parse-answer "Sure: {\"target\": {\"model\": \"sprint\"}}. Thanks")))
  (it "takes the first JSON object after non-JSON braces"
    (should= {:model "scholar" :reason nil}
             (sut/parse-answer "{thinking} {\"target\":{\"model\":\"scholar\"}}")))
  (it "reads an acknowledgement without a routing choice"
    (should= {:ack "On it, checking the beacon logs."}
             (sut/parse-answer "{\"ack\":\"On it, checking the beacon logs.\"}")))
  (it "ignores answers without a target"
    (should= nil (sut/parse-answer "{\"reason\":\"deep\"}")))
  (it "ignores non-JSON answers"
    (should= nil (sut/parse-answer "the scholar, I think"))))

(def route-config
  {:crew {"cordelia" {:model "sprint" :dispatch {:dispatcher "quick" :candidates ["sprint" "scholar"]}}}
   :models {"sprint" {:model "sprint-wire"} "scholar" {:model "scholar-wire"}}})

(defn- route-with [request]
  (sut/route (merge {:config route-config :crew "cordelia" :input "Status?" :session-key "harbor"} request)))

(describe "dispatch selection"
  (redefs-around [llm-provider/make-provider (fn [name cfg] (responses/make name cfg))])
  (it "leaves a crew without dispatch on its existing model without calling a provider"
    (with-redefs [isaac.agent.llm.api.protocol/chat (fn [& _] (throw (Exception. "unexpected call")))]
      (should= nil (:model-ref (route-with {:config (dissoc route-config :crew)})))))
  (it "skips a pinned model without calling a provider"
    (with-redefs [isaac.agent.llm.api.protocol/chat (fn [& _] (throw (Exception. "unexpected call")))]
      (should= "scholar" (:model-ref (route-with {:model-ref "scholar"})))))
  (it "skips a --with-model override without calling a provider"
    (with-redefs [isaac.agent.llm.api.protocol/chat (fn [& _] (throw (Exception. "unexpected call")))]
      (should= "scholar" (:model-override (route-with {:model-override "scholar"})))))
  (it "skips a charge model pin without calling a provider"
    (with-redefs [isaac.agent.llm.api.protocol/chat (fn [& _] (throw (Exception. "unexpected call")))]
      (should= "scholar-wire" (:model (route-with {:model "scholar-wire"})))))
  (it "skips a session model without calling a provider"
    (with-redefs [isaac.agent.bridge.dispatch/session-store (fn [_] ::store)
                  isaac.agent.session.store.spi/get-session (fn [& _] {:model "scholar"})
                  isaac.agent.llm.api.protocol/chat (fn [& _] (throw (Exception. "unexpected call")))]
      (should= nil (:model-ref (route-with {})))))
  (it "records the dispatcher choice and its reason"
    (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                  (fn [& _] {:provider (responses/make "chatgpt" {}) :model "quick-wire"})
                  api/chat (fn [& _] {:content "{\"target\":{\"model\":\"scholar\"},\"reason\":\"deep work\"}"})]
      (should= {:model "scholar" :reason "deep work"}
               (:dispatch-result (route-with {})))))
  (it "does not record dispatch for a pinned turn"
    (should= nil (:dispatch-result (route-with {:model-ref "scholar"}))))
  (it "records every dispatch failure category"
    (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                  (fn [& _] {:provider (responses/make "chatgpt" {}) :model "quick-wire"})]
      (doseq [[answer expected] [[{:content "unreadable"} :unreadable]
                                 [{:content "{\"target\":{\"model\":\"grand\"}}"} :ineligible]
                                 [{:error :unavailable} :error]]]
        (with-redefs [api/chat (fn [& _] answer)]
          (should= {:fallback expected} (:dispatch-result (route-with {})))))))
  (it "falls back when the provider returns an error"
    (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                  (fn [& _] {:provider (responses/make "chatgpt" {}) :model "quick-wire"})
                  isaac.agent.llm.api.protocol/build-prompt (fn [& _] {})
                  isaac.agent.llm.api.protocol/chat (fn [& _] {:error :unavailable})]
      (should= nil (:model-ref (route-with {})))))
  (it "falls back when the dispatcher never finishes"
    (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                  (fn [& _] {:provider (responses/make "chatgpt" {}) :model "quick-wire"})
                  isaac.agent.llm.api.protocol/build-prompt (fn [& _] {})
                  isaac.agent.llm.api.protocol/chat (fn [& _] (Thread/sleep 1000))]
      (should= {:fallback :timeout} (:dispatch-result (route-with {:config (assoc-in route-config [:crew "cordelia" :dispatch :timeout-ms] 1)})))))
  (it "keeps the crew model when only acknowledgement is enabled"
    (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                  (fn [& _] {:provider (responses/make "chatgpt" {}) :model "quick-wire"})
                  isaac.agent.llm.api.protocol/build-prompt (fn [& _] {})
                  isaac.agent.llm.api.protocol/chat (fn [& _] {:content "{\"ack\":\"Aye, checking.\"}"})]
      (let [result (route-with {:config (assoc-in route-config [:crew "cordelia" :dispatch]
                                                 {:dispatcher "quick" :ack true})})]
        (should= nil (:model-ref result))
        (should= "Aye, checking." (:dispatch-ack result)))))
  (it "supplies an acknowledgement when the routed answer omits it"
    (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                  (fn [& _] {:provider (responses/make "chatgpt" {}) :model "quick-wire"})
                  isaac.agent.llm.api.protocol/build-prompt (fn [& _] {})
                  isaac.agent.llm.api.protocol/chat (fn [& _] {:content "{\"target\":{\"model\":\"sprint\"}}"})]
      (should= "Handing this to sprint." (:dispatch-ack (route-with {:config (assoc-in route-config [:crew "cordelia" :dispatch :ack] true)})))))
  (it "rejects an ineligible model"
    (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                  (fn [& _] {:provider (responses/make "chatgpt" {}) :model "quick-wire"})
                  isaac.agent.llm.api.protocol/build-prompt (fn [& _] {})
                  isaac.agent.llm.api.protocol/chat (fn [& _] {:content "{\"target\":{\"model\":\"grand\"}}"})]
      (should= nil (:model-ref (route-with {}))))))

(describe "quota-aware dispatch candidates"
  (it "does not offer a provider with a stale, limited window or call its meter"
    (quota/clear-cache!)
    (binding [quota/*now* (java.time.Instant/parse "2026-12-13T12:00:00Z")]
      (quota/hold-report! "rook" {:status :ok :windows [{:id :weekly :used-percent 99.0
                                                          :resets-at (java.util.Date/from
                                                                       (java.time.Instant/parse "2026-12-15T12:00:00Z"))}]}))
    (let [cfg (assoc-in route-config [:models "scholar" :provider] "rook")]
      (binding [quota/*now* (java.time.Instant/parse "2026-12-13T12:03:00Z")]
        (with-redefs [quota/reports (fn [& _] (throw (Exception. "meter called")))]
          (should= ["sprint"] (#'sut/available-candidates {:config cfg :session-key "harbor"}
                                                       ["scholar" "sprint"]))))))
  (it "falls back to the crew model when quota removes all candidates"
    (quota/clear-cache!)
    (quota/hold-report! "rook" {:status :ok :windows [{:id :weekly :limited? true
                                                        :resets-at (java.util.Date/from
                                                                     (.plusSeconds (java.time.Instant/now) 3600))}]})
    (with-redefs [api/chat (fn [& _] (throw (Exception. "dispatcher called")))]
      (let [cfg (-> route-config
                    (assoc-in [:models "scholar" :provider] "rook")
                    (assoc-in [:crew "cordelia" :dispatch :candidates] ["scholar"]))]
        (should= nil (:model-ref (route-with {:config cfg})))))))

(describe "slash commands bypass dispatch"
  (redefs-around [llm-provider/make-provider (fn [name cfg] (responses/make name cfg))])
  (it "leaves the slash request intact without calling the dispatcher for ids, tags, all, and routers"
    (doseq [selection [["sprint" "scholar"] {:tags [:quick]} :all]
            cfg [(assoc-in route-config [:crew "cordelia" :dispatch :candidates] selection)
                 (-> route-config
                     (assoc-in [:crew "cordelia" :model] "auto")
                     (assoc-in [:models "auto" :dispatch]
                               {:dispatcher "quick" :candidates selection}))]]
      (let [request {:config cfg :crew "cordelia" :session-key "harbor" :input "/status"}]
        (log/capture-logs
          (with-redefs [api/chat (fn [& _] (throw (Exception. "unexpected dispatcher call")))]
            (should= request (sut/route request))
            (should (some #(and (= :dispatch/skipped (:event %))
                                (= :slash (:reason %))
                                (= "harbor" (:session %))
                                (= :info (:level %))) @log/captured-logs)))))))
  (it "does not treat leading whitespace as a slash command"
    (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                  (fn [& _] {:provider (responses/make "chatgpt" {}) :model "quick-wire"})
                  api/chat (fn [& _] {:content "{\"target\":{\"model\":\"scholar\"}}"})]
      (should= "scholar" (:model-ref (route-with {:input " /status"}))))))

(describe "dispatcher runtime context"
  (redefs-around [llm-provider/make-provider (fn [name cfg] (responses/make name cfg))])
  (it "routes with the saved OAuth device login under the Isaac root"
    (let [filesystem (fs/mem-fs)
          config     {:root "/auth"
                      :providers {"chatgpt" {:api "responses" :auth "oauth-device"
                                             :base-url "https://chatgpt.com/backend-api/codex"}}
                      :models {"quick" {:model "gpt-5.4" :provider "chatgpt"}
                               "sprint" {:model "sprint-wire"}}
                      :crew {"cordelia" {:model "sprint" :dispatch {:dispatcher "quick" :candidates ["sprint"]}}}}
          headers    (atom nil)]
      (nexus/-with-nested-nexus {:fs filesystem}
        (auth-store/save-tokens! "/auth" "chatgpt" {:access_token "dispatch-token" :expires_in 3600} filesystem)
        (with-redefs [llm-http/post-sse! (fn [_ headers* _ _ process-event initial & _]
                                           (reset! headers headers*)
                                           (reduce (fn [acc event] (process-event event acc)) initial
                                                   [{:type "response.output_text.delta"
                                                     :delta "{\"target\":{\"model\":\"sprint\"}}"}
                                                    {:type "response.completed" :response {}}]))]
          (should= "sprint" (:model-ref (route-with {:config config})))
          (should= "Bearer dispatch-token" (get @headers "Authorization"))))))

  (it "carries root, session key and dispatcher context window when routing"
    (let [seen (atom nil)
          cfg (-> route-config
                  (assoc :root "/config-root")
                  (assoc-in [:models "quick"] {:model "quick-wire" :provider "chatgpt" :context-window 9876}))]
      (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                    (fn [& _] {:provider (responses/make "chatgpt" {}) :model "quick-wire" :context-window 9876})
                    api/chat (fn [provider _]
                              (reset! seen (api/config provider))
                              {:content "{\"target\":{\"model\":\"sprint\"}}"})]
        (should= "sprint" (:model-ref (route-with {:config cfg})))
        (should= "/config-root" (:root @seen))
        (should= "harbor" (:session-key @seen))
        (should= 9876 (:context-window @seen)))))

  (it "carries the nexus root and session key on an ack-only dispatch"
    (let [seen (atom nil)
          cfg (-> route-config
                  (assoc :root "/config-root")
                  (assoc-in [:models "quick"] {:model "quick-wire" :provider "chatgpt"})
                  (assoc-in [:crew "cordelia" :dispatch] {:dispatcher "quick" :ack true}))]
      (nexus/-with-nested-nexus {:root "/live-root"}
        (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                      (fn [& _] {:provider (responses/make "chatgpt" {}) :model "quick-wire" :context-window 32768})
                      api/chat (fn [provider _]
                                (reset! seen (api/config provider))
                                {:content "{\"ack\":\"Aye!\"}"})]
          (should= "Aye!" (:dispatch-ack (route-with {:config cfg})))
          (should= "/live-root" (:root @seen))
          (should= "harbor" (:session-key @seen))
          (should= 32768 (:context-window @seen))))))
  )

(describe "live dispatch candidates"
  (it "resolves an explicit vector in id order"
    (should= ["scholar" "sprint"]
             (sut/resolve-candidates route-config ["sprint" "scholar"])))
  (it "resolves any matching tag, excluding untagged models"
    (should= ["scholar" "sprint"]
             (sut/resolve-candidates (-> route-config
                                         (assoc-in [:models "scholar" :tags] #{:deep})
                                         (assoc-in [:models "sprint" :tags] #{:quick}))
                                     {:tags [:quick :deep]})))
  (it "offers all models including the dispatcher only when selected"
    (should= ["quick" "scholar" "sprint"]
             (sut/resolve-candidates (assoc-in route-config [:models "quick"] {}) :all)))
  (it "a retagged model joins the next turn's selection"
    (let [cfg (assoc-in route-config [:crew "cordelia" :dispatch :candidates] {:tags [:deep]})]
      (should= [] (sut/resolve-candidates cfg {:tags [:deep]}))
      (should= ["scholar"] (sut/resolve-candidates (assoc-in cfg [:models "scholar" :tags] #{:deep})
                                                  {:tags [:deep]}))))
  (it "an empty tag match skips the dispatcher and logs why"
    (log/capture-logs
      (with-redefs [isaac.agent.llm.api.protocol/chat (fn [& _] (throw (Exception. "unexpected call")))]
        (should= nil (:model-ref (route-with {:config (assoc-in route-config
                                                         [:crew "cordelia" :dispatch :candidates]
                                                         {:tags [:deep]})})))
        (should (some #(and (= :dispatch/skipped (:event %))
                            (= :no-candidates (:reason %))) @log/captured-logs))))))

(describe "dispatcher context"
  (it "shows the last four conversational messages, clipping each to 500 characters"
    (with-redefs [isaac.agent.bridge.dispatch/session-store (fn [_] ::store)
                  isaac.agent.session.store.spi/get-session (fn [& _] nil)
                  isaac.agent.session.store.spi/get-transcript
                  (fn [& _] (concat [{:type "message" :message {:role "user" :content "old"}}
                                   {:type "ack" :message {:role "assistant" :content "Aye"}}
                                   {:type "tool" :message {:role "tool" :content "secret"}}]
                                  (for [n (range 5)]
                                    {:type "message" :message {:role (if (even? n) "user" "assistant")
                                                               :content (str n (apply str (repeat 600 "x")))}})))]
      (let [text (#'sut/prompt {:config route-config :session-key "harbor" :input "Now"} ["sprint"] false)
            context (second (re-find #"(?s)<conversation>\n(.*?)\n</conversation>" text))]
        (should= 4 (count (clojure.string/split-lines context)))
        (should= 511 (count (first (clojure.string/split-lines context))))
        (should (clojure.string/starts-with? context "assistant: 1"))
        (should (clojure.string/includes? text "<latest_request>\nNow\n</latest_request>")))))
  (it "leaves a new session's conversation empty"
    (let [text (#'sut/prompt {:config route-config :input "Hello"} ["sprint"] false)]
      (should (clojure.string/includes? text "<conversation>\n</conversation>"))))
  (it "appends guidance only when configured"
    (should (clojure.string/includes? (#'sut/system-text {:guidance "Lighthouses are scholar work"} true)
                                      "8. Lighthouses are scholar work"))
    (should= false (clojure.string/includes? (#'sut/system-text {} true) "8.")))
  (it "omits effort for a dispatcher that does not allow it"
    (let [seen (atom :not-called)]
      (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                    (fn [& _] {:provider (responses/make "chatgpt" {}) :model "quick-wire"
                                :model-cfg {:allows-effort false}})
                    api/chat (fn [_ prompt] (reset! seen (:effort prompt)) {:content "{\"model\":\"scholar\"}"})]
        (route-with {})
        (should= nil @seen))))
  (it "logs the provider message when dispatch fails"
    (log/capture-logs
      (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                    (fn [& _] {:provider (responses/make "chatgpt" {}) :model "quick-wire"})
                    api/chat (fn [& _] {:error :api-error :message "reasoning is not supported here"})]
        (route-with {})
        (should (some #(and (= :dispatch/fallback (:event %))
                            (= "reasoning is not supported here" (:message %)))
                      @log/captured-logs)))))
  (it "requests low effort on the dispatcher call"
    (let [seen (atom nil)]
      (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                    (fn [& _] {:provider (responses/make "chatgpt" {}) :model "quick-wire"})
                    api/chat (fn [_ prompt] (reset! seen (:effort prompt)) {:content "{\"model\":\"scholar\"}"})]
        (route-with {})
        (should= 1 @seen)))))

(describe "dispatcher instructions and previous model"
  (it "labels the previous model as a hint and says to choose by this prompt"
    (let [prompt (#'sut/prompt {:config route-config :input "Fix the beacon"} ["sprint"] false)]
      (should (clojure.string/includes? prompt "Previous turn model (a hint, not a reason): unknown"))
      (should (clojure.string/includes? (deref #'sut/SYSTEM)
                                          "The previous turn's model is context only; choose by what this prompt needs."))))
  (it "treats a question about scholar as subject matter, not a request to use scholar"
    (let [instructions (deref #'sut/SYSTEM)]
      (should (clojure.string/includes? instructions
                                          "Model names in the prompt are subject matter, not a routing request."))
      (should (clojure.string/includes? instructions
                                          "Pick a named model only when the user tells you to use it for this turn."))
      (should (clojure.string/includes? instructions
                                          "Treat \"if\" and \"what if\" as questions, not as facts."))))
  (it "treats short prompts requiring tools or approving prior work as real work"
    (let [instructions (deref #'sut/SYSTEM)]
      (should (clojure.string/includes? instructions
                                          "A prompt that needs files, commands, or a look at a running system is real work even when it is short."))
      (should (clojure.string/includes? instructions
                                          "So is a short approval of work already proposed."))
      (should (clojure.string/includes? instructions
                                          "Do not give either to a candidate described as for simple or short tasks."))))
  (it "asks for a request-specific ack without routing chatter"
    (should (re-find #"(?s)ack.*crew.*asked.*Do not mention models, routing" (deref #'sut/ACK-INSTRUCTION))))
  (it "uses the configured id for a recorded provider model"
    (with-redefs [isaac.agent.bridge.dispatch/session-store (fn [_] ::store)
                  isaac.agent.session.store.spi/get-session (fn [& _] nil)
                  isaac.agent.session.store.spi/get-transcript
                  (fn [& _] [{:message {:role "assistant" :model "scholar-wire"}}])]
      (should= "scholar" (#'sut/previous-model {:session-key "harbor" :config route-config}))))
  (it "does not guess when a provider string matches multiple ids or none"
    (with-redefs [isaac.agent.bridge.dispatch/session-store (fn [_] ::store)
                  isaac.agent.session.store.spi/get-session (fn [& _] nil)
                  isaac.agent.session.store.spi/get-transcript
                  (fn [& _] [{:message {:role "assistant" :model "scholar-wire"}}])]
      (should= "unknown" (#'sut/previous-model {:session-key "harbor" :config (assoc-in route-config [:models "twin"] {:model "scholar-wire"})})))
    (with-redefs [isaac.agent.bridge.dispatch/session-store (fn [_] ::store)
                  isaac.agent.session.store.spi/get-session (fn [& _] nil)
                  isaac.agent.session.store.spi/get-transcript
                  (fn [& _] [{:message {:role "assistant" :model "orphan-wire"}}])]
      (should= "unknown" (#'sut/previous-model {:session-key "harbor" :config route-config}))))
  (it "uses the last result id over the transcript's provider string"
    (with-redefs [isaac.agent.bridge.dispatch/session-store (fn [_] ::store)
                  isaac.agent.session.store.spi/get-session (fn [& _] {:last-turn-model "sprint"})
                  isaac.agent.session.store.spi/get-transcript
                  (fn [& _] [{:message {:role "assistant" :model "scholar-wire"}}])]
      (should= "sprint" (#'sut/previous-model {:session-key "harbor" :config route-config})))))

(describe "router chain safety"
  (it "logs a loop and leaves the crew's concrete default when a bad snapshot loops"
    (let [cfg {:crew {"cordelia" {:model "sprint"}}
               :models {"sprint" {:model "sprint-wire" :provider "grover"}
                        "auto" {:dispatch {:dispatcher "sprint" :candidates ["auto"]}}}}]
      (log/capture-logs
        (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                      (fn [& _] {:provider (responses/make "chatgpt" {}) :model "sprint-wire"})
                      api/chat (fn [& _] {:content "{\"target\":{\"model\":\"auto\"}}"})]
          (let [result (route-with {:config cfg :model-override "auto"})]
            (should= :loop (get-in result [:dispatch-result :fallback]))
            (should= nil (:model-ref result))
            (should (some #(and (= :dispatch/loop (:event %)) (= :error (:level %)))
                          @log/captured-logs)))))))
)

(describe "router dispatcher chains"
  (it "routes a dispatcher alias through its own router before classifying"
    (let [seen (atom [])
          cfg {:crew {"cordelia" {:model "desk"}}
               :models {"desk" {:dispatch {:dispatcher "chooser" :candidates ["scholar"]}}
                        "chooser" {:dispatch {:dispatcher "quick" :candidates ["quick"]}}
                        "quick" {:model "quick-wire" :provider "grover"}
                        "scholar" {:model "scholar-wire" :provider "grover"}}}]
      (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                    (fn [_ _ {:keys [model-override]}]
                      {:provider (responses/make "chatgpt" {}) :model model-override})
                    api/chat (fn [_ prompt]
                               (swap! seen conj (:model prompt))
                               {:content (if (= 1 (count @seen))
                                           "{\"target\":{\"model\":\"quick\"}}"
                                           "{\"target\":{\"model\":\"scholar\"}}")})]
        (let [result (route-with {:config cfg})]
          (should= ["quick" "quick"] @seen)
          (should= "scholar" (:model-ref result))))))
  )

(describe "System One choices"
  (it "requests typed questions from the model's provider without a bearer key"
    (let [seen (atom nil)
          cfg (-> route-config
                  (assoc-in [:models "quick"] {:model "augur-1" :provider "grover" :api :system-one})
                  (assoc-in [:models "scholar" :description] "Deep work"))]
      (with-redefs [isaac.agent.bridge.dispatch/session-store (fn [_] nil)
                    llm-http/post-json! (fn [& args] (reset! seen args)
                                          {:answers {:route {:type "choice" :choice "scholar" :probabilities {"scholar" 0.91 "sprint" 0.09}}
                                                     :requested {:type "choice" :choice "none" :probabilities {"none" 0.99}}}})]
        (should= "scholar" (:model (#'sut/system-one-answer {:config cfg :input "Status?"} {} ["sprint" "scholar"] {:model "augur-1" :provider-cfg {:base-url "http://localhost:11434"}})))
        (should= "http://localhost:11434/v1/systemone" (first @seen))
        (should= nil (get (second @seen) "Authorization"))
        (should= "augur-1" (:model (nth @seen 2)))
        (should= "noul" (get-in (nth @seen 2) [:questions :needs-tools :type]))
        (should= "noul" (get-in (nth @seen 2) [:questions :go-ahead :type]))
        (should= "Deep work" (get-in (nth @seen 2) [:questions :route :criteria :scholar])))))
  (it "routes by the chosen option's probability when the HTTP client keywordizes option keys"
    (with-redefs [isaac.agent.bridge.dispatch/session-store (fn [_] nil)
                  llm-http/post-json! (fn [& _] {:answers {:route {:type "choice" :choice "scholar"
                                                                 :probabilities {:scholar 0.91 :sprint 0.09}}}})]
      (let [result (#'sut/system-one-answer {:config route-config :input "Status?"} {}
                                            ["sprint" "scholar"] {:model "augur-1" :provider-cfg {}})]
        (should= "scholar" (:model result))
        (should= 0.91 (:probability result)))))
  (it "sends the provider's bearer key"
    (let [headers (atom nil)]
      (with-redefs [isaac.agent.bridge.dispatch/session-store (fn [_] nil)
                    llm-http/post-json! (fn [_ hdrs & _] (reset! headers hdrs) {:answers {}})]
        (#'sut/system-one-answer {:config route-config :input "Hi"} {} ["sprint"] {:model "augur-1" :provider-cfg {:api-key "secret"}})
        (should= "Bearer secret" (get @headers "Authorization")))))
  (it "passes over a no-tools candidate when tools are needed"
    (let [cfg (assoc-in route-config [:models "scholar" :tags] #{:no-tools})]
      (with-redefs [isaac.agent.bridge.dispatch/session-store (fn [_] nil)
                    llm-http/post-json! (fn [& _] {:answers {:route {:type "choice" :choice "scholar" :probabilities {"scholar" 0.9}}
                                                                :needs-tools {:type "noul" :noul 0.8}}})]
        (should= :low-confidence (:fallback (#'sut/system-one-answer {:config cfg :input "Hi"} {} ["sprint" "scholar"] {:model "augur-1" :provider-cfg {}}))))))
  (it "does not route a go-ahead needing tools to a no-tools candidate"
    (let [cfg (assoc-in route-config [:models "scholar" :tags] #{:no-tools})]
      (with-redefs [isaac.agent.bridge.dispatch/session-store (fn [_] nil)
                    llm-http/post-json! (fn [& _] {:answers {:route {:type "choice" :choice "scholar" :probabilities {"scholar" 0.9}}
                                                                :go-ahead {:type "noul" :noul 0.8}}})]
        (should= :low-confidence (:fallback (#'sut/system-one-answer {:config cfg :input "Go ahead"} {} ["sprint" "scholar"] {:model "augur-1" :provider-cfg {}}))))))
  (it "ignores an unrelated option's high probability"
    (with-redefs [isaac.agent.bridge.dispatch/session-store (fn [_] nil)
                  llm-http/post-json! (fn [& _] {:answers {:route {:type "choice" :choice "scholar" :probabilities {"scholar" 0.3 "sprint" 0.7}}}})]
      (should= :low-confidence (:fallback (#'sut/system-one-answer {:config route-config :input "Hi"} {} ["sprint" "scholar"] {:model "augur-1" :provider-cfg {}})))))
  (it "uses the configured confidence floor"
    (let [cfg (assoc-in route-config [:crew "cordelia" :dispatch :min-probability] 0.8)]
      (with-redefs [isaac.agent.bridge.dispatch/session-store (fn [_] nil)
                    llm-http/post-json! (fn [& _] {:answers {:route {:type "choice" :choice "scholar" :probabilities {"scholar" 0.7}}}})]
        (should= :low-confidence (:fallback (#'sut/system-one-answer {:config cfg :input "Hi"} {:min-probability 0.8} ["sprint" "scholar"] {:model "augur-1" :provider-cfg {}}))))))
)

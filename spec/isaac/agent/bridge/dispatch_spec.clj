(ns isaac.agent.bridge.dispatch-spec
  (:require
    [isaac.agent.bridge.dispatch :as sut]
    [isaac.foundation.logger :as log]
    [speclj.core :refer [describe it should= should]]))

(describe "dispatcher answers"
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
  (it "falls back when the provider returns an error"
    (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                  (fn [& _] {:provider ::provider :model "quick-wire"})
                  isaac.agent.llm.api.protocol/build-prompt (fn [& _] {})
                  isaac.agent.llm.api.protocol/chat (fn [& _] {:error :unavailable})]
      (should= nil (:model-ref (route-with {})))))
  (it "falls back when the dispatcher never finishes"
    (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                  (fn [& _] {:provider ::provider :model "quick-wire"})
                  isaac.agent.llm.api.protocol/build-prompt (fn [& _] {})
                  isaac.agent.llm.api.protocol/chat (fn [& _] (Thread/sleep 1000))]
      (should= nil (:model-ref (route-with {:config (assoc-in route-config [:crew "cordelia" :dispatch :timeout-ms] 1)})))))
  (it "keeps the crew model when only acknowledgement is enabled"
    (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                  (fn [& _] {:provider ::provider :model "quick-wire"})
                  isaac.agent.llm.api.protocol/build-prompt (fn [& _] {})
                  isaac.agent.llm.api.protocol/chat (fn [& _] {:content "{\"ack\":\"Aye, checking.\"}"})]
      (let [result (route-with {:config (assoc-in route-config [:crew "cordelia" :dispatch]
                                                 {:dispatcher "quick" :ack true})})]
        (should= nil (:model-ref result))
        (should= "Aye, checking." (:dispatch-ack result)))))
  (it "does not schedule an acknowledgement when the answer omits it"
    (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                  (fn [& _] {:provider ::provider :model "quick-wire"})
                  isaac.agent.llm.api.protocol/build-prompt (fn [& _] {})
                  isaac.agent.llm.api.protocol/chat (fn [& _] {:content "{\"target\":{\"model\":\"sprint\"}}"})]
      (should= nil (:dispatch-ack (route-with {:config (assoc-in route-config [:crew "cordelia" :dispatch :ack] true)})))))
  (it "rejects an ineligible model"
    (with-redefs [isaac.agent.config.resolve/resolve-crew-context
                  (fn [& _] {:provider ::provider :model "quick-wire"})
                  isaac.agent.llm.api.protocol/build-prompt (fn [& _] {})
                  isaac.agent.llm.api.protocol/chat (fn [& _] {:content "{\"target\":{\"model\":\"grand\"}}"})]
      (should= nil (:model-ref (route-with {}))))))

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

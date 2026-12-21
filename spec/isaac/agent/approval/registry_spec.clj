(ns isaac.agent.approval.registry-spec
  (:require
    [clojure.string :as str]
    [isaac.agent.approval.registry :as sut]
    [isaac.agent.approval.source :as source]
    [isaac.agent.spec-helper :as helper]
    [isaac.foundation.logger :as log]
    [speclj.core :refer [describe it should-not should=]]))

(defn stables []
  (reify source/ApprovalSource
    (pending [_] [{:id "req-3" :summary "Fetch the wheelbarrow"}])
    (approve [_ id proof]
      (when (and (= "req-3" id) (= "  signed hére\r\nsecond line\n" proof)) :approved))
    (deny [_ _])))

(defn sandpit []
  (reify source/ApprovalSource
    (pending [_] (lazy-seq (throw (ex-info "confidential summary" {}))))
    (approve [_ _ proof] (throw (ex-info proof {:proof proof})))
    (deny [_ id] (throw (ex-info "could not deny" {:id id})))))

(defn broken [] (throw (ex-info "could not construct" {})))

(def module-index
  {:isaac.stables {:manifest {:isaac.agent/approval-sources
                              {:stables {:factory 'isaac.agent.approval.registry-spec/stables}}}}
   :isaac.mire    {:manifest {:isaac.agent/approval-sources
                             {:sandpit {:factory 'isaac.agent.approval.registry-spec/sandpit}
                              :broken  {:factory 'isaac.agent.approval.registry-spec/broken}}}}})

(defn log-fields []
  (mapv #(select-keys % [:level :event :source :id]) @log/captured-logs))

(describe "approval registry"
  (helper/with-captured-logs)

  (it "lists healthy sources even when a factory or lazy request list throws"
    (should= [{:source "stables" :id "req-3" :summary "Fetch the wheelbarrow"}]
             (sut/pending (sut/sources module-index)))
    (should= [{:level :warn :event :approval/source-failed :source "broken"}
              {:level :warn :event :approval/source-failed :source "sandpit"}]
             (log-fields))
    (should-not (str/includes? (pr-str @log/captured-logs) "confidential summary")))

  (it "passes the exact request id and proof to the selected source"
    (let [entry (get (sut/sources module-index) "stables")]
      (should= :approved (sut/approve! entry "req-3" "  signed hére\r\nsecond line\n"))
      (should= [{:level :info :event :approval/approved :source "stables" :id "req-3"}] (log-fields))))

  (it "refuses unless the source explicitly returns approved"
    (let [entry (get (sut/sources module-index) "stables")]
      (should= :refused (sut/approve! entry "req-3" "not approved"))
      (should= [{:level :warn :event :approval/refused :source "stables" :id "req-3"}] (log-fields))))

  (it "reports approval failure without logging exception data or proof"
    (let [entry (get (sut/sources module-index) "sandpit")]
      (should= :source-failed (sut/approve! entry "req-3" "confidential proof"))
      (should= [{:level :warn :event :approval/source-failed :source "sandpit" :id "req-3"}] (log-fields))
      (should-not (str/includes? (pr-str @log/captured-logs) "confidential proof"))))

  (it "does not report a throwing denial as successful"
    (let [entry (get (sut/sources module-index) "sandpit")]
      (should= :source-failed (sut/deny! entry "req-3"))
      (should= [{:level :warn :event :approval/source-failed :source "sandpit" :id "req-3"}] (log-fields))))
  )

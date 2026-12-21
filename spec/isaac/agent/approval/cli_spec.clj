(ns isaac.agent.approval.cli-spec
  (:require
    [isaac.agent.approval.cli :as sut]
    [isaac.agent.approval.source :as source]
    [isaac.agent.spec-helper :as helper]
    [isaac.foundation.cli.api :as cli-api]
    [isaac.foundation.cli.host :as host]
    [speclj.core :refer [describe it should=]])
  (:import (java.io StringReader StringWriter)))

(def requests (atom []))

(defn greenhouse []
  (reify source/ApprovalSource
    (pending [_] [{:id "req-3" :summary "Open the greenhouse"}])
    (approve [_ id proof] (swap! requests conj [:approve id proof]) :approved)
    (deny [_ id] (swap! requests conj [:deny id]))))

(def config
  {:module-index {:isaac.plants {:manifest {:isaac.agent/approval-sources
                                            {:garden/greenhouse {:factory 'isaac.agent.approval.cli-spec/greenhouse}}}}}})

(defn run-approvals [args]
  (let [output (StringWriter.)]
    (binding [*out* output]
      (let [exit-code (cli-api/run :approvals {:_raw-args args :config config})]
        [exit-code (str output)]))))

(describe "approvals CLI"
  (helper/with-captured-logs)

  (it "lists a qualified source id so the same name can be used to approve or deny"
    (should= [0 "garden/greenhouse  req-3  Open the greenhouse\n"] (run-approvals [])))

  (it "preserves all stdin characters, including whitespace and trailing newline"
    (reset! requests [])
    (let [proof " signed hére\r\nsecond line\n"]
      (with-redefs [host/in #(StringReader. proof)]
        (should= [0 "approved garden/greenhouse req-3\n"]
                 (run-approvals ["approve" "garden/greenhouse" "req-3"])))
      (should= [[:approve "req-3" proof]] @requests)))

  (it "denies a request without accessing stdin"
    (reset! requests [])
    (with-redefs [host/in #(throw (ex-info "must not access stdin" {}))]
      (should= [0 "denied garden/greenhouse req-3\n"]
               (run-approvals ["deny" "garden/greenhouse" "req-3"])))
    (should= [[:deny "req-3"]] @requests))

  (it "rejects an unknown source without accessing stdin"
    (with-redefs [host/in #(throw (ex-info "must not access stdin" {}))]
      (should= [1 "unknown approval source: nowhere\n"] (run-approvals ["approve" "nowhere" "req-3"]))))

  (it "rejects incomplete commands"
    (should= [1 (str "Usage: isaac " sut/USAGE "\n")] (run-approvals ["approve" "garden/greenhouse"])))
  )

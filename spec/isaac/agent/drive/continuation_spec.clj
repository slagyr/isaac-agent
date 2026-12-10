(ns isaac.agent.drive.continuation-spec
  (:require
    [isaac.agent.attention :as attention]
    [isaac.agent.comm.protocol :as comm]
    [isaac.agent.drive.continuation :as sut]
    [isaac.foundation.logger :as log]
    [speclj.core :refer [describe it should should= should-be-nil should-not]]))

(describe "continuation plan"
  (it "continues only a wrapped-up turn, and only while the budget remains"
    (let [wrapped {:ended-by :cycle-limit :exhaustion :wrapped-up}]
      (should-be-nil (#'sut/continuation-plan {:ended-by :reply} 0 2))
      (should-be-nil (#'sut/continuation-plan {:ended-by :cycle-limit :exhaustion :stopped} 0 2))
      (should= {:action :continue :continuation 1 :budget 2}
               (#'sut/continuation-plan wrapped 0 2))
      (should= {:action :exhausted :continuation 2 :budget 2}
               (#'sut/continuation-plan wrapped 2 2))))

  (it "reads the continuation count off the charge origin"
    (should= 0 (#'sut/continuation-count {}))
    (should= 2 (#'sut/continuation-count {:origin {:kind :memory :continuation 2}}))))

(deftype ExhaustionFailingComm [])

(extend ExhaustionFailingComm
  comm/Comm
  (merge comm/defaults
         {:on-bulletin (fn [_ _ _]
                         (throw (IllegalStateException. "secret-token-123")))}))

(describe "advisory continuation exhaustion bulletin"
  (it "returns the completed reply and logs a safe warning when exhaustion delivery fails"
    (let [reply {:content "Here is my wrap-up" :ended-by :cycle-limit :exhaustion :wrapped-up}
          notified (atom false)]
      (with-redefs [attention/maybe-notify-continuations-exhausted!
                    (fn [& _] (reset! notified true))]
        (log/capture-logs
          (should= reply (sut/maybe-continue!
                           {:cycle {:continuations 0} :config {}}
                           {} (->ExhaustionFailingComm) "exhausted-lost" reply))
          (should= true @notified)
          (let [warnings (filter #(= :comm/bulletin-failed (:event %)) @log/captured-logs)
                entry (first warnings)]
            (should= 1 (count warnings))
            (should= :warn (:level entry))
            (should= "exhausted-lost" (:session entry))
            (should= :turn/continuations-exhausted (:kind entry))
            (should= "java.lang.IllegalStateException" (:ex-class entry))
            (should-not (contains? entry :error))
            (should-not (contains? entry :root-error))
            (should-not (re-find #"secret-token-123" (pr-str entry))))))))
)

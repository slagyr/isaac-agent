(ns isaac.approvals.lockbox
  (:require [isaac.agent.approval.source :as source]))

(defn approval-source []
  (reify source/ApprovalSource
    (pending [_] [{:id "req-7" :summary "login to staging.example (lease 15m)"}])
    (approve [_ id proof]
      (if (and (= "req-7" id) (= "stella-signed" proof)) :approved :refused))
    (deny [_ id]
      (when-not (= "req-7" id)
        (throw (ex-info "No such request" {}))))))

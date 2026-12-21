(ns isaac.approvals.quicksand
  (:require [isaac.agent.approval.source :as source]))

(defn- fail! []
  (throw (ex-info "The request sank into quicksand" {})))

(defn approval-source []
  (reify source/ApprovalSource
    (pending [_] (fail!))
    (approve [_ _ _] (fail!))
    (deny [_ _] (fail!))))

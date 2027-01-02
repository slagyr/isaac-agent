(ns isaac.agent.approval.steps.notifier-steps
  (:require
    [gherclj.core :refer [defgiven defwhen helper!]]
    [isaac.agent.approval.helpers.notifier :as notifier]))

(helper! isaac.agent.approval.helpers.notifier)

(defgiven "the lockbox has these requests:" notifier/set-lockbox-requests!)
(defwhen "the approval notifier ticks" notifier/tick!)

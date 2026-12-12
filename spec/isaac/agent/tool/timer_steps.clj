(ns isaac.agent.tool.timer-steps
  (:require
    [gherclj.core :refer [defgiven defwhen defthen helper!]]
    [isaac.agent.tool.timer-helpers]))

(helper! isaac.agent.tool.timer-helpers)

(defgiven "a queued timer turn for the session" isaac.agent.tool.timer-helpers/queued-timer!)
(defgiven "a timer turn the worker has claimed" isaac.agent.tool.timer-helpers/claimed-timer!)
(defgiven "a timer turn that finished with outcome {outcome:string}" isaac.agent.tool.timer-helpers/finished-timer!)
(defgiven "a timer turn that finished with no outcome" isaac.agent.tool.timer-helpers/finished-without-outcome!)
(defgiven "a timer turn that was absorbed into the session's current turn" isaac.agent.tool.timer-helpers/absorbed-timer!)
(defgiven "no timer with handle {handle:string}" isaac.agent.tool.timer-helpers/unknown-timer!)
(defwhen "cancel reads the pending snapshot and a worker claims that turn before the write" isaac.agent.tool.timer-helpers/cancel-after-claim!)
(defwhen "the session cancels that timer" isaac.agent.tool.timer-helpers/cancel-timer!)
(defwhen #"the session cancels \"([^\"]+)\"" isaac.agent.tool.timer-helpers/cancel-handle!)
(defthen "cancel reports {message:string}" isaac.agent.tool.timer-helpers/cancel-reports)
(defthen "the turn stays running" isaac.agent.tool.timer-helpers/turn-stays-running)

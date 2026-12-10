(ns isaac.agent.throwable-sites-spec
  "Catch sites log exception classes, never messages."
  (:require
    [isaac.agent.bridge.core :as bridge]
    [isaac.agent.drive.observer :as observer]
    [isaac.agent.resource-pool :as pool]
    [isaac.foundation.logger :as log]
    [speclj.core :refer [after describe it should-not-contain should=]]))

(defn- logged [event]
  (first (filter #(= event (:event %)) @log/captured-logs)))

(defn- should-log [expected event]
  (let [entry (logged event)]
    (should= expected (select-keys entry (keys expected)))
    (should-not-contain :root-ex-class entry)))

(describe "throwable log fields at catch sites"

  (after (pool/set-wake-hook! nil))

  (it "logs :pool/wake-failed with only the class"
    (pool/set-wake-hook! (fn [] (throw (IllegalStateException. "hook jammed"))))
    (log/capture-logs
      (#'pool/nudge-wake!)
      (should-log {:level :warn :error "java.lang.IllegalStateException" :ex-class "java.lang.IllegalStateException"}
                  :pool/wake-failed)))

  (it "logs :pool/release-failed with only the class"
    (let [boom (reify pool/ResourcePool
                 (try-acquire [_ _] nil)
                 (release! [_ _] (throw (Exception. "berth exploded"))))]
      (log/capture-logs
        (#'pool/release-one! {:resource-pool boom :token :t})
        (should-log {:level :warn :error "java.lang.Exception" :ex-class "java.lang.Exception"}
                    :pool/release-failed))))

  (it "logs :turn/finalization-step-failed with the step and class"
    (log/capture-logs
      (#'bridge/isolate-cleanup! :clear-turn-marker #(throw (RuntimeException. "marker stuck")))
      (should-log {:level    :warn
                   :step     :clear-turn-marker
                   :error    "java.lang.RuntimeException"
                   :ex-class "java.lang.RuntimeException"}
                  :turn/finalization-step-failed)))

  (it "logs :turn/observer-failed with the method and class"
    (let [obs (reify observer/TurnObserver
                (on-turn-started [_ _] (throw (Exception. "lookout exploded")))
                (on-turn-ended [_ _ _])
                (on-turn-died [_ _ _]))]
      (log/capture-logs
        (#'observer/invoke-one obs :on-turn-started {:session-key "crows-nest"} nil)
        (should-log {:level    :warn
                     :method   :on-turn-started
                     :error    "java.lang.Exception"
                     :ex-class "java.lang.Exception"}
                    :turn/observer-failed)))))

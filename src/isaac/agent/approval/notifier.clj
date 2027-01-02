(ns isaac.agent.approval.notifier
  "Poll module sources independently; send only through the outbound queue."
  (:require
    [isaac.agent.approval.registry :as registry]
    [isaac.agent.comm.delivery.queue :as queue]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.logger :as log]
    [isaac.foundation.nexus :as nexus]
    [isaac.foundation.scheduler.runtime :as scheduler])
  (:import (java.util.concurrent TimeUnit)))

(def ^:private POLL-MS 5000)
(def ^:private TIMEOUT-MS 3000)
(def ^:private TASK-ID :approvals/tick)

(defn- monotonic-ms [] (.toMillis TimeUnit/NANOSECONDS (System/nanoTime)))

(defn create
  "Create process-local notification state. Clock and timeout can be injected."
  ([] (create {}))
  ([{:keys [now-ms timeout-ms] :or {now-ms monotonic-ms timeout-ms TIMEOUT-MS}}]
   {:state (atom {}) :now-ms now-ms :timeout-ms timeout-ms}))

(defn- mark-health! [state source failed?]
  (when (not= failed? (true? (get-in @state [source :failed?])))
    (swap! state assoc-in [source :failed?] failed?)
    (if failed?
      (log/warn :approval/source-failed :source source)
      (log/info :approval/source-recovered :source source))))

(defn- enqueue-new! [state source notify requests]
  (doseq [{:keys [id summary message link quiet]} requests
          :when (and (not quiet) (not (contains? (get-in @state [source :sent]) id)))]
    (try
      (queue/enqueue! (assoc notify
                       :comm (keyword (:comm notify))
                       :content (str (or message summary) (when link (str " " link)))
                       :origin {:kind :approval}))
      (swap! state update-in [source :sent] (fnil conj #{}) id)
      (catch Exception _
        ;; Queue failures can retry next poll. Exception data may contain the record.
        (log/error :approval/enqueue-failed :source source)))))

(defn- collect-requests [entry]
  (try
    (binding [log/*quiet?* true]
      (registry/pending-from entry))
    (catch Throwable _ :failed)))

(defn- finish-poll! [{:keys [state now-ms]} source notify requests]
  (locking state
    (let [{:keys [deadline expired?]} (get-in @state [source :poll])]
      (try
        (when-not (or (::stopped? @state) expired?)
          (let [failed? (or (= :failed requests) (>= (now-ms) deadline))]
            (mark-health! state source failed?)
            (when-not failed?
              (enqueue-new! state source notify requests))))
        (finally (swap! state update source dissoc :poll))))))

(defn- start-poll! [{:keys [state now-ms timeout-ms] :as notifier} source entry notify]
  (let [done   (promise)
        run!   (bound-fn []
                 (try
                   (finish-poll! notifier source notify (collect-requests entry))
                   (finally (deliver done :done))))
        thread (doto (Thread. ^Runnable run! "isaac-approval-poll") (.setDaemon true))]
    (swap! state assoc-in [source :poll] {:thread thread :deadline (+ (now-ms) timeout-ms)})
    (.start thread)
    done))

(defn- expire-polls! [{:keys [state now-ms]}]
  (doseq [[source {:keys [poll]}] @state
          :when (and poll (not (:expired? poll)) (>= (now-ms) (:deadline poll)))]
    ;; Interrupt once, but do not free the slot until the thread actually exits.
    (swap! state assoc-in [source :poll :expired?] true)
    (mark-health! state source true)
    (.interrupt ^Thread (:thread poll))))

(defn tick!
  "Start one poll per idle source without waiting. Returns completion promises for new polls."
  [{:keys [state] :as notifier} config]
  (locking state
    (when-not (::stopped? @state)
      (expire-polls! notifier)
      (let [notify (get-in config [:approvals :notify])]
        (when (:comm notify)
          (into [] (keep (fn [[source entry]]
                           (when-not (get-in @state [source :poll])
                             (start-poll! notifier source entry notify))))
                (registry/sources (:module-index config))))))))

(defn start! [_]
  (let [notifier (create)
        sched    (nexus/get :scheduler)]
    (scheduler/schedule! sched {:id TASK-ID
                                :trigger {:kind :interval :ms POLL-MS}
                                :coalesce :skip
                                :handler (fn [_] (tick! notifier (loader/snapshot "approval notifier tick")))})
    {:scheduler sched :notifier notifier}))

(defn stop! [{:keys [scheduler notifier]}]
  (scheduler/cancel! scheduler TASK-ID)
  (let [state (:state notifier)]
    (locking state
      (swap! state assoc ::stopped? true)
      (doseq [[_ {:keys [poll]}] @state :when poll]
        (.interrupt ^Thread (:thread poll))))))

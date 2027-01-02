(ns isaac.agent.comm.delivery.worker
  (:require
    [isaac.agent.comm.allow :as allow]
    [isaac.agent.comm.delivery.queue :as queue]
    [isaac.agent.comm.protocol :as comm]
    [isaac.foundation.config.loader :as loader]
    [isaac.agent.comm.registry :as comm-registry]
    [isaac.foundation.logger :as log]
    [isaac.foundation.nexus :as nexus]
    [isaac.foundation.scheduler.runtime :as scheduler]
    [isaac.agent.tool.memory :as memory]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.session.store.sidecar :as sidecar])
  (:import
    (java.time Instant)))

(def default-tick-ms 10000)

(def ^:private delays-ms
  {1 1000
   2 5000
   3 30000
   4 120000
   5 600000})

(defn- backoff-ms [attempts]
  (get delays-ms attempts))

(defn- approval? [record]
  (= :approval (get-in record [:origin :kind])))

(defn- audit-fields
  "Structured fields shared by the :comm.delivery/* audit events. The
   comm's :result carries the failure reason; without it the log says only
   that something failed."
  ([record] (audit-fields record nil))
  ([record result]
   ;; Reading only :target logged `:target nil` on every iMessage line,
   ;; which reads as "this record has no recipient" during diagnosis.
   (let [target (allow/record-target record)]
     (cond-> {:id   (:id record)
              :comm (:comm record)}
       (some? target)          (assoc :target target)
       (some? (:crew record))  (assoc :crew (:crew record))
       (some? (:session record)) (assoc :session (:session record))
       (and (not (approval? record)) (some? (:error result))) (assoc :error (:error result))))))

(defn- dead-letter! [record attempts reason result]
  (queue/move-to-failed! (:id record) {:attempts attempts})
  (log/error :comm.delivery/dead-lettered
             (assoc (audit-fields record result)
                    :attempts attempts
                    :reason   reason)))

(defn send! [record]
  (let [slots (:comms (loader/snapshot "delivery worker tick"))
        slot  (:comm record)
        slot-cfg (or (get slots slot) (get slots (keyword slot)) (get slots (some-> slot name)))]
    (if-not (allow/allowed? slot-cfg record)
      (do
        (log/warn :comm/outbound-refused :comm (:comm record) :target (allow/record-target record))
        {:ok false :transient? false :error :comm/outbound-refused})
      (if-let [comm-inst (comm-registry/comm-for (:comm record))]
        ;; A transport can log a rejected payload or response body. The queue
        ;; keeps its own delivery audit without exposing approval words or links.
        (binding [log/*quiet?* (or log/*quiet?* (approval? record))]
          (comm/send! comm-inst record))
        {:ok false :transient? false}))))

(defn- due? [record now]
  (if-let [next-attempt-at (:next-attempt-at record)]
    (not (.isAfter (Instant/parse next-attempt-at) now))
    true))

(defn- reschedule! [now record result]
  (let [attempts (inc (:attempts record 0))]
    (if-let [delay-ms (backoff-ms attempts)]
      (if (= attempts 5)
        (dead-letter! record attempts :exhausted result)
        (do
          (log/info :comm.delivery/attempt-failed
                    (assoc (audit-fields record result) :attempts attempts))
          (queue/update-pending! (:id record) {:attempts        attempts
                                               :next-attempt-at (str (.plusMillis now delay-ms))})))
      (dead-letter! record attempts :exhausted result))))

(defn- sender-label [record]
  (let [crew    (not-empty (str (:crew record)))
        session (not-empty (str (:session record)))]
    (if (and crew session)
      (str "crew " crew " from session " session)
      (name (get-in record [:origin :kind] :unknown)))))

(defn- note-target! [record result]
  (when-let [target (:target result)]
    (let [sessions-store (or (store/registered-store)
                             (sidecar/create-store (nexus/get :root)))
          key            (str (name (keyword (:comm record))) ":" target)]
      (doseq [session (store/list-sessions sessions-store)
              :when (and (contains? (:comms session) key)
                         (not= (:session record) (:id session)))]
        (store/append-message! sessions-store (:id session)
                               {:role "assistant"
                                :content (str (when-let [marker (:marker result)] (str marker " "))
                                              "[sent here by " (sender-label record) "] " (:content record))})))))

(defn- process-record! [now record]
  (when (due? record now)
    (let [result (try
                   (send! record)
                   (catch Exception e
                     {:error (.getMessage e) :ok false :transient? true}))]
      (cond
        (:ok result)
        (do
          (log/info :comm.delivery/delivered
                    (assoc (audit-fields record) :attempts (:attempts record 0)))
          (when-not (approval? record) (note-target! record result))
          (queue/delete-pending! (:id record)))

        (:defer? result)
        (log/info :comm.delivery/deferred (audit-fields record result))

        (false? (:transient? result))
        (dead-letter! record (:attempts record 0) :permanent result)

        :else
        (reschedule! now record result)))))

(defn tick!
  [{:keys [now]}]
  (let [now (or now (memory/now))]
    (doseq [record (queue/list-pending)]
      (process-record! now record))))

(defn start!
  [{:keys [tick-ms]
    :or   {tick-ms default-tick-ms}}]
  (let [shared-scheduler (or (nexus/get :scheduler)
                             (throw (ex-info "delivery worker requires :scheduler in isaac.foundation.nexus" {})))]
    (scheduler/schedule! shared-scheduler
                         {:id      :delivery/tick
                          :trigger {:kind :interval :ms tick-ms}
                          :handler (fn [_] (tick! {}))})
    {:scheduler shared-scheduler
     :task-id   :delivery/tick}))

(defn stop! [{:keys [scheduler task-id]}]
  (when scheduler
    (scheduler/cancel! scheduler task-id)))

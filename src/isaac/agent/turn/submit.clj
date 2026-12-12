(ns isaac.agent.turn.submit
  "Queue-only Agent turn submission for other in-process modules."
  (:require
    [isaac.foundation.config.loader :as loader]
    [isaac.agent.drive.observer :as observer]
    [isaac.agent.resource-pool :as pool]
    [isaac.agent.frequencies :as frequencies]
    [isaac.agent.session.store.spi :as sessions]
    [isaac.agent.turn.queue :as queue]
    [isaac.agent.turn.worker :as worker]))

(defn submit!
  "Accept one durable, keyed turn without running it. Returns its stable request record."
  [{:keys [root config frequencies resource-pools observers prompt preamble cycle id key origin from crew effort] :as request}]
  (let [cfg         (or config (loader/snapshot "turn submit"))
        pool-refs   (mapv keyword resource-pools)
        pools       (pool/resolve-submitted cfg pool-refs)
        ;; Normalize once here so the record persisted below already carries
        ;; a vector :session — the wake-time re-resolution (isaac.agent.turn.worker/
        ;; wake-charge) reads :frequencies straight off the durable record and
        ;; must see the same shape submit-time resolution used (isaac-n8rb).
        frequencies (frequencies/normalize frequencies)
        resolved    (when-not (:error pools)
                      (frequencies/resolve-session-targets frequencies (sessions/registered-store) cfg))
        obs         (when (and resolved (not (:error resolved)))
                      (observer/resolve-submitted observers))
        sender      (or from {:kind :submit})
        for-party   (or (:for request) (when (= :handle (:kind sender)) sender))
        error       (or (:error pools) (:error resolved) (:error obs))]
    (when error
      (throw (ex-info (or (:message pools) (:message resolved) (:message obs) (name error))
                      {:reason error})))
    (when (and (:session frequencies) (not (:session-key resolved)))
      (throw (ex-info "turn submission requires an existing session" {:frequencies frequencies})))
    (let [accepted (binding [queue/*root* (or root (loader/root))]
                     (queue/enqueue! (cond-> {:input          prompt
                                             :key            key
                                             :origin         (or origin {:kind :submit})
                                             :from           sender
                                             :resource-pools pool-refs
                                             :observers      observers
                                             :state          :queued}
                                       for-party (assoc :for for-party)
                                       (contains? request :names-speakers)
                                       (assoc :names-speakers (:names-speakers request))
                                       (some? id) (assoc :id id)
                                       (some? preamble) (assoc :preamble preamble)
                                       (some? cycle) (assoc :cycle cycle)
                                       (some? crew) (assoc :crew crew)
                                       (some? effort) (assoc :effort effort)
                                       (:session frequencies) (assoc :session (:session-key resolved)
                                                                     :frequencies frequencies)
                                       (not (:session frequencies)) (assoc :frequencies frequencies))))]
      ;; Durable acceptance precedes the nudge. A running turn may still own
      ;; this session; its release and the periodic tick retry admission.
      (when-not (:already-accepted? accepted)
        (worker/wake!))
      accepted)))

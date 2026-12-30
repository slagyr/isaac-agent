(ns isaac.agent.bridge.resume
  (:require
    [clojure.set :as set]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.fs :as fs]
    [isaac.agent.throwable :as throwable]
    [isaac.foundation.logger :as log]
    [isaac.foundation.nexus :as nexus]
    [isaac.agent.resource-pool :as pool]
    [isaac.agent.bridge.cancellation :as cancellation]
    [isaac.agent.drive.observer :as observer]
    [isaac.agent.session.store.impl-common :as store-common]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.tool.monitor :as monitor]
    [isaac.agent.turn.queue :as queue])
  (:import
    (java.time Instant)))

(def default-resume-window-ms 600000)

(def ^:private resume-note
  "interrupted by a restart; continue from the transcript.")

(def ^:private synthesized-tool-result
  "Interrupted before/during execution; result unknown — verify side effects before repeating.")

(defn- filesystem []
  (or (fs/instance) (nexus/get :fs) (fs/real-fs)))

(defn- instant->epoch-ms [v]
  (cond
    (instance? Instant v) (.toEpochMilli ^Instant v)
    (string? v) (.toEpochMilli (Instant/parse v))
    (number? v) (long v)
    :else (throw (ex-info "resume requires Instant, ISO string, or epoch ms" {:now v}))))

(defn- marker-time-ms [marker]
  (some-> (or (:interrupted-at marker) (:started-at marker)) instant->epoch-ms))

(defn- comm-stale?
  "Only an interactive turn goes stale. Every other source is a work order:
   nobody is waiting on it, so however old it is, it still wants doing."
  [marker window-ms now-ms]
  (and (= :comm (:source marker))
       (when-let [t (marker-time-ms marker)]
         (> (- now-ms t) window-ms))))

(defn- dangling-tool-call-ids [transcript]
  (let [tool-call-ids (->> transcript
                           (filter #(= "message" (:type %)))
                           (mapcat store-common/entry-toolcall-ids)
                           set)
        tool-result-ids (->> transcript
                             (filter #(= "message" (:type %)))
                             (keep (fn [entry]
                                     (when (= "toolResult" (get-in entry [:message :role]))
                                       (or (get-in entry [:message :toolCallId])
                                           (get-in entry [:message :id])
                                           (:id entry)))))
                             set)]
    (seq (set/difference tool-call-ids tool-result-ids))))

(defn- repair-dangling-tool-calls! [sess session-id]
  (let [transcript (store/get-transcript sess session-id)
        dangling   (dangling-tool-call-ids transcript)]
    (when (seq dangling)
      (log/warn :resume/transcript-repair
                :session session-id
                :repair :dangling-tool-call
                :tool-call-ids (vec dangling))
      (doseq [call-id dangling]
        (store/append-message! sess session-id
                                {:role       "toolResult"
                                 :toolCallId call-id
                                 :content    synthesized-tool-result}))
      true)))

(defn- session-store
  "The crew policy for a session id. The session record read is a primitive
   (policy-neutral); everything transcript-shaped goes through the policy."
  [session-store cfg session-id]
  session-store)

(defn- repair-transcript! [session-store cfg session-id]
  (let [sess session-store]
    (or (store/repair-transcript! sess session-id)
        (repair-dangling-tool-calls! sess session-id))))

(defn- same-session? [session-id record]
  (= session-id (store/canonical-session-key (:session record))))

(defn- queue-record-for-session [session-id id]
  (when-let [record (queue/read-held id)]
    (when (same-session? session-id record) record)))

(defn- subagent-record? [record]
  (= :subagent (get-in record [:origin :kind])))

(defn- shutdown-marker-without-id? [marker]
  (and (:suspended marker)
       (nil? (:turn-id marker))
       (nil? (:retry-at marker))
       ;; Older ordinary queue markers used the default :cli source for children.
       (or (= :subagent (:source marker))
           (and (= :cli (:source marker)) (#{:clean :unclean} (:boundary marker))))))

(defn- legacy-record-for-session [session-id marker]
  (or (when-let [id (:turn-id marker)]
        (let [record (queue-record-for-session session-id id)]
          (when (subagent-record? record) record)))
      (->> (queue/all-turns)
           (filter #(and (same-session? session-id %)
                         (or (= :running (:state %))
                             (queue/parked? %)
                             (and (= :suspended (:state %))
                                  (subagent-record? %)
                                  (shutdown-marker-without-id? marker)))))
           (sort-by :created-at)
           last)))

(defn- interrupted-record [session-id marker]
  (if-let [id (:queue-turn-id marker)]
    (queue-record-for-session session-id id)
    (legacy-record-for-session session-id marker)))

(defn- resumed-observers
  "The marker owns weather-parked observers; restart markers have none, so
   carry the interrupted record's observers and its original request id."
  [marker old-record]
  (if (:observers marker)
    {:observers (:observers marker) :observer-turn-id (:turn-id marker)}
    (when (seq (:observers old-record))
      {:observers        (:observers old-record)
       :observer-turn-id (or (:observer-turn-id old-record) (:id old-record))})))

(defn- lease-resume-keys [leases]
  (into {} (keep (fn [{:keys [pool resume-key] :as lease}]
                   (when (contains? lease :resume-key)
                     [(keyword pool) resume-key]))) leases))

(defn- enqueue-resume-turn!
  "Parks the resumed turn in the normal turn queue (isaac-yxch). Resume is
   recovery work, not boot work: the scan hands the turn over and returns, so
   starting the components never waits on a turn that may legitimately run for
   minutes. The queue worker drives it and logs its own outcome.

   If the interrupted turn has a queue record, that record is closed (:state :finished, :outcome :interrupted,
   :resumed-by the new record's id) and the new record carries :resumes
   naming it (isaac-ziqg) — a resumed turn closes the record it replaces."
  [{:keys [session-store root]} session-id marker]
  (try
    ;; The note is persisted here, the way a parked CLI turn persists its user
    ;; message at submit time: the queue worker drives a :from-queue? charge and
    ;; never re-appends the input.
    (store/append-message! session-store session-id
                            {:role "user" :content resume-note})
    (binding [queue/*root* root]
      (queue/with-turn-lock
        (fn []
          (let [old-record (interrupted-record session-id marker)
                ;; Cancellation may have closed this child before the handoff.
                resumable? (or (nil? old-record)
                               (#{:running :suspended} (:state old-record)))
                resume-keys (lease-resume-keys (:leases marker))
                new-record (when resumable?
                             (queue/enqueue!
                               (cond-> (merge {:session session-id
                                               :input resume-note
                                               :origin {:kind :resume :source (:source marker)}
                                               :root root
                                               :resource-pools (mapv (comp keyword :pool) (:leases marker))}
                                              (resumed-observers marker old-record))
                                 (seq resume-keys) (assoc :resume-keys resume-keys)
                                 old-record (assoc :resumes (:id old-record)
                                                   :from (:from old-record)
                                                   :names-speakers (:names-speakers old-record)
                                                   :for (:for old-record))
                                 ;; This is a cumulative checkpoint, not a count to add again.
                                 (some? (:cycles old-record)) (assoc :cycles (:cycles old-record))
                                 (and (nil? old-record) (:delivery-id marker))
                                 (assoc :observer-turn-id (:delivery-id marker)))))]
            (when (and old-record new-record)
              (queue/transition-turn! (:id old-record) #{:running :suspended}
                                      {:state :finished :outcome :interrupted
                                       :resumed-by (:id new-record)}))
            (boolean new-record)))))
    (catch Throwable t
      (log/warn :resume/enqueue-failed
                (merge {:session session-id} (throwable/log-fields t)))
      false)))

(defn- clear-marker! [session-store root session-id]
  (store/clear-turn-marker! session-store session-id)
  (when root
    (store-common/clear-turn-marker!* root session-id (filesystem))))

(defn- release-orphaned-leases! [cfg marker]
  (doseq [{:keys [pool release-id]} (:leases marker)]
    (when-let [instance (pool/resolve cfg pool)]
      (pool/release-all! [{:resource-pool instance :release-id release-id}]))))

(defn- resume-parked!
  "Hands a due parked turn to the queue. It takes the session's reservation and
   reads the marker again under it, as the weather sweep does, so a sweep
   already running can't drive the same turn."
  [{:keys [session-store root cfg now-ms] :as opts} session-id]
  (if (store/mark-in-flight! session-store session-id)
    (try
      (let [marker (store/get-turn-marker session-store session-id)]
        (cond
          (not (store/parked-marker? marker)) {:dropped 1}
          (or (nil? (:retry-at marker))
              (< now-ms (instant->epoch-ms (:retry-at marker)))) {:deferred 1}
          :else
          (do
            (log/info :turn/resumed
                      :session session-id
                      :trigger :boot
                      :suspended-ms (when-let [at (:suspended-at marker)]
                                      (- now-ms (instant->epoch-ms at))))
            (repair-transcript! session-store cfg session-id)
            (try
              (if (enqueue-resume-turn! opts session-id marker)
                {:requeued 1}
                {:dropped 1})
              (finally
                (clear-marker! session-store root session-id))))))
      (finally
        (store/clear-in-flight! session-store session-id)))
    {:deferred 1}))

(defn- resume-marker!
  [{:keys [session-store root cfg window-ms now-ms] :as opts} marker]
  (let [session-id (or (:session-id marker) (get marker "session-id"))]
    (cond
      (true? (:cancelled marker))
      (do
        (clear-marker! session-store root session-id)
        (when (true? (:suspended marker))
          (binding [queue/*root* root]
            (queue/finish-parked! session-id (cancellation/cancelled-result))))
        {:dropped 1})

      (comm-stale? marker window-ms now-ms)
      (do
        (log/info :resume/comm-stale :session session-id)
        (store/clear-turn-marker! session-store session-id)
        {:dropped 1})

      (and (true? (:suspended marker))
           (when-let [retry (:retry-at marker)]
             (< now-ms (instant->epoch-ms retry))))
      (do
        (log/info :resume/weather-deferred
                  :session session-id
                  :retry-at (:retry-at marker))
        {:deferred 1})

      (and (true? (:suspended marker))
           (:retry-at marker))
      (resume-parked! opts session-id)

      :else
      (do
        (repair-transcript! session-store cfg session-id)
        (try
          (if (enqueue-resume-turn! opts session-id marker)
            {:requeued 1}
            {:dropped 1})
          (finally
            (clear-marker! session-store root session-id)))))))

(defn- fail-orphaned-subagents! [root markers]
  (let [marked (set (map :session-id markers))]
    (binding [queue/*root* root]
      (doseq [record (queue/all-turns)
              :when (and (= :subagent (get-in record [:origin :kind]))
                         (#{:running :suspended} (:state record))
                         (not (contains? marked (store/canonical-session-key (:session record)))))]
        (let [parent (get-in record [:origin :parent])]
          (log/warn :subagent/orphaned :parent parent :session (:session record) :turn-id (:id record))
          (observer/ensure-builtins!)
          (observer/notify! (keep observer/resolve-ref (:observers record))
                            :on-turn-died {:request-id (:id record)} "interrupted by a restart")
          (queue/transition-turn! (:id record) #{:running :suspended}
                                  {:state :finished :outcome :failed}))))))

(def orphaned-suspended-age-ms
  "Grace period for records without a live weather park: thirty minutes."
  (* 30 60 1000))

(defn- old-suspended? [record now-ms]
  (when-let [created (try (some-> (:created-at record) instant->epoch-ms)
                          (catch Exception _ nil))]
    (> (- now-ms created) orphaned-suspended-age-ms)))

(defn sweep-orphaned-suspended!
  "At boot, close stale parked queue records not owned by a live weather marker.
   A marker owns only the newest parked record in its session. Returns the
   number repaired; a second pass leaves finished records untouched."
  [root markers now]
  (binding [queue/*root* root]
    (let [now-ms (instant->epoch-ms now)
          owned  (->> markers
                      (filter :suspended)
                      (keep (fn [marker]
                              (let [session-id (or (:session-id marker) (:session marker))]
                                (if-let [id (:queue-turn-id marker)]
                                  (some-> (queue-record-for-session session-id id) :id)
                                  (some-> (queue/parked-record session-id) :id)))))
                      set)]
      (->> (queue/all-turns)
           (filter #(and (queue/parked? %)
                         (old-suspended? % now-ms)
                         (not (contains? owned (:id %)))))
           (keep #(queue/transition-turn! (:id %) #{:suspended}
                                          {:state :finished :outcome :interrupted
                                           :reason :orphaned-suspended}))
           count))))

(defn resume-interrupted-turns!
  [{:keys [session-store root now cfg resume-window-ms]
    :or   {resume-window-ms default-resume-window-ms}}]
  (when-not session-store
    (throw (ex-info "resume-interrupted-turns! requires :session-store" {})))
  (let [root       (or root (nexus/get :root) (loader/root))
        cfg        (or cfg (loader/snapshot "startup resume scan"))
        now-ms     (instant->epoch-ms (or now (Instant/now)))
        window-ms  (or resume-window-ms
                       (get-in cfg [:turn-resume-window-ms])
                       default-resume-window-ms)
        _          (store/prune-running-turns! session-store)
        markers    (vec (store/turn-markers session-store))
        opts       {:session-store session-store
                    :root          root
                    :cfg           cfg
                    :window-ms     window-ms
                    :now-ms        now-ms}
        _          (sweep-orphaned-suspended! root markers now-ms)
        ;; A process can die after claiming a request but before creating a
        ;; session marker. Requeue that exact record for the normal worker.
        records    (binding [queue/*root* root] (queue/all-turns))
        _          (binding [queue/*root* root]
                     (doseq [record records
                             :when (and (= :running (:state record))
                                        (not= :subagent (get-in record [:origin :kind]))
                                        (not (some #(same-session? (:session-id %) record) markers)))]
                       (queue/update-turn! (:id record) {:state :queued})))
        _          (doseq [marker markers]
                     (release-orphaned-leases! cfg marker))
        summary    (reduce (fn [acc marker]
                             (merge-with + acc (or (resume-marker! opts marker) {})))
                           {:markers  (count markers)
                            :requeued 0
                            :dropped  0}
                           markers)]
    (fail-orphaned-subagents! root markers)
    (binding [queue/*root* root]
      (doseq [record records] (monitor/recover! record)))
    (log/info :resume/scan-complete
              :markers (:markers summary)
              :requeued (:requeued summary)
              :dropped (:dropped summary))
    nil))

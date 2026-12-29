(ns isaac.agent.turn.worker
  "Wake the turn-request waiting room: clock ticks plus release-token nudges."
  (:require
    [clojure.string :as str]
    [isaac.agent.bridge.cancellation :as bridge-cancel]
    [isaac.agent.bridge.core :as bridge]
    [isaac.agent.comm.registry :as comm-registry]
    [isaac.agent.charge :as charge]
    [isaac.foundation.config.loader :as loader]
    [isaac.agent.drive.observer :as observer]
    [isaac.agent.drive.weather :as weather]
    [isaac.foundation.fs :as fs]
    [isaac.agent.throwable :as throwable]
    [isaac.foundation.logger :as log]
    [isaac.foundation.nexus :as nexus]
    [isaac.foundation.scheduler.runtime :as scheduler]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.frequencies :as frequencies]
    [isaac.agent.session.context :as session-context]
    [isaac.foundation.naming :as naming]
    [isaac.agent.tool.memory :as memory]
    [isaac.agent.turn.queue :as queue]
    [isaac.agent.resource-pool :as pool]))

(def default-tick-ms 10000)

;; The smallest weather backoff is 30 s, so a 10 s sweep is prompt without
;; being busy.
(def default-sweep-tick-ms 10000)

(def default-expire-tick-ms
  "How often stored replies past their TTL are dropped (queue/expire-replies!)."
  3600000)

(defonce ^:private tick-state* (atom :idle))
(defonce ^:private running-scheduler* (atom nil))

(defn- wake-config [record]
  (or (let [snapshot (loader/snapshot "turn-queue wake — resolve parked request against live config")]
        (when (seq snapshot) snapshot))
      (when-let [root (or (:root record) (nexus/get :root) (loader/root))]
        (try
          (loader/load-config! root (or (nexus/get :fs) (fs/instance))
                               "turn-queue wake — empty snapshot, load from root")
          (catch Throwable t
            (log/warn :turn.queue/config-load-failed
                      (merge {:id (:id record)} (throwable/log-fields t)))
            nil)))
      {}))

(defn- wake-charge [record now cfg]
  (let [ss      (or (nexus/get-in [:sessions :store]) (store/registered-store))
        target  (when-let [address (:frequencies record)]
                  (frequencies/resolve-session-targets address ss cfg
                    (set (store/in-flight-sessions ss))))
        session-key (or (when (and (:create? target) (not (:busy? target)))
                          (let [name (or (:session-key target)
                                         (if (= :sequential (get-in cfg [:sessions :naming-strategy]))
                                           (naming/generate (store/make-naming-strategy
                                                              cfg (or (nexus/get :root) (loader/root)) ss
                                                              (or (nexus/get :fs) (fs/instance))))
                                           (store/mint-name)))]
                            (session-context/create-with-resolved-behavior!
                              name (merge {:config cfg :session-store ss
                                           :origin (assoc (:origin record) :kind :hail)}
                                          (:create-identity target)
                                          (frequencies/behavioral-override (:frequencies record))))
                            name))
                        (:session-key target)
                        (:session record))
        request (cond-> {:session-key session-key
                         :input       (:input record)
                         :attachments (:attachments record)
                         :now         now
                         :origin      (or (:origin record) {:kind :queue})
                         :from        (:from record)
                         :for         (:for record)
                         :config      cfg}
                  (contains? record :names-speakers) (assoc :names-speakers (:names-speakers record))
                  (:preamble record) (assoc :preamble (:preamble record))
                  (:cycle record) (assoc :cycle (:cycle record))
                  (get-in record [:frequencies :with-crew]) (assoc :crew (get-in record [:frequencies :with-crew]))
                  (get-in record [:frequencies :with-model]) (assoc :model-override (get-in record [:frequencies :with-model]))
                  (get-in record [:frequencies :with-context-mode])
                  (assoc :context-mode-override (keyword (get-in record [:frequencies :with-context-mode])))
                  (:crew record) (assoc :crew (:crew record))
                  (:effort record) (assoc :effort (:effort record))
                  (or (queue/live-comm (:id record)) (comm-registry/attached-comm session-key))
                  (assoc :comm (or (queue/live-comm (:id record)) (comm-registry/attached-comm session-key)))
                  (:observers record) (assoc :observers (:observers record))
                  (:resource-pools record) (assoc :resource-pools (:resource-pools record))
                  (:key record) (assoc :key (:key record))
                  (:id record) (assoc :turn-id (or (:observer-turn-id record) (:id record)))
                  (:cwd record) (assoc :cwd (:cwd record))
                  (:input-persisted? record) (assoc :input-persisted? true))
        built   (try
                  (charge/build request)
                  (catch Throwable t
                    (log/warn :turn.queue/build-failed
                              (merge {:id (:id record)} (throwable/log-fields t)))
                    (assoc request :charge/type :charge)))]
    (assoc built
           :address-busy? (:busy? target)
           :now now
           :resume-keys (:resume-keys record)
           :from-queue? true
           :held-id (:id record)
           :turn-id (or (:observer-turn-id record) (:id record))
           :root (or (:root record) (nexus/get :root) (loader/root))
           :session-store (or (nexus/get-in [:sessions :store]) (store/registered-store)))))

(defn- still-held? [result]
  (or (:held result)
      (and (:error result) (= :hold (:reason result)))))

(defn- coalesced-record [records]
  (let [first-record (first records)
        last-record  (last records)]
    (assoc first-record
           :input (str/join "\n" (map :input records))
           :attachments (vec (mapcat :attachments records))
           :origin (:origin last-record)
           :from (:from last-record)
           :names-speakers (:names-speakers last-record)
           :for (:for last-record)
           :held-ids (mapv :id records))))

(defn- release-reservation!
  "Clears the in-flight reservation admit! took and drops any cancel that
   landed while it was held but that no turn adopted, so it can't reach the
   session's next turn."
  [ss session-key]
  (store/clear-in-flight! ss session-key)
  (bridge-cancel/discard-pending! session-key))

(defn- admit! [charge]
  (let [ss (:session-store charge)
        session-key (:session-key charge)]
    (if (or (:address-busy? charge)
            (and session-key (not (store/claim-unparked! ss session-key))))
      (do (when-let [id (:held-id charge)]
            (queue/transition-turn! id #{:queued :held :waiting-session :running} {:state :held}))
          {:held true})
      (let [reserved? (boolean session-key)
            resolved (pool/resolve-submitted (:config charge) (:resource-pools charge))
            decision (if (:error resolved)
                       resolved
                       (pool/acquire-all! (:resource-pools resolved)
                                          {:session-key session-key :cwd (:cwd charge)
                                           :crew (:crew charge) :origin (:origin charge) :now (:now charge)
                                           :resume-keys (:resume-keys charge)}))]
        (if (:error decision)
          (do (when reserved? (release-reservation! ss session-key))
              (if (= :hold (:reason decision))
                (do (when-let [id (:held-id charge)]
                      (queue/transition-turn! id #{:queued :held :waiting-session :running} {:state :held}))
                    {:held true})
                decision))
          (try
            {:charge (assoc charge :session-reserved? reserved?
                                   :pool-leases (:leases decision)
                                   :cwd (or (some (comp :session/cwd :bindings) (:leases decision))
                                            (:cwd charge)))}
            (catch Throwable t
              (pool/release-all! (:leases decision))
              (when reserved? (release-reservation! ss session-key))
              (throw t))))))))

(declare tick!)

(defn- process-record! [now cfg record admitted]
  (let [result (try
                 (binding [pool/*defer-wake* (boolean (get-in record [:origin :parent]))]
                   (bridge/dispatch! admitted))
                 (catch Throwable t
                   (log/warn :turn.queue/wake-failed
                             (merge {:id (:id record)} (throwable/log-fields t)))
                   {:error :exception :message (throwable/error-text t)})
                 (finally
                   ;; The drive releases leases on its normal path; this also
                   ;; covers early errors and exceptions.
                   (binding [pool/*defer-wake* (boolean (get-in record [:origin :parent]))]
                     (pool/release-all! (:pool-leases admitted)))))
        ids (or (:held-ids record) [(:id record)])]
    (log/info :turn.queue/woke :id (:id record)
              :held? (boolean (still-held? result))
              :error (:error result) :session (:session-key admitted))
    (if (still-held? result)
      (doseq [id ids]
        (queue/transition-turn! id #{:running} {:state :held}))
      (doseq [id ids]
        (queue/transition-turn! id #{:running} (cond-> {:state (if (= "suspended" (:stopReason result)) :suspended :finished)
                                        :outcome (if (:error result) :error :ok)}
                                 (not= id (:id record)) (assoc :merged-into (:id record))
                                 (and (= id (:id record)) (nil? (:comm admitted))) (merge (queue/reply-attrs result))
                                 (:error result) (assoc :reason (or (:message result) (name (:error result))))))
        (queue/forget-live-comm! id)))
    ;; A cancel can land after the turn parks and before its record says so.
    (when (and (= "suspended" (:stopReason result))
               (not (store/parked? (:session-store admitted) (:session-key admitted))))
      (queue/finish-parked! (:session-key admitted) (bridge-cancel/cancelled-result)))
    ;; Keep the reservation through bookkeeping so a nested wake cannot
    ;; reclaim this record before it reaches :finished.
    (when (:session-reserved? admitted)
      (release-reservation! (:session-store admitted) (:session-key admitted))
      (when (and (not (get-in record [:origin :parent]))
                 (not (still-held? result)) (seq (queue/list-held))) (tick!)))))

;; A turn started asynchronously can itself trigger more async turn-queue
;; work before it settles — bridge.core's own-session drain-on-release
;; (isolate-cleanup! :drain-waiting-session) calls isaac.agent.turn.worker/tick!
;; from inside a *different* turn's finally block and discards what it
;; started. Tracking every started future here — not just the ones a
;; particular tick! call happened to start — lets await-idle! below wait out
;; that whole chain regardless of which call kicked each link off.
(defonce ^:private active-futures* (atom #{}))

(defn- run-record-async!
  "Starts one claimed record's turn on its own thread and returns immediately.
   The tick's job ends at claim + start; process-record!'s bookkeeping (outcome,
   merged ids, live-comm cleanup, held->:held on a hold) happens on that thread
   once the turn ends, so a long turn on one session never blocks another
   session's claimed turn from starting in the same pass (isaac-e9jl). Follows
   the same bound-fn + future idiom as isaac.agent.drive.turn/start-async-compaction!
   so dynamic bindings active at claim time (queue/*root*, memory/*now*) carry
   into the turn's thread.

   `cfg` is resolved by the CALLER, synchronously, before this future starts
   (isaac-8evx) — not re-derived here on the turn's own thread. isaac.foundation.nexus
   is a single process-wide atom, not a dynamic var, and is shared by every
   concurrently-running turn; reinstalling a captured snapshot of it on this
   thread would race every OTHER turn currently reading or writing it, so
   the fix threads the one value admission actually needs (the resolved
   config) through as a plain argument instead. A caller that installs a
   fresh config and calls tick! from inside its own nexus scope
   (isaac.foreman.core/retry!, loading a fresh snapshot before waking the
   queue, exactly as a CLI would) can return — unwinding that scope — before
   this future ever runs; wake-config's own ambient re-read would then see
   whatever the now-restored outer scope holds instead of the config the
   caller just installed, and could resolve a resource pool the caller's
   config plainly declares as :unknown-resource-pool."
  [now cfg record admitted]
  (let [self (promise)
        task (bound-fn []
               (try
                 (process-record! now cfg record admitted)
                 (catch Throwable t
                   (log/warn :turn.queue/record-crashed
                             (merge {:id (:id record)} (throwable/log-fields t))))
                 (finally
                   ;; Leave the registry on the way out, or a long-lived server
                   ;; keeps every finished turn's future (and result) forever.
                   (swap! active-futures* disj @self))))
        fut  (future (task))]
    (swap! active-futures* conj fut)
    (deliver self fut)
    fut))

(defn await-idle!
  "Blocks until every turn started via the turn queue — by this process,
   including any chained by an automatic drain — has finished, or timeout-ms
   elapses. Not used on the production path (the whole point of isaac-e9jl is
   that nothing should block on another session's turn); for tests and tools
   that need the queue to have gone fully quiet before asserting on it."
  ([] (await-idle! 30000))
  ([timeout-ms]
   (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
     (loop []
       (swap! active-futures* #(into #{} (remove realized?) %))
       (when-let [pending (seq @active-futures*)]
         (doseq [fut pending]
           (deref fut (max 1 (- deadline (System/currentTimeMillis))) ::timeout))
         (when (< (System/currentTimeMillis) deadline)
           (recur)))))))

(defn- request-tick! []
  (loop []
    (let [state @tick-state*]
      (cond
        (= :idle state)    (if (compare-and-set! tick-state* :idle :running) :run (recur))
        (= :running state) (if (compare-and-set! tick-state* :running :pending) :pending (recur))
        :else              :pending))))

(defn- finish-tick! []
  (loop []
    (let [state @tick-state*]
      (cond
        (= :pending state) (if (compare-and-set! tick-state* :pending :running) :run (recur))
        (= :running state) (if (compare-and-set! tick-state* :running :idle) :idle (recur))
        :else              :idle))))

(declare warn-idle-held!)

(defn- start-admitted! [now cfg record admitted claimed!]
  (let [started? (atom false)]
    (try
      (if (queue/claim! (:id record))
        (do (claimed!)
            (warn-idle-held! record now admitted)
            (run-record-async! now cfg record admitted)
            (reset! started? true))
        nil)
      (finally
        (when-not @started?
          (pool/release-all! (:pool-leases admitted))
          (when (:session-reserved? admitted)
            (release-reservation! (:session-store admitted) (:session-key admitted))))))))

(defn- warn-idle-held! [record now admitted]
  (when (and (#{:held :waiting-session} (:state record))
             (:session-key admitted)
             (:created-at record)
             (try (>= (.toMillis (java.time.Duration/between
                                  (java.time.Instant/parse (:created-at record)) now)) 30000)
                  (catch Exception _ false)))
    (log/warn :turn.queue/idle-held :session (:session-key admitted) :id (:id record))))

(defn- finish-refused! [charge admission]
  (let [{:keys [kind reason] :as outcome} (observer/outcome admission)]
    (when-let [record (queue/transition-turn! (:held-id charge) #{:queued :held :waiting-session}
                                              {:state :finished :outcome kind :reason reason})]
      (queue/forget-live-comm! (:id record))
      (observer/ensure-builtins!)
      (observer/notify! (observer/for-turn (keep observer/resolve-ref (:observers record)))
                        :on-turn-ended
                        {:session-key (:session-key charge) :request-id (:turn-id charge)
                         :config (:config charge) :result admission}
                        outcome))))

(defn- claim-and-start! [record now]
  (let [cfg (wake-config record)
        charge (wake-charge record now cfg)
        admission (admit! charge)]
    (if-let [admitted (:charge admission)]
      (start-admitted! now cfg record admitted (fn [] nil))
      (when-not (:held admission)
        (finish-refused! charge admission)))))

(defn- run-one-pass!
  "Admit a session and its pools synchronously before claiming a record."
  [now]
  (let [records (queue/list-held)
        waiting-sessions (distinct (map :session (filter #(= :waiting-session (:state %)) records)))
        waiting-ids (set (mapcat #(map :id (mapcat identity (queue/waiting-groups %))) waiting-sessions))]
    ;; A boot resume is a continuation, not fresh input. It must also outrank
    ;; requests a previous tick already moved out of :waiting-session.
    (doseq [record (->> records
                        (remove #(contains? waiting-ids (:id %)))
                        (sort-by #(case (get-in % [:origin :kind])
                                    :resume 0
                                    :subagent 2
                                    1)))]
      (when (or (nil? (:due-at record))
                (not (.isBefore ^java.time.Instant now (java.time.Instant/parse (:due-at record)))))
        (claim-and-start! record now)))
    (doseq [session waiting-sessions
            :when (not (store/in-flight? (or (nexus/get-in [:sessions :store])
                                              (store/registered-store)) session))
            records (queue/waiting-groups session)]
      (let [record (coalesced-record records)]
        (when (> (count records) 1)
          (log/info :turn/coalesced :session session :key (:coalesce-key record) :count (count records)))
        (let [cfg (wake-config record)
              admission (admit! (wake-charge record now cfg))]
          (when-let [admitted (:charge admission)]
            (start-admitted! now cfg record admitted
                             #(doseq [{id :id} records :when (not= id (:id record))]
                                (queue/claim! id)))))))))

(defn tick!
  "Claims and starts every runnable record, then returns — a long turn on
   one session never blocks another session's claimed turn from starting in
   the same pass, nor holds tick-state* (and so every later scheduled or
   woken tick) hostage until it finishes (isaac-e9jl). A caller that needs
   the turns this call started (and anything they chain) to have actually
   finished — a test, not the production scheduler or the resource-pool
   wake-hook — calls await-idle! afterward."
  ([] (tick! {}))
  ([{:keys [now]}]
   (let [now (or now (memory/now))]
     (when (= :run (request-tick!))
       (binding [queue/*root* (or queue/*root* (nexus/get :root) (loader/root))]
         ;; A pass that throws must not abandon a coalesced wake that arrived
         ;; while it ran: finish-tick! can still hand back :run (another pass
         ;; owed), and re-throwing immediately would leave tick-state* stuck
         ;; at :running forever — every later tick (interval or wake-hook)
         ;; then CASes :running->:pending and no-ops for good, silently
         ;; disabling the queue until a process restart (isaac-2lc4). Keep
         ;; looping until finish-tick! actually returns to :idle, then
         ;; surface the last failure, if any.
         (loop [pending-failure nil]
           (let [failure    (try
                              (run-one-pass! now)
                              nil
                              (catch Throwable t t))
                 next-state (finish-tick!)
                 failure    (or failure pending-failure)]
             (if (= :run next-state)
               (recur failure)
               (when failure
                 (throw failure))))))))))

(defn wake!
  "Wake the queue only when this process started its worker. Shell clients
   enqueue records for the server's scheduled tick instead of claiming them."
  []
  (when @running-scheduler*
    (tick!)))

(defn sweep-tick!
  "One weather sweep: re-drive the turns parked on provider weather whose
   :retry-at has come due. The sweep had no production caller before isaac-f3hq
   — it was reachable only from the feature steps, so a parked turn waited for
   the next boot to resume."
  ([] (sweep-tick! {}))
  ([{:keys [now]}]
   (when-let [session-store (or (nexus/get-in [:sessions :store]) (store/registered-store))]
     (binding [queue/*root* (or queue/*root* (nexus/get :root) (loader/root))]
       (weather/sweep-weather! {:session-store session-store
                                :cfg           (or (loader/snapshot "weather sweep — re-drive parked turns") {})
                                :now           (or now (memory/now))
                                :trigger       :sweep}))
     ;; Input that waited behind a turn this sweep resumed can run now.
     (wake!))))

(defn expire-tick!
  "One retention pass: drop stored replies older than queue/reply-ttl-ms."
  ([] (expire-tick! {}))
  ([{:keys [now]}]
   (queue/expire-replies! (or now (memory/now)))))

(defn start!
  [{:keys [tick-ms sweep-tick-ms expire-tick-ms]
    :or   {tick-ms default-tick-ms sweep-tick-ms default-sweep-tick-ms expire-tick-ms default-expire-tick-ms}}]
  (let [shared-scheduler (or (nexus/get :scheduler)
                             (throw (ex-info "turn queue worker requires :scheduler in isaac.foundation.nexus" {})))]
    (scheduler/schedule! shared-scheduler
                         {:id      :turn.queue/tick
                          :trigger {:kind :interval :ms tick-ms}
                          :handler (fn [_] (tick! {}))})
    (scheduler/schedule! shared-scheduler
                         {:id      :turn/sweep-weather
                          :trigger {:kind :interval :ms sweep-tick-ms}
                          :handler (fn [_] (sweep-tick! {}))})
    (scheduler/schedule! shared-scheduler
                         {:id      :turn/expire-replies
                          :trigger {:kind :interval :ms expire-tick-ms}
                          :handler (fn [_] (expire-tick! {}))})
    (pool/set-wake-hook! tick!)
    (reset! running-scheduler* shared-scheduler)
    {:scheduler      shared-scheduler
     :task-id        :turn.queue/tick
     :sweep-task-id  :turn/sweep-weather
     :expire-task-id :turn/expire-replies}))

(defn stop! [{:keys [scheduler task-id sweep-task-id expire-task-id]}]
  (when scheduler
    (compare-and-set! running-scheduler* scheduler nil)
    (scheduler/cancel! scheduler task-id)
    (when sweep-task-id
      (scheduler/cancel! scheduler sweep-task-id))
    (when expire-task-id
      (scheduler/cancel! scheduler expire-task-id))
    (pool/set-wake-hook! nil)))

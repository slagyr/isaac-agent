(ns isaac.agent.turn.queue-steps
  (:require
    [clojure.string :as str]
    [gherclj.core :as g :refer [defgiven defthen defwhen helper!]]
    [isaac.agent.drive.observer :as observer]
    [isaac.foundation.cli-steps :as fcli]
    [isaac.foundation.fs-steps :as fsteps]
    [isaac.foundation.config.api :as config]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.fs :as fs]
    [isaac.agent.llm.api.grover :as grover]
    [isaac.foundation.nexus :as nexus]
    [isaac.foundation.scheduler.runtime :as scheduler]
    [isaac.agent.session.session-steps :as session-steps]
    [isaac.agent.spec-helper :as helper]
    [isaac.agent.tool.memory :as memory]
    [isaac.agent.turn.queue :as queue]
    [isaac.agent.turn.submit :as submit]
    [isaac.agent.turn.worker :as worker]
    [isaac.agent.resource-pool :as pool])
  (:import
    (java.time Instant)))

(helper! isaac.agent.turn.queue-steps)

(defonce ^:private scripted-gates* (atom {}))

(defn- root-dir []
  (or (g/get :runtime-root-dir) (g/get :root)))

(defn- mem-fs []
  (or (g/get :mem-fs) (nexus/get :fs) (fs/real-fs)))

(defn- parse-iso [iso]
  (let [s (if (re-find #"[zZ]|[+-]\d{2}:?\d{2}$" iso) iso (str iso "Z"))]
    (Instant/parse s)))

(defn- with-feature-fs [f]
  (nexus/-with-nested-nexus {:fs (mem-fs)}
    (f)))

(defn- interpolate-held [s]
  (cond-> (str s)
    (g/get :held-id) (str/replace "#held-id" (g/get :held-id))
    (g/get :turn-id) (str/replace "#turn-id" (g/get :turn-id))))

(defonce ^:private parse-argv-wrapped?
  (do
    (alter-var-root #'fcli/parse-argv
      (fn [orig]
        (fn [args]
          (orig (interpolate-held args)))))
    true))

(fcli/register-isaac-run-wrapper!
  (fn [thunk]
    (binding [queue/*root* (root-dir)
              memory/*now* (or (g/get :current-time) memory/*now*)]
      (thunk))))

(fcli/register-isaac-run-postflight!
  (fn []
    (when-let [output (g/get :output)]
      (when-let [[_ id] (re-find #"(?:held|waiting|resumed-by):\s+([a-z0-9-]+)" output)]
        (g/assoc! :held-id id))
      (when-let [[_ id] (re-find #"(?:queued|held):\s+([a-z0-9-]+)" output)]
        (g/assoc! :turn-id id)))))

(fcli/register-isaac-run-preflight!
  (fn []
    (when-let [held-id (g/get :held-id)]
      (g/assoc! :held-id held-id))))

(defn- ensure-wake-hook! []
  (pool/set-wake-hook! worker/tick!))

(defn turn-queue-ticks-at [iso]
  (ensure-wake-hook!)
  (let [now (parse-iso iso)]
    (g/assoc! :current-time now)
    ;; Outside the nested scopes below: the worker wakes on the process-wide
    ;; snapshot, and a config registered inside a nested nexus dies with it.
    (session-steps/with-feature-config! "turn queue tick"
      (fn []
        (with-feature-fs
          (fn []
            (binding [memory/*now* now
                      queue/*root* (root-dir)]
              (nexus/-with-nested-nexus {:root (root-dir) :fs (mem-fs)}
                (config/dangerously-install-config! (g/get :feature-config) "feature: queue tick")
                ;; worker/tick! only claims and starts each runnable turn
                ;; before returning (isaac-e9jl); await-idle! waits out that
                ;; turn (and any it chains via a drain-on-release nudge)
                ;; before the next step runs.
                (worker/tick! {:now now})
                (worker/await-idle!)))))))))

(defn stored-replies-expired-at [iso]
  (let [now (parse-iso iso)]
    (with-feature-fs
      (fn []
        (binding [queue/*root* (root-dir)
                  memory/*now* now]
          (worker/expire-tick! {:now now}))))))

(defwhen "stored replies are expired at {s:string}"
  isaac.agent.turn.queue-steps/stored-replies-expired-at
  "Runs one reply retention pass against the feature's filesystem and fixed clock.")

(defn running-child-queue-starts-at [iso]
  (ensure-wake-hook!)
  (let [now (parse-iso iso)]
    (g/assoc! :current-time now)
    (session-steps/with-feature-config! "running child queue tick"
      (fn []
        (with-feature-fs
          (fn []
            (binding [memory/*now* now
                      queue/*root* (root-dir)]
              (nexus/-with-nested-nexus {:root (root-dir) :fs (mem-fs)}
                (config/dangerously-install-config! (g/get :feature-config) "feature: running child queue tick")
                ;; Claim and start, but do not await the parked provider.
                (worker/tick! {:now now})))))))))

(defn- running-child []
  (with-feature-fs
    #(binding [queue/*root* (root-dir)]
       (first (filter (fn [record]
                        (= :subagent (get-in record [:origin :kind])))
                      (queue/all-turns))))))

(defn running-child-waits-at-cycle [seconds expected]
  (let [ready? (fn []
                 (let [child (running-child)
                       active (when (:resumed-by child)
                                (with-feature-fs
                                  #(binding [queue/*root* (root-dir)]
                                     (some (fn [record]
                                             (when (= (:resumed-by child) (:id record)) record))
                                           (queue/all-turns)))))]
                   (and child
                        (= expected (:cycles (or active child)))
                        (grover/waiting? (:session child)))))]
    (helper/await-condition ready? (* 1000 seconds))
    (g/should (ready?))
    (g/assoc! :running-child-session (:session (running-child)))))

(defn release-running-child []
  (let [session (g/get :running-child-session)]
    (when-not session (throw (ex-info "running child session not captured" {})))
    (grover/release-wait! session)))

(defn running-child-finishes []
  (release-running-child)
  (worker/await-idle! 5000))

(g/after-scenario
  (fn []
    (when-let [session (g/get :running-child-session)]
      (grover/release-wait! session))
    ;; A failure before the first wait assertion still has a parked provider.
    (when-let [child (running-child)]
      (grover/release-wait! (:session child)))
    (worker/await-idle! 5000)
    (g/dissoc! :running-child-session)))

(defonce ^:private live-scheduler* (atom nil))

(defn- shutdown-live-scheduler! []
  (when-let [running @live-scheduler*]
    (worker/stop! {:scheduler running
                   :task-id       :turn.queue/tick
                   :sweep-task-id :turn/sweep-weather})
    (scheduler/shutdown! running)
    ;; A dead scheduler left in the nexus makes every later scenario think
    ;; background services are available.
    (nexus/deregister! [:scheduler])
    (reset! live-scheduler* nil)))

(defn weather-sweep-started []
  (shutdown-live-scheduler!)
  ;; Created, not started: the assertion reads the registered tasks, and a
  ;; running scheduler would drive turns in the background of every scenario
  ;; that follows this one.
  (let [instance (scheduler/create {:clock (fn [] (parse-iso "2026-04-21T10:00:00Z"))})]
    (nexus/register! [:scheduler] instance)
    (worker/start! {})
    (reset! live-scheduler* instance)
    ;; isaac.foundation.scheduler-steps reads the scheduler from here; its
    ;; "the scheduled tasks include:" step does the asserting.
    (g/assoc! :scheduler instance)))

(defn- new-scripted-state [limit]
  {:open?       (atom true)
   :inflight    (atom 0)
   :limit       limit
   :bindings    (atom {})
   :leases      (atom #{})
   :receipt     (atom {})
   :refusals    (atom {})
   :grants      (atom [])})

(defn- scripted-gate [name n]
  (let [state (get (swap! scripted-gates* update name
                          #(assoc (or % (new-scripted-state n)) :limit n)) name)]
    (reify pool/ResourcePool
      (try-acquire [_ ctx]
        (cond
          (false? @(:open? state)) :busy
          (contains? @(:refusals state) (:resume-key ctx))
          {:error :unrecoverable :message (get @(:refusals state) (:resume-key ctx))}
          :else
          ;; Claimed turns for different sessions now start concurrently
          ;; (isaac-e9jl), so two futures can call try-acquire at once —
          ;; check-then-swap on :inflight would let both through. swap-vals!
          ;; makes "am I under the limit" and "claim a slot" one atomic step:
          ;; only a call whose pre-swap value was still under the limit won.
          (let [limit (:limit state)
                [before _after] (swap-vals! (:inflight state)
                                            (fn [n] (if (< n limit) (inc n) n)))]
            (if (< before limit)
              (let [id (str (random-uuid))]
                (swap! (:leases state) conj id)
                (swap! (:grants state) conj {:release-id id :resume-key (:resume-key ctx)})
                (merge @(:receipt state) {:bindings @(:bindings state) :release-id id}))
              :busy))))
      (release! [_ token]
        (let [id (or (:release-id token) (:id token))]
          (when (contains? @(:leases state) id)
            (swap! (:leases state) disj id)
            (swap! (:inflight state) dec)))))))

(defn register-admits-n-resource-pool [name n]
  (let [n (if (string? n) (parse-long n) n)]
    (pool/register! :scripted (fn [{:keys [name limit]}] (scripted-gate name limit)))
    (scripted-gate name n)
    (fsteps/isaac-edn-file-exists
      (str "config/resource-pools/" name ".edn")
      {:headers ["path" "value"]
       :rows [["type" ":scripted"] ["name" (pr-str name)] ["limit" (str n)]]})))

(defn scripted-pool-binds [name table]
  (register-admits-n-resource-pool name 1)
  (let [state (get @scripted-gates* name)]
    (reset! (:bindings state)
            (into {} (map (fn [[key value]] [(keyword key) (if (= key "session/cwd")
                                             (str (root-dir) "/" value) value)]) (:rows table))))))

(defn scripted-pool-has-lease [name id]
  (register-admits-n-resource-pool name 1)
  (let [state (get @scripted-gates* name)]
    (swap! (:leases state) conj id)
    (swap! (:inflight state) inc)))

(defn scripted-pool-issues-key [name key]
  (swap! (get-in @scripted-gates* [name :receipt]) assoc :resume-key key))

(defn scripted-pool-refuses-key [name key reason]
  (swap! (get-in @scripted-gates* [name :refusals]) assoc key reason))

(defn resource-pools-granted-fresh-leases [table]
  (doseq [[name expected-key replaces] (:rows table)]
    (let [grants @(get-in @scripted-gates* [name :grants])
          {:keys [release-id resume-key]} (first grants)]
      (g/should= 1 (count grants))
      (g/should= expected-key resume-key)
      (g/should (and (seq release-id) (not= replaces release-id))))))

(defn recording-turn-observer [name]
  (let [endings (atom [])
        witness (reify observer/TurnObserver
                  (on-turn-started [_ _] nil)
                  (on-turn-ended [_ ctx outcome]
                    (swap! endings conj [(:request-id ctx) (if (map? outcome) (:kind outcome) outcome)
                                         (:reason outcome)]))
                  (on-turn-died [_ ctx reason]
                    (swap! endings conj [(:request-id ctx) :died reason])))]
    (g/update! :turn-observer-endings assoc name endings)
    (observer/register! (keyword name) (constantly witness))))

(defn turn-observer-endings [name table]
  (let [expected (mapv (fn [[id outcome reason]] [id (keyword outcome) reason]) (:rows table))]
    (g/should= expected @(g/get-in [:turn-observer-endings name]))))

(defn close-resource-pool [name]
  (let [state (get (swap! scripted-gates* update name #(or % (new-scripted-state 1))) name)]
    (reset! (:open? state) false)))

(defn open-resource-pool [name]
  (ensure-wake-hook!)
  (when-let [state (get @scripted-gates* name)]
    (reset! (:open? state) true)
    (session-steps/with-feature-config! "resource pool opened"
      (fn []
        (config/dangerously-install-config! (g/get :feature-config) "feature: pool opened")
        (pool/release-all! [{:resource-pool (scripted-gate name (:limit state))
                             :token (pool/->ReleaseToken "open")}])
        ;; release-all! only wakes the queue (worker/tick!, via the wake-hook)
        ;; — that only claims and starts the newly-admitted turn before
        ;; returning (isaac-e9jl); await it before the next step runs.
        (worker/await-idle!)))))

;; isaac-r209: a hail submits a charge by frequencies alone (crew/tags),
;; unresolved to any session until the turn queue claims it — the same
;; entry point isaac-hail uses (isaac.agent.turn.submit/submit!), not the
;; CLI's --session/--crew resolve-at-submit path. Two submits back to back,
;; before any tick, land both records in queue/list-held as :queued so a
;; single "the turn queue ticks at" claims both in the same pass.
(defn- do-submit! [input frequencies resource-pools]
  (session-steps/with-feature-config! "hail submit"
    (fn []
      (with-feature-fs
        (fn []
          (binding [queue/*root* (root-dir)]
            (nexus/-with-nested-nexus {:root (root-dir) :fs (mem-fs)}
              (config/dangerously-install-config! (g/get :feature-config) "feature: hail submit")
              (g/dissoc! :submit-error)
              (try
                (let [accepted (submit/submit! {:root           (root-dir)
                                                 :config         (g/get :feature-config)
                                                 :frequencies    frequencies
                                                 :resource-pools resource-pools
                                                 :prompt         input
                                                 :origin         {:kind :hail}})]
                  (g/assoc! :turn-id (:id accepted))
                  (g/assoc! :held-id (:id accepted))
                  accepted)
                (catch Exception e
                  (g/assoc! :submit-error (ex-message e))
                  nil)))))))))

(defn turn-submitted-with [table]
  (let [fields (reduce (fn [m [key value]]
                         (let [path (mapv keyword (str/split key #"\."))
                               v (if (= :kind (last path)) (keyword value)
                                     (if (#{:authenticated :names-speakers} (last path)) (= "true" value) value))]
                           (assoc-in m path v))) {} (:rows table))]
    (session-steps/with-feature-config! "attributed turn submit"
      (fn []
        (with-feature-fs
          (fn []
            (nexus/-with-nested-nexus {:root (root-dir) :fs (mem-fs)}
              (config/dangerously-install-config! (g/get :feature-config) "feature: attributed turn submit")
              (binding [queue/*root* (root-dir)]
                (submit/submit! (-> fields
                                    (assoc :root (root-dir) :config (g/get :feature-config)
                                           :prompt (:input fields) :frequencies {:session (:session fields)})
                                    (dissoc :input :session)))))))))))

(defn turn-submitted-with-frequencies [input table]
  (let [frequencies (into {} (map (fn [[key value]]
                                    [(keyword key) (if (= key "create") (keyword value) value)])
                                  (:rows table)))]
    (do-submit! input frequencies nil)))

(defn turn-submitted-to-crew [input crew]
  (do-submit! input {:crew crew} nil))

(defn turn-submitted-to-crew-with-pools [input crew resource-pools]
  (do-submit! input {:crew crew} (mapv keyword (str/split resource-pools #",\s*"))))

(defn turn-submitted-to-crew-with-create [input crew create-mode]
  (do-submit! input {:crew crew :create (keyword create-mode)} nil))

(defn hail-submission-failed [expected]
  (g/should (some? (g/get :submit-error)))
  (g/should (str/includes? (g/get :submit-error) expected)))

(defn hail-submission-did-not-wait []
  (g/should= [] (queue/list-held)))

(defn user-sends-with-resource-pools [content key-str resource-pools]
  (ensure-wake-hook!)
  (session-steps/user-sends-on-session
    content key-str (mapv keyword (str/split resource-pools #",\s*"))))

(defn session-waiting-on-model
  "Polls isaac.agent.llm.api.grover/waiting? — true once that session's turn has
   dequeued a scripted response tagged `wait` and is blocked in Grover's
   wait-gate, rather than having finished or never having started."
  [n session]
  (helper/await-condition #(grover/waiting? session) (* 1000 n))
  (g/should (grover/waiting? session)))

(defn model-releases-session
  "Delivers isaac.agent.llm.api.grover/release-wait! for that session's wait-gate,
   unblocking the turn that isaac.agent.llm.api.grover/waiting? found parked there."
  [session]
  ;; Wait for the second send to park before releasing the model's final call.
  (helper/await-condition
    #(with-feature-fs
       (fn [] (binding [queue/*root* (root-dir)]
                (seq (queue/waiting-groups session))))) 5000)
  (grover/release-wait! session))

(g/after-scenario
  (fn []
    ;; A scenario can end (or move to the next step) without every turn it
    ;; started having settled — e.g. a release that wakes the queue but
    ;; whose admitted turn the scenario never asserted on. worker/tick! only
    ;; claims and starts before returning (isaac-e9jl), so a straggler can
    ;; still be running when the next scenario resets scripted-gates* out
    ;; from under it. Best-effort drain before tearing anything else down.
    (worker/await-idle! 2000)
    (doseq [name (keys (g/get :turn-observer-endings))]
      (observer/unregister! (keyword name)))
    (g/dissoc! :turn-observer-endings)
    ;; Scenarios reuse literal orphaned lease IDs in separate simulated runtimes.
    ;; Do not let the previous scenario's release deduplication suppress recovery.
    (when (seq @scripted-gates*)
      (pool/clear!)
      (reset! scripted-gates* {}))
    (g/dissoc! :held-id)
    (g/dissoc! :turn-id)
    (shutdown-live-scheduler!)
    (g/dissoc! :scheduler)
    (pool/set-wake-hook! nil)))

(defwhen #"the turn queue ticks at \"([^\"]+)\"" isaac.agent.turn.queue-steps/turn-queue-ticks-at)

(defwhen "the weather sweep is started"
  isaac.agent.turn.queue-steps/weather-sweep-started
  "Starts the turn worker on a live shared scheduler so its tasks can be read.")

(defgiven #"a scripted resource pool \"([^\"]+)\" admits (\d+) turn at a time"
  isaac.agent.turn.queue-steps/register-admits-n-resource-pool)

(defgiven #"resource pool \"([^\"]+)\" is closed" isaac.agent.turn.queue-steps/close-resource-pool)

(defwhen #"resource pool \"([^\"]+)\" is opened" isaac.agent.turn.queue-steps/open-resource-pool)

(defwhen #"the user sends \"(.+)\" on session \"([^\"]+)\" with resource pools \"([^\"]+)\""
  isaac.agent.turn.queue-steps/user-sends-with-resource-pools)

(defgiven #"a scripted resource pool \"([^\"]+)\" binds:" isaac.agent.turn.queue-steps/scripted-pool-binds)
(defgiven #"resource pool \"([^\"]+)\" has lease \"([^\"]+)\" out" isaac.agent.turn.queue-steps/scripted-pool-has-lease)

(defgiven "resource pool {pool:string} issues resume key {key:string}"
  isaac.agent.turn.queue-steps/scripted-pool-issues-key
  "Adds a key to subsequent receipts from the named scripted pool, not to the release ID.")
(defgiven "resource pool {pool:string} cannot recover {key:string} because {reason:string}"
  isaac.agent.turn.queue-steps/scripted-pool-refuses-key
  "Only refuses acquisitions that supply the specified recovery key.")
(defthen "the resource pools granted fresh leases:"
  isaac.agent.turn.queue-steps/resource-pools-granted-fresh-leases
  "Checks the key supplied at acquisition and the fresh release ID for each named pool.")
(defgiven "a recording turn observer {name:string}"
  isaac.agent.turn.queue-steps/recording-turn-observer
  "Registers a real observer for this scenario and records its terminal callbacks in order.")
(defthen "turn observer {name:string} received these endings:"
  isaac.agent.turn.queue-steps/turn-observer-endings
  "Compares the whole list of terminal callbacks, including duplicates, in delivery order.")

;; isaac-r209: minimal new steps — submit a charge by frequencies alone
;; (crew), the same unresolved-until-claim shape isaac-hail uses, so the
;; turn queue's claim-time admission can be exercised from a feature.
(defwhen #"a turn with input \"([^\"]+)\" is submitted with frequencies:"
  isaac.agent.turn.queue-steps/turn-submitted-with-frequencies)

(defwhen #"a turn with input \"([^\"]+)\" is submitted to crew \"([^\"]+)\""
  isaac.agent.turn.queue-steps/turn-submitted-to-crew)

(defwhen #"a turn with input \"([^\"]+)\" is submitted to crew \"([^\"]+)\" with resource pools \"([^\"]+)\""
  isaac.agent.turn.queue-steps/turn-submitted-to-crew-with-pools)

(defwhen #"a turn with input \"([^\"]+)\" is submitted to crew \"([^\"]+)\" with create \"([^\"]+)\""
  isaac.agent.turn.queue-steps/turn-submitted-to-crew-with-create)

(defthen #"the hail submission failed with \"([^\"]+)\""
  isaac.agent.turn.queue-steps/hail-submission-failed)

(defthen "the hail submission did not wait"
  isaac.agent.turn.queue-steps/hail-submission-did-not-wait)

(defthen "within {n:int} seconds session {s:string} is waiting on the model"
  isaac.agent.turn.queue-steps/session-waiting-on-model
  "Polls isaac.agent.llm.api.grover/waiting? up to n seconds — true once that
   session's in-flight turn has dequeued a `wait`-tagged scripted response and
   is blocked in Grover's wait-gate (isaac-e9jl).")

(defwhen "the model releases session {s:string}"
  isaac.agent.turn.queue-steps/model-releases-session
  "isaac.agent.llm.api.grover/release-wait! for that session — unblocks the turn a
   prior 'is waiting on the model' step found parked there (isaac-e9jl).")

(defn latest-turn-on-session-matches [session table]
  (let [record (->> (with-feature-fs #(binding [queue/*root* (root-dir)] (queue/all-turns)))
                    (filter #(= session (:session %)))
                    (sort-by :created-at)
                    last)]
    (g/should-not-be-nil record)
    (doseq [[path expected] (:rows table)]
      (let [actual (get-in record (mapv keyword (str/split path #"\.")))]
        (g/should= expected (if (keyword? actual) (name actual) (str actual)))))))

(defthen "the latest turn on session \"{key:string}\" matches:"
  isaac.agent.turn.queue-steps/latest-turn-on-session-matches)

(defwhen "a turn is submitted with:" isaac.agent.turn.queue-steps/turn-submitted-with)

(defwhen "the running child's turn queue starts at {s:string}"
  isaac.agent.turn.queue-steps/running-child-queue-starts-at
  "Starts the queue worker without awaiting its Grover-gated child; teardown releases the child gate.")
(defthen "within {n:int} seconds the running child waits in cycle {n:int}"
  isaac.agent.turn.queue-steps/running-child-waits-at-cycle)
(defwhen "the running child's model is released"
  isaac.agent.turn.queue-steps/release-running-child)
(defwhen "the running child's model is released and its turn finishes"
  isaac.agent.turn.queue-steps/running-child-finishes)

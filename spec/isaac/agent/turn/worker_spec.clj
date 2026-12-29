(ns isaac.agent.turn.worker-spec
  (:require
    [isaac.agent.bridge.core :as bridge]
    [isaac.agent.comm.registry :as comm-registry]
    [isaac.agent.charge :as charge]
    [isaac.foundation.config.loader :as loader]
    [isaac.agent.drive.weather :as weather]
    [isaac.agent.drive.turn :as drive-turn]
        [isaac.agent.drive.observer :as observer]
    [isaac.agent.drive.request :as drive-request]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]
    [isaac.foundation.scheduler.runtime :as scheduler]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.session.store.sidecar]
    [isaac.agent.session.spec-helper :as session-helper]
    [isaac.agent.spec-helper :as helper]
    [isaac.agent.turn.queue :as queue]
    [isaac.agent.turn.submit :as turn-submit]
    [isaac.agent.turn.worker :as sut]
    [isaac.agent.resource-pool :as pool]
    [speclj.core :refer :all])
  (:import
    (java.time Instant)))

;; run-one-pass! claims a record and starts its turn on its own thread, then
;; moves on (isaac-e9jl) — tick! returns before the turn finishes. Every
;; assertion on a record's post-dispatch state must first wait for that
;; thread to finish the isaac.agent.turn.worker/process-record! bookkeeping (claim!
;; already moved it off :queued/:held/:waiting-session, so "settled" is
;; simply "no longer :running"). Call from inside the enclosing with-redefs
;; so the mocked vars are still in effect while the turn's thread runs
;; (with-redefs alters a var's root binding, visible to every thread, but
;; only for as long as the form is active).
(defn- await-settled! [id]
  (helper/await-condition #(not= :running (:state (queue/read-held id)))))

(describe "turn.worker"

  (helper/with-captured-logs)

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (nexus/-with-nexus {:root "/test/isaac" :fs (fs/mem-fs)}
      (with-redefs [store/mark-in-flight! (fn [_ _] true)
                    store/clear-in-flight! (fn [_ _] nil)
                    pool/resolve-submitted (fn [_ _] {:resource-pools []})]
        (example))))

  (it "starts a turn submitted by the ending turn's observer when it replies or hits its cycle limit"
    (doseq [ended-by [:reply :cycle-limit]]
      (session-helper/with-memory-store
        (session-helper/create-session! "/test/isaac" "harbor")
        (queue/enqueue! {:id (str "first-" (name ended-by)) :session "harbor" :input "First"})
        (let [second-id (str "second-" (name ended-by))
              busy (atom false)
              seen (atom [])]
          (with-redefs [store/mark-in-flight! (fn [_ _] (compare-and-set! busy false true))
                        store/clear-in-flight! (fn [_ _] (reset! busy false))
                        bridge/dispatch! (fn [charge]
                                           (swap! seen conj (:input charge))
                                           (when (= "First" (:input charge))
                                             ;; The observer runs before this turn releases its reservation.
                                             (queue/enqueue! {:id second-id :session "harbor" :input "Second"})
                                             (sut/tick!))
                                           {:ended-by ended-by})]
            (sut/tick!)
            (helper/await-condition #(= :finished (:state (queue/read-held second-id))) 3000)
            (sut/await-idle!))
          (should= ["First" "Second"] @seen)))))

  (it "a real ending observer's next turn starts after reply and cycle-limit finalization"
    (let [results (atom {})]
      (doseq [ended-by [:reply :cycle-limit]]
        (session-helper/with-memory-store
          (session-helper/create-session! "/test/isaac" "harbor")
          (let [sched (-> (scheduler/create {:clock #(Instant/parse "2026-03-01T14:00:00Z")}) scheduler/start!)
                seen (atom [])
                follow-on (promise)
                lookout (reify observer/TurnObserver
                          (on-turn-started [_ _])
                          (on-turn-ended [_ ctx _]
                            (when (= "first" (:request-id ctx))
                              (deliver follow-on
                                (turn-submit/submit! {:root "/test/isaac" :config {}
                                                      :frequencies {:session "harbor"}
                                                      :prompt "Second"}))))
                          (on-turn-died [_ _ _]))]
            (try
              (nexus/register! [:scheduler] sched)
              (sut/start! {:tick-ms 60000})
              (observer/register! :asa1-lookout (fn [_] lookout))
              (queue/enqueue! {:id "first" :session "harbor" :input "First" :observers [:asa1-lookout]
                               :origin {:kind :subagent :parent "bridge"}})
              (with-redefs [charge/build (fn [request] (assoc request :charge/type :charge))
                            drive-request/build-turn (fn [c] {:charge c})
                            drive-turn/run-turn-body!
                            (fn [_ input _] (swap! seen conj input) {:ended-by ended-by})]
                (sut/tick!)
                (let [accepted (deref follow-on 2000 nil)]
                  (should-not-be-nil accepted)
                  (helper/await-condition #(= :finished (:state (queue/read-held (:id accepted)))) 2000)
                  (sut/await-idle! 2000)
                  (swap! results assoc ended-by @seen)
                  (should= :finished (:state (queue/read-held "first")))))
              (finally
                (sut/stop! {:scheduler sched :task-id :turn.queue/tick :sweep-task-id :turn/sweep-weather})
                (scheduler/stop! sched)
                (observer/unregister! :asa1-lookout))))))
      (should= {:reply ["First" "Second"] :cycle-limit ["First" "Second"]} @results)))

  (it "starts an observer-submitted turn without waiting for another turn or scheduler interval"
    (session-helper/with-memory-store
      (session-helper/create-session! "/test/isaac" "harbor")
      (let [sched (-> (scheduler/create {:clock #(Instant/parse "2026-03-01T14:00:00Z")}) scheduler/start!)
            seen (atom [])]
        (try
          (nexus/register! [:scheduler] sched)
          ;; The clock interval is intentionally long: only the submission may wake this turn.
          (sut/start! {:tick-ms 60000})
          (with-redefs [bridge/dispatch! (fn [charge] (swap! seen conj (:input charge)) {})]
            (let [accepted (turn-submit/submit! {:root "/test/isaac" :config {}
                                                 :frequencies {:session "harbor"}
                                                 :prompt "From the observer"})]
              (helper/await-condition #(= :finished (:state (queue/read-held (:id accepted)))) 2000)
              (sut/await-idle! 2000)
              (should= ["From the observer"] @seen)))
          (finally
            (sut/stop! {:scheduler sched :task-id :turn.queue/tick :sweep-task-id :turn/sweep-weather})
            (scheduler/stop! sched))))))

  (it "warns and starts an overdue held request when its session has no running turn"
    (session-helper/with-memory-store
      (session-helper/create-session! "/test/isaac" "harbor")
      (queue/enqueue! {:id "orphan" :session "harbor" :input "Second" :state :held
                       :created-at "2026-03-01T17:59:00Z"})
      (with-redefs [bridge/dispatch! (fn [_] {:content "Done"})]
        (sut/tick! {:now (Instant/parse "2026-03-01T18:00:00Z")})
        (await-settled! "orphan"))
      (should= {:level :warn :event :turn.queue/idle-held :session "harbor" :id "orphan"}
               (select-keys (first (filter #(= :turn.queue/idle-held (:event %))
                                           @isaac.foundation.logger/captured-logs))
                            [:level :event :session :id]))))

  (it "does not warn for an overdue request cancelled between admission and claim"
    (session-helper/with-memory-store
      (session-helper/create-session! "/test/isaac" "harbor")
      (queue/enqueue! {:id "cancelled" :session "harbor" :input "Second" :state :held
                       :created-at "2026-03-01T17:59:00Z"})
      (with-redefs [queue/claim! (fn [id]
                                  (queue/transition-turn! id #{:held} {:state :finished :outcome :cancelled})
                                  nil)]
        (sut/tick! {:now (Instant/parse "2026-03-01T18:00:00Z")}))
      (should= :cancelled (:outcome (queue/read-held "cancelled")))
      (should= [] (filter #(= :turn.queue/idle-held (:event %))
                          @isaac.foundation.logger/captured-logs))))

  (it "warns when a waiting-session request finally starts after thirty seconds idle"
    (session-helper/with-memory-store
      (session-helper/create-session! "/test/isaac" "harbor")
      (queue/enqueue! {:id "waiting" :session "harbor" :input "Second" :state :waiting-session
                       :created-at "2026-03-01T17:59:00Z"})
      (with-redefs [bridge/dispatch! (fn [_] {:content "Done"})]
        (sut/tick! {:now (Instant/parse "2026-03-01T18:00:00Z")})
        (await-settled! "waiting"))
      (should= "waiting" (:id (first (filter #(= :turn.queue/idle-held (:event %))
                                              @isaac.foundation.logger/captured-logs))))))

  (it "warns for each overdue request started after the session goes idle"
    (session-helper/with-memory-store
      (session-helper/create-session! "/test/isaac" "harbor")
      (doseq [id ["first-wait" "second-wait"]]
        (queue/enqueue! {:id id :session "harbor" :input id :state :waiting-session
                         :created-at "2026-03-01T17:59:00Z"}))
      (with-redefs [bridge/dispatch! (fn [_] {:content "Done"})]
        (sut/tick! {:now (Instant/parse "2026-03-01T18:00:00Z")})
        (sut/await-idle!))
      (should= #{"first-wait" "second-wait"}
               (set (map :id (filter #(= :turn.queue/idle-held (:event %))
                                     @isaac.foundation.logger/captured-logs))))))

  (it "does not warn for an old hold while its session is still running"
    (session-helper/with-memory-store
      (session-helper/create-session! "/test/isaac" "harbor")
      (queue/enqueue! {:id "busy" :session "harbor" :input "Second" :state :waiting-session
                       :created-at "2026-03-01T17:59:00Z"})
      (with-redefs [store/in-flight? (fn [_ _] true)]
        (sut/tick! {:now (Instant/parse "2026-03-01T18:00:00Z")}))
      (should= :waiting-session (:state (queue/read-held "busy")))
      (should= [] (filter #(= :turn.queue/idle-held (:event %))
                          @isaac.foundation.logger/captured-logs))))

  (it "does not revive a cancelled replacement when admission parks it"
    (queue/enqueue! {:id "replacement" :session "scout" :state :held})
    (queue/transition-turn! "replacement" #{:held} {:state :finished :outcome :cancelled})
    (#'sut/admit! {:held-id "replacement" :address-busy? true})
    (should= :finished (:state (queue/read-held "replacement")))
    (should= nil (queue/claim! "replacement")))

  (it "does not revive a cancelled replacement after a stale admission snapshot"
    (queue/enqueue! {:id "replacement" :session "scout" :state :held})
    (let [decision-read (promise) resume (promise)]
      (with-redefs [pool/acquire-all! (fn [_ _]
                                       (deliver decision-read true)
                                       (deref resume 3000 nil)
                                       {:error :busy :reason :hold})]
        (let [admitting (future (#'sut/admit!
                                 {:held-id "replacement" :resource-pools [] :config {} :session-key nil}))]
          (try
            (should= true (deref decision-read 3000 false))
            (queue/transition-turn! "replacement" #{:held} {:state :finished :outcome :cancelled})
            (deliver resume true)
            (should= {:held true} (deref admitting 3000 nil))
            (should= :finished (:state (queue/read-held "replacement")))
            (finally (deliver resume true)))))))

  (it "does not revive a cancelled replacement when a resource hold parks it"
    (queue/enqueue! {:id "replacement" :session "scout" :state :held})
    (queue/transition-turn! "replacement" #{:held} {:state :finished :outcome :cancelled})
    (with-redefs [pool/acquire-all! (fn [_ _] {:error :busy :reason :hold})]
      (#'sut/admit! {:held-id "replacement" :resource-pools [] :config {} :session-key nil}))
    (should= :finished (:state (queue/read-held "replacement"))))

  (it "does not revive a cancelled replacement when a running dispatch parks again"
    (queue/enqueue! {:id "replacement" :session "scout" :state :running
                     :origin {:kind :subagent :parent "bridge"}})
    (with-redefs [bridge/dispatch! (fn [_]
                                     (queue/transition-turn! "replacement" #{:running}
                                                             {:state :finished :outcome :cancelled})
                                     {:held true})]
      (#'sut/process-record! (Instant/parse "2026-03-01T18:00:00Z") {} {:id "replacement"}
                             {:session-key nil}))
    (should= :cancelled (:outcome (queue/read-held "replacement")))
    (should= :finished (:state (queue/read-held "replacement"))))

  (it "returns a worksite lease when the queue claim throws"
    (queue/enqueue! {:id "berth-1" :session "harbor" :input "Leave harbor"
                     :resource-pools [:worksite]})
    (let [released (atom [])
          lease {:resource-pool :worksite :release-id "chart-room|token"}]
      (with-redefs [pool/resolve-submitted (fn [_ _] {:resource-pools [:worksite]})
                    pool/acquire-all! (fn [_ _] {:leases [lease]})
                    pool/release-all! (fn [leases] (swap! released conj leases))
                    queue/claim! (fn [_] (throw (ex-info "queue disk failed" {})))]
        (should-throw Exception "queue disk failed" (sut/tick!)))
      (should= [[lease]] @released)))

  (it "returns a worksite lease if admission fails after acquisition"
    (queue/enqueue! {:id "berth-2" :session "harbor" :input "Leave harbor"
                     :resource-pools [:worksite]})
    (let [released (atom [])
          broken-binding (reify clojure.lang.ILookup
                           (valAt [_ _] (throw (ex-info "binding failed" {})))
                           (valAt [_ _ _] (throw (ex-info "binding failed" {}))))
          lease {:resource-pool :worksite :release-id "chart-room|token" :bindings broken-binding}]
      (with-redefs [pool/resolve-submitted (fn [_ _] {:resource-pools [:worksite]})
                    pool/acquire-all! (fn [_ _] {:leases [lease]})
                    pool/release-all! (fn [leases] (swap! released conj leases))]
        (should-throw Exception "binding failed" (sut/tick!)))
      (should= [[lease]] @released)))

  (it "does not dispatch a durable timer until its due time"
    (queue/enqueue! {:id "timed" :session "bridge" :input "Check scouts"
                     :origin {:kind :timer} :due-at "2026-03-01T18:02:00Z" :state :queued})
    (let [seen (atom [])]
      (with-redefs [bridge/dispatch! (fn [charge] (swap! seen conj charge) {})]
        (sut/tick! {:now (Instant/parse "2026-03-01T18:01:59Z")})
        (should= [] @seen)
        (should= :queued (:state (queue/read-held "timed")))
        (sut/tick! {:now (Instant/parse "2026-03-01T18:02:00Z")})
        (await-settled! "timed"))
      (should= :timer (get-in (first @seen) [:origin :kind]))))

  (it "leaves a held turn parked when dispatch parks again"
    (queue/enqueue! {:id         "berth-1"
                     :session    "harbor"
                     :input      "Leave harbor"
                     :resource-pools [:night-watch]
                     :state      :held})
    (let [ran (atom [])]
      (with-redefs [bridge/dispatch! (fn [charge]
                                       (swap! ran conj charge)
                                       {:held true :id "berth-1" :reason :hold})]
        (sut/tick! {:now (Instant/parse "2026-03-01T14:00:00Z")})
        (await-settled! "berth-1"))
      (should= 1 (count @ran))
      (should= "berth-1" (:id (queue/read-held "berth-1")))))

  (it "does not overwrite a cancelled child result during worker bookkeeping"
    (queue/enqueue! {:id "resume-turn" :session "child" :input "Continue"
                     :origin {:kind :resume} :observer-turn-id "old-child"})
    (let [seen (atom nil)]
      (with-redefs [bridge/dispatch! (fn [_]
                                       (reset! seen (queue/update-turn! "resume-turn"
                                                  {:state :finished :outcome :cancelled}))
                                       {:stopReason "end_turn"})]
        (sut/tick! {:now (Instant/parse "2026-03-01T18:00:00Z")})
        (sut/await-idle!))
      (should= :cancelled (:outcome @seen))
      (should= :cancelled (:outcome (queue/read-held "resume-turn")))))

  (it "leaves a weather-parked child suspended until its resumed turn ends"
    (queue/enqueue! {:id "child-turn" :session "child" :input "Count moorings"
                     :origin {:kind :subagent :parent "bridge"}})
    (with-redefs [bridge/dispatch! (fn [_] {:stopReason "suspended" :unavailable? true})]
      (sut/tick! {:now (Instant/parse "2026-03-01T18:00:00Z")})
      (await-settled! "child-turn"))
    (should= :suspended (:state (queue/read-held "child-turn"))))

  (it "uses the original child handle for observer callbacks after a boot resume"
    (queue/enqueue! {:id "resume-turn" :session "child" :input "Continue"
                     :observers [[:subagent "bridge" "child" "scout" "parrot"]]
                     :observer-turn-id "child-turn"})
    (let [seen (atom nil)]
      (with-redefs [bridge/dispatch! (fn [charge] (reset! seen charge) {})]
        (sut/tick! {:now (Instant/parse "2026-03-01T18:00:00Z")})
        (await-settled! "resume-turn"))
      (should= "child-turn" (:turn-id @seen))
      (should= [[:subagent "bridge" "child" "scout" "parrot"]] (:observers @seen))))

  (it "retries a resumed turn using the same key and ends the original observer once on permanent refusal"
    (let [attempts (atom [])
          endings (atom [])
          key {:berth 3}
          gate (reify pool/ResourcePool
                 (try-acquire [_ ctx]
                   (let [seen (swap! attempts conj (:resume-key ctx))]
                     (if (= 1 (count seen)) :busy {:error :unrecoverable :message "Berth 3 was removed"})))
                 (release! [_ _] nil))
          lookout (reify observer/TurnObserver
                    (on-turn-started [_ _] nil)
                    (on-turn-ended [_ ctx outcome] (swap! endings conj [(:request-id ctx) outcome]))
                    (on-turn-died [_ ctx reason] (swap! endings conj [(:request-id ctx) :died reason])))
          now (Instant/parse "2026-04-21T10:00:00Z")]
      (observer/register! :hogv-lookout (constantly lookout))
      (try
        (queue/enqueue! {:id "resume-turn" :session "harbor" :input "Continue"
                         :origin {:kind :resume} :observer-turn-id "t-orig" :observers [:hogv-lookout]
                         :resource-pools [:dock] :resume-keys {:dock key}})
        (with-redefs [pool/resolve-submitted (fn [_ _] {:resource-pools [{:name :dock :pool gate}]})]
          (sut/tick! {:now now})
          (should= :held (:state (queue/read-held "resume-turn")))
          (should= [] @endings)
          (sut/tick! {:now (.plusSeconds now 1)})
          (sut/tick! {:now (.plusSeconds now 2)}))
        (should= [key key] @attempts)
        (should= {:state :finished :outcome :error :reason "Berth 3 was removed"}
                 (select-keys (queue/read-held "resume-turn") [:state :outcome :reason]))
        (should= [["t-orig" {:kind :error :reason "Berth 3 was removed"}]] @endings)
        (finally (observer/unregister! :hogv-lookout)))))

  (it "keeps a request held when its selected session is already in flight"
    (queue/enqueue! {:id "berth-1" :frequencies {:session-tags #{:project/warp} :create :never}
                     :input "Seal leak"})
    (with-redefs [store/registered-store (fn [] :sessions)
                  store/in-flight-sessions (fn [_] #{"engine-room"})
                  isaac.agent.frequencies/resolve-session-targets
                  (fn [_ _ _ busy]
                    (should= #{"engine-room"} busy)
                    {:busy? true})
                  bridge/dispatch! (fn [_] (throw (ex-info "should not dispatch" {})))]
      (sut/tick! {:now (Instant/parse "2026-03-01T18:00:00Z")})
      (await-settled! "berth-1"))
    (should= :held (:state (queue/read-held "berth-1"))))

  (it "parks a queued turn as held when its selected session is already in flight"
    (queue/enqueue! {:id "berth-queued" :frequencies {:session-tags #{:project/warp} :create :never}
                     :input "Seal leak" :state :queued})
    (with-redefs [store/registered-store (fn [] :sessions)
                  store/in-flight-sessions (fn [_] #{"engine-room"})
                  isaac.agent.frequencies/resolve-session-targets
                  (fn [_ _ _ busy]
                    (should= #{"engine-room"} busy)
                    {:busy? true})
                  bridge/dispatch! (fn [_] (throw (ex-info "should not dispatch" {})))]
      (sut/tick! {:now (Instant/parse "2026-03-01T18:00:00Z")})
      (await-settled! "berth-queued"))
    (should= :held (:state (queue/read-held "berth-queued"))))

  (it "creates a session for a create-enabled hail at admission with its tags and origin"
    (queue/enqueue! {:id "coil-1" :frequencies {:session-tags #{:project/warp}
                                                  :create :if-missing :with-crew "bartholomew"}
                     :origin {:source :hail} :input "Seal leak"})
    (let [opened (atom nil)]
      (with-redefs [loader/snapshot (fn [_] {:crew {"bartholomew" {:model "grover"}}})
                    store/registered-store (fn [] :sessions)
                    isaac.agent.frequencies/resolve-session-targets
                    (fn [_ _ _ _] {:create? true :create-identity {:tags #{:project/warp}}})
                    store/mint-name (fn [] "session-1")
                    isaac.agent.session.context/create-with-resolved-behavior!
                    (fn [name opts] (reset! opened [name opts]) {:id name})
                    charge/build identity
                    bridge/dispatch! (fn [_] {})]
        (sut/tick! {:now (Instant/parse "2026-03-01T18:00:00Z")})
        (await-settled! "coil-1"))
      (should= "session-1" (first @opened))
      (should= #{:project/warp} (get-in @opened [1 :tags]))
      (should= "bartholomew" (get-in @opened [1 :crew]))
      (should= {:source :hail :kind :hail} (get-in @opened [1 :origin]))))

  (it "creates the named session with its crew before dispatching a queued turn"
    (queue/enqueue! {:id "coil-named" :frequencies {:session "crows-nest" :crew "lookout"
                                                    :create :if-missing}
                     :input "Signal the fleet"})
    (let [opened (atom nil)
          ran    (atom nil)]
      (with-redefs [loader/snapshot (fn [_] {:crew {"lookout" {:model "echo"}}})
                    store/registered-store (fn [] :sessions)
                    isaac.agent.frequencies/resolve-session-targets
                    (fn [_ _ _ _] {:session-key "crows-nest" :create? true
                                   :create-identity {:crew "lookout"}})
                    isaac.agent.session.context/create-with-resolved-behavior!
                    (fn [name opts] (reset! opened [name opts]) {:id name})
                    charge/build identity
                    bridge/dispatch! (fn [charge] (reset! ran charge) {})]
        (sut/tick! {:now (Instant/parse "2026-03-01T18:00:00Z")})
        (await-settled! "coil-named"))
      (should= "crows-nest" (first @opened))
      (should= "lookout" (get-in @opened [1 :crew]))
      (should= "crows-nest" (:session-key @ran))))

  (it "passes the submitted cycle override to the charge at admission"
    (queue/enqueue! {:id "coil-1" :session "coil-work" :input "Seal leak"
                     :cycle {:limit 1 :checkpoint-every 1}})
    (let [seen (atom nil)]
      (with-redefs [charge/build (fn [request] (reset! seen request) request)
                    bridge/dispatch! (fn [_] {})]
        (sut/tick! {:now (Instant/parse "2026-03-01T18:00:00Z")})
        (await-settled! "coil-1"))
      (should= {:limit 1 :checkpoint-every 1} (:cycle @seen))))

  (it "forwards a string :with-context-mode to charge/build as a keyword override"
    (queue/enqueue! {:id "coil-mode" :session "mooring" :input "Status report"
                     :frequencies {:session "mooring" :with-context-mode "full"}})
    (let [seen (atom nil)]
      (with-redefs [store/in-flight-sessions (fn [_] #{})
                    isaac.agent.frequencies/resolve-session-targets
                    (fn [_ _ _ _] {:session-key "mooring"})
                    charge/build (fn [request] (reset! seen request) request)
                    bridge/dispatch! (fn [_] {})]
        (sut/tick! {:now (Instant/parse "2026-10-09T09:15:00Z")})
        (await-settled! "coil-mode"))
      (should= :full (:context-mode-override @seen))))

  (it "forwards a keyword :with-context-mode to charge/build unchanged"
    (queue/enqueue! {:id "coil-mode-kw" :session "crows-nest" :input "Status report"
                     :frequencies {:session "crows-nest" :with-context-mode :reset}})
    (let [seen (atom nil)]
      (with-redefs [store/in-flight-sessions (fn [_] #{})
                    isaac.agent.frequencies/resolve-session-targets
                    (fn [_ _ _ _] {:session-key "crows-nest"})
                    charge/build (fn [request] (reset! seen request) request)
                    bridge/dispatch! (fn [_] {})]
        (sut/tick! {:now (Instant/parse "2026-10-09T09:15:00Z")})
        (await-settled! "coil-mode-kw"))
      (should= :reset (:context-mode-override @seen))))

  (it "uses sequential session naming when the loaded configuration requests it"
    (queue/enqueue! {:id "coil-2" :frequencies {:session-tags #{:project/warp} :create :if-missing
                                                   :with-crew "bartholomew"}
                     :origin {:source :hail} :input "Seal leak"})
    (let [opened (atom nil)]
      (with-redefs [loader/snapshot (fn [_] {:sessions {:naming-strategy :sequential}
                                            :crew {"bartholomew" {:model "grover"}}})
                    store/registered-store (fn [] :sessions)
                    isaac.agent.frequencies/resolve-session-targets
                    (fn [_ _ _ _] {:create? true :create-identity {:tags #{:project/warp}}})
                    isaac.agent.session.context/create-with-resolved-behavior!
                    (fn [name _] (reset! opened name) {:id name})
                    charge/build identity
                    bridge/dispatch! (fn [_] {})]
        (sut/tick! {:now (Instant/parse "2026-03-01T18:00:00Z")})
        (await-settled! "coil-2"))
      (should= "session-1" @opened)))

  (it "passes a submitted preamble to the charge at admission"
    (queue/enqueue! {:id "berth-1" :session "harbor" :input "Leave harbor"
                     :preamble "Bridge watch instructions"})
    (let [seen (atom nil)]
      (with-redefs [charge/build (fn [request] (reset! seen request) request)
                    bridge/dispatch! (fn [_] {})]
        (sut/tick! {:now (Instant/parse "2026-03-01T23:30:00Z")})
        (await-settled! "berth-1"))
      (should= "Bridge watch instructions" (:preamble @seen))))

  (it "runs a held turn whose stack now passes and drops it"
    (queue/enqueue! {:id         "berth-1"
                     :session    "harbor"
                     :input      "Leave harbor"
                     :resource-pools [:night-watch]
                     :state      :held})
    (let [ran (atom [])]
      (with-redefs [bridge/dispatch! (fn [charge]
                                       (swap! ran conj charge)
                                       {:content "Setting sail"})]
        (sut/tick! {:now (Instant/parse "2026-03-01T23:30:00Z")})
        (await-settled! "berth-1"))
      (should= 1 (count @ran))
      (should= "harbor" (:session-key (first @ran)))
      (should= "Leave harbor" (:input (first @ran)))
      (should= :ok (:outcome (queue/read-held "berth-1")))))

  (it "records a failed wake reason and finish time"
    (queue/enqueue! {:id "lamp-7" :session "harbor" :input "Trim lamp" :state :queued})
    (with-redefs [bridge/dispatch! (fn [_] {:error :provider :message "lamp oil spilled"})]
      (sut/tick! {:now (Instant/parse "2026-03-01T18:00:00Z")})
      (await-settled! "lamp-7"))
    (let [record (queue/read-held "lamp-7")]
      (should= :error (:outcome record))
      (should= "lamp oil spilled" (:reason record))
      (should (:started-at record))
      (should (:finished-at record))))

  (it "runs every held turn whose stack now passes"
    (queue/enqueue! {:id "later" :session "quay" :input "three"
                     :resource-pools [] :created-at "2026-03-01T14:00:02Z"})
    (queue/enqueue! {:id "first" :session "jetty" :input "two"
                     :resource-pools [] :created-at "2026-03-01T14:00:01Z"})
    (let [ran (atom [])]
      (with-redefs [bridge/dispatch! (fn [charge]
                                       (swap! ran conj (:session-key charge))
                                       {})]
        (sut/tick! {:now (Instant/parse "2026-03-01T23:30:00Z")})
        (await-settled! "later")
        (await-settled! "first"))
      ;; Both run — but no longer necessarily in submit order: each claimed
      ;; turn starts on its own thread and moves on (isaac-e9jl), so
      ;; completion order across different sessions is no longer guaranteed.
      (should= #{"jetty" "quay"} (set @ran))
      (should= [] (queue/list-held))))

  (it "starts a claimed turn on its own thread so a slow session doesn't stall another session in the same pass (isaac-e9jl)"
    (queue/enqueue! {:id "first" :session "jetty" :input "one" :resource-pools []})
    (queue/enqueue! {:id "second" :session "quay" :input "two" :resource-pools []})
    (let [started (promise)
          release (promise)
          ran     (atom [])]
      (with-redefs [bridge/dispatch! (fn [charge]
                                       (swap! ran conj (:session-key charge))
                                       (when (= "jetty" (:session-key charge))
                                         (deliver started true)
                                         @release)
                                       {})]
        ;; The pre-fix synchronous tick would block here for as long as
        ;; "jetty" holds dispatch!, since run-one-pass! dispatched each
        ;; record inline. Bound the deref so a regression fails fast
        ;; instead of hanging the suite.
        (should= false (= ::timeout
                          (deref (future (sut/tick! {:now (Instant/parse "2026-03-01T23:30:00Z")}))
                                 2000 ::timeout)))
        @started
        ;; "quay" (second) finishes without waiting for "jetty" (first),
        ;; which is still blocked inside dispatch!.
        (await-settled! "second")
        (should= :finished (:state (queue/read-held "second")))
        (should= :running (:state (queue/read-held "first")))
        (deliver release true)
        (await-settled! "first"))
      (should= #{"jetty" "quay"} (set @ran))
      (should= [] (queue/list-held))))

  (it "does not run a duplicate turn for a coalesced member exposed by a nested drain (isaac-2tez)"
    ;; bridge.core's own-session drain-waiting-session fires a nested tick!
    ;; from inside dispatch! (its finally, after clearing in-flight but
    ;; before process-record! marks the coalesced group's members
    ;; :finished). Before isaac-2tez, run-one-pass! claimed only the merged
    ;; record's own id, leaving the other coalesced member still
    ;; :waiting-session — visible to that nested tick!, which re-discovers
    ;; it and starts a second, spurious turn for it alone.
    (queue/enqueue! {:id "two" :session "harbor" :input "two" :state :waiting-session
                     :coalesce-key "t1" :created-at "2026-03-01T14:00:01Z"})
    (queue/enqueue! {:id "three" :session "harbor" :input "three" :state :waiting-session
                     :coalesce-key "t1" :created-at "2026-03-01T14:00:02Z"})
    (let [ran (atom [])]
      (with-redefs [bridge/dispatch! (fn [charge]
                                       (swap! ran conj (:input charge))
                                       (sut/tick! {:now (Instant/parse "2026-03-01T14:00:03Z")})
                                       {:content "Both answered."})]
        (sut/tick! {:now (Instant/parse "2026-03-01T14:00:00Z")})
        (sut/await-idle!))
      (should= ["two\nthree"] @ran)))

  (it "accepts the next tick after queue inspection fails"
    (let [calls (atom 0)]
      (with-redefs [queue/list-held (fn []
                                     (if (= 1 (swap! calls inc))
                                       (throw (ex-info "broken queue" {}))
                                       []))]
        (should-throw Exception "broken queue" (sut/tick!))
        (sut/tick!))
      (should= 2 @calls)))

  (it "does not wedge the tick loop forever when a coalesced wake arrives during a failing pass (isaac-2lc4)"
    ;; A wake (interval fire, or the resource-pool release hook) that lands
    ;; while a tick is already running is coalesced: request-tick! moves
    ;; :running -> :pending instead of dropping it, and the running tick's
    ;; finish-tick! picks that up as one more owed pass. Before isaac-2lc4,
    ;; a pass that threw re-raised immediately without taking that owed
    ;; pass, stranding tick-state* off :idle — every later tick (scheduled
    ;; or wake-hook) then no-ops forever, exactly like the production
    ;; turn-queue going silent after one bad pass. Simulate the coalesced
    ;; wake by calling tick! recursively from inside queue/list-held, from
    ;; the still-:running first pass, then let that first pass throw.
    (let [calls (atom 0)]
      (with-redefs [queue/list-held (fn []
                                     (let [n (swap! calls inc)]
                                       (when (= 1 n)
                                         (sut/tick! {:now (Instant/parse "2026-03-01T18:00:00Z")})
                                         (throw (ex-info "broken queue" {})))
                                       []))]
        (should-throw Exception "broken queue"
                      (sut/tick! {:now (Instant/parse "2026-03-01T18:00:00Z")})))
      ;; The coalesced pass (owed because of the nested wake) must have run
      ;; as part of draining back to :idle, not been abandoned.
      (should= 2 @calls)
      ;; And the mechanism must still be live for the next call — not wedged.
      (with-redefs [queue/list-held (fn [] (swap! calls inc) [])]
        (sut/tick! {:now (Instant/parse "2026-03-01T18:00:10Z")}))
      (should= 3 @calls)))

  (it "does not drop a held turn that parks again on wake"
    (queue/enqueue! {:id         "berth-1"
                     :session    "harbor"
                     :input      "Leave harbor"
                     :resource-pools [:night-watch]
                     :state      :held})
    (with-redefs [bridge/dispatch! (fn [_]
                                     {:held true :id "berth-1" :reason :hold})]
      (sut/tick! {:now (Instant/parse "2026-03-01T23:30:00Z")})
      (await-settled! "berth-1"))
    (should= "berth-1" (:id (queue/read-held "berth-1"))))

  (it "builds the wake charge from the current config snapshot"
    (queue/enqueue! {:id         "berth-1"
                     :session    "harbor"
                     :input      "Leave harbor"
                     :resource-pools [:night-watch]
                     :state      :held})
    (let [seen (atom nil)
          cfg  {:defaults {:frequencies {:crew "main"} :crew {:model "echo"}}
                :crew     {"main" {:model "echo"}}
                :models   {"echo" {:model "echo" :provider "grover"}}}]
      (with-redefs [loader/snapshot (fn [_] cfg)
                    charge/build    (fn [request]
                                      (reset! seen request)
                                      (assoc request :charge/type :charge :model "echo"))
                    bridge/dispatch! (fn [_] {:content "Setting sail"})]
        (sut/tick! {:now (Instant/parse "2026-03-01T23:30:00Z")})
        (await-settled! "berth-1"))
      (should= cfg (:config @seen))
      (should= "harbor" (:session-key @seen))
      (should= "Leave harbor" (:input @seen))))

  (it "loads config from the isaac root when the snapshot is empty"
    (let [fs* (nexus/get :fs)]
      (fs/mkdirs fs* "/test/isaac/config/models")
      (fs/mkdirs fs* "/test/isaac/config/crew")
      (fs/mkdirs fs* "/test/isaac/config/providers")
      (fs/spit fs* "/test/isaac/config/isaac.edn"
               (pr-str {:defaults {:frequencies {:crew "main"} :crew {:model "grover"}}}))
      (fs/spit fs* "/test/isaac/config/models/grover.edn"
               (pr-str {:model "echo" :provider :grover}))
      (fs/spit fs* "/test/isaac/config/crew/main.edn"
               (pr-str {:model :grover :soul "You are Atticus."}))
      (fs/spit fs* "/test/isaac/config/providers/grover.edn"
               (pr-str {})))
    (queue/enqueue! {:id         "berth-1"
                     :session    "harbor"
                     :input      "Leave harbor"
                     :resource-pools [:night-watch]
                     :state      :held})
    (let [seen (atom nil)]
      (with-redefs [loader/snapshot  (fn [_] nil)
                    charge/build     (fn [request]
                                       (reset! seen request)
                                       (assoc request :charge/type :charge :model "echo"))
                    bridge/dispatch! (fn [_] {:content "Setting sail"})]
        (sut/tick! {:now (Instant/parse "2026-03-01T23:30:00Z")})
        (await-settled! "berth-1"))
      (should= "grover" (get-in @seen [:config :defaults :crew :model]))
      (should= "harbor" (:session-key @seen))))

  (it "does not wake a turn from a process without a running queue worker"
    (queue/enqueue! {:id "berth-shell" :session "harbor" :input "Leave harbor"})
    (with-redefs [sut/tick! (fn [] (throw (ex-info "shell ticked" {})))]
      (sut/wake!))
    (should= :held (:state (queue/read-held "berth-shell"))))

  (it "registers its tick and the weather sweep with the shared scheduler"
    (nexus/-with-nexus {}
      (let [sched (-> (scheduler/create {:clock (fn [] (Instant/parse "2026-03-01T14:00:00Z"))})
                      scheduler/start!)]
        (try
          (nexus/register! [:scheduler] sched)
          (let [handle (sut/start! {:tick-ms 10000})
                ticks  (atom 0)]
            (with-redefs [sut/tick! (fn [] (swap! ticks inc))]
              (sut/wake!))
            (should= 1 @ticks)
            (should= [{:id :turn.queue/tick :trigger {:kind :interval :ms 10000}}
                      {:id :turn/sweep-weather :trigger {:kind :interval :ms 10000}}
                      {:id :turn/expire-replies :trigger {:kind :interval :ms 3600000}}]
                     (mapv #(select-keys % [:id :trigger]) (scheduler/list-tasks sched)))
            (sut/stop! handle)
            (with-redefs [sut/tick! (fn [] (throw (ex-info "stopped worker ticked" {})))]
              (sut/wake!))
            (should= [] (mapv :id (scheduler/list-tasks sched))))
          (finally
            (scheduler/stop! sched)
            (pool/set-wake-hook! nil))))))

  (it "runs a stored-reply retention pass on its expire task"
    (nexus/-with-nexus {}
      (let [sched (-> (scheduler/create {:clock (fn [] (Instant/parse "2026-03-01T14:00:00Z"))})
                      scheduler/start!)
            passes (atom [])]
        (try
          (nexus/register! [:scheduler] sched)
          (let [handle (sut/start! {})
                task   (first (filter #(= :turn/expire-replies (:id %)) (scheduler/list-tasks sched)))]
            (with-redefs [sut/expire-tick! (fn [opts] (swap! passes conj opts))]
              ((:handler task) {}))
            (sut/stop! handle))
          (finally
            (scheduler/stop! sched)
            (pool/set-wake-hook! nil)))
        (should= [{}] @passes))))

  (it "sweeps weather on its own tick"
    (let [swept (atom [])
          store (reify Object)]
      (nexus/-with-nested-nexus {:sessions {:store store}}
        (with-redefs [weather/sweep-weather! (fn [opts] (swap! swept conj opts))]
          (sut/sweep-tick! {:now (Instant/parse "2026-03-01T14:00:00Z")})))
      (should= 1 (count @swept))
      (should= store (:session-store (first @swept)))
      (should= :sweep (:trigger (first @swept)))
      (should= (Instant/parse "2026-03-01T14:00:00Z") (:now (first @swept)))))

  (it "re-drives a due auth-parked named child from its persisted session marker"
    (let [root     "/test/isaac"
          ss       (isaac.agent.session.store.sidecar/create-store root)
          parked   (Instant/parse "2026-03-01T14:00:00Z")
          swept-at (Instant/parse "2026-03-01T14:05:01Z")
          seen     (atom [])
          marker-path (str root "/sessions/scout/child-weather/turn.edn")]
      (store/open-session! ss "Child Weather" {:crew "scout"})
      (queue/enqueue! {:id "sidecar-child" :session "Child Weather"
                       :input "Watch the tide" :origin {:kind :subagent :parent "bridge"}})
      (with-redefs [bridge/dispatch!
                    (fn [charge]
                      (weather/stamp-weather! ss (:session-key charge)
                        {:unavailable? true :reason :auth :retry-after-ms 300000}
                        {:now parked :turn-id (:turn-id charge)}))]
        (sut/tick! {:now parked})
        (await-settled! "sidecar-child"))
      (should= :suspended (:state (queue/read-held "sidecar-child")))
      (should= true (fs/exists? (nexus/get :fs) marker-path))
      (should= ["child-weather"] (mapv :session-id (store/turn-markers ss)))
      (should= true (:suspended (store/get-turn-marker ss "Child Weather")))
      (nexus/-with-nested-nexus {:sessions {:store ss}}
        (with-redefs [drive-turn/run-turn! (fn [charge]
                                            (swap! seen conj charge)
                                            {:stopReason "end_turn"})]
          (sut/sweep-tick! {:now swept-at})))
      (should= ["sidecar-child"] (mapv :turn-id @seen))
      (should= nil (store/get-turn-marker ss "Child Weather"))))

  (it "sweeps nothing when no session store is registered"
    (let [swept (atom [])]
      (nexus/-with-nexus {}
        (with-redefs [store/registered-store    (fn [] nil)
                      weather/sweep-weather! (fn [opts] (swap! swept conj opts))]
          (sut/sweep-tick!)))
      (should= [] @swept)))

  (it "does not wake parked turns on token release until start!"
    (pool/set-wake-hook! nil)
    (let [ran (atom [])]
      (with-redefs [bridge/dispatch! (fn [charge]
                                       (swap! ran conj charge)
                                       {:content "should not run"})]
        (queue/enqueue! {:id "orphan" :session "harbor" :input "stay parked" :state :held})
        (let [gate (reify pool/ResourcePool
                     (try-acquire [_ _] (pool/->ReleaseToken "lease"))
                     (release! [_ _] nil))
              {:keys [leases]} (pool/acquire-all! [{:name :dock :pool gate}] {})]
          (pool/release-all! leases)))
      (should= [] @ran)
      (should= "orphan" (:id (queue/read-held "orphan")))))

  (it "resolves wake-config synchronously, before tick! returns, so a caller's own nexus scope (isaac.foreman.core/retry!, loading a fresh snapshot before waking the queue, exactly as a CLI would) has not yet moved on when the config is read (isaac-8evx)"
    (let [real-snapshot loader/snapshot
          tick-returned? (atom false)
          read-when      (atom ::not-yet)]
      (queue/enqueue! {:id "berth-1" :session "harbor" :input "Leave harbor"
                       :resource-pools [] :created-at "2026-03-01T14:00:00Z"})
      (with-redefs [bridge/dispatch! (fn [_] {:content "Setting sail"})
                    loader/snapshot  (fn [reason]
                                       (when (= ::not-yet @read-when)
                                         (reset! read-when (if @tick-returned? :after-tick-returned :before-tick-returned)))
                                       (real-snapshot reason))]
        (sut/tick! {:now (Instant/parse "2026-03-01T23:30:00Z")})
        (reset! tick-returned? true)
        (await-settled! "berth-1"))
      ;; Before isaac-8evx, this read happened inside process-record!, on the
      ;; turn's own future thread, which only starts once tick! has already
      ;; returned (isaac-e9jl: claim + start, then return) — so a caller that
      ;; installs a fresh config and calls tick! from inside its own nexus
      ;; scope could have already unwound that scope (isaac.foundation.nexus
      ;; is one process-wide atom, not a dynamic var) by the time this read
      ;; actually ran, and could see whatever the now-restored outer scope
      ;; holds instead — including nothing at all.
      (should= :before-tick-returned @read-when))))

(describe "attached session background turns"
  (helper/with-captured-logs)
  (around [example]
    (nexus/-with-nexus {:root "/test/isaac" :fs (fs/mem-fs)}
      (binding [isaac.agent.comm.registry/*registry* (atom (isaac.agent.comm.registry/fresh-registry))]
        (with-redefs [store/mark-in-flight! (fn [_ _] true)
                      store/clear-in-flight! (fn [_ _] nil)
                      pool/resolve-submitted (fn [_ _] {:resource-pools []})]
          (example)))))

  (it "uses the attached comm for a subagent result on the parent session"
    (let [seen (atom [])
          attached :toad]
      (isaac.agent.comm.registry/attach-session! "parent" attached)
      (queue/enqueue! {:id "scout-result" :session "parent" :input "Three moorings."
                       :origin {:kind :subagent}})
      (with-redefs [bridge/dispatch! (fn [charge] (swap! seen conj charge) {})]
        (sut/tick! {:now (Instant/parse "2026-03-01T18:00:00Z")})
        (await-settled! "scout-result"))
      (should= attached (:comm (first @seen)))))

  (it "keeps a request's own comm ahead of the attachment"
    (let [seen (atom [])]
      (isaac.agent.comm.registry/attach-session! "parent" :toad)
      (queue/enqueue! {:id "prompt" :session "parent" :input "Send a scout." :comm :prompt})
      (with-redefs [bridge/dispatch! (fn [charge] (swap! seen conj charge) {})]
        (sut/tick! {:now (Instant/parse "2026-03-01T18:00:00Z")})
        (await-settled! "prompt"))
      (should= :prompt (:comm (first @seen))))))

;; The bound decided in experiments/turn-reply-persist (32 KiB of text).
(def ^:private reply-limit 32768)

;; Simulates a restart: the process-local live comm is gone, then the worker
;; wakes the record and its turn ends with result.
(defn- restart-and-wake! [id result]
  (queue/forget-live-comm! id)
  (let [seen (atom [])]
    (with-redefs [bridge/dispatch! (fn [charge] (swap! seen conj charge) result)]
      (sut/tick! {:now (Instant/parse "2026-03-01T04:30:00Z")})
      (await-settled! id))
    @seen))

(describe "turn.worker final reply on the record"
  ;; A queued turn's live comm is process-local (queue/live-comm). After a
  ;; restart it is gone and the woken turn ends comm-less, so the record is
  ;; the only place a later reader (a cron tick) can find the reply.
  (helper/with-captured-logs)
  (around [example]
    (nexus/-with-nexus {:root "/test/isaac" :fs (fs/mem-fs)}
      (with-redefs [store/mark-in-flight! (fn [_ _] true)
                    store/clear-in-flight! (fn [_ _] nil)
                    pool/resolve-submitted (fn [_ _] {:resource-pools []})]
        (example))))

  (it "stores the final reply on a queued turn that wakes after a restart"
    (queue/enqueue! {:id "watch-1" :session "watch" :input "Report the watch."
                     :origin {:kind :cron :name "watch-report"} :comm :cron-comm
                     :state :waiting-session :reason :waiting-session})
    (let [seen (restart-and-wake! "watch-1" {:content "Dawn watch clear."})
          record (queue/read-held "watch-1")]
      (should-be-nil (:comm (first seen)))
      (should= :finished (:state record))
      (should= :ok (:outcome record))
      (should= "Dawn watch clear." (:reply record))
      (should-not-contain :reply-truncated? record)))

  (it "reads a normalized provider response's text"
    (queue/enqueue! {:id "watch-2" :session "watch" :input "Report." :state :queued})
    (restart-and-wake! "watch-2" {:response {:content "Fog on the bar."}})
    (should= "Fog on the bar." (:reply (queue/read-held "watch-2"))))

  (it "bounds a runaway reply and says it was cut"
    (queue/enqueue! {:id "watch-3" :session "watch" :input "Report." :state :queued})
    (restart-and-wake! "watch-3" {:content (apply str (repeat (+ reply-limit 5) "x"))})
    (let [record (queue/read-held "watch-3")]
      (should= reply-limit (count (:reply record)))
      (should= true (:reply-truncated? record))
      (should= (+ reply-limit 5) (:reply-chars record))))

  (it "keeps a reply of exactly the bound whole"
    (queue/enqueue! {:id "watch-4" :session "watch" :input "Report." :state :queued})
    (restart-and-wake! "watch-4" {:content (apply str (repeat reply-limit "y"))})
    (let [record (queue/read-held "watch-4")]
      (should= reply-limit (count (:reply record)))
      (should-not-contain :reply-truncated? record)
      (should-not-contain :reply-chars record)))

  (it "stores no reply for a turn that ended in error"
    (queue/enqueue! {:id "watch-5" :session "watch" :input "Report." :state :queued})
    (restart-and-wake! "watch-5" {:error :llm-error :message "context length exceeded" :content "partial"})
    (let [record (queue/read-held "watch-5")]
      (should= :error (:outcome record))
      (should-not-contain :reply record)))

  (it "stores no reply for a turn with no assistant text"
    (queue/enqueue! {:id "watch-6" :session "watch" :input "Report." :state :queued})
    (restart-and-wake! "watch-6" {:content "  \n "})
    (let [record (queue/read-held "watch-6")]
      (should= :ok (:outcome record))
      (should-not-contain :reply record)))

  (it "stores no reply when the content is not text"
    (queue/enqueue! {:id "watch-8" :session "watch" :input "Report." :state :queued})
    (restart-and-wake! "watch-8" {:content [{:type "text" :text "blocks"}]})
    (let [record (queue/read-held "watch-8")]
      (should= :finished (:state record))
      (should= :ok (:outcome record))
      (should-not-contain :reply record)))

  (it "stores no reply for a turn parked as suspended"
    (queue/enqueue! {:id "watch-7" :session "watch" :input "Report." :state :queued})
    (with-redefs [store/parked? (let [asked (atom -1)] (fn [_ _] (pos? (swap! asked inc))))]
      (restart-and-wake! "watch-7" {:stopReason "suspended" :content "half a report"}))
    (let [record (queue/read-held "watch-7")]
      (should= :suspended (:state record))
      (should-not-contain :reply record)))

  ;; experiments/turn-reply-retention: a comm that was present already got
  ;; the reply through on-turn-end, so no second copy is written.
  (it "stores no reply when the turn woke on its live comm"
    (queue/enqueue! {:id "watch-9" :session "watch" :input "Report." :comm :cron-comm
                     :state :waiting-session :reason :waiting-session})
    (let [seen (atom [])]
      (with-redefs [bridge/dispatch! (fn [charge] (swap! seen conj charge) {:content "Dawn watch clear."})]
        (sut/tick! {:now (Instant/parse "2026-03-01T04:30:00Z")})
        (await-settled! "watch-9"))
      (should= :cron-comm (:comm (first @seen)))
      (should= :finished (:state (queue/read-held "watch-9")))
      (should-not-contain :reply (queue/read-held "watch-9"))))

  (it "stores no reply when the session has an attached comm"
    (queue/enqueue! {:id "watch-10" :session "watch" :input "Report." :state :queued})
    (with-redefs [comm-registry/attached-comm (fn [k] (when (= "watch" k) :discord))]
      (restart-and-wake! "watch-10" {:content "Dawn watch clear."}))
    (should= :finished (:state (queue/read-held "watch-10")))
    (should-not-contain :reply (queue/read-held "watch-10")))

  (it "stores the reply on the merged record only; members point at it"
    (queue/enqueue! {:id "c-1" :session "watch" :input "one" :state :waiting-session
                     :coalesce-key "w" :created-at "2026-03-01T04:00:01Z"})
    (queue/enqueue! {:id "c-2" :session "watch" :input "two" :state :waiting-session
                     :coalesce-key "w" :created-at "2026-03-01T04:00:02Z"})
    (with-redefs [bridge/dispatch! (fn [_] {:content "Both answered."})]
      (sut/tick! {:now (Instant/parse "2026-03-01T04:30:00Z")})
      (sut/await-idle!))
    (should= "Both answered." (:reply (queue/read-held "c-1")))
    (should= "c-1" (:merged-into (queue/read-held "c-2")))
    (should-not-contain :reply (queue/read-held "c-2"))))

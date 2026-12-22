(ns isaac.agent.bridge.suspended-record-sweep-spec
  (:require
    [isaac.agent.bridge.resume :as sut]
    [isaac.agent.session.spec-helper :as helper]
    [isaac.agent.session.store.spi :as session-store]
    [isaac.agent.turn.queue :as queue]
    [isaac.foundation.config.api :as config]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer :all])
  (:import (java.time Instant)))

(def now (Instant/parse "2026-04-21T10:00:00Z"))
(def root "/test/suspended-sweep")

(defn- record! [id session at & [attrs]]
  (queue/enqueue! (merge {:id id :session session :input "test fixture" :state :suspended
                          :created-at at :origin {:kind :cron}} attrs)))

(defn- marker! [session]
  (session-store/record-turn-marker! (session-store/registered-store) session
    {:session-id session :suspended true :reason :wall :retry-at "2026-04-21T11:00:00Z"}))

(defn- boot! []
  (sut/resume-interrupted-turns! {:session-store (session-store/registered-store)
                                  :root root :cfg {} :now now}))

(describe "boot repairs abandoned weather records"
  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (nexus/-with-nested-nexus {:root root :fs (fs/mem-fs)}
      (helper/with-memory-store
        (config/dangerously-install-config! {} "spec")
        (example))))

  (it "finishes an old orphan without inventing a reply"
    (record! "old" "watch" "2026-04-21T09:29:59Z")
    (boot!)
    (let [r (queue/read-held "old")]
      (should= :finished (:state r))
      (should= :interrupted (:outcome r))
      (should= :orphaned-suspended (:reason r))
      (should-not-contain :reply r)
      (should-not-be-nil (:finished-at r))))

  (it "never touches an old record owned by a live weather park"
    (record! "park" "watch" "2026-04-20T09:00:00Z")
    (marker! "watch")
    (let [before (queue/read-held "park")]
      (boot!)
      (should= before (queue/read-held "park"))
      (should-not-be-nil (session-store/get-turn-marker (session-store/registered-store) "watch"))))

  (it "repairs older strays while preserving the newest parked record of the session"
    (record! "stray" "watch" "2026-04-20T09:00:00Z")
    (record! "current" "watch" "2026-04-21T08:00:00Z")
    (marker! "watch")
    (boot!)
    (should= :finished (:state (queue/read-held "stray")))
    (should= :suspended (:state (queue/read-held "current")))
    (should= "current" (:id (queue/parked-record "watch"))))

  (it "does not rewrite a repaired record on a second boot"
    (record! "old" "watch" "2026-04-21T09:00:00Z")
    (boot!)
    (let [first-write (queue/read-held "old")]
      (boot!)
      (should= first-write (queue/read-held "old"))))

  (it "leaves records at the age boundary, with invalid time, and subagents alone"
    (record! "edge" "watch" "2026-04-21T09:30:00Z")
    (record! "bad" "watch" "not-an-instant")
    (record! "scout" "watch" "2026-04-20T09:00:00Z" {:origin {:kind :subagent}})
    (should= 0 (sut/sweep-orphaned-suspended! root [] now))
    (should= :suspended (:state (queue/read-held "edge")))
    (should= :suspended (:state (queue/read-held "bad")))
    (should= :suspended (:state (queue/read-held "scout"))))

  (it "does not mistake a non-weather marker for ownership"
    (record! "old" "watch" "2026-04-20T09:00:00Z")
    (session-store/record-turn-marker! (session-store/registered-store) "watch"
      {:session-id "watch" :suspended false :retry-at "2026-04-21T11:00:00Z"})
    ;; Run the one-off sweep directly: a non-weather marker may be resumed by boot.
    (should= 1 (sut/sweep-orphaned-suspended! root
                 (session-store/turn-markers (session-store/registered-store)) now))
    (should= :finished (:state (queue/read-held "old"))))
  )

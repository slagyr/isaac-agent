(ns isaac.agent.tool.timer-spec
  (:require
    [cheshire.core :as json]
    [isaac.agent.tool.timer :as sut]
    [isaac.agent.tool.memory :as memory]
    [isaac.agent.turn.queue :as queue]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer :all])
  (:import (java.time Instant)))

(describe "session timers"
  (around [example]
    (nexus/-with-nexus {:root "/test/timer" :fs (fs/mem-fs)}
      (binding [memory/*now* (Instant/parse "2026-03-01T18:00:00Z")]
        (example))))

  (it "persists a due turn for the original session"
    (with-redefs [loader/snapshot (fn [_] {})]
      (let [result (json/parse-string (:result (sut/set-tool {"session_key" "bridge" "state_dir" "/test/timer"
                                                               "after" 120 "note" "Check on the scouts."})) true)
            turn (queue/read-held (:handle result))]
        (should= "2026-03-01T18:02:00Z" (:due result))
        (should= "bridge" (:session turn))
        (should= {:kind :timer} (:origin turn))
        (should= "Check on the scouts." (:input turn)))))

  (it "lists and cancels only pending timers owned by the session"
    (with-redefs [loader/snapshot (fn [_] {})]
      (let [handle (:handle (json/parse-string (:result (sut/set-tool {"session_key" "bridge" "state_dir" "/test/timer"
                                                                        "after" 120 "note" "Check."})) true))]
        (should= 1 (count (:timers (json/parse-string (:result (sut/list-tool {"session_key" "bridge" "state_dir" "/test/timer"})) true))))
        (should (:isError (sut/cancel-tool {"session_key" "other" "state_dir" "/test/timer" "handle" handle})))
        (sut/cancel-tool {"session_key" "bridge" "state_dir" "/test/timer" "handle" handle})
        (should= [] (:timers (json/parse-string (:result (sut/list-tool {"session_key" "bridge" "state_dir" "/test/timer"})) true))))))

  ;; (Scenario: a claim between the pending snapshot and the cancel write is refused)
  ;; A turn the worker claimed between the pending snapshot and the write
  ;; stays running, and cancel says so.
  (it "does not cancel a timer claimed after the pending snapshot"
    (let [turn (queue/enqueue! {:id "alarm" :session "bridge" :input "Check."
                                :origin {:kind :timer} :state :queued})
          claimed (atom nil)
          list-held queue/list-held]
      (with-redefs [queue/list-held (fn [] (let [snapshot (list-held)]
                                            (reset! claimed (queue/claim! (:id turn)))
                                            snapshot))]
        (let [reply (sut/cancel-tool {"session_key" "bridge" "state_dir" "/test/timer"
                                      "handle" (:id turn)})]
          (should= :running (:state @claimed))
          (should (:isError reply))
          (should= "timer already running" (:error reply))
          (should= :running (:state (queue/read-held (:id turn))))))))

  ;; (Scenario: cancel of a running timer says it is running)
  (it "says a running timer is running"
    (let [id "lost-running"
          list-held queue/list-held]
      (queue/enqueue! {:id id :session "bridge" :input "Check."
                       :origin {:kind :timer} :state :queued})
      (with-redefs [queue/list-held
                    (fn []
                      (let [snapshot (list-held)]
                        (queue/update-turn! id {:state :running})
                        snapshot))]
        (should= "timer already running"
                 (:error (sut/cancel-tool {"session_key" "bridge" "state_dir" "/test/timer"
                                           "handle" id}))))))

  ;; (Scenario: cancel of a timer that fired says it fired)
  (it "says a timer that finished ok already fired"
    (let [id "lost-finished-ok"
          list-held queue/list-held]
      (queue/enqueue! {:id id :session "bridge" :input "Check."
                       :origin {:kind :timer} :state :queued})
      (with-redefs [queue/list-held
                    (fn []
                      (let [snapshot (list-held)]
                        (queue/update-turn! id {:state :finished :outcome :ok})
                        snapshot))]
        (should= "timer already fired"
                 (:error (sut/cancel-tool {"session_key" "bridge" "state_dir" "/test/timer"
                                           "handle" id}))))))

  ;; (Scenario: cancel of a timer cancelled already says it was cancelled)
  (it "says a timer finished cancelled was already cancelled"
    (let [id "lost-finished-cancelled"
          list-held queue/list-held]
      (queue/enqueue! {:id id :session "bridge" :input "Check."
                       :origin {:kind :timer} :state :queued})
      (with-redefs [queue/list-held
                    (fn []
                      (let [snapshot (list-held)]
                        (queue/update-turn! id {:state :finished :outcome :cancelled})
                        snapshot))]
        (should= "timer already cancelled"
                 (:error (sut/cancel-tool {"session_key" "bridge" "state_dir" "/test/timer"
                                           "handle" id}))))))

  ;; (Scenario: cancel of a dropped timer says it was dropped)
  (it "says a dropped timer was dropped"
    (let [id "lost-finished-dropped"
          list-held queue/list-held]
      (queue/enqueue! {:id id :session "bridge" :input "Check."
                       :origin {:kind :timer} :state :queued})
      (with-redefs [queue/list-held
                    (fn []
                      (let [snapshot (list-held)]
                        (queue/update-turn! id {:state :finished :outcome :dropped})
                        snapshot))]
        (should= "timer already dropped"
                 (:error (sut/cancel-tool {"session_key" "bridge" "state_dir" "/test/timer"
                                           "handle" id}))))))

  ;; (Scenario: cancel of a timer that ended in an error says it did not run)
  (it "says a timer finished in error did not run"
    (let [id "lost-finished-error"
          list-held queue/list-held]
      (queue/enqueue! {:id id :session "bridge" :input "Check."
                       :origin {:kind :timer} :state :queued})
      (with-redefs [queue/list-held
                    (fn []
                      (let [snapshot (list-held)]
                        (queue/update-turn! id {:state :finished :outcome :error})
                        snapshot))]
        (should= "timer did not run (error)"
                 (:error (sut/cancel-tool {"session_key" "bridge" "state_dir" "/test/timer"
                                           "handle" id}))))))

  ;; (Scenario: cancel of an interrupted timer says it did not run)
  (it "says an interrupted timer did not run"
    (let [id "lost-finished-interrupted"
          list-held queue/list-held]
      (queue/enqueue! {:id id :session "bridge" :input "Check."
                       :origin {:kind :timer} :state :queued})
      (with-redefs [queue/list-held
                    (fn []
                      (let [snapshot (list-held)]
                        (queue/update-turn! id {:state :finished :outcome :interrupted})
                        snapshot))]
        (should= "timer did not run (interrupted)"
                 (:error (sut/cancel-tool {"session_key" "bridge" "state_dir" "/test/timer"
                                           "handle" id}))))))

  ;; (Scenario: cancel of a failed timer says it did not run)
  (it "says a failed timer did not run"
    (let [id "lost-finished-failed"
          list-held queue/list-held]
      (queue/enqueue! {:id id :session "bridge" :input "Check."
                       :origin {:kind :timer} :state :queued})
      (with-redefs [queue/list-held
                    (fn []
                      (let [snapshot (list-held)]
                        (queue/update-turn! id {:state :finished :outcome :failed})
                        snapshot))]
        (should= "timer did not run (failed)"
                 (:error (sut/cancel-tool {"session_key" "bridge" "state_dir" "/test/timer"
                                           "handle" id}))))))

  ;; (Scenario: cancel of a finished timer with no outcome names no outcome)
  (it "names no outcome for a finished timer that recorded none"
    (let [id "lost-finished-nil"
          list-held queue/list-held]
      (queue/enqueue! {:id id :session "bridge" :input "Check."
                       :origin {:kind :timer} :state :queued})
      (with-redefs [queue/list-held
                    (fn []
                      (let [snapshot (list-held)]
                        (queue/update-turn! id {:state :finished :outcome nil})
                        snapshot))]
        (should= "timer already finished"
                 (:error (sut/cancel-tool {"session_key" "bridge" "state_dir" "/test/timer"
                                           "handle" id}))))))

  ;; (Scenario: cancel of an absorbed timer says it was absorbed)
  (it "says an absorbed timer was absorbed"
    (let [id "lost-absorbed"
          list-held queue/list-held]
      (queue/enqueue! {:id id :session "bridge" :input "Check."
                       :origin {:kind :timer} :state :queued})
      (with-redefs [queue/list-held
                    (fn []
                      (let [snapshot (list-held)]
                        (queue/update-turn! id {:state :absorbed :outcome :ok})
                        snapshot))]
        (should= "timer already absorbed"
                 (:error (sut/cancel-tool {"session_key" "bridge" "state_dir" "/test/timer"
                                           "handle" id}))))))

  ;; (Scenario: an unknown handle keeps the not-found message)
  (it "keeps the not-found message for a handle that was never pending"
    (should= "timer handle not found"
             (:error (sut/cancel-tool {"session_key" "bridge" "state_dir" "/test/timer"
                                       "handle" "no-such-timer"}))))

  (it "refuses a second timer when the crew's pending limit is one"
    (with-redefs [loader/snapshot (fn [_] {:defaults {:crew {:max-timers 1}}})]
      (sut/set-tool {"session_key" "bridge" "state_dir" "/test/timer" "after" 120 "note" "First"})
      (should-contain "timer limit reached (1 pending)"
                      (:error (sut/set-tool {"session_key" "bridge" "state_dir" "/test/timer" "after" 300 "note" "Second"}))))))

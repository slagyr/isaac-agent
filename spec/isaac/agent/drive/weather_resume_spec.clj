(ns isaac.agent.drive.weather-resume-spec
  (:require
    [isaac.agent.drive.turn :as drive-turn]
    [isaac.agent.drive.weather :as sut]
    [isaac.agent.session.store.memory :as mem-store]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.turn.queue :as queue]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer :all])
  (:import
    (java.time Instant)))

;; experiments/weather-resume-close: a weather resume closes the queued record
;; it carries on, the way a restart resume does, and keeps the reply that the
;; resume's null comm threw away.

(def ^:private dawn (Instant/parse "2026-03-09T06:00:00Z"))

(defn- parked! [record]
  (queue/enqueue! (merge {:session "watch" :input "Report the watch." :state :suspended :outcome :ok
                          :origin {:kind :cron :name "watch-report"}}
                         record)))

(defn- weather-marker! [ss session]
  (store/record-turn-marker! ss session {:session-id   session
                                         :suspended    true
                                         :reason       :wall
                                         :suspended-at "2026-03-09T05:50:00Z"
                                         :retry-at     "2026-03-09T05:59:00Z"
                                         :turn-id      "watch-1"}))

(defn- resume! [ss result]
  (with-redefs [drive-turn/run-turn! (fn [_] result)]
    (sut/sweep-weather! {:session-store ss :cfg {} :now dawn})))

(describe "weather resume closes the parked record"

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (nexus/-with-nexus {:root "/test/isaac" :fs (fs/mem-fs)}
      (example)))

  (with ss (mem-store/create-store))
  (before (weather-marker! @ss "watch"))

  (it "finishes the parked record and keeps the reply nobody received"
    (parked! {:id "watch-1"})
    (resume! @ss {:content "Dawn watch clear."})
    (let [record (queue/read-held "watch-1")]
      (should= :finished (:state record))
      (should= :ok (:outcome record))
      (should= "Dawn watch clear." (:reply record))
      (should-not-be-nil (:finished-at record))
      (should-be-nil (store/get-turn-marker @ss "watch"))))

  (it "bounds a runaway resumed reply like any stored reply"
    (parked! {:id "watch-1"})
    (resume! @ss {:content (apply str (repeat 32770 "x"))})
    (let [record (queue/read-held "watch-1")]
      (should= 32768 (count (:reply record)))
      (should= true (:reply-truncated? record))
      (should= 32770 (:reply-chars record))))

  (it "finishes a resumed turn that ended in error with its reason and no reply"
    (parked! {:id "watch-1"})
    (resume! @ss {:error :llm-error :message "lamp oil spilled" :content "partial"})
    (let [record (queue/read-held "watch-1")]
      (should= :finished (:state record))
      (should= :error (:outcome record))
      (should= "lamp oil spilled" (:reason record))
      (should-not-contain :reply record)))

  (it "names the error kind when the failed resume carries no message"
    (parked! {:id "watch-1"})
    (resume! @ss {:error :llm-error})
    (should= "llm-error" (:reason (queue/read-held "watch-1"))))

  (it "leaves the record parked when the resumed turn parks again"
    (parked! {:id "watch-1"})
    (let [before (queue/read-held "watch-1")]
      (resume! @ss {:stopReason "suspended" :unavailable? true})
      (should= before (queue/read-held "watch-1"))))

  (it "closes only the session's latest parked record"
    (parked! {:id "watch-old" :created-at "2026-03-08T06:00:00Z"})
    (parked! {:id "watch-1" :created-at "2026-03-09T05:49:00Z"})
    (parked! {:id "other-1" :session "other" :created-at "2026-03-09T05:49:30Z"})
    (resume! @ss {:content "Dawn watch clear."})
    (should= :finished (:state (queue/read-held "watch-1")))
    (should= :suspended (:state (queue/read-held "watch-old")))
    (should= :suspended (:state (queue/read-held "other-1"))))

  (it "leaves a parked subagent record to its observer"
    (parked! {:id "watch-1" :origin {:kind :subagent :parent "bridge"}})
    (let [before (queue/read-held "watch-1")]
      (resume! @ss {:content "Moorings counted."})
      (should= before (queue/read-held "watch-1"))))

  (it "writes nothing when the session has no parked record"
    (queue/enqueue! {:id "watch-9" :session "watch" :input "Earlier." :state :finished :outcome :ok})
    (let [before (queue/read-held "watch-9")]
      (resume! @ss {:content "Dawn watch clear."})
      (should= before (queue/read-held "watch-9"))
      (should= ["watch-9"] (map :id (queue/all-turns))))))

(ns isaac.agent.turn.reply-retention-spec
  (:require
    [isaac.agent.spec-helper :as helper]
    [isaac.agent.tool.memory :as memory]
    [isaac.agent.turn.queue :as sut]
    [isaac.agent.turn.store :as store]
    [isaac.agent.turn.worker :as worker]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer :all])
  (:import
    (java.time Instant)))

;; The TTL decided in experiments/turn-reply-retention: eight days.
(def ^:private ttl-ms (* 8 24 60 60 1000))

(def ^:private dawn (Instant/parse "2026-03-09T06:00:00Z"))

(defn- before-dawn [ms] (str (.minusMillis dawn ms)))

(defn- record! [record]
  (sut/enqueue! (merge {:session "watch" :input "Report the watch." :state :finished :outcome :ok} record)))

(defn- cleared-events []
  (filter #(= :turn.queue/replies-cleared (:event %)) @log/captured-logs))

(describe "turn.store swap-turn!"
  (it "replaces a file record with f's result"
    (let [s (store/file-store (fs/mem-fs) "/test/isaac")]
      (store/submit! s {:id "one" :state :finished :reply "text"})
      (should= {:id "one" :state :finished} (store/swap-turn! s "one" #(dissoc % :reply)))
      (should= {:id "one" :state :finished} (store/read-turn s "one"))))

  (it "leaves a file record alone when f returns nil"
    (let [s (store/file-store (fs/mem-fs) "/test/isaac")]
      (store/submit! s {:id "one" :state :finished :reply "text"})
      (should-be-nil (store/swap-turn! s "one" (constantly nil)))
      (should= {:id "one" :state :finished :reply "text"} (store/read-turn s "one"))))

  (it "does nothing for a missing file record"
    (let [s (store/file-store (fs/mem-fs) "/test/isaac")
          called (atom false)]
      (should-be-nil (store/swap-turn! s "none" (fn [r] (reset! called true) r)))
      (should= false @called)))

  (it "replaces a memory record with f's result, or leaves it on nil"
    (let [s (store/memory-store)]
      (store/submit! s {:id "one" :state :finished :reply "text"})
      (should-be-nil (store/swap-turn! s "one" (constantly nil)))
      (should= "text" (:reply (store/read-turn s "one")))
      (should= {:id "one" :state :finished} (store/swap-turn! s "one" #(dissoc % :reply)))
      (should= {:id "one" :state :finished} (store/read-turn s "one"))
      (should-be-nil (store/swap-turn! s "none" #(assoc % :touched true)))
      (should-be-nil (store/read-turn s "none")))))

(describe "turn.queue stored reply retention"
  (helper/with-captured-logs)

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (nexus/-with-nexus {:root "/test/isaac" :fs (fs/mem-fs)}
      (binding [memory/*now* dawn]
        (example))))

  (it "drops the reply text once delivered, keeping why, when and how long"
    (record! {:id "w-1" :reply "Dawn watch clear."})
    (sut/clear-reply! "w-1" :delivered)
    (let [r (sut/read-held "w-1")]
      (should-not-contain :reply r)
      (should= :delivered (:reply-cleared r))
      (should= (str dawn) (:reply-cleared-at r))
      (should= 17 (:reply-chars r))
      (should= :finished (:state r))
      (should= :ok (:outcome r))))

  (it "keeps a truncated reply's full length and its truncation flag"
    (record! {:id "w-2" :reply "xxxx" :reply-truncated? true :reply-chars 40000})
    (sut/clear-reply! "w-2" :delivered)
    (let [r (sut/read-held "w-2")]
      (should-not-contain :reply r)
      (should= 40000 (:reply-chars r))
      (should= true (:reply-truncated? r))))

  (it "leaves a record with no reply untouched"
    (record! {:id "w-3"})
    (let [before (sut/read-held "w-3")]
      (should-be-nil (sut/clear-reply! "w-3" :delivered))
      (should= before (sut/read-held "w-3"))))

  (it "does not overwrite the first clearing with a second"
    (record! {:id "w-4" :reply "Dawn watch clear."})
    (sut/clear-reply! "w-4" :delivered)
    (should-be-nil (sut/clear-reply! "w-4" :expired))
    (should= :delivered (:reply-cleared (sut/read-held "w-4"))))

  (it "drops the stored replies of one session's turns, and only those"
    (record! {:id "a-1" :session "design-chat" :reply "one"})
    (record! {:id "a-2" :session "design-chat" :reply "two"})
    (record! {:id "a-3" :session "design-chat"})
    (record! {:id "b-1" :session "watch" :reply "kept"})
    (let [before (sut/read-held "a-3")]
      (should= 2 (sut/clear-session-replies! "design-chat"))
      (should= :session-deleted (:reply-cleared (sut/read-held "a-1")))
      (should-not-contain :reply (sut/read-held "a-2"))
      (should= before (sut/read-held "a-3"))
      (should= "kept" (:reply (sut/read-held "b-1")))
      (should= [{:reason :session-deleted :count 2}]
               (map #(select-keys % [:reason :count]) (cleared-events)))))

  (it "logs nothing when a session had no stored replies"
    (record! {:id "b-1" :session "watch"})
    (should= 0 (sut/clear-session-replies! "watch"))
    (should= [] (cleared-events)))

  (it "expires replies of turns finished more than eight days ago"
    (record! {:id "old" :reply "stale" :finished-at (before-dawn (inc ttl-ms))})
    (record! {:id "edge" :reply "edge" :finished-at (before-dawn ttl-ms)})
    (record! {:id "new" :reply "fresh" :finished-at (before-dawn 1000)})
    ;; The given time wins over the clock.
    (should= 1 (binding [memory/*now* (.plusMillis dawn ttl-ms)] (worker/expire-tick! {:now dawn})))
    (should= :expired (:reply-cleared (sut/read-held "old")))
    (should-not-contain :reply (sut/read-held "old"))
    (should= "edge" (:reply (sut/read-held "edge")))
    (should= "fresh" (:reply (sut/read-held "new")))
    (should= [{:reason :expired :count 1}]
             (map #(select-keys % [:reason :count]) (cleared-events))))

  (it "expires against the clock when no time is given"
    (record! {:id "old" :reply "stale" :finished-at (before-dawn (inc ttl-ms))})
    (worker/expire-tick!)
    (should= :expired (:reply-cleared (sut/read-held "old"))))

  (it "leaves old records with no reply, or no finish time, untouched"
    (record! {:id "bare" :finished-at (before-dawn (* 2 ttl-ms))})
    (record! {:id "unstamped" :reply "kept"})
    (record! {:id "garbled" :reply "kept" :finished-at "yesterday"})
    (let [before (mapv sut/read-held ["bare" "unstamped" "garbled"])]
      (should= 0 (sut/expire-replies! dawn))
      (should= before (mapv sut/read-held ["bare" "unstamped" "garbled"])))))

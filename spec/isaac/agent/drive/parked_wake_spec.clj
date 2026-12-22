(ns isaac.agent.drive.parked-wake-spec
  (:require
    [clojure.string :as str]
    [isaac.agent.bridge.cancellation :as cancellation]
    [isaac.agent.bridge.core :as bridge]
    [isaac.agent.bridge.resume :as resume]
    [isaac.agent.bridge.suspend :as suspend]
    [isaac.agent.drive.turn :as drive-turn]
    [isaac.agent.drive.weather :as sut]
    [isaac.agent.session.store.memory :as mem-store]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.spec-helper :as helper]
    [isaac.agent.turn.queue :as queue]
    [isaac.agent.turn.worker :as worker]
    [isaac.foundation.config.api :as config]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer :all])
  (:import
    (java.time Instant)
    (java.util.concurrent CountDownLatch)))

(def ^:private root "/test/isaac")
(def ^:private parked-at (Instant/parse "2026-03-09T05:50:00Z"))
(def ^:private before-retry (Instant/parse "2026-03-09T05:55:00Z"))
(def ^:private after-retry (Instant/parse "2026-03-09T06:55:00Z"))

(def ^:private cfg
  {:defaults  {:frequencies {:crew "main"} :crew {:model "beacon"}}
   :crew      {"main" {:model "beacon" :soul "You are a watchkeeper."}}
   :models    {"beacon" {:model "echo" :provider :grover :context-window 32768}
               "relay"  {:model "echo" :provider :lantern :context-window 32768}}
   :providers {:grover  {:api :grover :auth "none"}
               :lantern {:api :grover :auth "none"}}})

(defn- login! [entries]
  (fs/mkdirs (nexus/get :fs) root)
  (fs/spit (nexus/get :fs) (str root "/auth.json") entries))

(defn- park!
  ([ss] (park! ss :wall))
  ([ss reason]
   (queue/enqueue! {:id "watch-1" :session "watch" :input "Report the watch." :state :suspended
                    :origin {:kind :cron :name "watch-report"}})
   (sut/stamp-weather! ss "watch" {:unavailable? true :reason reason :retry-after-ms 3600000}
                       {:provider "grover" :model "echo" :routed "grover" :now parked-at :turn-id "watch-1"
                        :credential-store {:root root :fs (nexus/get :fs)}})))

(defn- sweep! [ss now]
  (sut/sweep-weather! {:session-store ss :cfg cfg :now now}))

(defn- runs-during [f]
  (let [runs (atom 0)]
    (with-redefs [drive-turn/run-turn! (fn [_] (swap! runs inc) {:content "Dawn watch clear."})]
      (f))
    @runs))

(defn- record [] (queue/read-held "watch-1"))

(describe "waking a parked turn"
  (helper/with-captured-logs)

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (nexus/-with-nexus {:root root :fs (fs/mem-fs)}
      (binding [queue/*root* root]
        (let [ss (mem-store/create-store)]
          (nexus/register! [:sessions :store] ss)
          (config/dangerously-install-config! cfg "spec")
          (try
            (store/open-session! ss "watch" {:crew "main" :config cfg})
            (login! "{\"grover\":{\"type\":\"oauth\",\"access\":\"old-lamp-oil\"}}")
            (example)
            (finally (config/dangerously-install-config! nil "spec")
                     (suspend/clear!)
                     (cancellation/clear!)))))))

  (with ss (nexus/get-in [:sessions :store]))

  (context "after a login"
    (it "resumes before the retry time"
      (park! @ss)
      (should= 0 (runs-during #(sweep! @ss before-retry)))
      (login! "{\"grover\":{\"type\":\"oauth\",\"access\":\"new-lamp-oil\"}}")
      (should= 1 (runs-during #(sweep! @ss before-retry)))
      (should= :finished (:state (record))))

    (it "keeps a digest of the credential on the marker, never the token"
      (park! @ss)
      (let [marker (store/get-turn-marker @ss "watch")]
        (should= 64 (count (get-in marker [:suspended-on :credential])))
        (should-not (str/includes? (pr-str marker) "old-lamp-oil"))))

    (it "ignores the order the stored fields are written in"
      (login! "{\"grover\":{\"type\":\"oauth\",\"access\":\"old\"}}")
      (park! @ss)
      (login! "{\"grover\":{\"access\":\"old\",\"type\":\"oauth\"}}")
      (should= 0 (runs-during #(sweep! @ss before-retry))))

    (it "does not take a logout for a login"
      (park! @ss)
      (login! "{}")
      (should= 0 (runs-during #(sweep! @ss before-retry))))

    (it "leaves a park no login can clear until its retry time"
      (park! @ss :launch-failed)
      (login! "{\"grover\":{\"type\":\"oauth\",\"access\":\"new-lamp-oil\"}}")
      (should= 0 (runs-during #(sweep! @ss before-retry)))
      (should= 1 (runs-during #(sweep! @ss after-retry))))

    (it "leaves a marker written without a credential until its retry time"
      (park! @ss)
      (store/record-turn-marker! @ss "watch" (update (store/get-turn-marker @ss "watch") :suspended-on
                                                     select-keys [:provider :model]))
      (login! "{\"grover\":{\"type\":\"oauth\",\"access\":\"new-lamp-oil\"}}")
      (should= 0 (runs-during #(sweep! @ss before-retry))))

    (it "does not wake a turn whose session switched to a model on another provider"
      (park! @ss)
      (store/update-session! @ss "watch" {:model "relay"})
      (login! "{\"grover\":{\"type\":\"oauth\",\"access\":\"new-lamp-oil\"}}")
      (should= 0 (runs-during #(sweep! @ss before-retry)))
      (should= 1 (runs-during #(sweep! @ss after-retry)))))

  (context "exactly once"
    (it "when sweeps and login wakes race"
      (dotimes [_ 50]
        (park! @ss)
        (login! (str "{\"grover\":{\"access\":\"" (random-uuid) "\"}}"))
        (should= 1 (runs-during
                     #(let [go    (CountDownLatch. 1)
                            race  (fn [f] (future (.await go) (f)))
                            racers (doall [(race (fn [] (sweep! @ss before-retry)))
                                           (race (fn [] (sut/wake-on-login! @ss "watch")))
                                           (race (fn [] (sweep! @ss after-retry)))
                                           (race (fn [] (sut/wake-on-login! @ss "watch")))])]
                        (.countDown go)
                        (run! deref racers))))
        (should-not (store/in-flight? @ss "watch"))))

    (it "leaves a newly extended park alone when boot scanned the old retry time"
      (park! @ss)
      (let [claim! store/mark-in-flight!
            next-retry (str (.plusSeconds after-retry 60))]
        (with-redefs [store/mark-in-flight! (fn [ss session & [turn-id]]
                                             (store/record-turn-marker! ss session
                                               (assoc (store/get-turn-marker ss session) :retry-at next-retry))
                                             (claim! ss session turn-id))]
          (resume/resume-interrupted-turns! {:session-store @ss :root root :cfg cfg :now after-retry}))
        (should= :suspended (:state (record)))
        (should= next-retry (:retry-at (store/get-turn-marker @ss "watch")))))

    (it "when a boot resume finds the session already being driven"
      (park! @ss)
      (store/mark-in-flight! @ss "watch")
      (resume/resume-interrupted-turns! {:session-store @ss :root root :cfg cfg :now after-retry})
      (should= :suspended (:state (record)))
      (should= ["watch-1"] (map :id (queue/all-turns)))
      (should= true (:suspended (store/get-turn-marker @ss "watch")))))

  (context "new input"
    (it "can't reserve a session its parked turn holds, and leaves it free for the resume"
      (park! @ss)
      (should= false (store/claim-unparked! @ss "watch"))
      (should-not (store/in-flight? @ss "watch")))

    (it "can reserve it once the parked turn is cancelled"
      (park! @ss)
      (store/request-cancel! @ss "watch")
      (should= true (store/claim-unparked! @ss "watch"))
      (store/clear-in-flight! @ss "watch")))

  (context "cancelled"
    (it "closes the record of a turn cancelled between its park and its bookkeeping"
      (queue/enqueue! {:id "watch-1" :session "watch" :input "Report the watch." :state :queued
                       :origin {:kind :cron :name "watch-report"}})
      (with-redefs [bridge/dispatch! (fn [_]
                                       (store/record-turn-marker! @ss "watch" {:suspended true :retry-at (str after-retry)})
                                       (cancellation/cancel! "watch")
                                       {:stopReason "suspended"})]
        (worker/tick! {:now parked-at})
        (worker/await-idle! 5000))
      (should= {:state :finished :outcome :cancelled} (select-keys (record) [:state :outcome])))

    (it "closes the record when the cancel lands during the resume"
      (park! @ss)
      (with-redefs [drive-turn/run-turn! (fn [_] (cancellation/cancel! "watch") {:stopReason "cancelled"})]
        (sweep! @ss after-retry))
      (should= {:state :finished :outcome :cancelled} (select-keys (record) [:state :outcome]))
      (should-be-nil (store/get-turn-marker @ss "watch")))

    (it "closes the record at boot when only the marker was stamped"
      (park! @ss)
      (store/request-cancel! @ss "watch")
      (resume/resume-interrupted-turns! {:session-store @ss :root root :cfg cfg :now after-retry})
      (should= {:state :finished :outcome :cancelled} (select-keys (record) [:state :outcome]))
      (should= 1 (count (queue/all-turns))))

    (it "is not what a graceful shutdown does to a turn caught mid-resume"
      (park! @ss)
      (with-redefs [drive-turn/run-turn! (fn [_]
                                           (suspend/suspend! {:session-store @ss :timeout-ms 0})
                                           (suspend/interrupt-result "watch"))]
        (sweep! @ss after-retry))
      (should= :suspended (:state (record)))
      (should= true (:suspended (store/get-turn-marker @ss "watch")))
      (should-not (suspend/session-suspended? "watch")))))

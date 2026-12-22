(ns isaac.agent.bridge.parked-admission-spec
  (:require
    [isaac.agent.bridge.core :as bridge]
    [isaac.agent.bridge.resume :as resume]
    [isaac.agent.comm.protocol :as comm]
    [isaac.agent.llm.api.grover :as grover]
    [isaac.agent.session.store.memory :as mem-store]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.spec-helper :as helper]
    [isaac.agent.turn.queue :as queue]
    [isaac.agent.turn.worker :as worker]
    [isaac.foundation.config.api :as config]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer :all])
  (:import
    (java.time Instant)))

(deftype CapturedComm [ends])
(extend CapturedComm comm/Comm
        (merge comm/defaults
               {:on-turn-end (fn [ch _ result]
                               (swap! (.-ends ch) conj {:content (or (:content result) (get-in result [:response :content]))
                                                       :stopReason (:stopReason result)}))
                :send! (fn [_ _] {:ok true})}))

(def cfg {:defaults {:frequencies {:crew "main"} :crew {:model "grover"}}
          :crew {"main" {:model :grover :soul "You are a watchkeeper."}}
          :models {"grover" {:model "echo" :provider :grover :context-window 32768}}
          :providers {:grover {:api :grover :auth "none"}}})

(defn- record [id]
  (queue/read-held id))

(defn- direct! [ss channel text]
  (bridge/dispatch! {:root "/test/isaac" :session-store ss :config cfg
                     :session-key "watch" :crew "main" :origin {:kind :cli}
                     :input text :comm channel}))

(describe "a new user turn during a weather park"
  (helper/with-captured-logs)

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (nexus/-with-nexus {:root "/test/isaac" :fs (fs/mem-fs)}
      (let [ss (mem-store/create-store)]
        (nexus/register! [:sessions :store] ss)
        (config/dangerously-install-config! cfg "spec")
        (try
          (store/open-session! ss "watch" {:crew "main" :config cfg})
          (grover/install-test-fixture!)
          (example)
          (finally (config/dangerously-install-config! nil "spec"))))))

  (it "runs the parked A before later B and C, with one reply per recipient and no suspended record"
    (let [ss (nexus/get-in [:sessions :store])
          b-ends (atom [])
          c-ends (atom [])
          b (->CapturedComm b-ends)
          c (->CapturedComm c-ends)]
      (grover/enqueue! [{:type "unavailable" :reason "wall" :retry-after-ms 60000 :model "echo"}
                        {:type "text" :content "A complete." :model "echo"}
                        {:type "text" :content "B complete." :model "echo"}
                        {:type "text" :content "C complete." :model "echo"}])
      (queue/enqueue! {:id "a" :session "watch" :input "A" :crew "main" :origin {:kind :cron}
                       :state :waiting-session})
      (worker/tick! {:now (Instant/parse "2026-05-25T13:00:00Z")})
      (worker/await-idle! 10000)
      (should= :suspended (:state (record "a")))
      (let [marker (store/get-turn-marker ss "watch")]
        (should= true (:suspended marker))
        (should= :waiting-session (:reason (direct! ss b "B")))
        (should= :waiting-session (:reason (direct! ss c "C")))
        (should= marker (store/get-turn-marker ss "watch"))
        (should= ["B" "C"] (mapv :input (map first (queue/waiting-groups "watch"))))
        (worker/tick! {:now (Instant/parse "2026-05-25T13:00:01Z")})
        (worker/await-idle! 10000)
        (should= marker (store/get-turn-marker ss "watch"))
        (should= [] @b-ends)
        (should= [] @c-ends)
        (worker/sweep-tick! {:now (.plusSeconds (Instant/parse (:retry-at marker)) 1)})
        (should= "A complete." (:reply (record "a")))
        (worker/tick! {:now (.plusSeconds (Instant/parse (:retry-at marker)) 2)})
        (worker/await-idle! 10000)
        (should= [{:content "B complete." :stopReason nil}] @b-ends)
        (should= [{:content "C complete." :stopReason nil}] @c-ends)
        (should= 0 (count (filter #(= :turn/absorbed (:event %)) @log/captured-logs)))
        (should= :finished (:state (record "a")))
        (should-not (some #(= :suspended (:state %)) (queue/all-turns)))
        (should-be-nil (store/get-turn-marker ss "watch")))))

  (it "keeps A's reply its own when B arrives just before the weather sweep, with no worker tick between"
    (let [ss (nexus/get-in [:sessions :store])
          b-ends (atom [])
          b (->CapturedComm b-ends)]
      (grover/enqueue! [{:type "unavailable" :reason "wall" :retry-after-ms 60000 :model "echo"}
                        {:type "text" :content "A complete." :model "echo"}
                        {:type "text" :content "B complete." :model "echo"}])
      (queue/enqueue! {:id "a" :session "watch" :input "A" :crew "main" :origin {:kind :cron}
                       :state :waiting-session})
      (worker/tick! {:now (Instant/parse "2026-05-25T13:00:00Z")})
      (worker/await-idle! 10000)
      (let [marker (store/get-turn-marker ss "watch")]
        (should= :waiting-session (:reason (direct! ss b "B")))
        (worker/sweep-tick! {:now (.plusSeconds (Instant/parse (:retry-at marker)) 1)})
        (should= "A complete." (:reply (record "a")))
        (should= [] @b-ends)
        (worker/tick! {:now (.plusSeconds (Instant/parse (:retry-at marker)) 2)})
        (worker/await-idle! 10000)
        (should= [{:content "B complete." :stopReason nil}] @b-ends)
        (should= 0 (count (filter #(= :turn/absorbed (:event %)) @log/captured-logs))))))

  (it "admits a boot resume ahead of an older held request for that session"
    (let [ss  (nexus/get-in [:sessions :store])
          now (Instant/parse "2026-05-25T13:02:00Z")]
      (grover/enqueue! [{:type "text" :content "A complete." :model "echo"}
                        {:type "text" :content "B complete." :model "echo"}])
      (queue/enqueue! {:id "a" :session "watch" :input "A" :state :suspended})
      (queue/enqueue! {:id "b" :session "watch" :input "B" :state :held
                       :created-at "2026-05-25T13:00:10Z"})
      (store/record-turn-marker! ss "watch" {:source :cron :suspended true :retry-at (str now)})
      (resume/resume-interrupted-turns! {:session-store ss :cfg cfg :now now})
      (worker/tick! {:now now})
      (worker/await-idle!)
      (should= "A complete." (:reply (record (:resumed-by (record "a")))))
      (should= "B complete." (:reply (record "b")))))

  (it "admits an explicit boot resume ahead of B while keeping B parked"
    (let [ss (nexus/get-in [:sessions :store])
          b-ends (atom [])
          b (->CapturedComm b-ends)]
      (grover/enqueue! [{:type "unavailable" :reason "wall" :retry-after-ms 60000 :model "echo"}
                        {:type "text" :content "A complete." :model "echo"}
                        {:type "text" :content "B complete." :model "echo"}])
      (queue/enqueue! {:id "a" :session "watch" :input "A" :crew "main" :origin {:kind :cron}
                       :state :waiting-session})
      (worker/tick!)
      (worker/await-idle! 10000)
      (should= :suspended (:state (record "a")))
      (should= :waiting-session (:reason (direct! ss b "B")))
      (let [marker (store/get-turn-marker ss "watch")]
        (resume/resume-interrupted-turns! {:session-store ss :root "/test/isaac" :cfg cfg
                                           :now (.plusSeconds (Instant/parse (:retry-at marker)) 1)})
        (let [resumed (:resumed-by (record "a"))]
          (should-not-be-nil resumed)
          (should= :waiting-session (:state (ffirst (queue/waiting-groups "watch"))))
          (worker/tick!)
          (worker/await-idle! 10000)
          (should= :finished (:state (record resumed)))
          (should= "A complete." (:reply (record resumed)))
          (should= [{:content "B complete." :stopReason nil}] @b-ends)
          (should-be-nil (store/get-turn-marker ss "watch"))))))
  )

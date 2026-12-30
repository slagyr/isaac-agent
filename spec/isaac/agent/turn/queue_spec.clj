(ns isaac.agent.turn.queue-spec
  (:require
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]
    [isaac.foundation.module.loader :as module-loader]
    [isaac.agent.spec-helper :as helper]
    [isaac.agent.turn.queue :as sut]
    [speclj.core :refer [around describe it should should= should-not]]))

(defn identify-cordelia [handle]
  (when (= "cordelia-7" (:id handle))
    {:kind :contact :id "cordelia" :authenticated true}))

(describe "turn.queue"

  (helper/with-captured-logs)

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (nexus/-with-nexus {:root "/test/isaac" :fs (fs/mem-fs)}
      (example)))

  (it "stores a held turn under turns"
    (sut/enqueue! {:id         "berth-1"
                   :session    "harbor"
                   :resource-pools [:night-watch]
                   :input      "Leave harbor"
                   :state      :held})
    (should= {:id         "berth-1"
              :session    "harbor"
              :resource-pools [:night-watch]
              :input      "Leave harbor"
              :state      :held}
             (select-keys (sut/read-held "berth-1")
                          [:id :session :resource-pools :input :state])))

  (it "lets everything waiting on a session join its running turn, and says so once"
    (let [heard (atom 0)
          stop! (sut/on-waiting! "harbor" #(swap! heard inc))
          wait! (fn [id session state]
                  (sut/enqueue! {:id id :session session :input id :state state :mid-turn-input :queue}))
          mode  #(:mid-turn-input (sut/read-held %))]
      (wait! "tide-1" "harbor" :waiting-session)
      (wait! "tide-2" "harbor" :waiting-session)
      (wait! "tide-3" "harbor" :running)
      (wait! "tide-4" "lagoon" :waiting-session)
      (should= 2 (sut/join-waiting! "harbor"))
      (should= [:join :join :queue :queue] (mapv mode ["tide-1" "tide-2" "tide-3" "tide-4"]))
      (should= 1 @heard)
      (should= 0 (sut/join-waiting! "reef"))
      (stop!)))

  (it "announces a waiting request to that session's listener until it stops listening"
    (let [heard (atom 0)
          stop! (sut/on-waiting! "harbor" #(swap! heard inc))]
      (sut/announce-waiting! "harbor")
      (sut/announce-waiting! "lagoon")
      (should= 1 @heard)
      (stop!)
      (sut/announce-waiting! "harbor")
      (should= 1 @heard)))

  (it "keeps going when a listener throws"
    (let [stop! (sut/on-waiting! "harbor" #(throw (IllegalStateException. "gone")))]
      (sut/announce-waiting! "harbor")
      (stop!)))

  (it "keeps the speaker-naming choice on a held turn"
    (let [record (sut/enqueue! {:id "named" :input "Cordelia: Leave harbor"
                                :names-speakers true :from {:kind :handle :id "cordelia-7"}})]
      (should= true (:names-speakers record))
      (should= true (:names-speakers (sut/read-held "named")))))

  (it "identifies a bare queued turn without inferring it from opaque origin"
    (let [record (sut/enqueue! {:id "tide-9" :origin {:kind :cron}})]
      (should= {:kind :submit} (:from record))
      (should-not (contains? record :for))
      (should= {:kind :submit} (:from (sut/read-held "tide-9")))))

  (it "identifies each handle before storing a turn without trusting an identifier's authentication"
    (let [handle {:kind :handle :comm :logbook :id "cordelia-7" :authenticated false}
          index {:isaac.roster.almanac {:manifest {:isaac.agent/identifiers
                                                   {:almanac {:factory 'isaac.agent.turn.queue-spec/identify-cordelia}}}}}]
      (with-redefs [loader/snapshot (fn [& _] {:module-index index})
                    module-loader/activate! (fn [& _] nil)]
        (let [record (sut/enqueue! {:id "tide-9" :from handle :for handle})]
          (should= {:kind :contact :id "cordelia" :authenticated false} (:from record))
          (should= (:from record) (:for (sut/read-held "tide-9")))))))

  (it "leaves non-handles and unknown handles unchanged"
    (let [crew {:kind :crew :id "marvin"}
          handle {:kind :handle :comm :logbook :id "unknown"}]
      (should= crew (:from (sut/enqueue! {:id "crew" :from crew})))
      (should= handle (:from (sut/enqueue! {:id "unknown" :from handle})))))

  (it "delegated submissions replace a tool's claimed sender and beneficiary"
    (binding [sut/*delegator* {:crew "ketch" :for {:kind :contact :id "cordelia"}}]
      (let [record (sut/enqueue! {:id "gull-2" :from {:kind :cli}
                                  :for {:kind :contact :id "hieronymus"}})]
        (should= {:kind :crew :id "ketch"} (:from record))
        (should= {:kind :contact :id "cordelia"} (:for record)))))

  (it "delegation for nobody drops even an explicitly claimed beneficiary"
    (binding [sut/*delegator* {:crew "ketch"}]
      (let [record (sut/enqueue! {:id "gull-2" :from {:kind :cli}
                                  :for {:kind :contact :id "hieronymus"}})]
        (should= {:kind :crew :id "ketch"} (:from record))
        (should-not (contains? record :for)))))

  (it "stores the held file at turns/<id>.edn"
    (sut/enqueue! {:id "berth-1" :session "harbor" :state :held})
    (should (fs/exists? (nexus/get :fs) "/test/isaac/turns/berth-1.edn")))

  (it "lists held turns in submit order"
    (sut/enqueue! {:id "later" :session "quay" :created-at "2026-03-01T14:00:02Z"})
    (sut/enqueue! {:id "first" :session "jetty" :created-at "2026-03-01T14:00:01Z"})
    (should= ["first" "later"] (mapv :id (sut/list-held))))

  (it "drops a held turn so it is no longer listed"
    (sut/enqueue! {:id "berth-1" :session "harbor"})
    (sut/delete-held! "berth-1")
    (should= :ok (:outcome (sut/read-held "berth-1")))
    (should= [] (sut/list-held)))

  (it "groups consecutive waiting records with the same coalesce key"
    (doseq [record [{:id "one" :session "harbor" :input "one" :state :waiting-session :coalesce-key "T1" :created-at "2026-03-01T14:00:01Z"}
                    {:id "two" :session "harbor" :input "two" :state :waiting-session :coalesce-key "T1" :created-at "2026-03-01T14:00:02Z"}
                    {:id "three" :session "harbor" :input "three" :state :waiting-session :created-at "2026-03-01T14:00:03Z"}]]
      (sut/enqueue! record))
    (should= [["one" "two"] ["three"]]
             (mapv (comp (partial mapv :id)) (sut/waiting-groups "harbor"))))
  )

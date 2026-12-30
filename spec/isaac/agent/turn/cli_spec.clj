(ns isaac.agent.turn.cli-spec
  (:require
    [clojure.string :as str]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]
    [isaac.agent.spec-helper :as helper]
    [isaac.agent.turn.cli :as sut]
    [isaac.agent.turn.submit]
    [isaac.agent.tool.subagent]
    [isaac.agent.drive.observer :as observer]
    [isaac.agent.turn.queue :as queue]
    [speclj.core :refer :all]))

(describe "turns cli"

  (helper/with-captured-logs)

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (nexus/-with-nexus {:root "/test/isaac" :fs (fs/mem-fs)}
      (example)))

  (it "lists held turns with session, resource-pools, and state"
    (queue/enqueue! {:id         "berth-1"
                     :session    "harbor"
                     :resource-pools [:night-watch]
                     :state      :held
                     :created-at "2026-03-01T14:00:00Z"})
    (let [output (with-out-str
                   (should= 0 (sut/run-fn {:_raw-args ["list"] :root "/test/isaac"})))]
      (should (str/includes? output "harbor"))
      (should (str/includes? output "night-watch"))
      (should (str/includes? output "held"))))

  (it "shows elapsed hold time for each waiting request"
    (queue/enqueue! {:id "old" :session "harbor" :state :held
                     :created-at "2026-03-01T14:00:00Z"})
    (with-redefs [isaac.agent.tool.memory/now (fn [] (java.time.Instant/parse "2026-03-01T14:02:05Z"))]
      (let [output (with-out-str
                     (should= 0 (sut/run-fn {:_raw-args ["list"] :root "/test/isaac"})))]
        (should (str/includes? output "HELD FOR"))
        (should (str/includes? output "2m 5s")))))

  (it "lists held turns in submit order"
    (queue/enqueue! {:id "later" :session "quay" :created-at "2026-03-01T14:00:02Z"})
    (queue/enqueue! {:id "first" :session "jetty" :created-at "2026-03-01T14:00:01Z"})
    (let [output (with-out-str
                   (should= 0 (sut/run-fn {:_raw-args ["list"] :root "/test/isaac"})))]
      (should (< (str/index-of output "jetty")
                 (str/index-of output "quay")))))

  (it "shows the durable id, session, state and outcome after completion"
    (queue/enqueue! {:id "berth-1" :session "harbor" :state :queued})
    (queue/update-turn! "berth-1" {:state :finished :outcome :ok})
    (let [output (with-out-str
                   (should= 0 (sut/run-fn {:_raw-args ["show" "berth-1"] :root "/test/isaac"})))]
      (doseq [fragment ["id: berth-1" "session: harbor" "state: finished" "outcome: ok"
                        "created-at: " "finished-at: "]]
        (should (str/includes? output fragment)))))

  (it "tells a held turn's observers it died when dropped, without starting it"
    (let [events (atom [])]
      (observer/register! :witness (fn [_]
                                     (reify observer/TurnObserver
                                       (on-turn-started [_ _] (swap! events conj :started))
                                       (on-turn-ended [_ _ _] (swap! events conj :ended))
                                       (on-turn-died [_ ctx reason]
                                         (swap! events conj [:died (:session-key ctx) (:request-id ctx) reason])))))
      (try
        (queue/enqueue! {:id "berth-1" :session "harbor" :state :held :observers [:witness]})
        (with-out-str (should= 0 (sut/run-fn {:_raw-args ["drop" "berth-1"] :root "/test/isaac"})))
        (should= [[:died "harbor" "berth-1" "dropped"]] @events)
        (finally (observer/unregister! :witness)))))

  (it "reports a dropped recovery once to each observer under the original request id"
    (let [events  (atom [])
          witness (fn [[name]]
                    (reify observer/TurnObserver
                      (on-turn-started [_ _])
                      (on-turn-ended [_ _ _])
                      (on-turn-died [_ ctx reason]
                        (swap! events conj [name (:request-id ctx) reason]))))
          drop!   #(sut/run-fn {:_raw-args ["drop" "t-recovery"] :root "/test/isaac"})]
      (observer/register! :witness witness)
      (try
        (queue/enqueue! {:id "t-original" :session "harbor" :state :finished
                         :outcome :interrupted :resumed-by "t-recovery"})
        (queue/enqueue! {:id "t-recovery" :session "harbor" :state :queued
                         :resumes "t-original" :observer-turn-id "t-original"
                         :observers [[:witness "lookout"] [:witness "logbook"]]})
        (let [output (with-out-str (should= 0 (drop!)))]
          (should (str/includes? output "dropped t-recovery")))
        (with-out-str (should= 1 (drop!)))
        (should= [["lookout" "t-original" "dropped"] ["logbook" "t-original" "dropped"]] @events)
        (should= :interrupted (:outcome (queue/read-held "t-original")))
        (should= :dropped (:outcome (queue/read-held "t-recovery")))
        (finally (observer/unregister! :witness)))))

  (it "notifies a dropped child exactly once"
    (queue/enqueue! {:id "child" :session "scout" :state :held
                     :origin {:kind :subagent :parent "bridge"}
                     :observers [[:subagent "bridge" "scout" "scout" "parrot"]]})
    (let [delivered (atom [])]
      (with-redefs [isaac.agent.turn.submit/submit! (fn [request] (swap! delivered conj request))]
        (with-out-str (should= 0 (#'sut/run-drop {:root "/test/isaac"} "child")))
        (observer/on-turn-died ((isaac.agent.tool.subagent/observer-factory)
                                ["bridge" "scout" "scout" "parrot"])
                               {:request-id "child"} "dropped")
        (with-out-str (should= 1 (#'sut/run-drop {:root "/test/isaac"} "child"))))
      (should= 1 (count @delivered))))

  (it "does not drop a child claimed while drop awaits the store lock"
    (queue/enqueue! {:id "child" :session "scout" :state :held})
    (let [claimed (queue/claim! "child")
          output (with-out-str (should= 1 (#'sut/run-drop {:root "/test/isaac"} "child")))]
      (should= :running (:state claimed))
      (should= :running (:state (queue/read-held "child")))
      (should (str/includes? output "not found"))))

  (it "shows sender and beneficiary fields alongside origin without changing their maps"
    (queue/enqueue! {:id "tide-9" :origin {:kind :hail}
                     :from {:kind :handle :comm :logbook :id "cordelia-7" :authenticated true}
                     :for {:kind :crew :id "bartholomew"}})
    (let [output (with-out-str (sut/run-fn {:_raw-args ["show" "tide-9"] :root "/test/isaac"}))]
      (doseq [fragment ["origin.kind: hail" "from.kind: handle" "from.comm: logbook"
                        "from.id: cordelia-7" "from.authenticated: true"
                        "for.kind: crew" "for.id: bartholomew"]]
        (should (str/includes? output fragment)))))

  (it "reports an unknown turn id"
    (let [err (java.io.StringWriter.)
          output (binding [*err* err]
                   (should= 1 (sut/run-fn {:_raw-args ["show" "unknown"] :root "/test/isaac"}))
                   (str err))]
      (should (str/includes? output "unknown"))))

  (it "shows the full durable record including opaque origin and timings"
    (queue/enqueue! {:id "tide-9" :session "harbor" :input "Leave harbor"
                     :origin {:kind :hail :data {:route "quay"}} :state :queued})
    (queue/claim! "tide-9")
    (queue/update-turn! "tide-9" {:state :finished :outcome :error :reason "lamp oil spilled"})
    (let [output (with-out-str (should= 0 (sut/run-fn {:_raw-args ["show" "tide-9"] :root "/test/isaac"})))]
      (doseq [fragment ["input: Leave harbor" "origin.kind: hail" "origin.data: {:route \"quay\"}"
                        "started-at: " "finished-at: " "reason: lamp oil spilled"]]
        (should (str/includes? output fragment)))))

  (it "shows thread and reply-to before params so hail chains read in order"
    (queue/enqueue! {:id "turn-1" :input "Resonance climbing" :origin {:source :hail
                                                                           :thread-id "thread-7"
                                                                           :reply-to "hail-42"
                                                                           :params {:coil "secondary"}}})
    (let [output (with-out-str (sut/run-fn {:_raw-args ["show" "turn-1"] :root "/test/isaac"}))]
      (should (< (str/index-of output "origin.thread-id: thread-7")
                 (str/index-of output "origin.reply-to: hail-42")))))

  (it "shows resumed-by on the closed record a resume replaced (isaac-ziqg)"
    (queue/enqueue! {:id "t-orig" :session "harbor" :state :queued})
    (queue/update-turn! "t-orig" {:state :finished :outcome :interrupted :resumed-by "t-new"})
    (let [output (with-out-str
                   (should= 0 (sut/run-fn {:_raw-args ["show" "t-orig"] :root "/test/isaac"})))]
      (doseq [fragment ["state: finished" "outcome: interrupted" "resumed-by: t-new"]]
        (should (str/includes? output fragment)))))

  (it "lists the resumes link even when neither record is currently held (isaac-ziqg)"
    (queue/enqueue! {:id "t-orig" :session "harbor" :state :queued})
    (queue/update-turn! "t-orig" {:state :finished :outcome :interrupted :resumed-by "t-new"})
    (queue/enqueue! {:id "t-new" :session "harbor" :state :queued :resumes "t-orig"})
    (queue/update-turn! "t-new" {:state :finished :outcome :ok})
    (let [output (with-out-str
                   (should= 0 (sut/run-fn {:_raw-args ["list"] :root "/test/isaac"})))]
      (should (str/includes? output "resumes: t-orig"))))

  (it "drops a held turn and prints dropped"
    (queue/enqueue! {:id "berth-1" :session "harbor"})
    (let [output (with-out-str
                   (should= 0 (sut/run-fn {:_raw-args ["drop" "berth-1"] :root "/test/isaac"})))]
      (should (str/includes? output "dropped"))
      (should= :dropped (:outcome (queue/read-held "berth-1"))))))

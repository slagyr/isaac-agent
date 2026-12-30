(ns isaac.agent.bridge.resume-spec
  (:require
    [cheshire.core :as json]
    [isaac.agent.bridge.core :as bridge]
    [isaac.agent.bridge.resume :as sut]
    [isaac.agent.bridge.suspend :as suspend]
    [isaac.agent.llm.api.grover :as grover]
    [isaac.agent.tool.fs-bounds]
    [isaac.agent.tool.subagent :as subagent]
    [isaac.agent.turn.submit :as submit]
    [isaac.foundation.config.api :as config]
    [isaac.agent.drive.observer :as observer]
    [isaac.agent.drive.turn :as drive-turn]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.foundation.nexus :as nexus]
    [isaac.agent.resource-pool :as pool]
    [isaac.agent.session.spec-helper :as helper]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.session.store.sidecar :as sidecar]
    [isaac.agent.spec-helper :as foundation-helper]
    [isaac.agent.turn.queue :as queue]
    [isaac.agent.turn.worker :as worker]
    [speclj.core :refer [around describe it should should-contain should-not should-not-be-nil
                         should-not-contain should=]])
  (:import
    (java.time Instant)))

(def test-root "/test/isaac")

(describe "bridge resume"
  (foundation-helper/with-captured-logs)

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [it]
    (nexus/-with-nested-nexus {:root test-root :fs (fs/mem-fs)}
      (helper/with-memory-store
        (config/dangerously-install-config! {} "spec")
        (it))))

  (it "logs scan-complete when no turn markers exist"
    (should= nil
             (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                             :root          test-root
                                             :cfg           {}
                                             :now           (Instant/parse "2026-07-07T16:37:28Z")}))
    (let [entry (first (filter #(= :resume/scan-complete (:event %)) @log/captured-logs))]
      (should-not-be-nil entry)
      (should= :info (:level entry))
      (should= 0 (:markers entry))
      (should= 0 (:requeued entry))
      (should= 0 (:dropped entry))))

  (it "prunes a dead owner's entry before the durable marker resume scan"
    (let [fs* (nexus/get :fs)
          owner (sidecar/create-store test-root fs*)
          path (str test-root "/sessions/.running/logbook.edn")]
      (store/open-session! owner "logbook" {:crew "main"})
      (fs/mkdirs fs* (str test-root "/sessions/.running"))
      (fs/spit fs* path (pr-str {:session "logbook" :pid 999999999
                                :host (.getHostName (java.net.InetAddress/getLocalHost))}))
      (store/record-turn-marker! owner "logbook" {:source :cli :session-id "logbook"
                                                   :started-at "2026-04-21T09:59:30Z"})
      (sut/resume-interrupted-turns! {:session-store owner :root test-root :cfg {}
                                      :now (Instant/parse "2026-04-21T10:00:00Z")})
      (should-not (fs/exists? fs* path))
      (should= 1 (count (binding [queue/*root* test-root] (queue/list-held))))))

  (it "requeues a crashed running turn under its original id when no marker exists"
    (helper/create-session! test-root "logbook")
    (queue/enqueue! {:id "tide-9" :session "logbook" :input "Leave harbor" :state :running})
    (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                    :root test-root :cfg {}
                                    :now (Instant/parse "2026-04-21T10:00:00Z")})
    (let [turns (binding [queue/*root* test-root] (queue/list-held))]
      (should= 1 (count turns))
      (should= "tide-9" (:id (first turns)))
      (should= :queued (:state (first turns)))))

  (it "fails a markerless suspended scout and tells bridge why it died"
    (helper/create-session! test-root "scout")
    (queue/enqueue! {:id "scout-turn" :session "scout" :state :suspended
                     :origin {:kind :subagent :parent "bridge"}
                     :observers [[:subagent "bridge" "scout" "scout" "parrot"]]})
    (let [deaths (atom [])]
      (with-redefs [observer/notify! (fn [_ method ctx reason]
                                       (swap! deaths conj [method (:request-id ctx) reason]))]
        (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                        :root test-root :cfg {}
                                        :now (Instant/parse "2026-04-21T10:00:00Z")}))
      (should= [[:on-turn-died "scout-turn" "interrupted by a restart"]] @deaths))
    (let [record (first (binding [queue/*root* test-root] (queue/all-turns)))
          entry  (first (filter #(= :subagent/orphaned (:event %)) @log/captured-logs))]
      (should= :finished (:state record))
      (should= :failed (:outcome record))
      (should= :warn (:level entry))
      (should= "bridge" (:parent entry))
      (should= "scout" (:session entry))
      (should= "scout-turn" (:turn-id entry))))

  (it "fails a markerless running scout rather than requeuing it"
    (helper/create-session! test-root "scout")
    (queue/enqueue! {:id "scout-turn" :session "scout" :state :running
                     :origin {:kind :subagent :parent "bridge"}
                     :observers [[:subagent "bridge" "scout" "scout" "parrot"]]})
    (with-redefs [observer/notify! (fn [& _] nil)]
      (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                      :root test-root :cfg {}
                                      :now (Instant/parse "2026-04-21T10:00:00Z")}))
    (should= :failed (:outcome (first (binding [queue/*root* test-root] (queue/all-turns)))))
    (should= [] (binding [queue/*root* test-root] (queue/list-held))))

  (it "leaves a marker-backed suspended scout for normal resume"
    (helper/create-session! test-root "scout")
    (queue/enqueue! {:id "scout-turn" :session "scout" :state :suspended
                     :origin {:kind :subagent :parent "bridge"}
                     :observers [[:subagent "bridge" "scout" "scout" "parrot"]]})
    (store/record-turn-marker! (store/registered-store) "scout"
                               {:session-id "scout" :suspended true :source :subagent
                                :retry-at "2026-04-21T11:00:00Z"})
    (with-redefs [observer/notify! (fn [& _] (throw (Exception. "not orphaned")))]
      (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                      :root test-root :cfg {}
                                      :now (Instant/parse "2026-04-21T10:00:00Z")}))
    (should= :suspended (:state (first (binding [queue/*root* test-root] (queue/all-turns)))))
    (should= nil (first (filter #(= :subagent/orphaned (:event %)) @log/captured-logs))))

  (it "resumes a legacy suspended child stored under its display name with the original handle"
    (helper/create-session! test-root "Candid Tarn")
    (let [ss (store/registered-store)
          refs [[:subagent "bridge" "Candid Tarn" "scout" "parrot"]]]
      (queue/enqueue! {:id "child-handle" :session "Candid Tarn" :state :suspended
                       :origin {:kind :subagent :parent "bridge"} :observers refs})
      (store/record-turn-marker! ss "Candid Tarn" {:source :cli :suspended true :boundary :clean})
      (with-redefs [observer/notify! (fn [& _] (throw (Exception. "not orphaned")))]
        (sut/resume-interrupted-turns! {:session-store ss :root test-root :cfg {}}))
      (let [[replacement] (queue/list-held)
            original (queue/read-held "child-handle")]
        (should= {:session "candid-tarn" :observers refs :observer-turn-id "child-handle" :resumes "child-handle"}
                 (select-keys replacement [:session :observers :observer-turn-id :resumes]))
        (should= (:id replacement) (:resumed-by original))
        (should= :interrupted (:outcome original)))))

  (it "links a second shutdown to the current queue record, not the original observer handle"
    (helper/create-session! test-root "Candid Tarn")
    (let [ss (store/registered-store)
          child "candid-tarn"
          refs [[:subagent "bridge" "Candid Tarn" "scout" "parrot"]]
          opts {:session-store ss :root test-root :cfg {}}]
      (queue/enqueue! {:id "child-handle" :session "Candid Tarn" :state :suspended
                       :origin {:kind :subagent :parent "bridge"} :observers refs})
      (bridge/record-turn-marker! ss child {:origin {:kind :subagent} :held-id "child-handle"})
      (store/record-turn-marker! ss child (assoc (store/get-turn-marker ss child) :suspended true :boundary :clean))
      (sut/resume-interrupted-turns! opts)
      (let [[first-resume] (queue/list-held)
            first-id (:id first-resume)]
        (queue/claim! first-id)
        (bridge/record-turn-marker! ss child {:origin (:origin first-resume) :held-id first-id
                                             :turn-id "child-handle" :observers refs})
        (let [marker (store/get-turn-marker ss child)]
          (should= first-id (:queue-turn-id marker))
          (should-not-contain :observers marker)
          (store/record-turn-marker! ss child (assoc marker :suspended true :boundary :clean)))
        (queue/transition-turn! first-id #{:running} {:state :suspended})
        ;; A newer running record in the same session is not the marker's turn.
        (queue/enqueue! {:id "other-turn" :session child :state :running
                         :created-at "2099-01-01T00:00:00Z"})
        (sut/resume-interrupted-turns! opts)
        (let [[replacement] (queue/list-held)]
          (should= {:observers refs :observer-turn-id "child-handle" :resumes first-id}
                   (select-keys replacement [:observers :observer-turn-id :resumes]))
          (should= (:id replacement) (:resumed-by (queue/read-held first-id)))
          (should= first-id (:resumed-by (queue/read-held "child-handle")))
          (should= :running (:state (queue/read-held "other-turn")))))))

  (it "reports three cycles on the original child handle after two shutdowns"
    (let [cfg {:defaults {:frequencies {:crew "main"} :crew {:model "grover"}}
               :crew {"main" {:model :grover :soul "You are a watchkeeper."}}
               :models {"grover" {:model "echo" :provider :grover :context-window 32768}}
               :providers {:grover {:api :grover :auth "none"}}}
          ss (store/registered-store)
          opts {:session-store ss :root test-root :cfg cfg}
          child "Candid Tarn"
          child-id "candid-tarn"
          handle "child-handle"
          deliveries (atom [])]
      (config/dangerously-install-config! cfg "spec")
      (helper/create-session! test-root child {:config cfg})
      (grover/install-test-fixture!)
      (grover/reset-queue!)
      (grover/enqueue! [{:type "text" :content "Still surveying." :wait true}
                        {:type "text" :content "Still counting." :wait true}
                        {:type "text" :content "Three moorings."}])
      (try
        (with-redefs [submit/submit! (fn [request] (swap! deliveries conj request))]
          (queue/enqueue! {:id handle :session child :input "Count moorings." :state :queued
                           :origin {:kind :subagent :parent "bridge"}
                           :observers [[:subagent "bridge" child "main" "grover"]]})
          (doseq [waiting-session [child child-id]]
            (worker/tick!)
            (foundation-helper/await-condition #(grover/waiting? waiting-session) 5000)
            (should (grover/waiting? waiting-session))
            (suspend/suspend! {:session-store ss :timeout-ms 5000})
            (worker/await-idle!)
            (should= [] @deliveries)
            (sut/resume-interrupted-turns! opts))
          (worker/tick!)
          (worker/await-idle!)
          (sut/resume-interrupted-turns! opts)
          (worker/tick!)
          (worker/await-idle!)
          (should= 3 (count (grover/requests)))
          (let [children (-> (subagent/list-tool {"session_key" "bridge" "session_store" ss "state_dir" test-root})
                             :result (json/parse-string true) :children)
                ended (filter #(= :subagent/ended (:event %)) @log/captured-logs)]
            (should= child (:session (queue/read-held handle)))
            (should= [{:handle handle :state "done" :cycles 3}]
                     (mapv #(select-keys % [:handle :state :cycles]) children))
            (should= [3] (mapv :cycles ended))
            (should= [(str "subagent-" child "-" handle)] (mapv :id @deliveries))
            (should (re-find #"(?s)^Three moorings\..*cycles: 3 .*" (:prompt (first @deliveries))))))
        (finally
          (grover/reset-queue!)
          (worker/await-idle!)
          (suspend/clear!)
          (config/dangerously-install-config! nil "spec")))))

  (it "enqueues an interrupted comm turn on the turn queue instead of driving it on the scan thread"
    (helper/create-session! test-root "logbook")
    (store/record-turn-marker! (store/registered-store) "logbook"
                               {:source     :comm
                                :session-id "logbook"
                                :started-at "2026-04-21T09:59:30Z"})
    (let [driven (atom [])]
      (with-redefs [drive-turn/run-turn! #(swap! driven conj %)]
        (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                        :root          test-root
                                        :cfg           {}
                                        :now           (Instant/parse "2026-04-21T10:00:00Z")}))
      (should= [] @driven))
    (let [record (first (binding [queue/*root* test-root] (queue/list-held)))]
      (should-not-be-nil record)
      (should= "logbook" (:session record))
      (should-contain "interrupted" (:input record))
      (should= :resume (get-in record [:origin :kind]))
      (should= :comm (get-in record [:origin :source])))
    (let [entry (first (filter #(= :resume/scan-complete (:event %)) @log/captured-logs))]
      (should= 1 (:requeued entry))
      (should= 0 (:dropped entry)))
    (should= nil (store/get-turn-marker (store/registered-store) "logbook")))

  (it "links the original before cancellation of the replacement can complete"
    (helper/create-session! test-root "scout")
    (queue/enqueue! {:id "old" :session "scout" :state :suspended
                     :origin {:kind :subagent :parent "bridge"}})
    (let [enqueued (promise) release (promise) delivered (atom [])
          actual-enqueue queue/enqueue!]
      (with-redefs [queue/enqueue! (fn [record]
                                     (let [created (actual-enqueue (assoc record :id "new"))]
                                       (deliver enqueued true)
                                       (when-not (deref release 3000 false)
                                         (throw (ex-info "resume gate timed out" {})))
                                       created))
                    isaac.agent.tool.fs-bounds/root (constantly test-root)
                    isaac.agent.tool.fs-bounds/session-store (constantly (store/registered-store))
                    isaac.agent.turn.submit/submit! (fn [request] (swap! delivered conj request))]
        (let [resuming (future (#'sut/enqueue-resume-turn!
                                {:session-store (store/registered-store) :root test-root :cfg {}}
                                "scout" {:turn-id "old" :observers [[:subagent "bridge" "scout" "scout" "parrot"]]}))]
          (try
            (should= true (deref enqueued 3000 false))
            (let [cancelling (future (isaac.agent.tool.subagent/cancel-tool
                                     {"session_key" "bridge" "handle" "old"}))]
              ;; A cancelled replacement without the old-record link produces no delivery.
              ;; Force the cancellation path to finish before releasing the enqueue gate.
              (let [before (deref cancelling 250 :pending)]
                (deliver release true)
                (should= true (deref resuming 3000 false))
                (let [after (deref cancelling 3000 nil)]
                  (should= {:result "Child cancelled."} after)
                  (should= :pending before)
                  (should= :cancelled (:outcome (queue/read-held "old")))
                  (should= :cancelled (:outcome (queue/read-held "new")))
                  (should= 1 (count @delivered)))))
            (finally (deliver release true)))))))

  (it "does not enqueue a replacement for a child cancelled before resume"
    (helper/create-session! test-root "scout")
    (queue/enqueue! {:id "old" :session "scout" :state :finished :outcome :cancelled
                     :origin {:kind :subagent :parent "bridge"}})
    (should= false (#'sut/enqueue-resume-turn!
                     {:session-store (store/registered-store) :root test-root :cfg {}}
                     "scout" {:turn-id "old" :observers [[:subagent "bridge" "scout" "scout" "parrot"]]}))
    (should= 1 (count (binding [queue/*root* test-root] (queue/all-turns)))))

  (it "closes the stuck :running record a marker-backed resume replaces (isaac-ziqg)"
    (helper/create-session! test-root "logbook")
    (queue/enqueue! {:id "t-orig" :session "logbook" :input "Daily check" :state :running})
    (store/record-turn-marker! (store/registered-store) "logbook"
                               {:source     :cron
                                :session-id "logbook"
                                :started-at "2026-04-21T09:59:30Z"})
    (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                    :root          test-root
                                    :cfg           {}
                                    :now           (Instant/parse "2026-04-21T10:00:00Z")})
    (let [all        (binding [queue/*root* test-root] (queue/all-turns))
          old-record (first (filter #(= "t-orig" (:id %)) all))
          new-record (first (filter #(= "logbook" (:session %)) (remove #(= "t-orig" (:id %)) all)))]
      (should-not-be-nil new-record)
      (should= :finished (:state old-record))
      (should= :interrupted (:outcome old-record))
      (should= (:id new-record) (:resumed-by old-record))
      (should= "t-orig" (:resumes new-record))))

  ;; experiments/weather-resume-close: a restart during a weather park links
  ;; the parked queued record to the turn that carries it on.
  (it "closes the parked record a weather-marker boot resume replaces"
    (helper/create-session! test-root "logbook")
    (queue/enqueue! {:id "t-park" :session "logbook" :input "Daily check" :state :suspended :outcome :ok
                     :origin {:kind :cron :name "daily"}})
    (store/record-turn-marker! (store/registered-store) "logbook"
                               {:source :cron :session-id "logbook" :suspended true :reason :wall
                                :suspended-at "2026-04-21T09:50:00Z" :retry-at "2026-04-21T09:59:00Z"})
    (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                    :root test-root :cfg {}
                                    :now (Instant/parse "2026-04-21T10:00:00Z")})
    (let [all        (binding [queue/*root* test-root] (queue/all-turns))
          old-record (first (filter #(= "t-park" (:id %)) all))
          new-record (first (remove #(= "t-park" (:id %)) all))]
      (should= :finished (:state old-record))
      (should= :interrupted (:outcome old-record))
      (should= (:id new-record) (:resumed-by old-record))
      (should= "t-park" (:resumes new-record))))

  (it "closes a parked subagent record and links it to the turn a weather-marker boot resume queues"
    (helper/create-session! test-root "child")
    (queue/enqueue! {:id "child-turn" :session "child" :input "Count moorings" :state :suspended
                     :origin {:kind :subagent :parent "bridge"}})
    (store/record-turn-marker! (store/registered-store) "child"
                               {:session-id "child" :suspended true :source :subagent
                                :retry-at "2026-04-21T09:59:00Z"
                                :observers [[:subagent "bridge" "child" "scout" "parrot"]]
                                :turn-id "child-turn"})
    (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                    :root test-root :cfg {}
                                    :now (Instant/parse "2026-04-21T10:00:00Z")})
    (let [all        (binding [queue/*root* test-root] (queue/all-turns))
          old-record (first (filter #(= "child-turn" (:id %)) all))
          new-record (first (remove #(= "child-turn" (:id %)) all))]
      (should= :finished (:state old-record))
      (should= :interrupted (:outcome old-record))
      (should= (:id new-record) (:resumed-by old-record))
      (should= "child-turn" (:resumes new-record))))

  (it "keeps the original sender and beneficiary on a resumed turn"
    (helper/create-session! test-root "logbook")
    (let [from {:kind :crew :id "ketch"}
          for-party {:kind :handle :comm :logbook :id "cordelia-7"}]
      (queue/enqueue! {:id "t-orig" :session "logbook" :input "Daily check"
                       :state :running :from from :for for-party})
      (store/record-turn-marker! (store/registered-store) "logbook"
                                 {:source :comm :session-id "logbook"
                                  :started-at "2026-04-21T09:59:30Z"})
      (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                      :root test-root :cfg {}
                                      :now (Instant/parse "2026-04-21T10:00:00Z")})
      (let [record (first (remove #(= "t-orig" (:id %))
                                  (binding [queue/*root* test-root] (queue/all-turns))))]
        (should= from (:from record))
        (should= for-party (:for record)))))

  (it "returns the orphaned dock lease before requeueing the interrupted turn"
    (helper/create-session! test-root "logbook")
    (let [released (atom [])]
      (pool/register! :scripted (fn [_] (reify pool/ResourcePool
                                          (try-acquire [_ _] :busy)
                                          (release! [_ receipt] (swap! released conj receipt)))))
      (store/record-turn-marker! (store/registered-store) "logbook"
                                 {:source :comm :session-id "logbook"
                                  :started-at "2026-04-21T09:59:30Z"
                                  :leases [{:pool "dock" :release-id "lease-7"}]})
      (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                      :root test-root :now (Instant/parse "2026-04-21T10:00:00Z")
                                      :cfg {:resource-pools {"dock" {:type :scripted}}}})
      (should= [{:release-id "lease-7"}] @released)
      (should= [:dock] (:resource-pools (first (binding [queue/*root* test-root] (queue/list-held)))))
      (pool/unregister! :scripted)))

  (it "queues the opaque recovery keys by name without making a key for the keyless pool"
    (helper/create-session! test-root "logbook")
    (let [ss (store/registered-store)]
      (store/record-turn-marker! ss "logbook"
                                 {:source :comm :session-id "logbook"
                                  :started-at "2026-04-21T09:59:30Z"
                                  :leases [{:pool "dock" :release-id "lease-7" :resume-key [3 :east]}
                                           {:pool "tide" :release-id "lease-8"}
                                           {:pool "crane" :release-id "lease-9" :resume-key false}]})
      (sut/resume-interrupted-turns! {:session-store ss :root test-root
                                      :now (Instant/parse "2026-04-21T10:00:00Z") :cfg {}})
      (binding [queue/*root* test-root]
        (let [record (first (queue/list-held))]
          (should= [:dock :tide :crane] (:resource-pools record))
          (should= {:dock [3 :east] :crane false} (:resume-keys record))))))

  (it "enqueues a weather-suspended turn whose retry-at has passed and clears its marker"
    (helper/create-session! test-root "trash-can")
    (store/record-turn-marker! (store/registered-store) "trash-can"
                               {:source       :comm
                                :session-id   "trash-can"
                                :suspended    true
                                :reason       :wall
                                :suspended-at "2026-04-21T09:50:00Z"
                                :retry-at     "2026-04-21T09:59:00Z"
                                :started-at   "2026-04-21T09:59:30Z"})
    (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                    :root          test-root
                                    :cfg           {}
                                    :now           (Instant/parse "2026-04-21T10:00:00Z")})
    (let [record (first (binding [queue/*root* test-root] (queue/list-held)))]
      (should-not-be-nil record)
      (should= "trash-can" (:session record)))
    (should= nil (store/get-turn-marker (store/registered-store) "trash-can")))

  (it "drops a marker whose turn cannot be enqueued, with a warning"
    (helper/create-session! test-root "logbook")
    (store/record-turn-marker! (store/registered-store) "logbook"
                               {:source     :comm
                                :session-id "logbook"
                                :started-at "2026-04-21T09:59:30Z"})
    (with-redefs [queue/enqueue! (fn [_] (throw (ex-info "store unavailable" {})))]
      (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                      :root          test-root
                                      :cfg           {}
                                      :now           (Instant/parse "2026-04-21T10:00:00Z")}))
    (let [entry (first (filter #(= :resume/enqueue-failed (:event %)) @log/captured-logs))]
      (should-not-be-nil entry)
      (should= :warn (:level entry))
      (should= "logbook" (:session entry)))
    (let [entry (first (filter #(= :resume/scan-complete (:event %)) @log/captured-logs))]
      (should= 0 (:requeued entry))
      (should= 1 (:dropped entry)))
    (should= nil (store/get-turn-marker (store/registered-store) "logbook")))

  (it "retains the child's observer and original handle through a boot resume"
    (helper/create-session! test-root "child")
    (store/record-turn-marker! (store/registered-store) "child"
                               {:session-id "child" :suspended true :source :subagent
                                :retry-at "2026-04-21T09:59:00Z"
                                :observers [[:subagent "bridge" "child" "scout" "parrot"]]
                                :turn-id "child-turn"})
    (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                    :root test-root :now (java.time.Instant/parse "2026-04-21T10:00:00Z")})
    (let [record (first (binding [queue/*root* test-root] (queue/list-held)))]
      (should= [[:subagent "bridge" "child" "scout" "parrot"]] (:observers record))
      (should= "child-turn" (:observer-turn-id record))))

  (it "closes the original suspended child when weather resumes it"
    (helper/create-session! test-root "scout")
    (queue/enqueue! {:id "child-turn" :session "scout" :input "Survey" :state :suspended
                     :cycles 3 :origin {:kind :subagent :parent "bridge"}
                     :observers [[:subagent "bridge" "scout" "scout" "parrot"]]})
    (store/record-turn-marker! (store/registered-store) "scout"
                               {:session-id "scout" :suspended true :source :weather
                                :retry-at "2026-04-21T09:59:00Z" :turn-id "child-turn"
                                :observers [[:subagent "bridge" "scout" "scout" "parrot"]]})
    (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                    :root test-root :cfg {}
                                    :now (Instant/parse "2026-04-21T10:00:00Z")})
    (let [records (binding [queue/*root* test-root] (queue/all-turns))
          old (first (filter #(= "child-turn" (:id %)) records))
          replacement (first (remove #(= "child-turn" (:id %)) records))]
      (should= :finished (:state old))
      (should= :interrupted (:outcome old))
      (should= (:id replacement) (:resumed-by old))
      (should= "child-turn" (:observer-turn-id replacement))
      (should (contains? #{:queued :held} (:state replacement)))))

  (it "carries the interrupted record's observers when the restart marker has none"
    (helper/create-session! test-root "bean-demo")
    (queue/enqueue! {:id "t-orig" :session "bean-demo" :input "Work the bean" :state :running
                     :observers [[:foreman "bean-work" "demo-1" {:mode :event :action :work}]]})
    (store/record-turn-marker! (store/registered-store) "bean-demo"
                               {:source :hail :session-id "bean-demo" :suspended true
                                :started-at "2026-04-21T09:59:30Z"})
    (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                    :root test-root :cfg {}
                                    :now (Instant/parse "2026-04-21T10:00:00Z")})
    (let [record (first (remove #(= "t-orig" (:id %))
                                (binding [queue/*root* test-root] (queue/all-turns))))]
      (should= [[:foreman "bean-work" "demo-1" {:mode :event :action :work}]] (:observers record))
      (should= "t-orig" (:observer-turn-id record))))

  (it "keeps the first request id across a second restart"
    (helper/create-session! test-root "bean-demo")
    (queue/enqueue! {:id "t-resume-1" :session "bean-demo" :input "Continue" :state :running
                     :observers [[:foreman "bean-work" "demo-1"]]
                     :observer-turn-id "t-orig"})
    (store/record-turn-marker! (store/registered-store) "bean-demo"
                               {:source :hail :session-id "bean-demo" :suspended true
                                :started-at "2026-04-21T09:59:30Z"})
    (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                    :root test-root :cfg {}
                                    :now (Instant/parse "2026-04-21T10:00:00Z")})
    (let [record (first (remove #(= "t-resume-1" (:id %))
                                (binding [queue/*root* test-root] (queue/all-turns))))]
      (should= [[:foreman "bean-work" "demo-1"]] (:observers record))
      (should= "t-orig" (:observer-turn-id record))))

  (it "adds no observer fields when the interrupted record had none"
    (helper/create-session! test-root "logbook")
    (queue/enqueue! {:id "t-orig" :session "logbook" :input "Daily check" :state :running})
    (store/record-turn-marker! (store/registered-store) "logbook"
                               {:source :cron :session-id "logbook"
                                :started-at "2026-04-21T09:59:30Z"})
    (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                    :root test-root :cfg {}
                                    :now (Instant/parse "2026-04-21T10:00:00Z")})
    (let [record (first (remove #(= "t-orig" (:id %))
                                (binding [queue/*root* test-root] (queue/all-turns))))]
      (should-not-contain :observers record)
      (should-not-contain :observer-turn-id record)))

  (it "drives the resumed turn with the observers and the original request id"
    (helper/create-session! test-root "bean-demo")
    (queue/enqueue! {:id "t-orig" :session "bean-demo" :input "Work the bean" :state :running
                     :observers [[:foreman "bean-work" "demo-1"]]})
    (store/record-turn-marker! (store/registered-store) "bean-demo"
                               {:source :hail :session-id "bean-demo" :suspended true
                                :started-at "2026-04-21T09:59:30Z"})
    (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                    :root test-root :cfg {}
                                    :now (Instant/parse "2026-04-21T10:00:00Z")})
    (let [seen (atom nil)
          id   (:id (first (remove #(= "t-orig" (:id %))
                                   (binding [queue/*root* test-root] (queue/all-turns)))))]
      (binding [queue/*root* test-root]
        (with-redefs [bridge/dispatch!       (fn [charge] (reset! seen charge) {})
                      store/mark-in-flight!  (fn [_ _] true)
                      store/clear-in-flight! (fn [_ _] nil)]
          (worker/tick! {:now (Instant/parse "2026-04-21T10:00:01Z")})
          (worker/await-idle!)))
      (should-not-be-nil id)
      (should= [[:foreman "bean-work" "demo-1"]] (:observers @seen))
      (should= "t-orig" (:turn-id @seen))))

  (it "enqueues a suspended hail marker like any other source, writing nothing under hail/"
    (helper/create-session! test-root "isaac-verify")
    (store/record-turn-marker! (store/registered-store) "isaac-verify"
                               {:source     :hail
                                :session-id "isaac-verify"
                                :suspended  true
                                :boundary   :clean
                                :started-at "2026-07-07T16:37:09Z"})
    (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                    :root          test-root
                                    :cfg           {}
                                    :now           (Instant/parse "2026-07-07T16:37:28Z")})
    (let [entry (first (filter #(= :resume/scan-complete (:event %)) @log/captured-logs))]
      (should-not-be-nil entry)
      (should= 1 (:markers entry))
      (should= 1 (:requeued entry))
      (should= 0 (:dropped entry)))
    (let [record (first (binding [queue/*root* test-root] (queue/list-held)))]
      (should-not-be-nil record)
      (should= "isaac-verify" (:session record))
      (should= :resume (get-in record [:origin :kind]))
      (should= :hail (get-in record [:origin :source])))
    (should-not (fs/exists? (nexus/get :fs) (str test-root "/hail")))
    (should= nil (store/get-turn-marker (store/registered-store) "isaac-verify")))

  (it "resumes an hour-old hail marker: a work order never goes stale"
    (helper/create-session! test-root "engine-room")
    (store/record-turn-marker! (store/registered-store) "engine-room"
                               {:source     :hail
                                :session-id "engine-room"
                                :started-at "2026-04-21T09:00:00Z"})
    (sut/resume-interrupted-turns! {:session-store    (store/registered-store)
                                    :root             test-root
                                    :cfg              {}
                                    :resume-window-ms 600000
                                    :now              (Instant/parse "2026-04-21T10:00:00Z")})
    (let [entry (first (filter #(= :resume/scan-complete (:event %)) @log/captured-logs))]
      (should= 1 (:requeued entry))
      (should= 0 (:dropped entry))))

  (it "clears the legacy marker path after enqueueing its turn"
    (let [fs*         (nexus/get :fs)
          session-id  "isaac-verify"
          marker-path (str test-root "/sessions/turns/" session-id ".edn")
          marker      {:source     :hail
                       :session-id session-id
                       :started-at "2026-07-07T16:37:09Z"}]
      (fs/mkdirs fs* (fs/parent marker-path))
      (fs/spit fs* marker-path (pr-str marker))
      ;; The memory store represents the startup scan result while the legacy
      ;; disk file preserves the exact path that resume must remove.
      (store/record-turn-marker! (store/registered-store) session-id marker)
      (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                      :root          test-root
                                      :cfg           {}
                                      :now           (Instant/parse "2026-07-07T16:37:28Z")})
      (should-not (fs/exists? fs* marker-path))
      (should-not-be-nil (first (binding [queue/*root* test-root] (queue/list-held))))))

  (it "logs scan-complete with dropped comm count for a stale comm marker"
    (helper/create-session! test-root "firewatch")
    (store/record-turn-marker! (store/registered-store) "firewatch"
                               {:source         :comm
                                :session-id     "firewatch"
                                :suspended      true
                                :boundary       :clean
                                :interrupted-at "2026-07-07T15:20:00Z"
                                :started-at     "2026-07-07T15:19:30Z"})
    (sut/resume-interrupted-turns! {:session-store      (store/registered-store)
                                    :root               test-root
                                    :cfg                {}
                                    :resume-window-ms   600000
                                    :now                (Instant/parse "2026-07-07T16:37:28Z")})
    (let [entry (first (filter #(= :resume/scan-complete (:event %)) @log/captured-logs))]
      (should-not-be-nil entry)
      (should= 1 (:markers entry))
      (should= 0 (:requeued entry))
      (should= 1 (:dropped entry)))
    (should= nil (store/get-turn-marker (store/registered-store) "firewatch")))

  (it "drops a cancelled hail marker the same as any other source, archiving nothing"
    (helper/create-session! test-root "engine-room")
    (store/record-turn-marker! (store/registered-store) "engine-room"
                               {:source     :hail
                                :session-id "engine-room"
                                :started-at "2026-04-21T09:59:30Z"
                                :cancelled  true})
    (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                    :root          test-root
                                    :cfg           {}
                                    :now           (Instant/parse "2026-04-21T10:00:00Z")})
    (let [entry (first (filter #(= :resume/scan-complete (:event %)) @log/captured-logs))]
      (should-not-be-nil entry)
      (should= 1 (:markers entry))
      (should= 0 (:requeued entry))
      (should= 1 (:dropped entry)))
    (should-not (fs/exists? (nexus/get :fs) (str test-root "/hail")))
    (should= [] (vec (binding [queue/*root* test-root] (queue/list-held))))
    (should= nil (store/get-turn-marker (store/registered-store) "engine-room")))

  (it "drops a cancelled comm marker without dispatching an interruption note"
    (helper/create-session! test-root "firewatch")
    (store/record-turn-marker! (store/registered-store) "firewatch"
                               {:source     :comm
                                :session-id "firewatch"
                                :started-at "2026-04-21T09:59:30Z"
                                :cancelled  true})
    (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                    :root          test-root
                                    :cfg           {}
                                    :now           (Instant/parse "2026-04-21T10:00:00Z")})
    (let [entry (first (filter #(= :resume/scan-complete (:event %)) @log/captured-logs))]
      (should= 1 (:dropped entry))
      (should= 0 (:requeued entry)))
    (should= nil (store/get-turn-marker (store/registered-store) "firewatch")))

  (it "defers a weather-suspended marker whose retry-at is still in the future"
    (helper/create-session! test-root "trash-can")
    (store/record-turn-marker! (store/registered-store) "trash-can"
                               {:source      :hail
                                :session-id  "trash-can"
                                :suspended   true
                                :reason      :wall
                                :retry-at    "2026-04-21T10:30:00Z"
                                :started-at  "2026-04-21T10:00:00Z"
                                :delivery-id "weather-hail"})
    (sut/resume-interrupted-turns! {:session-store (store/registered-store)
                                    :root          test-root
                                    :cfg           {}
                                    :now           (Instant/parse "2026-04-21T10:00:00Z")})
    (let [entry (first (filter #(= :resume/weather-deferred (:event %)) @log/captured-logs))]
      (should-not-be-nil entry)
      (should= "trash-can" (:session entry))
      (should= "2026-04-21T10:30:00Z" (:retry-at entry)))
    (should-not-be-nil (store/get-turn-marker (store/registered-store) "trash-can"))
    (should-not (fs/exists? (nexus/get :fs) (str test-root "/hail/deliveries/weather-hail.edn"))))
  )

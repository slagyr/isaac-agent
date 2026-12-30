(ns isaac.agent.tool.subagent-spec
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [isaac.agent.bridge.cancellation :as cancellation]
    [isaac.agent.drive.observer :as observer]
    [isaac.agent.resource-pool :as pool]
    [isaac.agent.session.context :as context]
    [isaac.agent.session.store.memory :as memory]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.spec-helper :as helper]
    [isaac.agent.tool.fs-bounds :as bounds]
    [isaac.agent.tool.subagent :as sut]
    [isaac.agent.turn.queue :as queue]
    [isaac.agent.turn.store :as turn-store]
    [isaac.agent.turn.submit :as submit]
    [isaac.agent.turn.worker :as worker]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer [around context describe it should= should should-not]]))

(def ^:private original-beneficiary {:kind :contact :id "cordelia"})
(def ^:private later-delegator {:crew "ketch" :for {:kind :contact :id "hieronymus"}})

(defn- enqueue-scout! [beneficiary state]
  (binding [queue/*delegator* {:crew "navigator" :for beneficiary}]
    (queue/enqueue! {:id "scout-work" :session "candid-tarn" :state state
                     :origin {:kind :subagent :parent "bridge"}})))

(defn- scout-observer []
  ((sut/observer-factory) ["bridge" "candid-tarn" "scout" "parrot"]))

(defn- scout-report []
  (queue/read-held "subagent-candid-tarn-scout-work"))

(describe "subagent__spawn"
  (helper/with-captured-logs)

  (it "queues a scout turn with its own crew and session"
    (let [queued (atom nil)
          opts (atom nil)
          cfg {:crew {"main" {:model "grover"} "scout" {:model "parrot"}}
               :models {"grover" {} "parrot" {}}}]
      (with-redefs [loader/snapshot (constantly cfg)
                    queue/all-turns (constantly [])
                    bounds/session-store (constantly :store)
                    bounds/root (constantly "/harbor")
                    fs/instance (constantly (fs/mem-fs))
                    store/get-session (fn [_ _] {:id "bridge" :crew "main" :cwd "/harbor"})
                    store/mint-name (constantly "scout-child")
                    context/create-with-resolved-behavior! (fn [_ options] (reset! opts options))
                    observer/ensure-builtins! (fn [] nil)
                    submit/submit! (fn [request] (reset! queued request) {:id "turn-1"})]
        (sut/spawn-tool {"session_key" "bridge" "prompt" "Count moorings" "crew" "scout"})
        (should= "scout" (:crew @opts))
        (should= "bridge" (:parent @opts))
        (should= {:session ["scout-child"] :create :never} (:frequencies @queued))
        (should= "Count moorings" (:prompt @queued))
        (should= "scout" (:crew @queued)))))

  (it "submits a result when the child's turn ends"
    (let [delivered (atom nil)
          recorded  (atom nil)
          factory   (sut/observer-factory)]
      (with-redefs [submit/submit! (fn [request] (reset! delivered request))
                    queue/transition-turn! (fn [_ _ attrs] (reset! recorded attrs))]
        (observer/on-turn-ended (factory ["bridge" "child" "scout" "parrot"])
                                {:request-id "turn-1" :content "Three moorings."
                                 :result {:usage {:requests 2 :prompt-tokens 10 :output-tokens 5}}} :ok))
      (should= 2 (:cycles @recorded))
      (should= {:kind :subagent :session "child"} (:origin @delivered))
      (should= ["bridge"] (get-in @delivered [:frequencies :session]))
      (should= "subagent-child-turn-1" (:id @delivered))
      (should= "Three moorings.\ncrew: scout model: parrot cycles: 2 tokens: 15 session: child"
               (:prompt @delivered))))

  (context "durable child reports"
    #_{:clj-kondo/ignore [:unresolved-symbol]}
    (around [example]
      (let [root "/test/scout-reports"
            ss   (memory/create-store root)]
        (nexus/-with-nexus {:root root :fs (fs/mem-fs) :sessions {:store ss}}
          (store/open-session! ss "bridge" {:crew "navigator"})
          (store/open-session! ss "candid-tarn" {:crew "scout" :model "parrot"})
          (with-redefs [worker/wake! (constantly nil)]
            (example)))))

    (it "attributes ordinary tool submissions to their caller even when they claim to be child reports"
      (let [origin {:kind :subagent :session "make-believe-scout"}]
        (binding [queue/*delegator* later-delegator]
          (submit/submit! {:config {} :frequencies {:session "bridge"}
                           :id "pretender" :prompt "Three moorings." :origin origin
                           :from {:kind :subagent :id "make-believe-scout"}
                           :for original-beneficiary}))
        (should= {:from {:kind :crew :id "ketch"} :for (:for later-delegator) :origin origin}
                 (select-keys (queue/read-held "pretender") [:from :for :origin]))))

    (it "reports a scout's result as from the scout and for the original beneficiary"
      (enqueue-scout! original-beneficiary :running)
      (binding [queue/*delegator* later-delegator]
        (observer/on-turn-ended (scout-observer) {:request-id "scout-work" :content "Three moorings."} :ok))
      (should= {:from {:kind :subagent :id "candid-tarn"}
                :origin {:kind :subagent :session "candid-tarn"}
                :for original-beneficiary}
               (select-keys (scout-report) [:from :origin :for])))

    (it "reports a delayed result for the beneficiary of the original work, not of the resumed turn"
      (enqueue-scout! original-beneficiary :suspended)
      (queue/enqueue! {:id "scout-resume" :session "candid-tarn" :state :running
                       :origin {:kind :resume} :observer-turn-id "scout-work" :for (:for later-delegator)})
      (observer/on-turn-ended (scout-observer) {:request-id "scout-work" :content "Three moorings."
                                                :result {:origin {:kind :resume}}} :ok)
      (should= original-beneficiary (:for (scout-report))))

    (it "does not borrow a beneficiary for a result when the scout worked for nobody"
      (enqueue-scout! nil :running)
      (binding [queue/*delegator* later-delegator]
        (observer/on-turn-ended (scout-observer) {:request-id "scout-work" :content "Three moorings."} :ok))
      (should-not (contains? (scout-report) :for)))

    (it "reports a failed scout's own identity and original beneficiary"
      (enqueue-scout! original-beneficiary :running)
      (binding [queue/*delegator* later-delegator]
        (observer/on-turn-died (scout-observer) {:request-id "scout-work"} "fog"))
      (let [report (scout-report)]
        (should= {:kind :subagent :id "candid-tarn"} (:from report))
        (should= original-beneficiary (:for report))
        (should (str/starts-with? (:input report) "Child failed: fog\n"))))

    (it "reports a running scout's cancellation as from that scout for the original beneficiary"
      (enqueue-scout! original-beneficiary :running)
      (binding [queue/*delegator* later-delegator]
        (observer/on-turn-ended (scout-observer) {:request-id "scout-work" :result {:ended-by :cancelled}} :ok))
      (let [report (scout-report)]
        (should= {:kind :subagent :id "candid-tarn"} (:from report))
        (should= original-beneficiary (:for report))
        (should (str/starts-with? (:input report) "Child cancelled.\n"))))

    (it "reports a queued scout's cancellation for the original beneficiary, not the caller of cancel"
      (enqueue-scout! original-beneficiary :queued)
      (binding [queue/*delegator* later-delegator]
        (should= {:result "Child cancelled."} (sut/cancel-tool {"session_key" "bridge" "handle" "scout-work"})))
      (let [report (scout-report)]
        (should= {:kind :subagent :id "candid-tarn"} (:from report))
        (should= original-beneficiary (:for report))
        (should (str/starts-with? (:input report) "Child cancelled.\n")))))

  (it "does not reduce the original child's count when a resumed turn ends"
    (let [record    (atom {:id "turn-1" :cycles 3})
          delivered (atom nil)
          factory   (sut/observer-factory)]
      (with-redefs [submit/submit! (fn [request] (reset! delivered request))
                    queue/all-turns (fn [] [@record])
                    queue/transition-turn! (fn [_ _ attrs] (swap! record merge attrs))]
        (observer/on-turn-ended (factory ["bridge" "child" "scout" "parrot"])
                                {:request-id "turn-1" :result {:origin {:kind :resume}
                                                                 :usage {:requests 1}}} :ok))
      (should= 3 (:cycles @record))
      (should= :finished (:state @record))))

  (it "delivers the original handle's three cycles after a resumed child completes"
    (let [record    (atom {:id "turn-1" :session "child" :state :running :cycles 2
                           :origin {:kind :subagent :parent "bridge"}})
          delivered (atom nil)
          factory   (sut/observer-factory)]
      (with-redefs [submit/submit! (fn [request] (reset! delivered request))
                    queue/all-turns (fn [] [@record])
                    queue/transition-turn! (fn [_ _ attrs] (swap! record merge attrs))
                    queue/update-turn! (fn [_ attrs] (swap! record merge attrs))
                    bounds/session-store (constantly :store)
                    bounds/root (constantly "/harbor")
                    fs/instance (constantly (fs/mem-fs))
                    store/get-session (fn [_ _] {:crew "scout" :model "parrot"})]
        ;; The resumed cycle stamps the original queue record before completion.
        (queue/update-turn! "turn-1" {:cycles 3})
        (observer/on-turn-ended (factory ["bridge" "child" "scout" "parrot"])
                                {:request-id "turn-1" :content "Three moorings."
                                 :result {:origin {:kind :resume} :usage {:requests 1}}} :ok)
        (should= 3 (:cycles @record))
        (should= 3 (get-in (json/parse-string (:result (sut/list-tool {"session_key" "bridge"})) true)
                           [:children 0 :cycles]))
        (should= "Three moorings.\ncrew: scout model: parrot cycles: 3 tokens: 0 session: child"
                 (:prompt @delivered)))))

  (it "delivers the replacement's cumulative count under the original handle after resume"
    (let [old (atom {:id "old-child" :session "scout" :state :finished :outcome :interrupted
                     :cycles 3 :origin {:kind :subagent :parent "bridge"}})
          new (atom {:id "resume-2" :session "scout" :state :running
                     :observer-turn-id "old-child" :cycles 5 :origin {:kind :resume :source :weather}})
          delivered (atom nil)]
      (with-redefs [submit/submit! (fn [request] (reset! delivered request))
                    queue/all-turns (fn [] [@old @new])
                    queue/transition-turn! (fn [id _ attrs] (swap! (if (= id "old-child") old new) merge attrs))]
        (observer/on-turn-ended ((sut/observer-factory) ["bridge" "scout" "scout" "parrot"])
                                {:request-id "old-child" :content "Done"
                                 :result {:origin {:kind :resume} :usage {:requests 2}}} :ok))
      (should= 5 (:cycles @old))
      (should= :finished (:state @old))
      (should= :ok (:outcome @old))
      (should= true (clojure.string/includes? (:prompt @delivered) "cycles: 5"))))

  (it "lists a resumed child under its original handle with the replacement's live state and count"
    (with-redefs [bounds/session-store (constantly :store)
                  bounds/root (constantly "/harbor")
                    fs/instance (constantly (fs/mem-fs))
                  queue/all-turns (constantly [{:id "old-child" :session "scout" :state :finished
                                                :outcome :interrupted :resumed-by "resume-2" :cycles 3
                                                :origin {:kind :subagent :parent "bridge"}}
                                               {:id "resume-2" :session "scout" :state :running
                                                :observer-turn-id "old-child" :cycles 4
                                                :origin {:kind :resume :source :weather}}])
                  store/get-session (fn [_ _] {:crew "scout" :model "parrot"})]
      (should= [{:handle "old-child" :crew "scout" :model "parrot"
                 :state "running" :cycles 4}]
               (:children (json/parse-string (:result (sut/list-tool {"session_key" "bridge"})) true)))))

  (it "ignores an unrelated session's record when listing and completing a resumed child"
    (log/capture-logs
      (let [root "/test/isolated-child"
            delivered (atom [])
            observer ((sut/observer-factory) ["bridge" "Candid Tarn" "scout" "parrot"])]
        (nexus/-with-nexus {:root root :fs (fs/mem-fs)}
          (let [old (queue/enqueue! {:id "old" :session "Candid Tarn" :state :finished :outcome :interrupted
                                     :cycles 1 :origin {:kind :subagent :parent "bridge"}})
                new (queue/enqueue! {:id "new" :session "candid-tarn" :state :running :cycles 3
                                     :observer-turn-id (:id old) :origin {:kind :resume}
                                     :created-at "2026-12-09T10:00:00Z"})
                other (queue/enqueue! {:id "other" :session "other-tarn" :state :running :cycles 99
                                       :observer-turn-id (:id old) :origin {:kind :resume}
                                       :created-at "2026-12-09T10:01:00Z"})]
            (with-redefs [bounds/root (constantly root)
                          bounds/session-store (constantly :store)
                          store/get-session (fn [_ _] {:crew "scout" :model "parrot"})
                          submit/submit! (fn [request] (swap! delivered conj request))]
              (let [listed (json/parse-string (:result (sut/list-tool {"session_key" "bridge"})) true)]
                (should= 3 (get-in listed [:children 0 :cycles])))
              (observer/on-turn-ended observer {:request-id (:id old) :content "Three moorings."
                                                :result {:origin {:kind :resume} :usage {:requests 1}}} :ok)
              (should= 3 (:cycles (queue/read-held (:id old))))
              (should= :finished (:state (queue/read-held (:id new))))
              (should= other (queue/read-held (:id other)))
              (should= 1 (count @delivered))))))))

  (it "does not invent a count for a resumed child before its first cycle"
    (let [started (str (.minusSeconds (java.time.Instant/now) 90))]
      (with-redefs [bounds/session-store (constantly :store)
                    bounds/root (constantly "/harbor")
                    fs/instance (constantly (fs/mem-fs))
                    queue/all-turns (constantly [{:id "old-child" :session "scout" :state :finished
                                                  :outcome :interrupted :resumed-by "resume-2"
                                                  :finished-at started
                                                  :origin {:kind :subagent :parent "bridge"}}
                                                 {:id "resume-2" :session "scout" :state :running
                                                  :started-at started :observer-turn-id "old-child"
                                                  :origin {:kind :resume :source :weather}}])
                    store/get-session (fn [_ _] {:crew "scout" :model "parrot"})]
        (let [child (first (:children (json/parse-string (:result (sut/list-tool {"session_key" "bridge"})) true)))]
          (should= "old-child" (:handle child))
          (should= "running" (:state child))
          (should= false (contains? child :cycles))
          (should (<= 89000 (:elapsed child) 120000))))))

  (it "lists a weather-parked child as suspended"
    (with-redefs [bounds/session-store (constantly :store)
                  bounds/root (constantly "/harbor")
                    fs/instance (constantly (fs/mem-fs))
                  queue/all-turns (constantly [{:id "one" :session "scout" :state :suspended
                                                :origin {:kind :subagent :parent "bridge"}}])
                  store/get-session (fn [_ _] {:crew "scout" :model "parrot"})]
      (should= "suspended" (get-in (json/parse-string (:result (sut/list-tool {"session_key" "bridge"})) true)
                                   [:children 0 :state]))))

  (it "keeps the interrupted original closed when a resumed child parks again"
    (let [changes (atom [])]
      (with-redefs [queue/all-turns (constantly [])
                    queue/transition-turn! (fn [id _ attrs] (swap! changes conj [id attrs]) true)]
        (observer/on-turn-ended ((sut/observer-factory) ["bridge" "child" "scout" "parrot"])
                                {:request-id "old-child"
                                 :result {:origin {:kind :resume} :stopReason "suspended"
                                          :usage {:requests 1}}} :ok))
      (should= [] @changes)))

  (it "does not deliver a result or log completion when the child parks for weather"
    (let [delivered (atom [])
          changes   (atom [])
          factory   (sut/observer-factory)]
      (with-redefs [submit/submit! (fn [request] (swap! delivered conj request))
                    queue/transition-turn! (fn [id _ attrs] (swap! changes conj [id attrs]) true)]
        (observer/on-turn-ended (factory ["bridge" "child" "scout" "parrot"])
                                {:request-id "turn-1" :result {:stopReason "suspended"
                                                                 :ended-by :provider-unavailable
                                                                 :unavailable? true}} {:kind :error :reason "weather"}))
      (should= [] @delivered)
      (should= [["turn-1" {:state :suspended}]] @changes)))

  (it "keeps the child suspended when shutdown reports a suspended outcome"
    (let [changes (atom [])]
      (with-redefs [queue/transition-turn! (fn [id _ attrs] (swap! changes conj [id attrs]) false)]
        (observer/on-turn-ended ((sut/observer-factory) ["bridge" "child" "scout" "parrot"])
                                {:request-id "turn-1" :result {:ended-by :suspended}} :suspended))
      (should= [["turn-1" {:state :suspended}]] @changes)))

  (it "reports elapsed-so-far and no false cycle count for a running child"
    (let [started (str (.minusSeconds (java.time.Instant/now) 90))]
      (with-redefs [bounds/session-store (constantly :store)
                    bounds/root (constantly "/harbor")
                    fs/instance (constantly (fs/mem-fs))
                    queue/all-turns (constantly [{:id "one" :session "scout" :state :running
                                                  :started-at started
                                                  :origin {:kind :subagent :parent "bridge"}}])
                    store/get-session (fn [_ _] {:crew "scout" :model "parrot"})]
        (let [child (get-in (json/parse-string (:result (sut/list-tool {"session_key" "bridge"})) true)
                            [:children 0])]
          (should= "running" (:state child))
          (should= false (contains? child :cycles))
          (should (<= 89000 (:elapsed child) 120000))))))

  (it "lists only children owned by bridge with the effective model before their turn runs"
    (with-redefs [bounds/session-store (constantly :store)
                  bounds/root (constantly "/harbor")
                    fs/instance (constantly (fs/mem-fs))
                  queue/all-turns (constantly [{:id "one" :session "scout" :state :queued
                                                :origin {:kind :subagent :parent "bridge"}
                                                :observers [[:subagent "bridge" "scout" "main" "grover"]]}
                                               {:id "other" :session "other" :state :queued
                                                :origin {:kind :subagent :parent "someone-else"}}])
                  store/get-session (fn [_ _] {:crew "main"})]
      (should= [{:handle "one" :crew "main" :model "grover" :state "queued" :cycles 0}]
               (:children (json/parse-string (:result (sut/list-tool {"session_key" "bridge"})) true)))))

  (it "cancels only a running child owned by the parent"
    (let [cancelled (atom [])]
      (with-redefs [bounds/session-store (constantly :store)
                    bounds/root (constantly "/harbor")
                    fs/instance (constantly (fs/mem-fs))
                    queue/all-turns (constantly [{:id "other" :session "other" :state :running
                                                  :origin {:kind :subagent :parent "elsewhere"}}
                                                 {:id "one" :session "scout" :state :running
                                                  :origin {:kind :subagent :parent "bridge"}}])
                    cancellation/cancel! (fn [session] (swap! cancelled conj session))]
        (should (:isError (sut/cancel-tool {"session_key" "bridge" "handle" "other"})))
        (should= [] @cancelled)
        (sut/cancel-tool {"session_key" "bridge" "handle" "one"})
        (should= ["scout"] @cancelled))))

  (it "cancels the queued replacement as well as the original child with one delivery"
    (let [old (atom {:id "old-child" :session "scout" :state :finished :outcome :interrupted
                     :resumed-by "resume-2" :origin {:kind :subagent :parent "bridge"}})
          replacement (atom {:id "resume-2" :session "scout" :state :queued
                             :observer-turn-id "old-child" :origin {:kind :resume}})
          delivered (atom [])]
      (with-redefs [bounds/session-store (constantly :store)
                    bounds/root (constantly "/harbor")
                    fs/instance (constantly (fs/mem-fs))
                    queue/all-turns (fn [] [@old @replacement])
                    queue/transition-turn! (fn [id _ attrs]
                                             (swap! (if (= id "old-child") old replacement) merge attrs))
                    store/get-session (fn [_ _] {:crew "scout" :model "parrot"})
                    submit/submit! (fn [request] (swap! delivered conj request))]
        (should= {:result "Child cancelled."}
                 (sut/cancel-tool {"session_key" "bridge" "handle" "old-child"}))
        (should= :cancelled (:outcome @old))
        (should= :finished (:state @replacement))
        (should= :cancelled (:outcome @replacement))
        (should= "cancelled" (get-in (json/parse-string (:result (sut/list-tool {"session_key" "bridge"})) true)
                                     [:children 0 :state]))
        (should= 1 (count @delivered)))))

  (it "clears a suspended replacement marker and closes both records"
    (let [old (atom {:id "old-child" :session "scout" :state :finished :outcome :interrupted
                     :origin {:kind :subagent :parent "bridge"}})
          replacement (atom {:id "resume-2" :session "scout" :state :suspended
                             :observer-turn-id "old-child" :origin {:kind :resume}})
          cleared (atom []) delivered (atom [])]
      (with-redefs [bounds/session-store (constantly :store)
                    bounds/root (constantly "/harbor")
                    fs/instance (constantly (fs/mem-fs))
                    queue/all-turns (fn [] [@old @replacement])
                    queue/transition-turn! (fn [id _ attrs]
                                             (swap! (if (= id "old-child") old replacement) merge attrs))
                    store/clear-turn-marker! (fn [_ session] (swap! cleared conj session))
                    store/get-session (fn [_ _] {:crew "scout" :model "parrot"})
                    submit/submit! (fn [request] (swap! delivered conj request))]
        (should= {:result "Child cancelled."}
                 (sut/cancel-tool {"session_key" "bridge" "handle" "old-child"}))
        (should= :cancelled (:outcome @old))
        (should= :finished (:state @replacement))
        (should= :cancelled (:outcome @replacement))
        (should= ["scout"] @cleared)
        (should= 1 (count @delivered)))))

  (it "signals a replacement already claimed before cancellation"
    (let [fs* (fs/mem-fs) root "/test/cancel-cas"
          delivered (atom []) signals (atom [])]
      (nexus/-with-nexus {:root root :fs fs*}
        (let [turns (turn-store/file-store fs* root)]
          (turn-store/submit! turns {:id "old" :session "scout" :state :finished :outcome :interrupted
                                     :resumed-by "new" :origin {:kind :subagent :parent "bridge"}})
          (turn-store/submit! turns {:id "new" :session "scout" :state :queued
                                     :observer-turn-id "old" :origin {:kind :resume}})
          (should= :running (:state (turn-store/claim! turns "new")))
          (with-redefs [bounds/root (constantly root)
                        bounds/session-store (constantly :store)
                        store/get-session (fn [_ _] {:crew "scout" :model "parrot"})
                        submit/submit! (fn [request] (swap! delivered conj request))
                        cancellation/cancel! (fn [session] (swap! signals conj session))]
            (should= {:result "Child cancellation requested."}
                     (sut/cancel-tool {"session_key" "bridge" "handle" "old"}))
            (should= ["scout"] @signals)
            (should= [] @delivered)
            (observer/on-turn-ended ((sut/observer-factory) ["bridge" "scout" "scout" "parrot"])
                                    {:request-id "old" :result {:origin {:kind :resume}
                                     :ended-by :cancelled :usage {:requests 1}}} :ok)
            (should= :finished (:state (turn-store/read-turn turns "new")))
            (should= :cancelled (:outcome (turn-store/read-turn turns "new")))
            (should= 1 (count @delivered)))))))

  (it "delivers once when cancellation wins the replacement before closing its original"
    (let [fs* (fs/mem-fs) root "/test/cancel-observer" paused (promise) resume (promise)
          delivered (atom [])]
      (nexus/-with-nexus {:root root :fs fs*}
        (let [turns (turn-store/file-store fs* root)]
          (turn-store/submit! turns {:id "old" :session "scout" :state :finished :outcome :interrupted
                                     :resumed-by "new" :origin {:kind :subagent :parent "bridge"}})
          (turn-store/submit! turns {:id "new" :session "scout" :state :queued
                                     :observer-turn-id "old" :origin {:kind :resume}})
          (with-redefs [bounds/root (constantly root)
                        bounds/session-store (constantly :store)
                        store/get-session (fn [_ _] {:crew "scout" :model "parrot"})
                        submit/submit! (fn [request] (swap! delivered conj request))
                        queue/transition-turn! (let [real queue/transition-turn!]
                                                 (fn [id from attrs]
                                                   (when (and (= id "old") (= :cancelled (:outcome attrs)))
                                                     (deliver paused true)
                                                     @resume)
                                                   (real id from attrs)))]
            (let [cancel (future (sut/cancel-tool {"session_key" "bridge" "handle" "old"}))]
              (should= true (deref paused 3000 false))
              (let [ending (future (observer/on-turn-ended
                                     ((sut/observer-factory) ["bridge" "scout" "scout" "parrot"])
                                     {:request-id "old" :content "wrong success"
                                      :result {:origin {:kind :resume} :usage {:requests 1}}} :ok))]
                (deliver resume true)
                (should= {:result "Child cancelled."} (deref cancel 3000 nil))
                (should= nil (deref ending 3000 :timed-out)))
              (should= :cancelled (:outcome (turn-store/read-turn turns "old")))
              (should= 1 (count @delivered))))))))

  (it "cancelling a running replacement finishes its record only after its turn ends"
    (let [fs* (fs/mem-fs) root "/test/running-cancel" delivered (atom []) signals (atom [])]
      (nexus/-with-nexus {:root root :fs fs*}
        (let [turns (turn-store/file-store fs* root)]
          (turn-store/submit! turns {:id "old" :session "scout" :state :finished :outcome :interrupted
                                     :resumed-by "new" :origin {:kind :subagent :parent "bridge"}})
          (turn-store/submit! turns {:id "new" :session "scout" :state :running
                                     :observer-turn-id "old" :origin {:kind :resume}})
          (with-redefs [bounds/root (constantly root)
                        bounds/session-store (constantly :store)
                        store/get-session (fn [_ _] {:crew "scout" :model "parrot"})
                        submit/submit! (fn [request] (swap! delivered conj request))
                        cancellation/cancel! (fn [session] (swap! signals conj session))]
            (should= {:result "Child cancellation requested."}
                     (sut/cancel-tool {"session_key" "bridge" "handle" "old"}))
            (should= :running (:state (turn-store/read-turn turns "new")))
            (observer/on-turn-ended ((sut/observer-factory) ["bridge" "scout" "scout" "parrot"])
                                    {:request-id "old" :result {:origin {:kind :resume}
                                     :ended-by :cancelled :usage {:requests 1}}} :ok)
            (should= ["scout"] @signals)
            (should= :cancelled (:outcome (turn-store/read-turn turns "old")))
            (should= :finished (:state (turn-store/read-turn turns "new")))
            (should= :cancelled (:outcome (turn-store/read-turn turns "new")))
            (should= 1 (count @delivered)))))))

  (it "does not deliver twice after an already cancelled child ends"
    (let [old (atom {:id "old" :state :finished :outcome :cancelled}) delivered (atom [])]
      (with-redefs [queue/all-turns (fn [] [@old])
                    queue/transition-turn! (fn [id from attrs]
                                             (when (from @old) (swap! old merge attrs)))
                    submit/submit! (fn [request] (swap! delivered conj request))]
        (observer/on-turn-ended ((sut/observer-factory) ["bridge" "scout" "scout" "parrot"])
                                {:request-id "old" :result {:usage {:requests 1}}} :ok)
        (should= :cancelled (:outcome @old))
        (should= [] @delivered))))

  (it "uses the newest active resume even when records arrive out of order"
    (with-redefs [bounds/session-store (constantly :store)
                  bounds/root (constantly "/harbor")
                    fs/instance (constantly (fs/mem-fs))
                  queue/all-turns (constantly [{:id "old-child" :session "scout" :state :finished
                                                :outcome :interrupted :origin {:kind :subagent :parent "bridge"}}
                                               {:id "resume-2" :session "scout" :state :running
                                                :created-at "2026-12-09T10:01:00Z"
                                                :observer-turn-id "old-child" :origin {:kind :resume}}
                                               {:id "resume-1" :session "scout" :state :suspended
                                                :created-at "2026-12-09T10:00:00Z"
                                                :observer-turn-id "old-child" :origin {:kind :resume}}])
                  store/get-session (fn [_ _] {:crew "scout" :model "parrot"})]
      (should= "running" (get-in (json/parse-string (:result (sut/list-tool {"session_key" "bridge"})) true)
                                  [:children 0 :state]))))

  (it "does not relapse a completed child to an earlier parked resume"
    (with-redefs [bounds/session-store (constantly :store)
                  bounds/root (constantly "/harbor")
                    fs/instance (constantly (fs/mem-fs))
                  queue/all-turns (constantly [{:id "old-child" :session "scout" :state :finished
                                                :outcome :ok :resumed-by "resume-1" :cycles 5
                                                :origin {:kind :subagent :parent "bridge"}}
                                               {:id "resume-1" :session "scout" :state :suspended
                                                :observer-turn-id "old-child" :cycles 4
                                                :origin {:kind :resume}}
                                               {:id "resume-2" :session "scout" :state :finished
                                                :observer-turn-id "old-child" :origin {:kind :resume}}])
                  store/get-session (fn [_ _] {:crew "scout" :model "parrot"})]
      (should= "done" (get-in (json/parse-string (:result (sut/list-tool {"session_key" "bridge"})) true)
                               [:children 0 :state]))))

  (it "cancels a suspended scout, clears its marker, and delivers cancellation to bridge"
    (let [changes (atom [])
          markers (atom [])
          delivered (atom [])]
      (with-redefs [bounds/session-store (constantly :store)
                    bounds/root (constantly "/harbor")
                    fs/instance (constantly (fs/mem-fs))
                    queue/all-turns (constantly [{:id "one" :session "scout" :state :suspended
                                                  :origin {:kind :subagent :parent "bridge"}}])
                    queue/transition-turn! (fn [id _ attrs] (swap! changes conj [id attrs]) true)
                    store/clear-turn-marker! (fn [_ session] (swap! markers conj session))
                    store/get-session (fn [_ _] {:crew "scout" :model "parrot"})
                    submit/submit! (fn [request] (swap! delivered conj request))]
        (should= {:result "Child cancelled."} (sut/cancel-tool {"session_key" "bridge" "handle" "one"})))
      (should= [["one" {:state :finished :outcome :cancelled}]] @changes)
      (should= ["scout"] @markers)
      (should= 1 (count @delivered))
      (should= "Child cancelled." (first (clojure.string/split-lines (:prompt (first @delivered)))))))

  (it "does not call a wake hook while the child releases its leases"
    (let [wakes (atom 0)]
      (pool/set-wake-hook! #(swap! wakes inc))
      (try
        (binding [pool/*defer-wake* true]
          (pool/release-all! []))
        (should= 0 @wakes)
        (pool/release-all! [])
        (should= 1 @wakes)
        (finally (pool/set-wake-hook! nil)))))
  )

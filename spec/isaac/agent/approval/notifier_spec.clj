(ns isaac.agent.approval.notifier-spec
  (:require
    [isaac.agent.approval.notifier :as sut]
    [isaac.agent.approval.source :as source]
    [isaac.agent.comm.delivery.queue :as queue]
    [isaac.agent.comm.delivery.worker :as delivery]
    [isaac.agent.comm.protocol :as comm]
    [isaac.agent.comm.registry :as comm-registry]
    [isaac.agent.session.store.sidecar :as sidecar]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.spec-helper :as helper]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.foundation.nexus :as nexus]
    [isaac.foundation.scheduler.runtime :as scheduler]
    [speclj.core :refer [around describe it should= should-not-contain]])
  (:import (java.util.concurrent CountDownLatch)))

(def ^:dynamic *sources* {})

(defn- source-for [poll!]
  (reify source/ApprovalSource
    (pending [_] (poll!))
    (approve [_ _ _] (throw (AssertionError. "notification must not approve")))
    (deny [_ _] (throw (AssertionError. "notification must not deny")))))

(defn lamp [] (source-for (get *sources* :lamp)))
(defn bell [] (source-for (get *sources* :bell)))

(deftype RecordingComm [send-record])

(extend RecordingComm comm/Comm
  (merge comm/defaults {:send! (fn [this record] ((.-send-record this) record))}))

(defn- module-index [& ids]
  {:fixture {:manifest {:isaac.agent/approval-sources
                        (into {} (map (fn [id] [id {:factory (symbol "isaac.agent.approval.notifier-spec" (name id))}])) ids)}}})

(defn- config [& ids]
  {:approvals {:notify {:comm "courier" :courier/target "ada"}}
   :module-index (apply module-index ids)})

(defn- poll! [notifier cfg]
  (doseq [done (sut/tick! notifier cfg)]
    (should= :done (deref done 2000 :timed-out))))

(defn- source-events []
  (->> @log/captured-logs
       (filter #(= "approval" (namespace (:event %))))
       (mapv #(select-keys % [:event :source]))))

(defn- wait-uninterruptibly! [^CountDownLatch latch]
  (when (= :interrupted (try (.await latch) (catch InterruptedException _ :interrupted)))
    (recur latch)))

(describe "approval notifications"
  (helper/with-captured-logs)
  #_{:clj-kondo/ignore [:invalid-arity]}
  (around [it]
    (nexus/-with-nexus {:root "/ship" :fs (fs/mem-fs)} (it)))

  (it "does not call sources without a comm in the settings"
    (let [calls (atom 0)]
      (binding [*sources* {:lamp #(swap! calls inc)}]
        (doseq [settings [nil {:notify {}} {:notify {:courier/target "ada"}}]]
          (poll! (sut/create) (assoc (config :lamp) :approvals settings))))
      (should= 0 @calls)
      (should= [] (queue/list-pending))))

  (it "queues an old source's summary once and copies comm-specific options unchanged"
    (binding [*sources* {:lamp #(vector {:id "same" :summary "Bring the binnacle" :proof "not for delivery"})}]
      (let [notifier (sut/create)
            cfg      (assoc-in (config :lamp) [:approvals :notify :courier/options] {:card ["plain" :urgent]})]
        (poll! notifier cfg)
        (poll! notifier cfg)
        (should= [{:comm :courier :courier/target "ada" :courier/options {:card ["plain" :urgent]}
                   :content "Bring the binnacle" :origin {:kind :approval}}]
                 (mapv #(dissoc % :id :attempts :created-at) (queue/list-pending))))))

  (it "sends after quiet clears and tracks identical ids independently per source"
    (let [quiet?   (atom true)
          notifier (sut/create)
          cfg      (config :lamp :bell)]
      (binding [*sources* {:lamp #(vector {:id "same" :summary "Bell or lamp?" :message "Light the lamp"
                                         :link "https://example.test/lamp" :quiet @quiet?})
                           :bell #(vector {:id "same" :summary "Ring the bell"})}]
        (poll! notifier cfg)
        (should= ["Ring the bell"] (mapv :content (queue/list-pending)))
        (reset! quiet? false)
        (poll! notifier cfg)
        (should= ["Light the lamp https://example.test/lamp" "Ring the bell"]
                 (sort (map :content (queue/list-pending)))))))

  (it "keeps polling healthy sources and logs only failures and recoveries, without source data"
    (let [down?    (atom true)
          notifier (sut/create)
          cfg      (config :lamp :bell)]
      (binding [*sources* {:lamp #(when @down? (lazy-seq (throw (ex-info "secret proof" {:link "secret link"}))))
                           :bell #(vector {:id "b" :summary "secret words"})}]
        (poll! notifier cfg)
        (poll! notifier cfg)
        (should= ["secret words"] (mapv :content (queue/list-pending)))
        (reset! down? false)
        (poll! notifier cfg)
        (poll! notifier cfg)
        (reset! down? true)
        (poll! notifier cfg)
        (should= [{:event :approval/source-failed :source "lamp"}
                  {:event :approval/source-recovered :source "lamp"}
                  {:event :approval/source-failed :source "lamp"}]
                 (source-events))
        (should-not-contain "secret" (pr-str @log/captured-logs)))))

  (it "does not let a hanging source delay a peer or pile up more polls"
    (let [entered  (promise)
          release  (CountDownLatch. 1)
          clock    (atom 0)
          calls    (atom 0)
          notifier (sut/create {:now-ms #(deref clock) :timeout-ms 100})
          cfg      (config :lamp :bell)]
      (binding [*sources* {:bell #(do (swap! calls inc) (deliver entered true) (wait-uninterruptibly! release)
                                      [{:id "slow" :summary "Too late"}])
                           :lamp #(vector {:id "fast" :summary "Fast response"})}]
        (let [running (sut/tick! notifier cfg)]
          (try
            (should= true (deref entered 1000 :never-entered))
            (helper/await-condition #(= ["Fast response"] (mapv :content (queue/list-pending))))
            (should= ["Fast response"] (mapv :content (queue/list-pending)))
            (reset! clock 5000)
            (poll! notifier cfg)
            (poll! notifier cfg)
            (should= 1 @calls)
            (should= [{:event :approval/source-failed :source "bell"}] (source-events))
            (finally (.countDown release)))
          (doseq [done running] (should= :done (deref done 2000 :timed-out)))
          (should= ["Fast response"] (mapv :content (queue/list-pending)))))))

  (it "lets the delivery worker refuse the recipient using the configured slot's allow list"
    (binding [*sources* {:lamp #(vector {:id "a" :summary "Keep this private"})}]
      (let [cfg   (assoc (config :lamp) :comms {"courier" {:comm/allow-to ["tess"]}})
            calls (atom 0)]
        (loader/set-snapshot! cfg "approval delivery spec")
        (poll! (sut/create) cfg)
        (let [id (:id (first (queue/list-pending)))]
          (with-redefs [comm-registry/comm-for (fn [_] (swap! calls inc))]
            (delivery/tick! {}))
          (should= 0 @calls)
          (should= [] (queue/list-pending))
          (should= "Keep this private" (:content (queue/read-failed id)))
          (should-not-contain "Keep this private" (pr-str @log/captured-logs))))))

  (it "never logs the approval text even when a comm logs and returns a sensitive error"
    (binding [*sources* {:lamp #(vector {:id "a" :summary "secret words" :link "https://secret.example/link"})}
              comm-registry/*registry* (atom (comm-registry/fresh-registry))]
      (let [cfg (config :lamp)]
        (poll! (sut/create) cfg)
        (comm-registry/register-instance! "courier"
          (->RecordingComm (fn [record]
                             (log/warn :fixture/send-failed :record record)
                             {:ok false :transient? false :error (:content record)})))
        (let [id (:id (first (queue/list-pending)))]
          (delivery/tick! {})
          (should= "secret words https://secret.example/link" (:content (queue/read-failed id)))
          (should-not-contain "secret" (pr-str @log/captured-logs))))))

  (it "does not copy an approval delivery into an agent's comm transcript"
    (binding [*sources* {:lamp #(vector {:id "a" :summary "Approve the lamp" :link "https://example.test/lamp"})}
              comm-registry/*registry* (atom (comm-registry/fresh-registry))]
      (let [sessions (sidecar/create-store "/ship")
            sent     (atom nil)]
        (store/open-session! sessions "ada-dm" {:crew "lookout"})
        (store/update-session! sessions "ada-dm" {:comms #{"courier:ada"}})
        (comm-registry/register-instance! "courier"
          (->RecordingComm (fn [record] (reset! sent (:content record)) {:ok true :target "ada"})))
        (poll! (sut/create) (config :lamp))
        (delivery/tick! {})
        (should= "Approve the lamp https://example.test/lamp" @sent)
        (should= [] (filter #(= "message" (:type %)) (store/get-transcript sessions "ada-dm"))))))

  (it "registers a five-second task and cancels it on stop"
    (let [sched (scheduler/create {})]
      (nexus/register! [:scheduler] sched)
      (let [handle (sut/start! {})]
        (try
          (should= [{:id :approvals/tick :trigger {:kind :interval :ms 5000}}]
                   (mapv #(select-keys % [:id :trigger]) (scheduler/list-tasks sched)))
          (finally (sut/stop! handle) (scheduler/shutdown! sched)))
        (should= [] (scheduler/list-tasks sched)))))
  )

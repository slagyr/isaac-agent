(ns isaac.agent.drive.turn-compaction-spec
  (:require
    [isaac.agent.attention :as attention]
    [isaac.agent.comm.protocol :as comm]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]
    [isaac.agent.drive.request :as turn-request]
    [isaac.agent.drive.tools-config :as tools-config]
    [isaac.agent.drive.turn-compaction :as sut]
    [isaac.agent.session.store.memory :as memory-store]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.llm.api.protocol :as api]
    [isaac.agent.session.compaction :as compaction]
    [isaac.foundation.logger :as log]
    [isaac.foundation.marigold :as marigold]
    [speclj.core :refer [around describe it should should= should-not should-not-be-nil]]))

(deftype StoppingProvider [name cfg]
  api/Api
  (chat [_ _] nil)
  (chat-stream [_ _ _] nil)
  (followup-messages [_ _ _ _ _] nil)
  (config [_] cfg)
  (display-name [_] name)
  (format-tools [_ tools] tools)
  (build-prompt [_ opts] opts))

(describe "perform-compaction!"
  (it "stops once the attempt limit is exceeded and does not compact"
    (let [provider (->StoppingProvider marigold/starcore {:api marigold/sky-api})]
      (with-redefs [compaction/compact! (fn [& _] (throw (ex-info "should not compact" {})))]
        (log/capture-logs
          (sut/perform-compaction! "attempt-limit" 4 1200 {:context-window 1000
                                                           :model "test-model"
                                                           :provider provider
                                                           :soul "You are Isaac."})
          (let [entry (first (filter #(= :session/compaction-stopped (:event %)) @log/captured-logs))]
            (should-not-be-nil entry)
            (should= :max-attempts (:reason entry))
            (should= 4 (:attempt entry))))))))

(describe "a blocked session's next try"
  (it "waits five minutes after the block, then twice as long after each further failure, up to an hour"
    (let [due? (fn [failures minutes]
                 (sut/recovery-due? {:block {:reason :compaction-failed :at "2026-10-01T10:00:00Z"}
                                     :compaction {:consecutive-failures failures}}
                                    (.plusSeconds (java.time.Instant/parse "2026-10-01T10:00:00Z") (* 60 minutes))))]
      (doseq [[failures minutes] [[3 5] [4 10] [5 20] [6 40] [7 60] [40 60]]]
        (should= [failures false true] [failures (due? failures (dec minutes)) (due? failures minutes)]))))
  (it "does not come when the block doesn't say when it began, or there is none"
    (let [now (java.time.Instant/parse "2026-10-01T10:00:00Z")]
      (should= false (sut/recovery-due? {:block {:reason :compaction-failed}} now))
      (should= false (sut/recovery-due? {:block {:reason :compaction-failed :at "yesterday"}} now))
      (should= false (sut/recovery-due? {} now))))
  (it "asks for attention at the block, not again when the try fails, and starts the wait over"
    (nexus/-with-nexus {:fs (fs/mem-fs)}
      (let [provider (->StoppingProvider marigold/starcore {:api marigold/sky-api})
            ss       (memory-store/create-store)
            notices  (atom 0)
            fail!    #(sut/perform-compaction! "keel" 1 800 {:session-store ss :context-window 1000
                                                             :model "test-model" :provider provider})]
        (log/capture-logs
          (store/open-session! ss "keel" {:crew "main"})
          (store/update-session! ss "keel" {:compaction {:consecutive-failures 2}})
          (with-redefs [compaction/compact! (fn [& _] {:error :rate-limited})
                        attention/maybe-notify-conversation-blocked! (fn [& _] (swap! notices inc))]
            (fail!)
            (should= 1 @notices)
            (store/update-session! ss "keel" {:block {:reason :compaction-failed :at "2026-10-01T10:00:00Z"}})
            (fail!)
            (should= 1 @notices)
            (should= 4 (get-in (store/get-session ss "keel") [:compaction :consecutive-failures]))
            (should-not (= "2026-10-01T10:00:00Z" (get-in (store/get-session ss "keel") [:block :at])))
            (should= 1 (count (filter #(= :session/compaction-stopped (:event %)) @log/captured-logs)))))))))

(deftype ThrowingBulletinComm [kind])

(extend ThrowingBulletinComm
  comm/Comm
  (merge comm/defaults
         {:on-bulletin (fn [ch _ bulletin]
                         (when (= (.-kind ch) (:kind bulletin))
                           (throw (IllegalStateException. "secret-token-123"))))}))

(defn- assert-bulletin-warning [kind session-key]
  (let [warnings (filter #(= :comm/bulletin-failed (:event %)) @log/captured-logs)
        entry (first warnings)]
    (should= 1 (count warnings))
    (should= :warn (:level entry))
    (should= session-key (:session entry))
    (should= kind (:kind entry))
    (should= "java.lang.IllegalStateException" (:ex-class entry))
    (should-not (contains? entry :error))
    (should-not (contains? entry :root-error))
    (should-not (re-find #"secret-token-123" (pr-str entry)))))

(describe "advisory compaction bulletins"
  (around [example]
    (nexus/-with-nexus {:fs (fs/mem-fs)} (example)))
  (it "keeps compacting when its start notice cannot be delivered"
    (let [called (atom 0)
          result (atom nil)
          ss (memory-store/create-store)
          provider (->StoppingProvider marigold/starcore {:api marigold/sky-api})]
      (log/capture-logs (store/open-session! ss "start-lost" {:crew "main"}))
      (with-redefs [compaction/compact! (fn [& _] (swap! called inc) {:error :rate-limited})]
        (log/capture-logs
          (reset! result (sut/perform-compaction! "start-lost" 1 800
                       {:comm (->ThrowingBulletinComm :compaction/start)
                        :session-store ss :context-window 1000 :model "test-model" :provider provider}))
          (should= 1 @called)
          (should= :rate-limited (:error @result))
          (assert-bulletin-warning :compaction/start "start-lost")))))

  (it "returns the real compaction failure when its failure notice cannot be delivered"
    (let [provider (->StoppingProvider marigold/starcore {:api marigold/sky-api})
          ss (memory-store/create-store)]
      (log/capture-logs (store/open-session! ss "failure-lost" {:crew "main"}))
      (with-redefs [compaction/compact! (fn [& _] {:error :rate-limited})]
        (log/capture-logs
          (let [result (sut/perform-compaction! "failure-lost" 1 800
                         {:comm (->ThrowingBulletinComm :compaction/failure)
                          :session-store ss :context-window 1000
                          :model "test-model" :provider provider})]
            (should= :rate-limited (:error result))
            (should= 1 (get-in (store/get-session ss "failure-lost")
                               [:compaction :consecutive-failures]))
            (assert-bulletin-warning :compaction/failure "failure-lost"))))))

  (it "keeps a successful splice when its success notice cannot be delivered"
    (let [provider (->StoppingProvider marigold/starcore {:api marigold/sky-api})
          ss (memory-store/create-store)]
      (log/capture-logs (store/open-session! ss "success-lost" {:crew "main"}))
      (with-redefs [compaction/compact! (fn [& _] {:summary "Saved"})
                    compaction/estimate-prompt-tokens (fn [& _] 400)]
        (log/capture-logs
          (sut/perform-compaction! "success-lost" 1 800
                {:comm (->ThrowingBulletinComm :compaction/success)
                 :session-store ss :context-window 1000
                 :model "test-model" :provider provider})
          (should= 0 (get-in (store/get-session ss "success-lost")
                             [:compaction :consecutive-failures]))
          (should (some #(= :session/compaction-completed (:event %)) @log/captured-logs))
          (assert-bulletin-warning :compaction/success "success-lost")))))
)

(describe "a request rebuilt after compaction"
  (it "still says that someone awaits the turn"
    (let [seen (atom nil)]
      (with-redefs [store/active-transcript       (fn [_ _] [])
                    tools-config/active-tools     (fn [_ _ _] [])
                    turn-request/build-chat-request (fn [_ opts] (reset! seen opts))]
        (#'sut/rebuild-chat-request "crows-nest" {:session-store :store :charge {:observers [:lookout]}})
        (should= true (:awaited? @seen))
        (#'sut/rebuild-chat-request "crows-nest" {:session-store :store :charge {}})
        (should= false (:awaited? @seen))))))

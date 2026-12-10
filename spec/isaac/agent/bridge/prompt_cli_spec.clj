(ns isaac.agent.bridge.prompt-cli-spec
  (:require
    [clojure.string :as str]
    [isaac.agent.config.runtime :as runtime]
    [isaac.agent.bridge.core :as bridge]
    [isaac.agent.bridge.prompt-cli :as sut]
    [isaac.agent.charge :as charge]
    [isaac.agent.comm.protocol :as comm]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.marigold :as marigold]
    [isaac.agent.session.context :as session-ctx]
    [isaac.agent.session.spec-helper :as helper]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.tool.builtin :as builtin]
    [isaac.agent.resource-pool :as pool]
    [isaac.agent.turn.queue :as queue]
    [speclj.core :refer :all]))

(def crew-name marigold/captain)
(def crew-soul (:soul (marigold/crew-cfg crew-name)))

(def base-opts
  {:root "/test/prompt"})

;; A complete cfg with both crews (atticus + ketch) so tests that exercise
;; --session / --crew dispatch against both can share one stub. Loader stubs
;; in the run describe return this; the missing-config test resets the atom
;; to a missing-config result.
(def synthetic-config
  {:defaults {:frequencies {:crew crew-name}}
   :crew   {crew-name {:name crew-name :soul crew-soul :model "grover"}
            "ketch"   {:name "ketch" :soul "You are a pirate." :model "grover2"}}
   :models {"grover"  {:alias "grover"  :model "echo"     :provider "grover" :context-window 32768}
            "grover2" {:alias "grover2" :model "echo-alt" :provider "grover" :context-window 16384}}})

(def loader-stub (atom {:config synthetic-config}))

(defn- fake-dispatch! [text]
  (fn [charge]
    (comm/on-chatter (:comm charge) (:session-key charge) nil text)
    {}))

(defn- fake-charge [request]
  (let [cfg       (:config request)
        crew-id   (or (:crew request) crew-name)
        crew-cfg  (get-in cfg [:crew crew-id])
        model-id  (:model crew-cfg)
        model-cfg (get-in cfg [:models model-id])]
    (merge request
           {:model (:model model-cfg)
            :soul  (:soul crew-cfg)})))

(describe "CLI Prompt"

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example] (helper/with-memory-store (example)))

  (describe "PromptComm"

    (it "renders compaction lifecycle and tool events to stderr while keeping response text separate"
      (let [collector   (#'sut/make-prompt-comm)
            channel     (:comm collector)
            err-writer  (java.io.StringWriter.)]
        (binding [*err* err-writer]
          (comm/on-bulletin channel "prompt-default" {:kind :compaction/start :total-tokens 95})
          (comm/on-tool-call channel "prompt-default" {:id "tc" :name "fs__grep" :arguments {:pattern "lettuce" :path "src"}})
          (comm/on-tool-result channel "prompt-default" {:id "tc" :name "fs__grep" :arguments {:pattern "lettuce" :path "src"}} "ok")
          (comm/on-bulletin channel "prompt-default" {:kind :compaction/success :tokens-saved 40})
          (comm/on-bulletin channel "prompt-default" {:kind :compaction/failure :error :llm-error :consecutive-failures 2})
          (comm/on-chatter channel "prompt-default" {:n 1} "here is the answer"))
        (should= "here is the answer" @(:text collector))
        (let [stderr (str err-writer)]
          (should (str/includes? stderr "🥬 compacting"))
          (should (str/includes? stderr "95"))
          (should (str/includes? stderr "🔍 fs__grep"))
          (should (str/includes? stderr "lettuce"))
          (should (str/includes? stderr "← fs__grep"))
          (should (str/includes? stderr "✨ compacted"))
          (should (str/includes? stderr "🥀 compaction failed"))
          (should (str/includes? stderr "llm-error"))
          (should-not (str/includes? stderr "🪦 compaction disabled"))))))

  (describe "tool-icon"

    (it "renders distinct icons for the known built-in tools"
      (should= "🔍" (@#'sut/tool-icon "fs__grep"))
      (should= "📖" (@#'sut/tool-icon "fs__read"))
      (should= "✏️" (@#'sut/tool-icon "fs__write"))
      (should= "✏️" (@#'sut/tool-icon "fs__edit"))
      (should= "⚙️" (@#'sut/tool-icon "exec__run"))
      (should= "🌐" (@#'sut/tool-icon "web__fetch"))
      (should= "💾" (@#'sut/tool-icon "memory__write"))
      (should= "🧰" (@#'sut/tool-icon "unknown"))))

  (describe "run"

    (before (reset! loader-stub {:config synthetic-config}))
    (redefs-around [loader/load-config!        (fn [& _] (:config @loader-stub))
                    loader/load-config-result  (fn [& _] @loader-stub)
                    runtime/install!           (fn [_] nil)
                    builtin/register-all!      (fn [] nil)
                    charge/build               fake-charge
                    session-ctx/create-with-resolved-behavior!
                    (fn [session-key opts]
                      (store/open-session! (:session-store opts)
                                           session-key
                                           (select-keys opts [:crew :tags :cwd :origin])))])

    (it "loads the root config when an embedded command receives a nil live config"
      (let [loaded (atom 0)]
        (with-redefs [loader/load-config! (fn [& _] (swap! loaded inc) synthetic-config)
                      bridge/dispatch! (fake-dispatch! "Hello")]
          (with-out-str (sut/run (assoc base-opts :message "Hi" :config nil))))
        (should= 1 @loaded)))

    (it "returns 1 and mentions 'required' when --message is missing"
      (let [output (with-out-str
                     (should= 1 (sut/run base-opts)))]
        (should (str/includes? output "required"))))

    (it "accepts a positional message through run-fn"
      (let [captured (atom nil)]
        (with-redefs [sut/run (fn [opts]
                                (reset! captured opts)
                                0)]
          (should= 0 (sut/run-fn (assoc base-opts :_raw-args ["Hello there"])))
          (should= "Hello there" (:message @captured)))))

    (it "fails clearly when no config exists"
      (reset! loader-stub {:missing-config? true
                           :errors          [{:key   "config"
                                              :value "no config found at /tmp/missing-config/.isaac/config/isaac.edn"}]})
      (let [err (java.io.StringWriter.)]
        (binding [*err* err]
          (with-out-str
            (should= 1 (sut/run {:home "/tmp/missing-config" :message "Hi"}))))
        (should (str/includes? (str err) "no config found"))
        (should (str/includes? (str err) "/tmp/missing-config/.isaac/config/isaac.edn"))))

    (it "does not wait for subagents from a previous prompt in the same session"
      (helper/create-session! "/test/prompt" "harbor" {:crew crew-name})
      (let [waited (atom false)]
        (with-redefs [bridge/dispatch! (fake-dispatch! "New answer")
                      queue/all-turns (fn [] [{:session "old-child" :origin {:parent "harbor"}
                                               :state :finished}])
                      isaac.agent.turn.worker/tick! (fn [] (reset! waited true))]
          (let [output (with-out-str (sut/run (assoc base-opts :message "New question" :session "harbor")))]
            (should-not @waited)
            (should (str/includes? output "New answer"))))))

    (it "prints the response text and returns 0"
      (with-redefs [bridge/dispatch! (fake-dispatch! "Test response")]
        (let [output (with-out-str
                       (should= 0 (sut/run (assoc base-opts :message "Hello"))))]
          (should (str/includes? output "Test response")))))

    (it "preserves the resolved module index threaded through CLI dispatch"
      (let [threaded-config (assoc synthetic-config :module-index {:isaac.episodes {}})
            captured        (atom nil)]
        (with-redefs [bridge/dispatch! (fn [charge]
                                         (reset! captured charge)
                                         (comm/on-chatter (:comm charge) (:session-key charge) nil "Ok")
                                         {})]
          (with-out-str
            (should= 0 (sut/run (assoc base-opts :config threaded-config :message "Hello")))))
        (should= (:module-index threaded-config) (get-in @captured [:config :module-index]))))

    (it "uses the default crew existing session"
      (helper/create-session! "/test/prompt" "harbor" {:crew crew-name})
      (let [used-key (atom nil)]
        (with-redefs [bridge/dispatch! (fn [charge]
                                         (reset! used-key (:session-key charge))
                                         (comm/on-chatter (:comm charge) (:session-key charge) nil "Hi")
                                         {})]
          (with-out-str (sut/run (assoc base-opts :message "Hi"))))
        (should= "harbor" @used-key)))

    (it "uses --session when provided"
      (helper/create-session! "/test/prompt" (str "agent:" crew-name ":cli:direct:user1"))
      (let [used-key (atom nil)]
        (with-redefs [bridge/dispatch! (fn [charge]
                                         (reset! used-key (:session-key charge))
                                         (comm/on-chatter (:comm charge) (:session-key charge) nil "Ok")
                                         {})]
           (with-out-str
             (sut/run (assoc base-opts :message "Next" :session (str "agent:" crew-name ":cli:direct:user1")))))
        (should= (str "agent:" crew-name ":cli:direct:user1") @used-key)))

    (it "uses the stored session crew when --session is provided without --crew"
      (helper/create-session! "/test/prompt" (str "agent:" crew-name ":cli:direct:user1") {:crew "ketch"})
      (let [captured (atom nil)]
        (with-redefs [bridge/dispatch! (fn [charge]
                                         (reset! captured charge)
                                         (comm/on-chatter (:comm charge) (str "agent:" crew-name ":cli:direct:user1") nil "Ok")
                                         {})]
          (with-out-str
            (sut/run {:root "/test/prompt"
                      :message   "Next"
                      :session   (str "agent:" crew-name ":cli:direct:user1")})))
        (should= "echo-alt" (:model @captured))
        (should= "You are a pirate." (:soul @captured))))

    (it "lets --with-crew override the stored session crew"
      (helper/create-session! "/test/prompt" (str "agent:" crew-name ":cli:direct:user1") {:crew "ketch"})
      (let [captured (atom nil)]
        (with-redefs [bridge/dispatch! (fn [charge]
                                         (reset! captured charge)
                                         (comm/on-chatter (:comm charge) (str "agent:" crew-name ":cli:direct:user1") nil "Ok")
                                         {})]
          (with-out-str
            (sut/run {:root        "/test/prompt"
                      :message     "Next"
                      :session     (str "agent:" crew-name ":cli:direct:user1")
                      :with-crew   crew-name})))
        (should= "echo" (:model @captured))
        (should= crew-soul (:soul @captured))))

    (it "selects an existing crew session with --crew"
      (helper/create-session! "/test/prompt" "ketch-session" {:crew "ketch"})
      (let [used-key (atom nil)]
        (with-redefs [bridge/dispatch! (fn [charge]
                                         (reset! used-key (:session-key charge))
                                         (comm/on-chatter (:comm charge) (:session-key charge) nil "Ok")
                                         {})]
          (with-out-str
            (sut/run (assoc base-opts :message "hello" :crew "ketch"))))
        (should= "ketch-session" @used-key)))

    (it "--create never with --crew and no match errors without opening a session"
      (let [err (java.io.StringWriter.)]
        (binding [*err* err]
          (with-out-str
            (should= 1 (sut/run (assoc base-opts :message "Hi" :crew "ketch" :create :never)))))
        (should (str/includes? (str err) "no session"))
        (should= [] (helper/list-sessions "/test/prompt"))))

    (it "--create always with --crew starts a fresh session and leaves the matching one untouched"
      (helper/create-session! "/test/prompt" "ketch-session" {:crew "ketch"})
      (let [used-key (atom nil)]
        (with-redefs [bridge/dispatch! (fn [charge]
                                         (reset! used-key (:session-key charge))
                                         (comm/on-chatter (:comm charge) (:session-key charge) nil "Ok")
                                         {})]
          (with-out-str
            (should= 0 (sut/run (assoc base-opts :message "Hi" :crew "ketch" :create :always)))))
        (should-not= "ketch-session" @used-key)
        (should= 2 (count (helper/list-sessions "/test/prompt")))))

    (it "--prefer oldest with --crew picks the oldest of multiple matching sessions"
      (helper/create-session! "/test/prompt" "older" {:crew "ketch" :updated-at "2026-04-10T10:00:00"})
      (helper/create-session! "/test/prompt" "recent" {:crew "ketch" :updated-at "2026-04-12T15:00:00"})
      (let [used-key (atom nil)]
        (with-redefs [bridge/dispatch! (fn [charge]
                                         (reset! used-key (:session-key charge))
                                         (comm/on-chatter (:comm charge) (:session-key charge) nil "Ok")
                                         {})]
          (with-out-str
            (sut/run (assoc base-opts :message "Status?" :crew "ketch" :prefer "oldest"))))
        (should= "older" @used-key)))

    (it "stores cwd on a newly created prompt session"
      (with-redefs [bridge/dispatch! (fake-dispatch! "Hello")]
        (with-out-str
          (sut/run (assoc base-opts :message "Hi")))
        (let [session (first (helper/list-sessions "/test/prompt"))]
          (should= (System/getProperty "user.dir") (:cwd session)))))

    (it "writes only crew when creating a fresh prompt session"
      (with-redefs [bridge/dispatch! (fake-dispatch! "Hello")]
        (with-out-str
          (sut/run (assoc base-opts :message "Hi" :session "fresh-prompt")))
        (let [session (helper/get-session "/test/prompt" "fresh-prompt")]
          (should= crew-name (:crew session))
          (should-not (contains? session :agent)))))

    (it "outputs JSON when --json is set"
      (with-redefs [bridge/dispatch! (fake-dispatch! "Hello")]
        (let [output (with-out-str
                       (sut/run (assoc base-opts :message "Hi" :json true)))]
          (should (str/includes? output "\"response\""))
          (should (str/includes? output "Hello")))))

    (it "tags a newly created session when --session-tag is provided"
      (with-redefs [bridge/dispatch! (fake-dispatch! "Hello")]
        (with-out-str
          (sut/run (assoc base-opts :message "Hi" :session-tag ["project/chess" "wip"])))
        (let [sessions (helper/list-sessions "/test/prompt")
              tagged   (first (filter #(= #{:project/chess :wip} (:tags %)) sessions))]
          (should (some? tagged))
          (should= #{:project/chess :wip} (:tags tagged)))))

    (it "forwards --observer lookout on the charge"
      (let [captured (atom nil)]
        (with-redefs [bridge/dispatch! (fn [charge]
                                         (reset! captured charge)
                                         (comm/on-chatter (:comm charge) (:session-key charge) nil "Ok")
                                         {})]
          (with-out-str
            (should= 0 (sut/run (assoc base-opts :message "Hi" :observer ["lookout"])))))
        (should= [:lookout] (:observers @captured))))

    (it "prints each response chunk as it arrives when an observer is submitted"
      (let [seen-during (atom nil)]
        (with-out-str
          (with-redefs [bridge/dispatch! (fn [charge]
                                           (comm/on-chatter (:comm charge) (:session-key charge) nil "Land ho ahead")
                                           (reset! seen-during (str *out*))
                                           {})]
            (should= 0 (sut/run (assoc base-opts :message "Hi" :observer ["lookout"])))))
        (should (str/includes? @seen-during "Land ho ahead"))))

    (it "forwards configured --pool dock as a named instance"
      (pool/register! :scripted (constantly :scripted-impl))
      (try
        (let [captured (atom nil)]
          (with-redefs [bridge/dispatch! (fn [charge]
                                           (reset! captured charge)
                                           (comm/on-chatter (:comm charge) (:session-key charge) nil "Ok")
                                           {})]
            (with-out-str
              (should= 0 (sut/run (assoc base-opts :message "Hi" :pool ["dock"]
                                               :config (assoc synthetic-config :resource-pools {"dock" {:type :scripted}}))))))
          (should= [:dock] (:resource-pools @captured)))
        (finally (pool/unregister! :scripted))))

    (it "prints held: <id> (<resource-pool> <reason>) and returns 0 when dispatch parks"
      (with-redefs [bridge/dispatch! (fn [_]
                                       {:held       true
                                        :id         "c62b1e28"
                                        :reason     :hold
                                        :message    "tide 22:00-06:00 held"
                                        :resource-pools ["tide:22:00-06:00"]})]
        (let [output (with-out-str
                       (should= 0 (sut/run (assoc base-opts :message "Leave harbor"
                                                  :pool ["night-watch"]
                                                  :config (assoc synthetic-config :resource-pools {"night-watch" {:type :tide :window "22:00-06:00"}})))))]
          (should (str/includes? output "held: c62b1e28"))
          (should (str/includes? output "tide 22:00-06:00")))))

    (it "refuses unknown --resource-pool names before dispatch"
      (let [dispatched? (atom false)]
        (with-redefs [bridge/dispatch! (fn [_]
                                         (reset! dispatched? true)
                                         {})]
          (let [err (java.io.StringWriter.)]
            (binding [*err* err]
              (with-out-str
                (should= 1 (sut/run (assoc base-opts :message "Hi" :pool ["foghorn"])))))
            (should (str/includes? (str err) "foghorn"))
            (should (str/includes? (str err) "unknown resource pool"))))
        (should-not @dispatched?)))

    (it "refuses unknown --observer names before dispatch"
      (let [dispatched? (atom false)]
        (with-redefs [bridge/dispatch! (fn [_]
                                         (reset! dispatched? true)
                                         {})]
          (let [err (java.io.StringWriter.)]
            (binding [*err* err]
              (with-out-str
                (should= 1 (sut/run (assoc base-opts :message "Hi" :observer ["foghorn:xyz"])))))
            (should (str/includes? (str err) "foghorn"))
            (should (str/includes? (str err) "unknown observer"))))
        (should-not @dispatched?)))

    (it "returns 1 when run-turn! returns an error"
      (with-redefs [bridge/dispatch! (fn [& _] {:error {:message "context length exceeded"}})]
        (binding [*err* (java.io.StringWriter.)]
          (with-out-str
            (should= 1 (sut/run (assoc base-opts :message "Hi")))))))

    (it "prints provider errors to stderr"
      (with-redefs [bridge/dispatch! (fn [& _] {:error :api-error :message "context length exceeded"})]
        (let [err-writer (java.io.StringWriter.)]
          (binding [*err* err-writer]
            (with-out-str
              (should= 1 (sut/run (assoc base-opts :message "Hi")))))
          (should (str/includes? (str err-writer) "context length exceeded")))))

    (it "--resume uses the most recent session"
      (helper/create-session! "/test/prompt" "older"  {:cwd "/test/prompt" :updated-at "2026-04-10T10:00:00"})
      (helper/create-session! "/test/prompt" "recent" {:cwd "/test/prompt" :updated-at "2026-04-12T15:00:00"})
      (let [used-key (atom nil)]
        (with-redefs [bridge/dispatch! (fn [charge]
                                         (reset! used-key (:session-key charge))
                                         (comm/on-chatter (:comm charge) (:session-key charge) nil "Ok")
                                         {})]
          (with-out-str
            (sut/run (assoc base-opts :message "Hi" :resume true))))
        (should= "recent" @used-key)))

    (it "--resume creates a new session when none exist"
      (let [used-key (atom nil)]
        (with-redefs [bridge/dispatch! (fn [charge]
                                         (reset! used-key (:session-key charge))
                                         (comm/on-chatter (:comm charge) (:session-key charge) nil "Ok")
                                         {})]
          (with-out-str
            (sut/run (assoc base-opts :message "Hi" :resume true))))
        (should (not= "prompt-default" @used-key))))

    (it "prints the collision and exits 1 when --session belongs to another crew"
      (let [ss (store/registered-store)]
        (store/open-session! ss "lantern-room" {:crew crew-name})
        (let [err (java.io.StringWriter.)]
          (binding [*err* err]
            (with-out-str
              (should= 1 (sut/run (assoc base-opts :message "hello" :crew "ketch"
                                         :session "lantern-room" :create :always)))))
          (should (str/includes? (str err) "session lantern-room belongs to crew"))
          (should= crew-name (:crew (store/get-session ss "lantern-room"))))))

    )
  )

(describe "prompt usage report"

  (it "totals what the caller asked for"
    (should= {:requests 2 :prompt-tokens 5000 :output-tokens 12 :total-tokens 5012}
             (#'sut/turn-usage {:usage {:requests 2 :prompt-tokens 5000 :output-tokens 12}})))

  (it "carries the cache split when the provider reported one"
    (should= {:requests 1 :prompt-tokens 100 :output-tokens 5 :total-tokens 105
              :cache-read-tokens 60 :cache-write-tokens 30}
             (#'sut/turn-usage {:usage {:requests 1 :prompt-tokens 100 :output-tokens 5
                                        :cache-read-tokens 60 :cache-write-tokens 30}})))

  (it "names requests the provider could not measure"
    (should= 1 (:unsupported-requests
                 (#'sut/turn-usage {:usage {:requests 1 :prompt-tokens 0 :output-tokens 0
                                            :unsupported-requests 1}}))))

  (it "says nothing when the turn reported no usage at all"
    (should-be-nil (#'sut/turn-usage {})))

  (it "renders one line the caller can read"
    (should= "usage: requests=1 prompt-tokens=5000 output-tokens=12 total-tokens=5012"
             (#'sut/usage-line (#'sut/turn-usage {:usage {:requests 1 :prompt-tokens 5000 :output-tokens 12}})))))

(ns isaac.agent.session.cli-spec
  (:require
    [cheshire.core :as json]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [isaac.foundation.fs :as fs]
    [isaac.agent.session.cli :as sut]
    [isaac.agent.bridge.cancellation :as cancellation]
    [isaac.agent.session.context :as session-ctx]
    [isaac.agent.session.store.impl-common :as common]
    [isaac.agent.session.spec-helper :as helper]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.session.store.sidecar :as sidecar]
    [isaac.foundation.nexus :as nexus]
    [isaac.agent.tool.builtin :as builtin]
    [isaac.agent.tool.memory :as memory]
    [isaac.agent.tool.registry :as tool-registry]
    [isaac.agent.turn.queue :as turn-queue]
    [speclj.core :refer :all]))

(describe "session cli"

  ;; experiments/turn-reply-retention: a deleted session's stored turn
  ;; replies (a second copy of its transcript) go with it.
  (it "deletes a session and drops its turns' stored replies, matched by its id"
    (helper/create-session! "/test/sessions" "Design Chat" {:crew "main"})
    (let [root (#'sut/resolve-root {:home "/test"})]
      (binding [turn-queue/*root* root]
        (turn-queue/enqueue! {:id "d-1" :session "design-chat" :input "hi" :state :finished :outcome :ok :reply "Design notes."})
        (turn-queue/enqueue! {:id "o-1" :session "other" :input "hi" :state :finished :outcome :ok :reply "Other notes."}))
      (let [output (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["delete" "Design Chat"]})))]
        (should-contain "deleted: Design Chat" output))
      (binding [turn-queue/*root* root]
        (should-not-contain :reply (turn-queue/read-held "d-1"))
        (should= :session-deleted (:reply-cleared (turn-queue/read-held "d-1")))
        (should= "Other notes." (:reply (turn-queue/read-held "o-1"))))))

  (it "leaves stored replies alone when the session to delete is not found"
    (let [root (#'sut/resolve-root {:home "/test"})]
      (binding [turn-queue/*root* root]
        (turn-queue/enqueue! {:id "d-1" :session "design-chat" :input "hi" :state :finished :outcome :ok :reply "Design notes."}))
      (with-out-str (should= 1 (sut/run-fn {:home "/test" :_raw-args ["delete" "design-chat"]})))
      (binding [turn-queue/*root* root]
        (should= "Design notes." (:reply (turn-queue/read-held "d-1"))))))

  #_{:clj-kondo/ignore [:invalid-arity :unresolved-symbol]}
  (around [it]
    (nexus/-with-nested-nexus {:root "/test/sessions"}
      (helper/with-memory-store
        (fs/mkdirs (nexus/get :fs) "/test/.isaac/config")
        (fs/spit (nexus/get :fs) "/test/.isaac/config/isaac.edn"
                 (pr-str {:defaults {:frequencies {:crew "main"}} :crew {"main" {}}}))
        (it))))

  (it "shows management help by default instead of listing sessions"
    (helper/create-session! "/test/sessions" "joe" {:crew "main"})
    (let [output (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args []})))]
      (should-not-contain "joe" output)
      (should-not-contain "SESSION" output)))

  (it "keeps session-file reads and session-directory scans inside the store boundary"
    (let [root (io/file "src/isaac/agent")
          callers (->> (file-seq root)
                       (filter #(.isFile %))
                       (filter #(str/ends-with? (.getName %) ".clj"))
                       (remove #(str/includes? (.getPath %) "/session/store/"))
                       (remove #(= "migrate.clj" (.getName %)))
                       (filter #(re-find #"(?:/session\.edn|session-edn-path|scan-session-dirs|children\*[^\n]*sessions-dir)"
                                         (str/replace (slurp %) #"(?m)^\s*;.*$" "")))
                       (map #(.getPath %)) vec)]
      (should= [] callers)))

  (it "repairs a missing index from disk on request"
    (let [fs* (nexus/get :fs)
          root "/test/.isaac"
          path (common/index-path root)]
      (fs/mkdirs fs* (common/session-dir root "main" "joe"))
      (fs/spit fs* (common/session-edn-path root "main" "joe")
               (common/write-edn {:id "joe" :crew "main"}))
      (fs/delete fs* path)
      (should= {} (common/read-index fs* root))
      (let [output (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["repair-index"]})))]
        (should-contain "indexed 1 sessions" output))
      (should= "main" (get-in (common/read-index fs* root) ["joe" :crew]))))

  (it "renders list output as JSON with sorted tags"
    (helper/create-session! "/test/sessions" "joe" {:crew "main" :tags #{:role/worker :project/chess}})
    (let [output (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["list" "--json"]})))
          rows   (json/parse-string output true)
          joe    (some #(when (= "joe" (:name %)) %) rows)]
      (should= "joe" (:name joe))
      (should= "main" (:crew joe))
      (should= ["project/chess" "role/worker"] (:tags joe))))

  (it "renders transcript size from bytes on disk, not token totals"
    (helper/create-session! "/test/sessions" "compact-chat" {:crew "main" :total-tokens 1000000 :last-input-tokens 5000})
    (helper/create-session! "/test/sessions" "roomy-chat" {:crew "main" :total-tokens 1000000 :last-input-tokens 5000})
    (helper/append-message! "/test/sessions" "compact-chat" {:role "user" :content "hi"})
    (helper/append-message! "/test/sessions" "compact-chat" {:role "assistant" :content "ok"})
    (doseq [_ (range 8)]
      (helper/append-message! "/test/sessions" "roomy-chat" {:role "user" :content "Please inspect the session transcript footprint carefully."})
      (helper/append-message! "/test/sessions" "roomy-chat" {:role "assistant" :content "I am measuring transcript size separately from tokens."}))
    (let [output (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["list"]})))]
      (should (re-find #"SESSION\s+AGE\s+SIZE\s+USED\s+WINDOW\s+PCT\s+CREW\s+CONTEXT" output))
      (should-not-contain "BLOCKED" output)
      (should (re-find #"compact-chat\s+\S+\s+\d+B\s+0\s+32,768\s+\d+%\s+main\s+full" output))
      (should (re-find #"roomy-chat\s+\S+\s+\d+(\.\d)?K\s+0\s+32,768\s+\d+%\s+main\s+full" output))
      (should-not-contain "1,000,000" output)))

  (it "lists the crew context mode unless the session overrides it"
    (helper/create-session! "/test/sessions" "lumen" {:crew "main"})
    (fs/spit (nexus/get :fs) "/test/.isaac/config/isaac.edn"
             (pr-str {:defaults {:frequencies {:crew "main"}}
                      :crew {"main" {:context-mode :reset}}}))
    (let [output (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["list"]})))]
      (should (re-find #"lumen.*main\s+reset" output)))
    (store/update-session! (store/registered-store) "lumen" {:context-mode :full})
    (let [output (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["list"]})))]
      (should (re-find #"lumen.*main\s+full" output))))

  (it "does not parse transcripts when listing SIZE"
    (helper/create-session! "/test/sessions" "joe" {:crew "main"})
    (with-redefs [store/get-transcript (fn [& _] (throw (ex-info "list must not parse transcripts" {})))]
      (let [output (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["list"]})))]
        (should-contain "joe" output))))

  (it "shows the crew allow-list tool count after registering builtins"
    (helper/create-session! "/test/sessions" "workbench" {:crew "toolsmith"})
    (tool-registry/clear!)
    (let [registered (atom nil)]
      (with-redefs [session-ctx/resolve-behavior (fn [_ _]
                                                   {:crew     "toolsmith"
                                                    :crew-cfg {:tools {:allow [:fs/read :fs/write]}}
                                                    :model    "echo"
                                                    :provider nil})
                    builtin/register-all!       (fn [allowed]
                                                  (reset! registered allowed)
                                                  (tool-registry/register! {:name "fs__read" :description "r"})
                                                  (tool-registry/register! {:name "fs__write" :description "w"}))]
        (let [output (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["show" "workbench"]})))]
          (should= #{:fs/read :fs/write} (set @registered))
          (should (re-find #"Tools\s+2" output))))))

  (it "hydrates show from disk when the registered store's atom is empty"
    (helper/create-session! "/test/sessions" "lantern-room" {:crew "cordelia"})
    (let [fresh (isaac.agent.session.store.memory/create-store "/test/sessions")]
      (store/register-store! fresh)
      (let [output (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["show" "lantern-room"]})))]
        (should (re-find #"Crew\s+cordelia" output))
        (should (re-find #"Session\s+lantern-room" output)))))

  (it "renders show output as JSON"
    (helper/create-session! "/test/sessions" "joe" {:crew "main" :tags #{:project/x}})
    (helper/update-session! "/test/sessions" "joe" {:crew "alice" :tags #{:project/x}})
    (let [output (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["show" "joe" "--json"]})))
          row    (json/parse-string output true)]
      (should= "joe" (:name row))
      (should= "alice" (:crew row))
      (should= ["project/x"] (:tags row))))

  (it "shows, changes and clears the title while retaining the session id"
    (helper/create-session! "/test/sessions" "joe" {:crew "main"})
    (should= 0 (sut/run-fn {:home "/test" :_raw-args ["set" "joe.title" "Beacon maintenance"]}))
    (let [json-output (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["show" "joe" "--json"]})))
          text-output (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["show" "joe"]})))
          list-output (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["list"]})))]
      (should= "Beacon maintenance" (:title (json/parse-string json-output true)))
      (should-contain "Beacon maintenance" text-output)
      (should (re-find #"CONTEXT\s+TITLE" list-output))
      (should (re-find #"joe.*Beacon maintenance" list-output)))
    (should= 0 (sut/run-fn {:home "/test" :_raw-args ["unset" "joe.title"]}))
    (should= "joe" (:id (helper/get-session "/test/sessions" "joe")))
    (should-not (:title (helper/get-session "/test/sessions" "joe"))))

  (it "filters sessions by tag"
    (helper/create-session! "/test/sessions" "joe" {:crew "main" :tags #{:project/chess}})
    (helper/create-session! "/test/sessions" "sue" {:crew "main" :tags #{:project/poker}})
    (let [output (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["list" "--tag" "project/chess"]})))]
      (should-contain "joe" output)
      (should-not-contain "sue" output)))

  (it "filters idle sessions with not-in-flight"
    (helper/create-session! "/test/sessions" "joe" {:crew "main" :tags #{:project/chess}})
    (helper/create-session! "/test/sessions" "sue" {:crew "main" :tags #{:project/chess}})
    (store/mark-in-flight! (store/registered-store) "joe")
    (let [output (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["list" "--tag" "project/chess" "--not-in-flight"]})))]
      (should-contain "sue" output)
      (should-not-contain "joe" output)))

  (it "activates a missing session when sessions set targets it"
    (should= 0 (sut/run-fn {:home "/test" :_raw-args ["set" "relay.tags.role/engineer"]}))
    (should= #{:role/engineer}
             (:tags (helper/get-session "/test/sessions" "relay"))))

  (it "adds a tag with sessions set"
    (helper/create-session! "/test/sessions" "joe" {:crew "main" :tags #{:project/x}})
    (should= 0 (sut/run-fn {:home "/test" :_raw-args ["set" "joe.tags.wip"]}))
    (should= #{:project/x :wip}
             (:tags (helper/get-session "/test/sessions" "joe"))))

  (it "replaces tags from an EDN set literal"
    (helper/create-session! "/test/sessions" "joe" {:crew "main" :tags #{:project/x}})
    (should= 0 (sut/run-fn {:home "/test" :_raw-args ["set" "joe.tags" "#{:isaac :ci}"]}))
    (should= #{:isaac :ci}
             (:tags (helper/get-session "/test/sessions" "joe"))))

  (it "replaces tags from an EDN vector and stores a keyword set"
    (helper/create-session! "/test/sessions" "joe" {:crew "main" :tags #{:project/x}})
    (should= 0 (sut/run-fn {:home "/test" :_raw-args ["set" "joe.tags" "[:ops :wip]"]}))
    (should= #{:ops :wip}
             (:tags (helper/get-session "/test/sessions" "joe"))))

  (it "explains both supported forms when tags are not a keyword set"
    (helper/create-session! "/test/sessions" "joe" {:crew "main" :tags #{:project/x}})
    (let [err (binding [*err* (java.io.StringWriter.)]
                (should= 1 (sut/run-fn {:home "/test" :_raw-args ["set" "joe.tags" "not-a-set"]}))
                (str *err*))]
      (should-contain "#{:tag-1 :tag-2}" err)
      (should-contain ".tags.<keyword>" err)))

  (it "removes a tag with sessions unset"
    (helper/create-session! "/test/sessions" "joe" {:crew "main" :tags #{:project/x :wip}})
    (should= 0 (sut/run-fn {:home "/test" :_raw-args ["unset" "joe.tags.wip"]}))
    (should= #{:project/x}
             (:tags (helper/get-session "/test/sessions" "joe"))))

  (it "supports namespaced tag members"
    (helper/create-session! "/test/sessions" "joe" {:crew "main" :tags #{}})
    (should= 0 (sut/run-fn {:home "/test" :_raw-args ["set" "joe.tags.role/worker"]}))
    (should= #{:role/worker}
             (:tags (helper/get-session "/test/sessions" "joe"))))

  (it "reassigns the crew when the target exists"
    (helper/create-session! "/test/sessions" "joe" {:crew "main"})
    (fs/spit (nexus/get :fs) "/test/.isaac/config/isaac.edn" (pr-str {:defaults {:frequencies {:crew "main"}} :crew {"main" {} "alice" {}}}))
    (should= 0 (sut/run-fn {:home "/test" :_raw-args ["set" "joe.crew" "alice"]}))
    (should= "alice" (:crew (helper/get-session "/test/sessions" "joe"))))

  (it "rejects immutable fields"
    (helper/create-session! "/test/sessions" "joe" {:crew "main"})
    (let [err (binding [*err* (java.io.StringWriter.)]
                (should= 1 (sut/run-fn {:home "/test" :_raw-args ["set" "joe.id" "different-id"]}))
                (str *err*))]
      (should-contain "immutable" err)))

  (it "rejects system-managed fields"
    (helper/create-session! "/test/sessions" "joe" {:crew "main"})
    (let [err (binding [*err* (java.io.StringWriter.)]
                (should= 1 (sut/run-fn {:home "/test" :_raw-args ["set" "joe.input-tokens" "42"]}))
                (str *err*))]
      (should-contain "system-managed" err)))

  (it "rejects unknown fields"
    (helper/create-session! "/test/sessions" "joe" {:crew "main"})
    (let [err (binding [*err* (java.io.StringWriter.)]
                (should= 1 (sut/run-fn {:home "/test" :_raw-args ["set" "joe.bogus" "value"]}))
                (str *err*))]
      (should-contain "no such field" err)
      (should-contain "bogus" err)))

  (it "bumps updated-at on successful mutation"
    (binding [memory/*now* (java.time.Instant/parse "2026-05-23T12:00:00Z")]
      (helper/create-session! "/test/sessions" "joe" {:crew "main" :updated-at "1999-12-31T23:59:59Z"}))
    (binding [memory/*now* (java.time.Instant/parse "2026-05-23T12:00:01Z")]
      (should= 0 (sut/run-fn {:home "/test" :_raw-args ["set" "joe.tags.wip"]})))
    (should= "2026-05-23T12:00:01Z"
             (:updated-at (helper/get-session "/test/sessions" "joe"))))

  (it "rejects reassignment to an unknown crew"
    (helper/create-session! "/test/sessions" "joe" {:crew "main"})
    (fs/spit (nexus/get :fs) "/test/.isaac/config/isaac.edn" (pr-str {:defaults {:frequencies {:crew "main"}} :crew {"main" {}}}))
    (let [err (binding [*err* (java.io.StringWriter.)]
                (should= 1 (sut/run-fn {:home "/test" :_raw-args ["set" "joe.crew" "nobody"]}))
                (str *err*))]
      (should-contain "nobody" err)))

  (it "renames an idle session preserving crew tags and tokens"
    (helper/create-session! "/test/sessions" "joe" {:crew "main" :tags #{:project/x :wip}})
    (helper/update-session! "/test/sessions" "joe" {:total-tokens 5000 :last-input-tokens 5000})
    (let [out (with-out-str
                (should= 0 (sut/run-fn {:home "/test" :_raw-args ["rename" "joe" "skipper"]})))
          entry (helper/get-session "/test/sessions" "skipper")]
      (should-contain "renamed: joe -> skipper" out)
      (should-contain "Reminder:" out)
      (should-be-nil (helper/get-session "/test/sessions" "joe"))
      (should= "skipper" (:key entry))
      (should= "main" (:crew entry))
      (should= #{:project/x :wip} (:tags entry))
      (should= 5000 (:total-tokens entry))))

  (it "refuses renaming an in-flight session"
    (helper/create-session! "/test/sessions" "joe" {:crew "main"})
    (store/mark-in-flight! (store/registered-store) "joe")
    (let [err (binding [*err* (java.io.StringWriter.)]
                (should= 1 (sut/run-fn {:home "/test" :_raw-args ["rename" "joe" "skipper"]}))
                (str *err*))]
      (should-contain "cannot rename in-flight session 'joe': a turn is in progress. Wait for it to finish or cancel it first." err)
      (should-not-be-nil (helper/get-session "/test/sessions" "joe"))
      (should-be-nil (helper/get-session "/test/sessions" "skipper"))))

  (it "refuses a rename collision without clobbering the target"
    (helper/create-session! "/test/sessions" "joe" {:crew "main"})
    (helper/create-session! "/test/sessions" "skipper" {:crew "ketch"})
    (let [err (binding [*err* (java.io.StringWriter.)]
                (should= 1 (sut/run-fn {:home "/test" :_raw-args ["rename" "joe" "skipper"]}))
                (str *err*))]
      (should-contain "cannot rename to 'skipper': a session with that key already exists." err)
      (should= "ketch" (:crew (helper/get-session "/test/sessions" "skipper")))
      (should-not-be-nil (helper/get-session "/test/sessions" "joe"))))

  (it "reports unreadable when the marker the reader rejects is moved aside"
    ;; install-cli! keeps a store that is already registered and a config
    ;; snapshot that is already committed, and ensure-runtime! runs its
    ;; install thunk once per function identity for the process. A planted
    ;; isaac.edn and a cleared :sessions slot therefore change nothing the
    ;; CLI reads: cancel still opens the fixture store at "/test/sessions".
    ;; The marker is planted where that store's root and the committed crew
    ;; say it lives, and the runtime slots this example touches are put back.
    (let [root    "/test/sessions"
          prior   (nexus/necho)
          marker  "{:suspended true :observers [#object[some.class 0x1 \"poison\"]]}\n"
          session (helper/create-session! root "poisoned" {:crew "cordelia"})]
      (try
        (fs/spit (nexus/get :fs)
                 (common/turn-marker-path root (:crew session) "poisoned")
                 marker)
        (let [out (with-out-str
                    (should= 0 (sut/run-fn {:home "/test" :_raw-args ["cancel" "poisoned"]})))]
          (should-contain "unreadable poisoned" out)
          (should-not (re-find #"cancelled poisoned" out))
          (should-be-nil (store/get-turn-marker (store/registered-store) "poisoned")))
        (finally
          (nexus/install! prior)))))

  (it "cancels a live session, reports it, and exits 0 (isaac-3mtu)"
    (helper/create-session! "/test/sessions" "engine-room" {:crew "scrapper"})
    (store/record-turn-marker! (store/registered-store) "engine-room"
                               {:source :cli :started-at "2026-09-21T18:20:00Z"})
    (let [out (with-out-str
                (should= 0
                         (sut/run-fn {:home "/test" :_raw-args ["cancel" "engine-room"]})))
          marker (store/get-turn-marker (store/registered-store) "engine-room")]
      (should-contain "cancelled engine-room" out)
      (should= true (:cancelled marker))))

  (it "reports an active sub-agent as cancellable by its own session id"
    (helper/create-session! "/test/sessions" "deckhand" {:crew "scrapper" :parent "captain"})
    (store/record-turn-marker! (store/registered-store) "deckhand" {:source :subagent})
    (let [out (with-out-str
                (should= 0 (sut/run-fn {:home "/test" :_raw-args ["cancel" "deckhand"]})))]
      (should-contain "cancelled deckhand" out)
      (should= true (:cancelled (store/get-turn-marker (store/registered-store) "deckhand")))))

  (it "stops the child turns of a running session on another crew"
    (helper/create-session! "/test/sessions" "captain" {:crew "main"})
    (helper/create-session! "/test/sessions" "deckhand" {:crew "scrapper" :parent "captain"})
    (store/mark-in-flight! (store/registered-store) "captain")
    (store/mark-in-flight! (store/registered-store) "deckhand")
    (store/record-turn-marker! (store/registered-store) "captain" {:source :cli})
    (store/record-turn-marker! (store/registered-store) "deckhand" {:source :subagent})
    (let [interrupted (atom [])
          parent-turn (cancellation/begin-turn! "captain")
          child-turn  (cancellation/begin-turn! "deckhand")]
      (try
        (cancellation/on-cancel! "deckhand" #(swap! interrupted conj "deckhand"))
        (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["cancel" "captain"]})))
        (should= true (:cancelled (store/get-turn-marker (store/registered-store) "deckhand")))
        (should= ["deckhand"] (distinct @interrupted))
        (finally
          (cancellation/end-turn! "captain" parent-turn)
          (cancellation/end-turn! "deckhand" child-turn)))))

  (it "interrupts a running turn's tool loop without waiting for it to finish"
    (helper/create-session! "/test/sessions" "nightwatch" {:crew "scrapper"})
    (store/mark-in-flight! (store/registered-store) "nightwatch")
    (store/record-turn-marker! (store/registered-store) "nightwatch" {:source :cron})
    (let [interrupted (atom false)
          turn (cancellation/begin-turn! "nightwatch")]
      (try
        (cancellation/on-cancel! "nightwatch" #(reset! interrupted true))
        (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["cancel" "nightwatch"]})))
        (should @interrupted)
        (finally (cancellation/end-turn! "nightwatch" turn)))))

  (it "lists 2,000 sessions from one running-folder read without per-session marker reads"
    (let [fs* (nexus/get :fs)
          s (store/registered-store)]
      (doseq [i (range 2000)]
        (helper/create-session! "/test/sessions" (str "deck-" i) {:crew "main"}))
      (store/mark-in-flight! s "deck-42")
      (let [reads (atom [])
            slurp* fs/slurp
            out (with-redefs [fs/slurp (fn [fs path & opts]
                                        (swap! reads conj path)
                                        (apply slurp* fs path opts))]
                  (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["list" "--in-flight"]}))))]
        (should-contain "deck-42" out)
        (should-not-contain "deck-43" out)
        (should= 1 (count (filter #(clojure.string/includes? % "/.running/") @reads)))
        (should-not (some #(clojure.string/ends-with? % "/turn.edn") @reads)))))

  (it "lists a durable turn on a non-default crew even without a local reservation"
    (helper/create-session! "/test/sessions" "nightwatch" {:crew "scrapper"})
    (store/mark-in-flight! (store/registered-store) "nightwatch")
    (store/record-turn-marker! (store/registered-store) "nightwatch" {:source :cron})
    (let [out (with-out-str
                (should= 0 (sut/run-fn {:home "/test" :_raw-args ["list" "--in-flight"]})))]
      (should-contain "nightwatch" out)))

  (it "does not signal a remote turn in this process when cancelling its durable marker"
    (helper/create-session! "/test/sessions" "remote-hail" {:crew "scrapper"})
    (let [s (store/registered-store)]
      (store/record-turn-marker! s "remote-hail" {:source :hail})
      (with-redefs [cancellation/cancel! (fn [_] (throw (ex-info "signalled the wrong process" {})))]
        (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["cancel" "remote-hail"]}))))
      (should= true (:cancelled (store/get-turn-marker s "remote-hail")))))

  (it "cancels a non-default crew's turn from a freshly opened CLI store"
    (helper/create-session! "/test/sessions" "dawn-watch" {:crew "scrapper"})
    (let [owner (store/registered-store)]
      (store/record-turn-marker! owner "dawn-watch" {:source :hail})
      (store/register-store! (sidecar/create-store "/test/sessions"))
      (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["cancel" "dawn-watch"]})))
      (should= true (:cancelled (store/get-turn-marker owner "dawn-watch")))))

  (it "lists a remote crew turn from a freshly opened CLI store"
    (helper/create-session! "/test/sessions" "remote-hail" {:crew "scrapper"})
    (store/mark-in-flight! (store/registered-store) "remote-hail")
    (store/record-turn-marker! (store/registered-store) "remote-hail" {:source :hail})
    (store/register-store! (sidecar/create-store "/test/sessions"))
    (let [out (with-out-str
                (should= 0 (sut/run-fn {:home "/test" :_raw-args ["list" "--in-flight"]})))]
      (should-contain "remote-hail" out)))

  (it "an idle session is absent from the remote in-flight listing"
    (helper/create-session! "/test/sessions" "idle-harbor" {:crew "scrapper"})
    (store/register-store! (sidecar/create-store "/test/sessions"))
    (let [out (with-out-str
                (should= 0 (sut/run-fn {:home "/test" :_raw-args ["list" "--in-flight"]})))]
      (should-not-contain "idle-harbor" out)))

  (it "cancels a crew child through a freshly opened CLI store"
    (helper/create-session! "/test/sessions" "captain" {:crew "main"})
    (helper/create-session! "/test/sessions" "deckhand" {:crew "scrapper" :parent "captain"})
    (let [owner (store/registered-store)]
      (store/record-turn-marker! owner "captain" {:source :cli})
      (store/record-turn-marker! owner "deckhand" {:source :subagent})
      (store/register-store! (sidecar/create-store "/test/sessions"))
      (with-out-str (should= 0 (sut/run-fn {:home "/test" :_raw-args ["cancel" "captain"]})))
      (should= true (:cancelled (store/get-turn-marker owner "deckhand")))))

  (it "refuses to cancel an idle session with exit 1 instead of a silent no-op"
    (helper/create-session! "/test/sessions" "engine-room" {:crew "scrapper"})
    (let [err (binding [*err* (java.io.StringWriter.)]
                (should= 1 (sut/run-fn {:home "/test" :_raw-args ["cancel" "engine-room"]}))
                (str *err*))]
      (should-contain "no turn is in progress" err)))

  (it "shows rename usage on --help"
    (let [out (with-out-str
                (should= 0 (sut/run-fn {:home "/test" :_raw-args ["rename" "--help"]})))]
      (should-contain "Usage: isaac sessions rename <old-id> <new-id>" out))))

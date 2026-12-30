(ns isaac.agent.session.session-steps
  (:require
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.set :as set]
    [clojure.string :as str]
    [gherclj.core :as g :refer [defgiven defwhen defthen helper!]]
    [isaac.foundation.config.api :as config]
    [isaac.foundation.config.config-steps :as config-steps]
    [isaac.foundation.config.loader :as loader]
    [isaac.agent.config.defaults :as defaults]
    [isaac.agent.config.resolve :as resolve]

    [isaac.foundation.fs-steps :as ffs]
    [isaac.foundation.harness-config-steps :as fconfig]
    [isaac.foundation.root-steps :as froot]

    [isaac.agent.drive.dispatch :as drive-dispatch]
    [isaac.agent.drive.weather :as weather]
    [isaac.agent.step-tables :as match]
    [isaac.foundation.fs :as fs]
    [isaac.agent.drive.request :as turn-request]
    [isaac.agent.drive.turn :as single-turn]
    [isaac.agent.llm.provider :as llm-provider]
    [isaac.agent.llm.api.grover :as grover]
    [isaac.agent.llm.http]
    [isaac.agent.llm.api.messages :as messages-api]
    [isaac.agent.llm.prompt.builder :as prompt]
    [isaac.agent.llm.tool-loop :as tool-loop]
    [isaac.agent.session.compaction :as session-compaction]
    [isaac.agent.bridge.cancellation :as bridge-cancel]
    [isaac.agent.bridge.core :as bridge]
    [isaac.agent.bridge.suspend :as bridge-suspend]
    [isaac.agent.bridge.resume :as bridge-resume]
    [isaac.agent.session.context :as session-ctx]
    [isaac.agent.system-sections :as system-sections]
    [isaac.foundation.logger :as log]
    [isaac.agent.comm.memory :as memory-comm]
    [isaac.agent.comm.registry :as comm-registry]
    [isaac.agent.comm.factory :as comm-factory]
    [isaac.agent.slash.registry :as slash-registry]
    [isaac.agent.charge :as charge]
    [isaac.agent.session.session-observer :as session-observer]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.session.store.sidecar :as sidecar-store]
    [isaac.agent.session.store.memory :as memory-store]
    [isaac.agent.session.store.impl-common :as session-impl-common]
    [isaac.agent.session.transcript :as transcript]
    [isaac.foundation.cli.host :as host]
    [isaac.foundation.cli-steps :as fcli]
    [isaac.foundation.cli.registry :as cli-registry]
    [isaac.foundation.module.loader :as module-loader]
    [isaac.foundation.nexus :as nexus]
    [isaac.agent.tool.memory :as memory]
    [isaac.agent.tool.subagent :as subagent]
    [isaac.agent.turn.submit :as turn-submit]
    [isaac.agent.drive.observer :as observer]
    [isaac.agent.spec-helper :as helper]
    [isaac.agent.tool.registry :as tool-registry]
    [isaac.agent.resource-pool :as pool]
    [isaac.agent.turn.worker :as turn-worker]
    [isaac.agent.turn.queue :as turn-queue]))

(helper! isaac.agent.session.session-steps)

(declare -drain-parked-turn! await-turn! loaded-config session-store)

(def turn-wait-ms
  "How long a step waits for a turn to finish (or to be held) before giving up."
  30000)

(def ^:private turn-timeout-message
  (str "turn did not complete within " (quot turn-wait-ms 1000) " seconds"))

(g/before-scenario
  (fn []
    (-drain-parked-turn!)))
(g/before-scenario g/reset!)
(g/before-scenario #(config/dangerously-install-config! nil "spec"))
(g/before-scenario module-loader/clear-activations!)
(g/before-scenario grover/install-test-fixture!)
(g/before-scenario session-compaction/clear-last-compaction-request!)
(g/before-scenario session-observer/reset-queues!)
(g/before-scenario slash-registry/clear!)

;; Capture the real `sidecar-store/create-store` once at load time so we can
;; always restore it after a scenario, regardless of any in-scenario rewrites.
;; Storing in gherclj's per-scenario state was unsafe: scenarios that called
;; `initialize-root!` more than once recaptured the already-stubbed var
;; and then "restored" the stub.
(defonce ^:private real-sidecar-create-store
  (var-get #'sidecar-store/create-store))

(g/after-scenario
  (fn []
    (-drain-parked-turn!)
    (bridge-cancel/clear!)
    (grover/reset-queue!)
    (grover/clear-own-tool-loop!)
    (pool/set-wake-hook! nil)
    (alter-var-root #'sidecar-store/create-store (constantly real-sidecar-create-store))))

;; The foundation root setup (isaac.foundation.root-steps/initialize-root!)
;; runs the foundation-grade reset; register the server-side teardown so
;; 'an empty Isaac root at' still resets runtime state and installs the
;; in-memory session store.
(alter-var-root #'ffs/directory-has-exactly-n-files
  (fn [orig]
    (fn [path n-str]
      (await-turn!)
      (orig path n-str))))

(froot/register-root-setup-hook!
  (fn [abs-dir]
    (grover/install-test-fixture!)
    (grover/reset-queue!)
    (grover/clear-own-tool-loop!)
    (drive-dispatch/clear-last-request!)
    ((requiring-resolve 'isaac.agent.attention/clear-throttle!))
    ((requiring-resolve 'isaac.agent.drive.provider-wall/clear-walls!))
    (bridge-cancel/clear!)
    (bridge-suspend/clear!)
    (reset! comm-registry/*registry* (comm-registry/fresh-registry))
    (when-let [ns-obj (find-ns 'isaac.comm.telly)]
      (remove-ns (ns-name ns-obj))
      ;; clear require bookkeeping and the comm defmethod so the next
      ;; scenario exercises a genuine fresh load (FAIL_ON_LOAD etc.)
      (let [loaded-libs (var-get #'clojure.core/*loaded-libs*)]
        (dosync (alter loaded-libs disj 'isaac.comm.telly)))
      (remove-method comm-factory/create :telly))
    (tool-registry/clear!)
    (single-turn/clear-async-compactions!)
    (pool/set-wake-hook! nil)
    (let [mem-store (memory-store/create-store abs-dir)]
      (store/register-store! mem-store)
      (alter-var-root #'sidecar-store/create-store (constantly (fn [& _] mem-store))))))

;; Foundation parse-isaac-value special-cases tools.allow as a comma-split of
;; unqualified keywords (legacy allow-list tables). Polar cascade values are
;; EDN (:all, [:exec/run], [:memory/*]); read those first so crew overlays land.
(defn- quote-hyphenated-edn-tokens
  "Quote unquoted hyphenated tokens so `[2026-03-01-1000-s1x1]` is a string
   vector. Bare hyphenated tokens are invalid EDN numbers."
  [value]
  (str/replace value
               #"(?<=[\[\{\s,])(?<!:)([A-Za-z0-9]+(?:-[A-Za-z0-9]+)+)(?=[\]\}\s,])"
               "\"$1\""))

(alter-var-root #'ffs/parse-isaac-value
  (fn [orig]
    (fn [file-path path value]
      (cond
        (and (#{"tools.allow" "tools.deny"} path)
             (or (str/starts-with? value "[")
                 (str/starts-with? value "{")
                 (str/starts-with? value ":")
                 (str/starts-with? value "\"")
                 (str/starts-with? value "#")))
        (edn/read-string value)

        (and (or (str/starts-with? value "[")
                 (str/starts-with? value "{"))
             (re-find #"[0-9]+-[0-9A-Za-z]" value))
        (try
          (edn/read-string value)
          (catch Exception _
            (edn/read-string (quote-hyphenated-edn-tokens value))))

        :else
        (orig file-path path value)))))

;; Foundation row-matches? treats the table value as a raw regex. Feature cells
;; written as #"..." (gherkin regex-cell convention) must unwrap to the inner
;; pattern so tools.allow / #":all" matches the check-tool-allow-tokens message.
(alter-var-root #'config-steps/row-matches?
  (fn [orig]
    (fn [entry expected]
      (let [raw   (get expected "value")
            inner (when (string? raw)
                    (second (re-matches #"^#\"(.*)\"$" raw)))
            expected (if inner (assoc expected "value" inner) expected)]
        (orig entry expected)))))

;; region ----- Helpers -----


(defn- root-dir []
  (or (g/get :runtime-root-dir)
      (g/get :root)))

(defn- home-dir []
  (or (g/get :root)
      (some-> (g/get :runtime-root-dir) fs/parent)))

(defn- mem-fs []
  (or (g/get :mem-fs) (nexus/get :fs) (fs/real-fs)))

(defn- with-feature-fs [f]
  (nexus/-with-nested-nexus {:fs (mem-fs)}
    (f)))

(defn- commit-feature-config!
  "Load the feature's on-disk config and commit it as the snapshot, so the
   in-flight readers (resolve-behavior etc.) see the current config. Uses the
   non-validating loader + dangerously-install-config! (rather than load-config!)
   because feature fixtures are intentionally partial and need not pass full
   production validation."
  []
  (when-let [root (root-dir)]
    (config/dangerously-install-config!
      (:config (loader/load-config-result {:root root :fs (mem-fs)}))
      "feature: session behavior config")))

(defn- invalidate-feature-config! []
  (g/dissoc! :feature-config))

(defonce ^:private foundation-minimal-config-patched? (atom false))
(defonce ^:private foundation-config-file-patched? (atom false))
(defonce ^:private foundation-isaac-file-patched? (atom false))

(when (compare-and-set! foundation-minimal-config-patched? false true)
  (when-let [minimal-config-var (ns-resolve 'isaac.foundation.root-steps 'minimal-config)]
    (alter-var-root minimal-config-var
                    #(assoc-in % [:defaults :crew :tools :max-parallel] 4))))

(defn- stamp-fixture-default-crew [path content]
  (if-not (= "isaac.edn" path)
    content
    (try
      (let [cfg (edn/read-string content)]
        (if (or (not (map? cfg))
                (contains? (or (get-in cfg [:defaults :frequencies]) {}) :crew)
                (and (contains? (or (get-in cfg [:defaults :crew]) {}) :model)
                     (contains? cfg :crew)))
          content
          (let [crew-id (if (= 1 (count (:crew cfg)))
                          (first (keys (:crew cfg)))
                          "main")]
            (pr-str (-> cfg
                        (assoc-in [:defaults :frequencies :crew] crew-id)
                        (update :crew (fn [crew]
                                        (let [crew (or crew {})]
                                          (if (contains? crew crew-id)
                                            crew
                                            (assoc crew crew-id {}))))))))))
      (catch Exception _ content))))

(when (compare-and-set! foundation-config-file-patched? false true)
  (alter-var-root #'config-steps/config-file-containing
                  (fn [orig]
                    (fn [path content]
                      (orig path (stamp-fixture-default-crew path content))))))

(when (compare-and-set! foundation-isaac-file-patched? false true)
  (alter-var-root #'ffs/isaac-file-exists-with-content
                  (fn [orig]
                    (fn [path content]
                      (orig path (stamp-fixture-default-crew path content))
                      (when (str/ends-with? path "/session.edn")
                        (store/register-store! (with-feature-fs #(real-sidecar-create-store (root-dir) (mem-fs)))))))))

(defn- notify-config-change! [_path]
  (invalidate-feature-config!))

(defn- with-current-time [f]
  (if-let [current-time (g/get :current-time)]
    (binding [memory/*now* current-time]
      (f))
    (f)))

(defn- session-store []
  (or (store/registered-store)
      (sidecar-store/create-store (root-dir))))

(defn- open-session [session-name]
  (when-let [entry (store/get-session (session-store) session-name)]
    (log/info :session/opened :sessionId (:id entry))
    entry))

(defn- list-sessions
  ([]
   (store/list-sessions (session-store)))
  ([crew-id]
   (store/list-sessions-by-agent (session-store) crew-id)))

(defn- most-recent-session []
  (store/most-recent-session (session-store)))

(defn- get-session [session-key]
  (store/get-session (session-store) session-key))

(defn- get-transcript [session-key]
  (store/get-transcript (session-store) session-key))

(defn- get-active-transcript [session-key]
  (store/active-transcript (session-store) session-key))

(defn- get-chronicle-transcript [session-key]
  (store/chronicle-transcript (session-store) session-key))

(defn- fixture-crew [entry]
  (or (:crew entry)
      (:agent entry)
      (get-in (loaded-config) [:defaults :frequencies :crew])
      "main"))

(defn- open-session! [session-name opts]
  (let [cfg  (or (try (loader/snapshot "feature session open")
                      (catch Exception _ nil))
                 (loaded-config)
                 {})
        crew (or (:crew opts) (get-in cfg [:defaults :frequencies :crew]) "main")
        entry (store/open-session! (session-store) session-name (assoc opts :crew crew :config cfg))]
    entry))

(defn- update-session! [session-key updates]
  (store/update-session! (session-store) session-key updates))

(defn- append-message! [session-key message]
  (store/append-message! (session-store) session-key message))

(defn- append-error! [session-key error-entry]
  (store/append-error! (session-store) session-key error-entry))

(defn- append-compaction! [session-key compaction]
  (store/append-compaction! (session-store) session-key compaction))

(defn- splice-compaction! [session-key compaction]
  (store/splice-compaction! (session-store) session-key compaction))

(defn- current-session []
  (with-feature-fs
    #(or (when-let [id (g/get :current-key)]
           (get-session id))
         (first (list-sessions)))))

(defn- current-key []
  (or (g/get :current-key)
      (:id (current-session))))

(declare unquote-string)

(declare current-model-config)
(declare current-agent-config)

(defn- current-provider []
  (or (:provider (current-session))
      (:provider (current-model-config))))

(defn- parse-behavior-value [field value]
  (let [value (some-> value unquote-string)]
    (when-not (str/blank? (or value ""))
      (case field
        "compaction"        (edn/read-string value)
        "context-mode"      (keyword (edn/read-string value))
        "observers"         (edn/read-string value)
        "effort"            (parse-long value)
        "history-retention" (edn/read-string value)
        "model"             (session-ctx/normalize-model-ref (edn/read-string value))
        value))))

(defn- loaded-config []
  (or (g/get :feature-config)
      (let [fs*         (mem-fs)
            load!       #(with-feature-fs (fn [] (:config (loader/load-config-result {:root (root-dir) :fs fs*}))))
            entity-dir? #(with-feature-fs (fn [] (seq (fs/children fs* (str (root-dir) "/config/" %)))))
            cfg         (load!)
            cfg         (if (and (or (entity-dir? "crew") (entity-dir? "models") (entity-dir? "providers"))
                                 (empty? (or (:crew cfg) {}))
                                 (empty? (or (:models cfg) {}))
                                 (empty? (or (:providers cfg) {})))
                          (load!)
                          cfg)]
        (g/assoc! :feature-config cfg)
        cfg)))

(defn- merged-agents []
  (or (:crew (loaded-config)) {}))

(defn- loaded-models []
  (or (:models (loaded-config)) {}))

(defn- provider-config []
  (let [provider-name (current-provider)
        base-name     (first (str/split (str provider-name) #":"))
        agent-cfg     (current-agent-config)
        model-cfg     (current-model-config)]
    (merge (or (get (g/get :provider-configs) provider-name)
               (get (g/get :provider-configs) base-name)
               (resolve/resolve-provider (loaded-config) provider-name))
           (select-keys model-cfg [:enforce-context-window]))))

(defn- current-agent-config []
  (let [agent-id (fixture-crew (current-session))]
    (get (merged-agents) agent-id)))

(defn- crew-config-path [crew-id]
  (str (root-dir) "/config/crew/" crew-id ".edn"))

(defn- configured-crew-ids []
  (with-feature-fs
    (fn []
      (let [dir (str (root-dir) "/config/crew")]
        (->> (or (fs/children (mem-fs) dir) [])
             (filter #(str/ends-with? % ".edn"))
             (map #(subs % 0 (- (count %) 4)))
             sort
             vec)))))

(defn active-crew-id []
  (or (:crew (current-session))
      (:agent (current-session))
      (when (= 1 (count (configured-crew-ids)))
        (first (configured-crew-ids)))
      (get-in (loaded-config) [:defaults :frequencies :crew])))

(defn- unique-observer-crew-id []
  (let [extras (filter (fn [[id crew]]
                         (and (not= "main" (name id))
                              (seq (:observers crew))))
                       (or (:crew (loaded-config)) {}))]
    (when (= 1 (count extras))
      (name (ffirst extras)))))

(defn- isaac-edn-path []
  (str (root-dir) "/config/isaac.edn"))

(defn- read-isaac-edn []
  (let [fs* (mem-fs) path (isaac-edn-path)]
    (if (fs/exists? fs* path) (edn/read-string (fs/slurp fs* path)) {})))

(defn- write-isaac-edn! [data]
  (let [fs* (mem-fs) path (isaac-edn-path)]
    (fs/mkdirs fs* (fs/parent path))
    (fs/spit   fs* path (pr-str data))))

(defn- update-crew-config! [crew-id f]
  (with-feature-fs
    (fn []
      (let [root-data (read-isaac-edn)
            crew-kw   (keyword crew-id)]
        (if (contains? (:crew root-data) crew-kw)
          ;; isaac-4g2k: a root-declared crew entity (written via "the isaac
          ;; EDN file config/isaac.edn exists with: crew.<id>...") wins over
          ;; the config/crew/<id>.edn entity file wholesale (foundation's
          ;; merge-root-entity-with-schema assoc-in's the whole entity). Write
          ;; into the root entity instead so a later allow/deny step merges
          ;; alongside whatever that root entity already declared, rather
          ;; than being silently discarded at config load.
          (write-isaac-edn! (update-in root-data [:crew crew-kw] f))
          (let [path    (crew-config-path crew-id)
                fs*     (mem-fs)
                current (if (fs/exists? fs* path) (edn/read-string (fs/slurp fs* path)) {})
                updated (f current)]
            (fs/mkdirs fs* (fs/parent path))
            (fs/spit   fs* path (pr-str updated))))
        (invalidate-feature-config!)))))

(defn- lookup-model-cfg [models model-id]
  (let [id (session-ctx/normalize-model-ref model-id)]
    (or (get models id)
        (get models (keyword id))
        (some (fn [[_ cfg]] (when (= id (:model cfg)) cfg)) models)
        (first (filter #(= id (:model %)) (vals models))))))

(defn- current-model-config []
  (let [models    (loaded-models)
        session   (current-session)
        agent     (current-agent-config)
        defaults  (get-in (loaded-config) [:defaults :crew])
        model-id  (or (:model session) (:model agent) (:model defaults))]
    (lookup-model-cfg models model-id)))

(defn- parse-model-content [content]
  (let [trimmed (when (string? content) (str/trim content))]
    (if (and (string? trimmed)
             (str/starts-with? trimmed "[")
             (str/ends-with? trimmed "]"))
      (try
        (let [parsed (edn/read-string trimmed)]
          (if (vector? parsed) parsed content))
        (catch Exception _
          content))
      (some-> content (str/replace "\\n" "\n")))))

(declare await-turn!)

(defn- last-llm-request
  "The captured LLM request for prompt assertions. The `the user sends`
   path stores it in :llm-request, but the `isaac is run with` (CLI) path
   drives prompt-cli/run without a postflight to capture it. Fall back to
   the process-global last request recorded by drive.dispatch so CLI-run
   scenarios still see the request the agent actually sent. Grover also
   records the last request it served (including the :stop summary cycle)."
  []
  (when (g/get :turn-future)
    (await-turn!))
  (or (g/get :llm-request)
      (drive-dispatch/last-request)
      (grover/last-request)))

(defn- prompt-tools []
  (vec (or (:tools (last-llm-request)) (:tools (g/get :built-prompt)) [])))

(defn- prompt-tool-name [tool]
  (or (:name tool)
      (get-in tool [:function :name])))

 (def ^:private queued-response-headers
   #{"model"
     "type"
     "content"
     "tool_call"
     "tool_calls"
     "arguments"
     "id"
     "wait"
     "status"
     "retry-after"
     "retry-after-ms"
     "reason"
     "message"
     "usage.input_tokens"
     "usage.gauge_prompt_tokens"
     "usage.prompt_tokens"
     "usage.output_tokens"
     "usage.cache_read_input_tokens"
     "usage.cache_creation_input_tokens"
     "usage.output_tokens_details.reasoning_tokens"
     "usage.input_tokens_details.cached_tokens"
     "usage.prompt_tokens_details.cached_tokens"
     "usage.completion_tokens"
     "reasoning.effort"
    "reasoning.summary"})

(defn- header-row? [row]
  (and (= "model" (first row))
       (every? queued-response-headers row)))

(defn- queued-response-row->map [headers row]
  (let [m                 (zipmap headers row)
         tool-name         (or (get m "tool_call") (get m "tool"))
         arguments         (get m "arguments")
         cache-read        (some-> (get m "usage.cache_read_input_tokens") not-empty parse-long)
         cache-write       (some-> (get m "usage.cache_creation_input_tokens") not-empty parse-long)
         input-tokens      (some-> (get m "usage.input_tokens") not-empty parse-long)
         gauge-tokens      (some-> (get m "usage.gauge_prompt_tokens") not-empty parse-long)
         prompt-tokens     (some-> (get m "usage.prompt_tokens") not-empty parse-long)
         output-tokens     (some-> (or (get m "usage.output_tokens")
                                       (get m "usage.completion_tokens")) not-empty parse-long)
         reasoning-tokens  (some-> (get m "usage.output_tokens_details.reasoning_tokens") not-empty parse-long)
         input-cached      (some-> (get m "usage.input_tokens_details.cached_tokens") not-empty parse-long)
         prompt-cached     (some-> (get m "usage.prompt_tokens_details.cached_tokens") not-empty parse-long)
         reasoning-effort  (some-> (get m "reasoning.effort") not-empty)
         reasoning-summary (some-> (get m "reasoning.summary") not-empty)
         wait?             (= "true" (some-> (get m "wait") not-empty str/lower-case))
         status            (some-> (get m "status") not-empty parse-long)
         retry-after       (some-> (get m "retry-after") not-empty parse-long)
         retry-after-ms    (some-> (get m "retry-after-ms") not-empty parse-long)
         reason            (some-> (get m "reason") not-empty)]
    (cond-> {}
      (some? (get m "type"))
      (assoc :type (get m "type"))

      (and (get m "id") (not (str/blank? (get m "id"))))
      (assoc :id (get m "id"))

      (some? (get m "message"))
      (assoc :message (get m "message"))

      (not (str/blank? (get m "code")))
      (assoc :code (get m "code"))

      status
      (assoc :status status)

      retry-after
      (assoc :retry-after retry-after)

      retry-after-ms
      (assoc :retry-after-ms retry-after-ms)

      reason
      (assoc :reason (keyword reason))

      (or (some? (get m "content"))
          (and (not (str/blank? arguments)) (str/blank? tool-name)))
      (assoc :content (parse-model-content (or (get m "content") arguments)))

      (get m "model")
      (assoc :model (let [v (get m "model")] (when-not (str/blank? v) v)))

      (= "tool_calls" (some-> (get m "type") str/lower-case))
      (assoc :type "tool_calls")

      (some? (when-not (str/blank? tool-name) tool-name))
      (assoc :tool_call tool-name)

      (and (not (str/blank? tool-name))
           (not (str/blank? arguments)))
      (assoc :arguments (try
                          (json/parse-string arguments true)
                          (catch Exception _ arguments)))

      (and (get m "tool_calls") (not (str/blank? (get m "tool_calls"))))
      (assoc :tool_calls (json/parse-string (get m "tool_calls") true))

      (or input-tokens prompt-tokens output-tokens)
      (assoc :usage (cond-> {:output_tokens (or output-tokens 0)}
                      input-tokens (assoc :input_tokens input-tokens)
                      prompt-tokens (assoc :prompt_tokens prompt-tokens)))

      gauge-tokens
      (assoc-in [:usage :gauge_prompt_tokens] gauge-tokens)

      reasoning-tokens
      (assoc-in [:usage :output_tokens_details :reasoning_tokens] reasoning-tokens)

      input-cached
      (assoc-in [:usage :input_tokens_details :cached_tokens] input-cached)

      prompt-cached
      (assoc-in [:usage :prompt_tokens_details :cached_tokens] prompt-cached)

      cache-read
      (assoc-in [:usage :cache_read_input_tokens] cache-read)

      cache-write
      (assoc-in [:usage :cache_creation_input_tokens] cache-write)

       wait?
       (assoc :wait true)

       (or reasoning-effort reasoning-summary)
       (assoc :reasoning (cond-> {}
                           reasoning-effort  (assoc :effort reasoning-effort)
                           reasoning-summary (assoc :summary reasoning-summary))))))

(defn- queued-responses [table]
  (loop [headers   (:headers table)
         rows      (:rows table)
         responses []]
    (if-let [row (first rows)]
      (if (header-row? row)
        (recur row (rest rows) responses)
        (recur headers (rest rows) (conj responses (queued-response-row->map headers row))))
      responses)))

(defn- unquote-string [s]
  (if (and (string? s) (<= 2 (count s)) (str/starts-with? s "\"") (str/ends-with? s "\""))
    (subs s 1 (dec (count s)))
    s))

(defn- record-turn-result! [{:keys [output request result]}]
  (let [outbound-requests (or (seq (grover/provider-requests))
                              (seq (isaac.agent.llm.http/outbound-requests)))
        outbound-requests (some-> outbound-requests vec)
        grover-request    (some-> (grover/last-request) (hash-map :body))
        tool-result       (some->> (g/get :channel-events)
                                   deref
                                   (filter #(= "tool-result" (:event %)))
                                   last
                                   :result)
        event-text        (->> (or (some-> (g/get :channel-events) deref) [])
                               (filter #(#{"text-chunk" "chatter"} (:event %)))
                               (map :text)
                               (clojure.string/join))
        response-content  (or (get-in result [:response :content]) (:content result))
        full-output       (str output (or response-content event-text))]
    (g/assoc! :dispatch-result result)
    (g/assoc! :llm-result result)
    (g/assoc! :llm-request request)
    ;; accumulate each completed turn's chat request per session so
    ;; cache-stability assertions can compare system text across turns
    (when-let [k (g/get :current-key)]
      (g/update! :chat-requests-by-session
                 (fn [m] (update (or m {}) k (fnil conj []) request))))
    (g/assoc! :provider-request (or (last outbound-requests)
                                    (grover/last-provider-request)
                                    grover-request))
    ;; Append across turns so multi-turn scenarios can index request N.
    (g/update! :outbound-http-requests
               (fn [prior]
                 (vec (concat (or prior []) (or outbound-requests [])))))
    (g/assoc! :outbound-http-request (or (last outbound-requests)
                                         (grover/last-provider-request)
                                         grover-request))
    (g/assoc! :tool-result tool-result)
    (g/assoc! :output full-output)
    result))

(defn- complete-turn! [turn-result]
  (record-turn-result! turn-result)
  ;; A Grover reply hold covers one reply; once its turn completes, later
  ;; slow turns are no longer held by the scenario.
  (g/dissoc! :grover-reply-hold-ms)
  (g/dissoc! :turn-future))

(defn await-turn! []
  (when-let [turn-future (g/get :turn-future)]
    (let [result (deref turn-future turn-wait-ms ::timeout)]
      (when (= ::timeout result)
        (throw (ex-info turn-timeout-message {})))
      (complete-turn! result)
      (session-observer/drain-all!)
      (g/update! :turn-futures-by-session
                 (fn [futures] (into {} (remove (fn [[_ f]] (= f turn-future)) futures)))))))

(defn -drain-parked-turn!
  "Release Grover wait-gates and cancel so a parked send cannot leak into
   the next scenario's scripted queue (CI flake after isaac-9xtv parking)."
  []
  (when-let [turn-future (g/get :turn-future)]
    (when-not (realized? turn-future)
      (doseq [session-key (keys @@#'grover/wait-gates*)]
        (grover/release-wait! session-key))
      (when-let [session-key (g/get :current-key)]
        (bridge-cancel/cancel! session-key))
      (when (= ::timeout (deref turn-future 2000 ::timeout))
        (future-cancel turn-future)))
    (g/dissoc! :turn-future)))

(defn- await-acp-turn! []
  (when-let [turn-future (g/get :acp-turn-future)]
    (let [result (deref turn-future 2000 ::timeout)]
      (when (= ::timeout result)
        (throw (ex-info "ACP turn did not complete within 2 seconds" {})))
      (g/dissoc! :acp-turn-future)
      result)))

;; endregion ^^^^^ Helpers ^^^^^

;; region ----- Given: Infrastructure -----


;; initialize-root! ("an empty Isaac root at" etc.), empty-state,
;; empty-state-directory, in-memory-state moved to
;; isaac.foundation.root-steps. The server-side teardown that initialize-root!
;; runs is registered via froot/register-root-setup-hook! above.

(defn- write-grover-provider-files! [root]
  (let [config-root   (str root "/config")
        fs*           (mem-fs)
        model-path    (str config-root "/models/grover.edn")
        provider-path (str config-root "/providers/grover.edn")]
    (fs/mkdirs fs* (str config-root "/models"))
    (fs/mkdirs fs* (str config-root "/providers"))
    (when-not (fs/exists? fs* model-path)
      (fs/spit fs* model-path (pr-str {:model "echo" :provider :grover :context-window 32768})))
    (when-not (fs/exists? fs* provider-path)
      (fs/spit fs* provider-path (pr-str {})))
    (invalidate-feature-config!)))

(defn- write-grover-defaults! []
  (let [root (str (root-dir) "/config")
        fs*  (mem-fs)]
    (fs/mkdirs fs* root)
    (fs/spit   fs* (str root "/isaac.edn")
                    (pr-str {:defaults {:frequencies {:crew "main"}
                                        :crew        {:model "grover"
                                                      :tools {:max-parallel 4
                                                              :directories  {:allow [:cwd :quarters]}}}}}))
    (fs/mkdirs fs* (str root "/crew"))
    (write-grover-provider-files! (root-dir))
    (fs/spit   fs* (str root "/crew/main.edn")
                    (pr-str {:model :grover :soul "You are Atticus."}))
    (invalidate-feature-config!)))

(defn ensure-grover-provider-files!
  "Materialize grover as a configured provider/model so CLI validation
   accepts :provider grover and the echo model alias after a partial
   'an Isaac root at' seed."
  []
  (when-let [root (root-dir)]
    (with-feature-fs #(write-grover-provider-files! root))))

(defn default-grover-setup []
  (grover/install-test-fixture!)
  (froot/initialize-root! "target/test-state" true)
  (with-feature-fs write-grover-defaults!))

(defn default-grover-setup-in [dir]
  (grover/install-test-fixture!)
  (froot/initialize-root! dir true)
  (with-feature-fs write-grover-defaults!))

(defn crew-has-tools [table]
  (let [tools (mapv (fn [row]
                      (let [t (zipmap (:headers table) row)]
                        {:name        (get t "name")
                         :description (get t "description")
                         :parameters  (json/parse-string (get t "parameters") true)}))
                    (:rows table))
        allow   (mapv (comp keyword :name) tools)
        crew-id (active-crew-id)]
    (g/assoc! :tools tools)
    (doseq [tool tools]
      (when-not (tool-registry/lookup (:name tool))
        (tool-registry/register! (assoc tool :handler (fn [_] {:result "ok"})))))
    (update-crew-config! crew-id #(update % :tools merge {:allow allow}))))

(defn config-applied
  "Delegates to the foundation-grade `config:` step implementation."
  [table]
  (fconfig/config-applied table))

(defn- persist-config-entry! [k v]
  (fconfig/persist-config-entry! k v))

(defn isaac-config-path-is [path value]
  (when-not (str/blank? (or value ""))
    (persist-config-entry! path value)))

(defn unavailable-tool-server [name]
  (g/update! :unavailable-test-servers (fnil conj #{}) name))

(defn test-unavailable-tool-servers []
  (vec (g/get :unavailable-test-servers)))

(defn crew-tool-allow [crew-id tools-str]
  (with-feature-fs
    (fn []
      (let [allow (->> (str/split tools-str #",")
                       (map str/trim)
                       (remove str/blank?)
                       (mapv keyword))]
        (update-crew-config! crew-id #(update % :tools merge {:allow allow}))))))

(defn telly-comm-module-registered []
  ;; Module ids contain dots; persist-config-entry! splits on "." so we
  ;; must write :isaac.comm.telly as a single :modules key.
  (when-let [root (root-dir)]
    (with-feature-fs
      (fn []
        (let [path    (str root "/config/isaac.edn")
              fs*     (mem-fs)
              current (if (fs/exists? fs* path) (edn/read-string (fs/slurp fs* path)) {})
              updated (update current :modules assoc :isaac.comm.telly
                              {:local/root "modules/isaac.comm.telly"})]
          (fs/mkdirs fs* (fs/parent path))
          (fs/spit   fs* path (pr-str updated))
          (invalidate-feature-config!))))))

(defn ollama-server-running []
  (g/update! :provider-configs
             (fn [m] (assoc (or m {}) "ollama" {:base-url "http://localhost:11434"}))))

(defn ollama-model-available [_model]
  nil)

(defn ollama-server-not-running []
  (g/update! :provider-configs
             (fn [m] (assoc (or m {}) "ollama" {:base-url "http://localhost:99999"}))))

(defn responses-queued [table]
  (let [stream (grover/take-next-responses-stream!)]
    (grover/reset-queue!)
    (when stream (grover/set-next-responses-stream! stream)))
  (when (g/get :llm-delay-enabled?)
    (grover/enable-delay!))
  (let [responses (queued-responses table)
        pending   (g/get :pending-grover-responses)]
    (grover/enqueue! (into (vec pending) responses))
    (g/dissoc! :pending-grover-responses)))

(defn grover-holds-next-reply [ms]
  (g/assoc! :grover-reply-hold-ms ms)
  (grover/hold-next-reply-ms! ms))

(defn next-responses-stream [table]
  (grover/set-next-responses-stream!
    (mapv (fn [row]
            (reduce (fn [event [header value]]
                      (if (str/blank? value)
                        event
                        (assoc-in event (mapv keyword (str/split header #"\.")) value)))
                    {} (map vector (:headers table) row)))
          (:rows table))))

(defn grover-raw-response [content]
  (grover/reset-queue!)
  (grover/set-raw-response! (edn/read-string content)))

(defn grover-wire-stop-reason [reason]
  (grover/set-wire-stop-reason! reason))

(defn grover-raw-tool-call [tool-name arguments]
  (g/assoc! :pending-grover-responses
            [{:type "tool_call" :tool_call tool-name :arguments arguments}]))

(defn cycle-limit-is [n]
  (g/assoc! :cycle-limit-loops n))

(defn llm-response-delayed [_seconds]
  (g/assoc! :llm-delay-enabled? true)
  (grover/enable-delay!))

(defn llm-throws-exception [message]
  (grover/reset-queue!)
  (grover/enqueue! [{:type "exception" :content message}]))

;; endregion ^^^^^ Given: Infrastructure ^^^^^

;; region ----- Given: Sessions & Transcripts -----

(defn- format-iso [instant]
  (.format (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss")
           (.atOffset instant java.time.ZoneOffset/UTC)))

(defn- create-session-from-row! [row-map]
  (with-feature-fs
    (fn []
      (commit-feature-config!)
      (let [name        (get row-map "name")
            agent       (or (get row-map "crew")
                            (get row-map "agent")
                            (let [prefix (first (str/split name #"-" 2))]
                              (when (contains? (merged-agents) prefix) prefix)))
            origin-kind (get row-map "origin.kind")
            origin-name (get row-map "origin.name")
            origin      (when origin-kind
                          (cond-> {:kind origin-kind}
                            origin-name (assoc :name origin-name)))
            history-retention (some-> (get row-map "history-retention") keyword)
            tags        (some-> (get row-map "tags") edn/read-string)
            comms       (some-> (get row-map "comms") (str/split #"\s*,\s*") set)
            entry       (or (open-session name)
                            (with-current-time
                              #(open-session! name {:crew agent :agent agent :cwd (root-dir)
                                                    :nonce (get row-map "nonce")
                                                    :tags tags
                                                    :history-retention history-retention
                                                    :origin origin})))
            compaction  (cond-> {}
                           (get row-map "compaction.strategy")  (assoc :strategy (keyword (get row-map "compaction.strategy")))
                           (get row-map "compaction.threshold") (assoc :threshold (Double/parseDouble (get row-map "compaction.threshold")))
                           (get row-map "compaction.head")      (assoc :head (Double/parseDouble (get row-map "compaction.head")))
                           (get row-map "compaction.consecutive-failures")
                           (assoc :consecutive-failures (parse-long (get row-map "compaction.consecutive-failures")))
                           (or (get row-map "compaction.async?")
                               (get row-map "compaction.async"))
                           (assoc :async? (= "true" (or (get row-map "compaction.async?")
                                                         (get row-map "compaction.async")))))
            now-str     (when-let [t (g/get :current-time)] (format-iso t))
             updates     (cond-> {}
                           (or (get row-map "updated-at") now-str) (assoc :updated-at (or (get row-map "updated-at") now-str))
                           (or (get row-map "createdAt") now-str) (assoc :createdAt (or (get row-map "createdAt") now-str))
                          (get row-map "model")        (assoc :model (get row-map "model"))
                          (get row-map "cwd")          (assoc :cwd (let [cwd (get row-map "cwd")]
                                                                      (if (str/starts-with? cwd "/")
                                                                        cwd
                                                                        (str (root-dir) "/" cwd))))
                           (get row-map "total-tokens")  (assoc :total-tokens (parse-long (get row-map "total-tokens")))
                           (get row-map "last-input-tokens") (assoc :last-input-tokens (parse-long (get row-map "last-input-tokens")))
                           (get row-map "token-drift-ratio") (assoc :token-drift-ratio (Double/parseDouble (get row-map "token-drift-ratio")))
                            (get row-map "input-tokens")  (assoc :input-tokens (parse-long (get row-map "input-tokens")))
                            (get row-map "output-tokens") (assoc :output-tokens (parse-long (get row-map "output-tokens")))
                            (get row-map "compaction-count") (assoc :compaction-count (parse-long (get row-map "compaction-count")))
                            (not (str/blank? (get row-map "block.reason")))
                            (assoc :block (cond-> {:reason (keyword (str/replace (get row-map "block.reason") #"^:" ""))}
                                            (not (str/blank? (get row-map "block.at")))
                                            (assoc :at (get row-map "block.at"))))
                            (get row-map "nonce") (assoc :nonce (get row-map "nonce"))
                            tags (assoc :tags tags)
                            comms (assoc :comms comms)
                            history-retention (assoc :history-retention history-retention)
                            (seq compaction) (assoc :compaction compaction))]
        (let [updates (cond-> updates
                        (and (contains? updates :total-tokens)
                             (not (contains? updates :last-input-tokens)))
                        (assoc :last-input-tokens (:total-tokens updates))
                        (and (contains? updates :input-tokens)
                             (not (contains? updates :turn-input-tokens)))
                        (assoc :turn-input-tokens (:input-tokens updates)))]
         (when (seq updates)
           (update-session! (:id entry) updates))
         (g/assoc! :current-key (:id entry))
         entry)))))

(defn sessions-exist [table]
  (doseq [row (:rows table)]
    (create-session-from-row! (zipmap (:headers table) row))))

(defn- parse-embedded-argv [argv]
  (->> (re-seq #"\"([^\"]*)\"|(\S+)" (str argv))
       (map (fn [[_ quoted bare]] (or quoted bare)))
       vec))

(defn- ensure-embedded-cli-commands!
  "Grover setup installs the live runtime without main/run, so CLI berths
   are not in the registry. A hosted server registers them at boot; do that
   once here without re-installing config."
  []
  (when-not (cli-registry/get-command "sessions")
    (module-loader/process-manifest-berths! (module-loader/builtin-index))))

(defn- capture-embedded! [thunk]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)]
    (binding [*out* out *err* err]
      (let [code (or (thunk) 0)]
        (g/assoc! :output (str out))
        (g/assoc! :stderr (str err))
        (g/assoc! :exit-code (long code))
        code))))

(defn command-run-embedded [argv]
  (let [argv (parse-embedded-argv argv)
        root (or (g/get :runtime-root-dir) (g/get :root))]
    (ensure-embedded-cli-commands!)
    (capture-embedded!
      (fn []
        (host/run-embedded {:argv argv :root root})))))

(defn command-run-embedded-with-cwd [argv cwd]
  (let [argv (parse-embedded-argv argv)
        root (or (g/get :runtime-root-dir) (g/get :root))]
    (ensure-embedded-cli-commands!)
    (capture-embedded!
      (fn []
        (host/run-embedded {:argv argv :root root :cwd cwd})))))

(defn session-exists-quoted [session-name]
  (g/should-not-be-nil (with-feature-fs #(get-session session-name))))

(defn session-exists [session-name]
  (when-not (with-feature-fs #(get-session session-name))
    (with-feature-fs #(open-session! session-name {:cwd (root-dir)})))
  (g/should-not-be-nil (with-feature-fs #(get-session session-name))))

(defn session-does-not-exist [session-name]
  (g/should-be-nil (with-feature-fs #(get-session session-name))))

(defn session-is-in-flight [session-name]
  (let [session-store (session-store)
        session-id    (#'store/name->id session-name)]
    (g/should (store/mark-in-flight! session-store session-id))
    (store/record-turn-marker! session-store session-id
                               {:source :feature :session-id session-id})))

(defn session-matches [key-str table]
  (await-turn!)
  (let [session (with-feature-fs #(get-session key-str))
        result  (match/match-object table session)]
    (g/should= [] (:failures result))))

(defn session-has-effort [session-name effort-str]
  (with-feature-fs
    (fn []
      (let [session (get-session session-name)
            n       (parse-long effort-str)]
        (update-session! (:id session) {:effort n})))))


(defn- append-transcript-entry! [key-str row-map]
  (with-feature-fs
    (fn []
      (let [entry-type (get row-map "type" "message")]
        (case entry-type
          "compaction"
          (append-compaction! key-str
                              {:summary          (get row-map "summary")
                               :firstKeptEntryId (get row-map "firstKeptEntryId")
                               :tokensBefore     (some-> (get row-map "tokensBefore") parse-long)})

          "toolCall"
          (append-message! key-str
                           {:role    "assistant"
                            :content [{:type      "toolCall"
                                       :id        (or (get row-map "id") (str (java.util.UUID/randomUUID)))
                                       :name      (get row-map "name")
                                       :arguments (or (some-> (get row-map "arguments") (json/parse-string true)) {})}]})

          "toolResult"
          (append-message! key-str
                           {:role       "toolResult"
                            :toolCallId (or (get row-map "id")
                                            (get row-map "message.id"))
                            :content    (get row-map "message.content")
                            :isError    (= "true" (get row-map "isError"))})

          ;; default: message
          (append-message! key-str
                           (cond-> {:role    (get row-map "message.role")
                                    :content (get row-map "message.content")}
                             (seq (get row-map "message.origin.kind"))
                             (assoc :origin (cond-> {:kind (keyword (get row-map "message.origin.kind"))}
                                              (seq (get row-map "message.origin.handle"))
                                              (assoc :handle (get row-map "message.origin.handle"))))

                             (get row-map "message.id")
                             (assoc :id (get row-map "message.id"))

                             (get row-map "message.toolCallId")
                             (assoc :toolCallId (get row-map "message.toolCallId"))

                             (get row-map "tokens")
                             (assoc :tokens (parse-long (get row-map "tokens")))

                             (get row-map "message.model")
                             (assoc :model (get row-map "message.model"))

                             (get row-map "message.provider")
                             (assoc :provider (get row-map "message.provider"))

                             (get row-map "message.crew")
                             (assoc :crew (get row-map "message.crew"))

                             (get row-map "message.api")
                             (assoc :api (get row-map "message.api"))

                             (get row-map "message.stopReason")
                             (assoc :stopReason (get row-map "message.stopReason"))

                             (or (get row-map "message.usage.input")
                                 (get row-map "message.usage.output"))
                             (assoc :usage (cond-> {}
                                             (get row-map "message.usage.input")
                                             (assoc :input (parse-long (get row-map "message.usage.input")))
                                             (get row-map "message.usage.output")
                                             (assoc :output (parse-long (get row-map "message.usage.output")))))

                             )))))))

(defn session-has-transcript [key-str table]
  (g/assoc! :current-key key-str)
  (doseq [row (:rows table)]
    (let [row-map (zipmap (:headers table) row)]
      (if-let [timestamp (get row-map "timestamp")]
        (binding [memory/*now* (java.time.Instant/parse timestamp)]
          (append-transcript-entry! key-str row-map))
        (append-transcript-entry! key-str row-map)))))

(defn session-has-error-entry [key-str content]
  (with-feature-fs
    #(append-error! key-str {:content (unquote-string content)
                             :error   ":llm-error"})))

;; endregion ^^^^^ Given: Sessions & Transcripts ^^^^^

;; region ----- When -----

(defn session-created-randomly []
  (let [entry (with-feature-fs #(open-session! nil {:cwd (root-dir)}))]
    (g/assoc! :current-key (:id entry))))

(defn session-created-without-name []
  (let [entry (with-feature-fs #(open-session! nil {:cwd (root-dir)}))]
    (g/assoc! :last-session entry)
    (g/assoc! :current-key (:id entry))))

(defn session-created-with-name-quoted [session-name]
  (try
    (let [entry (with-feature-fs #(open-session! session-name {:cwd (root-dir)}))]
      (g/assoc! :current-key (:id entry))
      (g/dissoc! :error))
    (catch clojure.lang.ExceptionInfo e
      (g/assoc! :error (.getMessage e)))))

(defn session-created-named [session-name]
  (let [entry (with-feature-fs #(open-session! session-name {:cwd (root-dir)}))]
    (g/assoc! :last-session entry)
    (g/assoc! :current-key (:id entry))))

(defn session-created-with-explicit-behavior [session-name field value]
  (let [name  (unquote-string session-name)
        value (parse-behavior-value field value)
        opts  (cond-> {}
                (some? value) (assoc (keyword field) value))
        entry (with-feature-fs #(do (commit-feature-config!)
                                    (session-ctx/create-with-resolved-behavior!
                                      name
                                      (assoc opts :crew (or (:crew opts)
                                                            (get-in (loaded-config) [:defaults :frequencies :crew])
                                                            "main")))))]
    (g/assoc! :last-session entry)
    (g/assoc! :current-key (:id entry))))

(defn session-exists-with-behavior [session-name field value]
  (let [name  (unquote-string session-name)
        value (parse-behavior-value field value)]
    (with-feature-fs
      (fn []
        (commit-feature-config!)
        (let [cfg   (loaded-config)
              crew  (or (unique-observer-crew-id) (defaults/crew-id cfg) "main")
              entry (or (get-session name)
                        (session-ctx/create-with-resolved-behavior!
                          name {:crew crew :config cfg :session-store (session-store)}))]
          (when (some? value)
            (update-session! (:id entry) {(keyword field) value}))
          (g/assoc! :current-key (:id entry)))))))

(defn resolved-behavior-matches [session-name table]
  (let [behavior (with-feature-fs #(do (commit-feature-config!)
                                       (session-ctx/resolve-behavior (unquote-string session-name))))
        result   (match/match-object table behavior)]
    (g/should= [] (:failures result))))

(defn resolved-behavior-has [session-name field value]
  (let [behavior (with-feature-fs #(do (commit-feature-config!)
                                       (session-ctx/resolve-behavior (unquote-string session-name))))
        expected (cond-> (parse-behavior-value field value)
                   (= "compaction" field) ((fn [compaction]
                                              (cond-> compaction
                                                (contains? compaction :head) (update :head double)
                                                (contains? compaction :threshold) (update :threshold double)))))
        actual   (get behavior (keyword field))]
    (if (= "compaction" field)
      (g/should= (merge actual expected) actual)
      (g/should= expected actual))))

(defn session-opened [session-name]
  (let [name  (unquote-string session-name)
        entry (with-feature-fs #(open-session name))]
    (g/assoc! :current-key (:id entry))))

(defn entries-appended [key-str table]
  (g/assoc! :current-key key-str)
  (doseq [row (:rows table)]
    (let [row-map (zipmap (:headers table) row)]
      (append-transcript-entry! key-str row-map))))

(defn two-large-tool-results-appended-concurrently [key-str]
  (g/assoc! :current-key key-str)
  (with-feature-fs
    (fn []
      (let [payload (apply str (repeat 80 "See [the TDD skill] "))
            store   (session-store)
            done    (java.util.concurrent.CountDownLatch. 2)
            errors  (atom [])
            append! (fn [id]
                      (try
                        (store/append-message! store key-str
                                               {:role       "toolResult"
                                                :id         id
                                                :toolCallId id
                                                :content    payload})
                        (catch Throwable t (swap! errors conj t))
                        (finally (.countDown done))))]
        (future (append! "call-port"))
        (future (append! "call-starboard"))
        (.await done)
        (when (seq @errors)
          (throw (ex-info "concurrent toolResult append failed" {:errors @errors})))))))

(defn- session-current-path [session]
  (session-impl-common/current-transcript-path
    (root-dir)
    (fixture-crew session)
    (:id session)))

(defn every-transcript-line-valid-edn [key-str]
  (with-feature-fs
    (fn []
      (let [session (get-session key-str)
            path    (session-current-path session)
            text    (or (fs/slurp (mem-fs) path) "")
            lines   (vec (remove str/blank? (str/split-lines text)))]
        (g/should (seq lines))
        (doseq [line lines]
          (let [parsed (try (session-impl-common/read-edn-line line)
                            (catch Exception e e))]
            (g/should (map? parsed))))))))

(defn effective-history-starts-after-transcript-entry-index [key-str idx]
  (with-feature-fs
    (fn []
      (let [idx     (long idx)
            session (get-session key-str)
            entries (vec (get-transcript key-str))
            kept    (vec (drop (inc idx) entries))]
        (session-impl-common/write-transcript! (root-dir)
                                              (fixture-crew session)
                                              (:id session)
                                              kept
                                              (mem-fs))))))

(defn compaction-spliced-into-session [key-str table]
  (g/assoc! :current-key key-str)
  (let [row-map         (into {}
                              (map (fn [row]
                                     (let [m (zipmap (:headers table) row)]
                                       [(get m "key") (get m "value")]))
                                   (:rows table)))
        first-kept-idx  (some-> (get row-map "firstKeptIndex") not-empty parse-long)
        compacted-idxs  (some-> (get row-map "compactedIndexes")
                                edn/read-string
                                ((fn [parsed]
                                   (cond
                                     (nil? parsed)                 []
                                     (number? parsed)              [parsed]
                                     (and (= 1 (count parsed))
                                          (sequential? (first parsed))) (vec (first parsed))
                                     :else                         (vec parsed)))))
        tokens-before   (some-> (get row-map "tokensBefore") not-empty parse-long)]
    (with-feature-fs
      (fn []
        (let [transcript    (->> (get-transcript key-str)
                                 (remove #(= "session" (:type %)))
                                 vec)
              first-kept-id (when (some? first-kept-idx)
                              (:id (nth transcript first-kept-idx nil)))
              compacted-ids (mapv (fn [idx]
                                    (or (:id (nth transcript idx nil))
                                        (throw (ex-info "invalid compacted index"
                                                        {:index idx :session key-str}))))
                                  compacted-idxs)]
          (splice-compaction! key-str
                              {:summary           (get row-map "summary")
                               :firstKeptEntryId  first-kept-id
                               :tokensBefore      tokens-before
                               :compactedEntryIds compacted-ids}))))))

(defn -prepare-next-send! []
  (when-let [prior (g/get :turn-future)]
    (when (realized? prior)
      (complete-turn! @prior))))

(def ^:dynamic *finish-unheld-turn?*
  "Blocking sends finish a first turn that the scenario does not hold.
   Sends 'without waiting' bind this false and keep returning while it runs."
  true)

(defn- turn-held?
  "True when the scenario itself keeps key-str's turn in flight: a Grover
   wait-gate, the LLM-delay switch, a timed Grover reply hold, or a tool call
   already started (cancel/suspend scenarios run endless tools). A turn that is
   merely slow (a loaded machine) is not held."
  [key-str events]
  (boolean (or (grover/waiting? key-str)
               (g/get :llm-delay-enabled?)
               (g/get :grover-reply-hold-ms)
               (some #(= "tool-call" (:event %)) @events))))

(defn -settle-pending-send!
  "A send whose turn did not finish within the first 50 ms deref. Only the first
   turn is settled: a send queued behind an existing turn never awaits, since
   :turn-future is that other turn. A blocking send waits until its turn either
   finishes (then records it) or is held by the scenario (then stays parked);
   the turn-start event alone is not a reason to stop waiting."
  [turn-future existing-turn-future key-str events]
  (when (nil? existing-turn-future)
    (when *finish-unheld-turn?*
      (helper/await-condition #(or (realized? turn-future) (turn-held? key-str events)) turn-wait-ms))
    (when (and (realized? turn-future)
               (not (grover/waiting? key-str)))
      (await-turn!))))

(defn normalize-feature-config [cfg]
  ;; Foundation normalizes entity tables from the cached schema. Keep the
  ;; already-loaded named pools even if that cache predates the pool descriptor.
  (assoc (loader/normalize-config cfg) :resource-pools (:resource-pools cfg)))

(defn user-sends-on-session
  ([content key-str]
   (user-sends-on-session content key-str nil nil nil))
  ([content key-str resource-pools]
   (user-sends-on-session content key-str resource-pools nil nil))
  ([content key-str resource-pools crew-id]
   (user-sends-on-session content key-str resource-pools crew-id nil))
  ([content key-str resource-pools crew-id coalesce-key]
   (-prepare-next-send!)
   (g/assoc! :current-key key-str)
   (grover/clear-provider-requests!)
   (isaac.agent.llm.http/clear-outbound-requests!)
   (drive-dispatch/clear-last-request!)
   (let [cfg           (cond-> (normalize-feature-config (loaded-config))
                         (seq (g/get :unavailable-test-servers))
                         (assoc-in [:module-index :isaac.tool.test-unavailable :manifest :isaac.agent/tool-providers]
                                   {:test-unavailable {:unavailable 'isaac.agent.session.session-steps/test-unavailable-tool-servers}}))
         _             (config/dangerously-install-config! cfg "spec")
         _             (commit-feature-config!)
         agent-cfg     (current-agent-config)
         model-cfg     (current-model-config)
         provider-name (:provider model-cfg)
         max-loops     (g/get :cycle-limit-loops)
         events        (atom [])
         channel       (memory-comm/channel events)
         p-cfg         (provider-config)
         send-opts     (cond-> {:soul           (:soul agent-cfg)
                                :provider       (when provider-name
                                                  (llm-provider/make-provider provider-name p-cfg))
                                :context-window (:context-window model-cfg)
                                :origin         {:kind :cli}
                                :comm           channel
                                :crew           (or crew-id
                                                     (:crew (get-session key-str))
                                                     (unique-observer-crew-id)
                                                     (active-crew-id))
                                :config         cfg}
                         (seq resource-pools) (assoc :resource-pools resource-pools)
                         coalesce-key (assoc :coalesce-key coalesce-key))]
     (g/assoc! :channel-events events)
     (g/assoc! :memory-comm-events events)
     (let [existing-turn-future (g/get :turn-future)
           turn-future          (future
                                  (let [result (atom nil)
                                        output (with-out-str
                                                 (with-feature-fs
                                                   (fn []
                                                     (with-current-time
                                                       (fn []
                                                         (try
                                                           (reset! result ((fn []
                                                                             (let [request (cond-> (assoc send-opts :session-key key-str :input content)
                                                                             (g/get :next-attachments) (assoc :attachments (g/get :next-attachments)))]
                                                                               (if max-loops
                                                                                 (with-redefs [tool-loop/default-max-loops max-loops]
                                                                                   (bridge/dispatch! (root-dir) request))
                                                                                 (bridge/dispatch! (root-dir) request))))))
                                                           (catch Exception e
                                                             (reset! result {:error :exception :message (.getMessage e)}))))))))]
                                    {:output  output
                                     :request (or (drive-dispatch/last-request)
                                                  (grover/last-request))
                                     :result  @result}))]
       (g/update! :turn-futures (fnil conj []) turn-future)
     (let [result (if existing-turn-future ::pending (deref turn-future 50 ::pending))]
         (if (= ::pending result)
           (do
             (g/update! :turn-futures-by-session (fnil assoc {}) key-str turn-future)
             (when-not existing-turn-future
               (g/assoc! :turn-future turn-future))
             (when-not existing-turn-future
               (helper/await-condition
                 (fn []
                   (or (realized? turn-future)
                       (some (fn [e] (= "turn-start" (:event e))) @events)
                       (grover/waiting? key-str)))
                 1000))
             ;; Wait-gated scripted replies and still-running turns stay
             ;; parked so later steps can cancel, suspend, or assert
             ;; in-flight state. Fast error/success turns finish here so
             ;; subsequent When/Then steps see the delivery queue.
             (-settle-pending-send! turn-future existing-turn-future key-str events))
           (do
             (when existing-turn-future
               (g/assoc! :turn-future existing-turn-future))
             (record-turn-result! result)
             (session-observer/drain-all!)))))
     (g/assoc! :memory-comm-events events))))

(defn charge-dispatched-with
  "Builds a charge via charge/build then dispatch! — the pre-built skip path."
  [table]
  (let [kv (into {}
                 (map (fn [[k v]] [(keyword k) (str v)])
                      (or (:rows table) [])))
        session-key (:session-key kv)
        crew        (:crew kv)
        input       (:input kv)]
    (g/assoc! :current-key session-key)
    (grover/clear-provider-requests!)
    (isaac.agent.llm.http/clear-outbound-requests!)
    (drive-dispatch/clear-last-request!)
    (let [cfg     (loader/normalize-config (loaded-config))
          _       (config/dangerously-install-config! cfg "spec")
          _       (commit-feature-config!)
          events  (atom [])
          channel (memory-comm/channel events)
          result  (atom nil)
          output  (with-out-str
                    (with-feature-fs
                      (fn []
                        (with-current-time
                          (fn []
                            (try
                              (reset! result
                                      (bridge/dispatch!
                                        (charge/build {:session-key session-key
                                                       :input       input
                                                       :crew        crew
                                                       :config      cfg
                                                       :origin      {:kind :cli}
                                                       :comm        channel})))
                              (catch Exception e
                                (reset! result {:error :exception :message (.getMessage e)}))))))))]
      (record-turn-result! {:output  output
                            :request (or (drive-dispatch/last-request)
                                         (grover/last-request))
                            :result  @result})
      (g/assoc! :memory-comm-events events)
      (g/assoc! :channel-events events))))

(defn turn-ends-on-session [key-str]
  (when-let [turn-future (or (g/get-in [:turn-futures-by-session key-str])
                             (g/get :turn-future))]
    (helper/await-condition #(or (realized? turn-future)
                                 (grover/waiting? key-str)))
    (when (and (not (realized? turn-future))
               (grover/waiting? key-str))
      (grover/release-wait! key-str))
    (let [result (deref turn-future turn-wait-ms ::timeout)]
      (when (= ::timeout result)
        (throw (ex-info turn-timeout-message {})))
      (g/update! :turn-futures-by-session dissoc key-str)
      (when (= turn-future (g/get :turn-future))
        (complete-turn! result))))
  ;; This session's release (in-flight clear, pool lease) can itself wake a
  ;; held or waiting-session turn on the turn queue — bridge.core's own
  ;; drain-on-release nudge starts it and moves on (isaac-e9jl); await that
  ;; chain too so the very next step can assert on its outcome.
  (turn-worker/await-idle!))

(defn session-in-flight-status [key-str expected]
  (g/should= (= "true" expected) (store/in-flight? (session-store) key-str)))

(defn dispatch-refused-with-reason [reason]
  (g/should= {:dispatched? false :reason (keyword reason)}
             (select-keys (or (g/get :dispatch-result) {}) [:dispatched? :reason])))

(defn turn-cancelled [key-str]
  (bridge-cancel/cancel! key-str)
  (await-turn!))

(defn in-flight-turns-suspended
  ([] (in-flight-turns-suspended {}))
  ([{:keys [timeout-ms]}]
   (let [store (session-store)]
     (helper/await-condition
       #(pos? (count (store/in-flight-sessions store)))
       10000)
     (bridge-suspend/suspend! {:timeout-ms (or timeout-ms bridge-suspend/default-timeout-ms)
                               :session-store store}))))

(defn in-flight-turns-suspended-with-timeout [timeout-ms]
  (in-flight-turns-suspended {:timeout-ms (parse-long timeout-ms)}))

(defn- load-disk-turn-markers! [store root]
  (when (and root store)
    (doseq [marker (session-impl-common/turn-markers* root (mem-fs))]
      (store/record-turn-marker! store (:session-id marker) marker))))

(defn child-turn-left-suspended-by-shutdown []
  (with-feature-fs
    (fn []
      (binding [turn-queue/*root* (root-dir)]
        (let [children (filter #(= :subagent (get-in % [:origin :kind])) (turn-queue/all-turns))
              child    (first children)]
          (when-not (= 1 (count children))
            (throw (ex-info "expected one child turn" {:children (count children)})))
          (turn-queue/update-turn! (:id child) {:state :suspended})
          (store/clear-turn-marker! (session-store) (:session child)))))))

(defgiven "the child turn is left suspended by a shutdown"
  isaac.agent.session.session-steps/child-turn-left-suspended-by-shutdown)

(defn interrupted-turns-resumed [instant]
  (with-feature-fs
    (fn []
      (let [store (session-store)
            root  (root-dir)
            cfg   (normalize-feature-config (loaded-config))]
        (config/dangerously-install-config! cfg "feature resume")
        (load-disk-turn-markers! store root)
        (bridge-resume/resume-interrupted-turns!
          {:session-store store
           :root          root
           :cfg           cfg
           :now           (java.time.Instant/parse instant)})))))

(defn torn-trailing-transcript-line [session-key fragment]
  (with-feature-fs
    (fn []
      (let [entry      (get-session session-key)
            fs*        (mem-fs)
            root       (root-dir)
            path       (session-impl-common/current-transcript-path
                          root (fixture-crew entry) (:id entry))
            transcript (get-transcript session-key)
            edn-lines  (mapv session-impl-common/write-edn transcript)]
        (fs/mkdirs fs* (fs/parent path))
        (fs/spit fs* path (str (apply str edn-lines) fragment))
        nil))))

(defn- channel-events-atom []
  (or (g/get :channel-events)
      (let [events (g/get :memory-comm-events)]
        (when (instance? clojure.lang.IDeref events) events))))

(defn turn-cancelled-after-n-tool-calls [key-str n]
  (if-let [events (channel-events-atom)]
    (do
      (helper/await-condition
        (fn []
          (<= n (->> @events
                     (filter (fn [e] (= "tool-call" (:event e))))
                     count)))
        5000)
      (bridge-cancel/cancel! key-str)
      (await-turn!))
    (g/assoc! :cancel-after-n-tool-calls {:session key-str :n n})))

(defn async-compaction-completes [key-str]
  (await-turn!)
  (single-turn/await-async-compaction! key-str))

(defn prompt-built-for-provider [key-str provider]
  (g/assoc! :current-key key-str)
  (with-feature-fs
    (fn []
      (let [session    (get-session key-str)
            agent-id   (fixture-crew session)
            cfg        (loaded-config)
            model-cfg  (current-model-config)
            ctx        (assoc (resolve/resolve-crew-context cfg agent-id)
                              :boot-files (session-ctx/read-boot-files (:cwd session)))
            provider'  (unquote-string provider)
            openai?    (or (str/includes? provider' "openai") (str/includes? provider' "grok"))
            builder    (if (str/includes? provider' "anthropic")
                         messages-api/build
                         prompt/build)
            prompt-msg (builder {:model      (:model model-cfg)
                                 :boot-files (:boot-files ctx)
                                 :nonce      (:nonce session)
                                 :soul       (:soul ctx)
                                 :filter-fn  (when openai? prompt/filter-messages-openai)
                                 :transcript (get-transcript key-str)})]
        (g/assoc! :built-prompt prompt-msg)))))

;; file-exists-with ("the file X exists with:") moved to isaac.foundation.fs-steps.

;; module-manifest-exists ("a module manifest ...:") moved to
;; isaac.foundation.root-steps.

(defn given-file-contains [path content]
  (with-feature-fs
    (fn []
      (let [abs-path (if (str/starts-with? path "/")
                       path
                       (str (System/getProperty "user.dir") "/" path))
            fs*      (mem-fs)]
        (fs/mkdirs fs* (fs/parent abs-path))
        (fs/spit   fs* abs-path content)
        (notify-config-change! abs-path)))))

(defn then-file-contains [path content]
  (await-turn!)
  (when-let [session-key (g/get :current-key)]
    (single-turn/await-async-compaction! session-key))
  (with-feature-fs
    (fn []
      (let [root-name (.getName (io/file (root-dir)))
            abs-path  (cond
                        (str/starts-with? path "/") path
                        (str/starts-with? path (str root-name "/")) (str (root-dir) "/" (subs path (inc (count root-name))))
                        :else (str (root-dir) "/" path))]
        (g/should (str/includes? (or (fs/slurp (mem-fs) abs-path) "") content))))))

(defn crew-has-file [crew-id filename content]
  (with-feature-fs
    (fn []
      (let [quarters (str (root-dir) "/crew/" crew-id)
            path     (str quarters "/" filename)
            fs*      (mem-fs)]
        (fs/mkdirs fs* quarters)
        (fs/spit   fs* path content)))))

(defn crew-has-quarters [crew-id]
  (with-feature-fs
    (fn []
      (fs/mkdirs (mem-fs) (str (root-dir) "/crew/" crew-id)))))

;; endregion ^^^^^ When ^^^^^

;; region ----- Then -----

(defn error-contains-quoted [expected]
  (g/should (str/includes? (or (g/get :error) "") expected)))

(defn session-count-is [n]
  (let [n (if (string? n) (parse-long n) n)]
    (g/should= n (count (with-feature-fs #(list-sessions))))))

(defn- session-match-entry [entry]
  (assoc entry
         :crew (or (:crew entry) (:agent entry))
         :file (str "sessions/" (fixture-crew entry)
                    "/" (:id entry) "/current.ednl")))

(defn- transcript-match-entry [entry include-compaction-message? denormalize-tool-call? denormalize-tool-result?]
  (let [calls (transcript/tool-calls (:message entry))
        type  (cond
                (and denormalize-tool-call? (seq calls))
                "toolCall"

                (and denormalize-tool-result?
                     (= "toolResult" (get-in entry [:message :role])))
                "toolResult"

                :else
                (:type entry))]
    (cond-> entry
      type (assoc :type type)

      (seq calls)
      (assoc :name (:name (first calls))
             :arguments (json/generate-string (:arguments (first calls))))

      (and include-compaction-message? (= "compaction" (:type entry)))
      (assoc :message {:content (:summary entry)})

      (and denormalize-tool-result? (= "toolResult" (get-in entry [:message :role])))
      (update :message dissoc :role)

      (= "toolResult" (get-in entry [:message :role]))
      (update-in [:message :content]
                 #(-> (or % "")
                      (str/replace #"^Error:\s*" "")
                      (str/replace #"^path outside allowed directories:.*$" "path outside allowed directories"))))))

(defn- normalize-transcript-table [table]
  (let [col-rename {"role" "message.role" "content-matcher" "message.content"}
        headers    (mapv #(get col-rename % %) (:headers table))
        table      (assoc table :headers headers)]
    (update table :rows
            (fn [rows]
              (mapv (fn [row]
                      (let [row-map (zipmap headers row)]
                        (mapv (fn [header cell]
                                (cond
                                  (and (= "message" (get row-map "type"))
                                       (= "message.content" header)
                                       (str/blank? cell))
                                  "#*"

                                  (and (= "message.content" header)
                                       (re-matches #"contains \"(.+)\"" cell))
                                  (let [[_ s] (re-matches #"contains \"(.+)\"" cell)]
                                    (str "#\".*\\Q" s "\\E.*\""))

                                  :else cell))
                              headers
                              row)))
                    rows)))))

(defn- transcript-row-pairs [headers row]
  (let [meta-col? (fn [h] (and (str/starts-with? h "#") (not= "#index" h)))
        row-map   (zipmap headers row)]
    (->> row-map
         (remove (fn [[header cell]]
                   (or (= "#index" header)
                       (meta-col? header)
                       (str/blank? cell))))
         vec)))

(defn- match-transcript-row [headers row transcript]
  (let [row-map    (zipmap headers row)
        pairs      (transcript-row-pairs headers row)
        role       (some-> (get row-map "message.role") not-empty)
        type       (some-> (get row-map "type") not-empty)
        candidates (cond->> transcript
                     role (filter #(= role (get-in % [:message :role])))
                     type (filter #(= type (:type %)))
                     true vec)
        candidates (if (seq candidates) candidates transcript)
        vtable     {:rows (mapv (fn [[header cell]] [header cell]) pairs)}]
    (or (some (fn [entry]
                (let [match-result (match/match-object vtable entry)]
                  (when (empty? (:failures match-result)) match-result)))
              candidates)
        (match/match-object vtable (first candidates)))))

(defn- transcript-match-result [table transcript]
  (let [headers        (:headers table)
        rows           (:rows table)
        expected-count (count rows)]
    (if (= 1 expected-count)
      (let [result (match-transcript-row headers (first rows) transcript)]
        {:captures (:captures result)
         :failures (:failures result)
         :pass?    (empty? (:failures result))})
      (loop [remaining rows
             row-num   0
             captures  {}
             failures  []]
        (if (empty? remaining)
          {:pass? (empty? failures) :failures failures :captures captures}
          (let [result (match-transcript-row headers (first remaining) transcript)]
            (recur (rest remaining)
                   (inc row-num)
                   (merge captures (:captures result))
                   (into failures (map #(str "Row " row-num ": " %) (:failures result))))))))))

(defn sessions-match [table]
  ;; Await any in-flight turn first — user-sends records immediately if dispatch
  ;; finishes in 50ms, otherwise parks :turn-future and waits until turn-start
  ;; so cancel/suspend see a live turn. This matcher is often the first Then
  ;; after a send.
  (await-turn!)
  (await-acp-turn!)
  (let [listing (mapv session-match-entry (with-feature-fs #(list-sessions)))
        result  (match/match-entries table listing)]
    (g/should= [] (:failures result))))

(defn session-file-is-quoted [expected-path]
  (let [entry (current-session)
        crew  (fixture-crew entry)]
    (g/should= expected-path (str "sessions/" crew "/" (:id entry) "/current.ednl"))))

(defn most-recent-session-is [session-name]
  (let [expected (unquote-string session-name)
        entry     (with-feature-fs #(most-recent-session))]
    (g/should= expected (:id entry))))

(defn- session-transcript-count* [transcript-fn key-str n]
  (await-turn!)
  (await-acp-turn!)
  (let [transcript (with-feature-fs #(transcript-fn key-str))]
    (g/should= (parse-long n) (count transcript))))

(defn session-transcript-count [key-str n]
  (session-transcript-count* get-chronicle-transcript key-str n))

(defn session-active-transcript-count [key-str n]
  (session-transcript-count* get-active-transcript key-str n))

(defn async-compaction-in-flight [key-str]
  (await-turn!)
  (g/should (single-turn/async-compaction-in-flight? key-str)))

(defn- await-transcript-turn! [key-str]
  (if-let [turn-future (g/get-in [:turn-futures-by-session key-str])]
    ;; A concurrently-parked session (isaac-e9jl lets sessions run side by
    ;; side) is only the single legacy :turn-future slot by accident of
    ;; which pending send filled it first — that equality is not a signal
    ;; that THIS session is the one under test. Block on it only when it is
    ;; not still intentionally wait-gated: an unrealized, actively-waiting
    ;; future is one this step should never force to completion (isaac-n8uv),
    ;; only read whatever it has already persisted.
    (when-not (and (not (realized? turn-future)) (grover/waiting? key-str))
      (let [result (deref turn-future turn-wait-ms ::timeout)]
        (when (= ::timeout result)
          (throw (ex-info turn-timeout-message {:session key-str})))
        (g/update! :turn-futures-by-session dissoc key-str)
        (when (= turn-future (g/get :turn-future))
          (complete-turn! result))))
    (when-not (seq (g/get :turn-futures-by-session))
      (await-turn!))))

(defn await-completed-turn-work!
  "Wait for queue work started by a finished send, but never wait on an
   intentionally parked Grover turn (which requires a later step to release it)."
  [key-str]
  (when (and (not (grover/waiting? key-str))
             (not (some grover/waiting? (keys (g/get :turn-futures-by-session)))))
    (turn-worker/await-idle!)))

(defn- transcript-mismatches
  "The table-vs-transcript mismatches as the transcript stands now (empty when
   it matches). Shared by the synchronous assertion and the polling 'within N
   seconds' variant so both use exactly one matching implementation."
  [transcript-fn key-str table]
  (let [table (normalize-transcript-table table)
        transcript (with-feature-fs #(transcript-fn key-str))
         explicit-idx? (some #(contains? % "#index") (map #(zipmap (:headers table) %) (:rows table)))
         wants-session? (some #(= "session" (get % "type")) (map #(zipmap (:headers table) %) (:rows table)))
         include-compaction-message? (not (some #{"summary"} (:headers table)))
         denormalize-tool-call?      (some #(= "toolCall" (get % "type"))
                                           (map #(zipmap (:headers table) %) (:rows table)))
         denormalize-tool-result?    (some #(= "toolResult" (get % "type"))
                                           (map #(zipmap (:headers table) %) (:rows table)))
         transcript (if (or explicit-idx? wants-session?)
                      transcript
                      (vec (remove #(= "session" (:type %)) transcript)))
         transcript   (mapv #(transcript-match-entry % include-compaction-message? denormalize-tool-call? denormalize-tool-result?)
                            transcript)
         transcript   (if denormalize-tool-call?
                        (vec (mapcat (fn [entry]
                                       (if-let [calls (seq (transcript/tool-calls (:message entry)))]
                                         (map (fn [call]
                                                (assoc entry :name (:name call)
                                                             :arguments (json/generate-string (:arguments call)))) calls)
                                         [entry])) transcript))
                        transcript)
         result       (if explicit-idx?
                       (match/match-entries table transcript)
                       (transcript-match-result table transcript))]
     (:failures result)))

(defn- transcript-matching-failures
  "Awaits any in-process turn machinery, then checks the transcript."
  [transcript-fn key-str table]
  (await-transcript-turn! key-str)
  (await-acp-turn!)
  (await-completed-turn-work! key-str)
  (transcript-mismatches transcript-fn key-str table))

(defn- session-transcript-matching* [transcript-fn key-str table]
  (g/should= [] (transcript-matching-failures transcript-fn key-str table)))

(defn session-transcript-matching [key-str table]
  (session-transcript-matching* get-transcript key-str table))

(defn within-seconds-session-transcript-matching
  "Polls the transcript every 1ms, up to n seconds, until it matches the
   table — for turns that finish on a background scheduler tick rather than
   one this process awaited directly (e.g. the production turn-queue tick,
   isaac-2lc4). Never waits for a turn to end, so it can look at one that is
   still running. Asserts once more after the wait so a genuine timeout raises
   the real mismatch instead of a generic 'condition never became true'."
  [n key-str table]
  (helper/await-condition
    #(empty? (transcript-mismatches get-transcript key-str table))
    (* 1000 n))
  (g/should= [] (transcript-mismatches get-transcript key-str table)))

(defn session-active-transcript-matching [key-str table]
  (session-transcript-matching* get-active-transcript key-str table))

(defn session-chronicle-transcript-matching [key-str table]
  (session-transcript-matching* get-chronicle-transcript key-str table))

(defn session-transcript-not-matching [key-str table]
  ;; A negative assertion may inspect a turn while it is intentionally wait-gated.
  (when-not (seq (g/get :turn-futures-by-session))
    (await-turn!))
  (await-acp-turn!)
  (let [table                  (normalize-transcript-table table)
        transcript             (with-feature-fs #(get-transcript key-str))
        explicit-idx?          (some #(contains? % "#index") (map #(zipmap (:headers table) %) (:rows table)))
        wants-session?         (some #(= "session" (get % "type")) (map #(zipmap (:headers table) %) (:rows table)))
        include-compaction?    (not (some #{"summary"} (:headers table)))
        denormalize-tool-call? (some #(= "toolCall" (get % "type"))
                                     (map #(zipmap (:headers table) %) (:rows table)))
        denormalize-tool-result? (some #(= "toolResult" (get % "type"))
                                       (map #(zipmap (:headers table) %) (:rows table)))
        transcript             (if (or explicit-idx? wants-session?)
                                 transcript
                                 (vec (remove #(= "session" (:type %)) transcript)))
        transcript             (mapv #(transcript-match-entry % include-compaction? denormalize-tool-call? denormalize-tool-result?)
                                   transcript)
        result                 (if explicit-idx?
                                 (match/match-entries table transcript)
                                 (transcript-match-result table transcript))]
    (g/should-not (empty? (:failures result)))))

(defn tool-results-pair-with-tool-calls-by-id [key-str]
  (await-turn!)
  (await-acp-turn!)
  (let [transcript      (with-feature-fs #(get-transcript key-str))
        tool-call-ids   (->> transcript
                             (mapcat #(transcript/tool-calls (:message %)))
                             (map :id)
                             set)
        tool-result-ids (->> transcript
                             (keep (fn [entry]
                                     (when (= "toolResult" (get-in entry [:message :role]))
                                       (or (get-in entry [:message :toolCallId])
                                           (get-in entry [:message :id])))))
                             vec)]
    (g/should (seq tool-result-ids))
    (doseq [tool-result-id tool-result-ids]
      (g/should (contains? tool-call-ids tool-result-id)))))

(defn session-has-compaction [key-str]
  (await-turn!)
  (let [entry      (with-feature-fs #(get-session key-str))
        transcript (with-feature-fs #(get-transcript key-str))]
    (g/should (or (pos? (or (:compaction-count entry) 0))
                  (some #(= "compaction" (:type %)) transcript)))))

(defn compaction-defaults [table]
  (let [rows (map #(zipmap (:headers table) %) (:rows table))]
    (doseq [row rows]
      (let [window (parse-long (get row "context-window"))]
        (g/should= (Double/parseDouble (get row "threshold")) (session-ctx/default-threshold window))
        (g/should= (Double/parseDouble (get row "head")) (session-ctx/default-head window))))))

(defn- build-session-prompt [content key-str & {:keys [guidance origin]}]
  (append-message! key-str {:role "user" :content content})
  (let [transcript (get-transcript key-str)
        session    (get-session key-str)
        agent-id   (fixture-crew session)
        cfg        (loaded-config)
        agents     (merged-agents)
        models     (loaded-models)
        agent-cfg  (get agents agent-id)
        model-cfg  (get models (:model agent-cfg))
        tools      (g/get :tools)
        provider'  (name (or (:provider model-cfg) ""))
        openai?    (or (str/includes? provider' "openai") (str/includes? provider' "grok"))
        builder    (if (str/includes? provider' "anthropic")
                     messages-api/build
                     prompt/build)
        skill-disclosure (session-ctx/read-skill-disclosure cfg (root-dir) (:cwd session) (mem-fs))
        ctx        (assoc (resolve/resolve-crew-context cfg agent-id)
                          :boot-files      (session-ctx/read-boot-files (:cwd session))
                          :rules-text      (session-ctx/read-rules-text cfg (root-dir) (:cwd session) (mem-fs))
                          :skill-menu-text (:menu-text skill-disclosure))]
    (let [sections (system-sections/resolve-sections {:crew agent-id :session-key key-str :cwd (:cwd session)
                                                      :config cfg :root (root-dir) :fs (mem-fs)
                                                      :module-index (:module-index cfg)})
          grants (set (mapcat :tools sections))
          _ (tool-registry/ensure-policy-tools! (:module-index cfg) grants)
          tools (or (seq tools) (tool-registry/tool-definitions grants (:module-index cfg)))]
    (builder {:boot-files     (:boot-files ctx)
              :sections       sections
              :context-window (:context-window model-cfg)
              :crew           agent-id
              :filter-fn      (when openai? prompt/filter-messages-openai)
              :guidance       guidance
              :model          (:model model-cfg)
              :nonce          (:nonce session)
              :origin         origin
              :rules-text     (:rules-text ctx)
              :session-name   key-str
              :skill-menu-text (:skill-menu-text ctx)
              :soul           (:soul ctx)
              :tools          tools
              :transcript     transcript}))))

(defn prompt-on-session-matches [content key-str table]
  (g/assoc! :current-key key-str)
  (with-feature-fs
    (fn []
      (let [prompt (build-session-prompt content key-str)
            _ (g/assoc! :built-prompt prompt)
            result (match/match-object table prompt)]
        (g/should= [] (:failures result))))))

(defn prompt-on-session-with-framing-matches [content key-str origin-edn guidance table]
  (g/assoc! :current-key key-str)
  (with-feature-fs
    (fn []
      (let [origin (edn/read-string origin-edn)
            result (match/match-object table (build-session-prompt content key-str :guidance guidance :origin origin))]
        (g/should= [] (:failures result))))))

(defn- request-system-text
  "Extract the system prompt text from a captured chat request, tolerant of both
   the Anthropic :system block-array shape and the messages[0] system-role shape."
  [request]
  (let [sys (:system request)]
    (cond
      (string? sys)                              sys
      (and (sequential? sys) (map? (first sys)))  (:text (first sys))
      :else (some (fn [m] (when (= "system" (:role m)) (:content m)))
                  (:messages request)))))

(defn last-n-chat-requests-system-text-identical [n-str key-str]
  (await-turn!)
  (await-acp-turn!)
  (let [n     (parse-long n-str)
        reqs  (get (g/get :chat-requests-by-session) key-str [])
        lastn (vec (take-last n reqs))
        texts (mapv request-system-text lastn)]
    (g/should= n (count lastn))
    (g/should (every? seq texts))
    (g/should (apply = texts))))

(defn last-chat-request-on-session-used-model [key-str expected-model]
  (await-turn!)
  (await-acp-turn!)
  (let [request (-> (get (g/get :chat-requests-by-session) key-str []) last)
        actual  (:model request)]
    (g/should-not-be-nil request)
    (g/should= expected-model actual)))

(defn session-sidecars-exist-for [table]
  (let [sidecars  (with-feature-fs #(or (fs/children (mem-fs) (str (root-dir) "/sessions")) []))
        actual    (->> sidecars
                       (filter #(str/ends-with? % ".edn"))
                       (remove #(= "index.edn" %))
                       (map #(subs % 0 (- (count %) (count ".edn"))))
                       set)
        expected   (set (map first (:rows table)))]
    (g/should= expected actual)))

(defn system-prompt-contains [text]
  (let [prompt (get-in (last-llm-request) [:messages 0 :content])]
    (g/should (str/includes? (or prompt "") text))))

(defn system-prompt-not-contains [text]
  (let [prompt (get-in (last-llm-request) [:messages 0 :content])]
    (g/should-not (str/includes? (or prompt "") text))))

(defn last-compaction-request-input-contains [text]
  (await-turn!)
  (let [content (get-in (session-compaction/last-compaction-request) [:messages 1 :content])]
    (g/should-not-be-nil content)
    (g/should (str/includes? content text))))

(defn compaction-request-matches [table]
  (await-turn!)
  (let [request (session-compaction/last-compaction-request)
        result  (match/match-object table request)]
    (g/should= [] (:failures result))))

(defn last-llm-request-matches [table]
  (await-turn!)
  (let [request (last-llm-request)
        result  (match/match-object table request)]
    (g/should= [] (:failures result))))

(defn last-provider-response-matches [table]
  (await-turn!)
  (let [response (or (:provider-response (g/get :llm-result))
                     (last (remove :error (drive-dispatch/results)))
                     (:response (g/get :llm-result))
                     (drive-dispatch/last-result)
                     (g/get :llm-result))
        result   (match/match-object table response)]
    (g/should= [] (:failures result))))

(defn llm-request-n-matches [n table]
  (await-turn!)
  (let [idx     (dec (long (if (string? n) (parse-long n) n)))
        request (nth (vec (grover/requests)) idx nil)
        result  (match/match-object table request)]
    (g/should= [] (:failures result))))

(defn llm-request-n-lacks-path [n path]
  (await-turn!)
  (let [idx     (dec (long (if (string? n) (parse-long n) n)))
        request (nth (vec (grover/requests)) idx nil)]
    (g/should-not-be-nil request)
    (g/should= nil (get request (keyword path)))))

(defn last-llm-request-has-no-effort []
  (await-turn!)
  (g/should-not (contains? (g/get :llm-request) :effort)))

(defn turn-result-is [expected]
  (await-turn!)
  (let [{:keys [stopReason ended-by error]} (g/get :llm-result)]
    (g/should= (unquote-string expected)
               (or stopReason
                   (when (= :error ended-by) (some-> error name))
                   (some-> ended-by name)
                   (some-> error name)))))

(defn turn-result-is-unavailable-with-retry-after-ms [ms-str]
  (when (g/get :turn-future) (await-turn!))
  (let [result (g/get :llm-result)]
    (g/should (:unavailable? result))
    (g/should= (parse-long ms-str) (:retry-after-ms result))))

(defn turn-result-is-unavailable-with-retry-after-ms-and-reason [ms-str reason-str]
  (when (g/get :turn-future) (await-turn!))
  (let [result (g/get :llm-result)]
    (g/should (:unavailable? result))
    (g/should= (parse-long ms-str) (:retry-after-ms result))
    (g/should= (keyword reason-str) (:reason result))))

(defn session-has-no-role [key-str role]
  (let [entries (with-feature-fs #(get-transcript key-str))
        role    (unquote-string role)]
    (g/should-not (some #(= role (get-in % [:message :role])) entries))))

(defn prompt-has-tool-count [n]
  (let [n (if (string? n) (parse-long n) n)]
    (g/should= n (count (prompt-tools)))))

(defn prompt-has-tools [table]
  (let [actual (set (map prompt-tool-name (prompt-tools)))
        expected (set (map first (:rows table)))]
    (g/should= expected (disj actual "provider__quota"))))

(defn prompt-does-not-have-tools [table]
  (let [actual (set (map prompt-tool-name (prompt-tools)))
        disallowed (set (map first (:rows table)))]
    (g/should-not (seq (set/intersection actual disallowed)))))

(defn prompt-messages-contain-tool-call [table]
  (let [messages (:messages (g/get :built-prompt))
        tc-msg   (first (filter #(contains? % :tool_calls) messages))
        result   (match/match-object table tc-msg)]
    (g/should= [] (:failures result))))

(defn prompt-messages-contain-tool-result [table]
  (let [messages (:messages (g/get :built-prompt))
        tr-msg   (first (filter #(= "tool" (:role %)) messages))
        result   (match/match-object table tr-msg)]
    (g/should= [] (:failures result))))

(defn prompt-messages-do-not-contain-key [key-name]
  (let [messages (:messages (g/get :built-prompt))
        kw       (keyword (unquote-string key-name))]
    (g/should-not (some #(contains? % kw) messages))))

(defn prompt-messages-do-not-contain-role [role]
  (let [role     (unquote-string role)
        messages (:messages (g/get :built-prompt))]
    (g/should-not (some #(= role (:role %)) messages))))

(defn tool-loop-request-contains [table]
  ;; The turn writes the assistant and toolResult entries this rebuilds from,
  ;; so read the transcript only once the turn has finished.
  (await-turn!)
  (with-feature-fs
    (fn []
      (let [key-str       (current-key)
            session       (get-session key-str)
            transcript    (get-transcript key-str)
            agent-id      (fixture-crew session)
            cfg           (loaded-config)
            model-cfg     (current-model-config)
            ctx           (assoc (resolve/resolve-crew-context cfg agent-id)
                                 :boot-files (session-ctx/read-boot-files (:cwd session)))
            provider-name (or (some (fn [[name cfg]]
                                      (when (contains? #{"chat-completions" "responses"} (:api cfg))
                                        name))
                                    (g/get :provider-configs))
                              (current-provider))
            provider-cfg  (get (g/get :provider-configs) provider-name)
            built-request (turn-request/build-chat-request
                            (llm-provider/make-provider provider-name provider-cfg)
                            {:boot-files (:boot-files ctx)
                             :model      (:model model-cfg)
                             :nonce      (:nonce session)
                             :soul       (:soul ctx)
                             :transcript transcript})
            messages      (if (some #(str/includes? (str %) "arrived during this turn")
                                    (mapcat identity (:rows table)))
                            (or (:messages (grover/last-request)) (:messages built-request))
                            (:messages built-request))
            relevant      (if-let [start (first (keep-indexed #(when (= "assistant" (:role %2)) %1) messages))]
                            (subvec (vec messages) start)
                            messages)
            result        (match/match-entries table relevant)]
        (g/should= [] (:failures result))))))

;; region ----- Turn markers (isaac-7li9) -----

(defn- parse-marker-value [v]
  (let [v (clojure.string/trim v)]
    (cond
      (= "#*" v)                        ::any
      (clojure.string/starts-with? v ":") (keyword (subs v 1))
      (re-matches #"-?\d+" v)            (parse-long v)
      (= "true" (str/lower-case v))     true
      (= "false" (str/lower-case v))    false
      :else                             v)))

(defn- marker-get [marker path]
  (reduce (fn [current segment]
            (let [[_ key index] (re-matches #"([^\[]+)(?:\[(\d+)\])?" segment)
                  value (when (map? current)
                          (or (get current (keyword key)) (get current key)))]
              (if index (get value (parse-long index)) value)))
          marker
          (str/split path #"\.")))

(defn turn-marker-matches [session-name table]
  (let [marker (or (with-feature-fs #(store/get-turn-marker (session-store) session-name))
                   (when (and (= session-name (g/get :current-key))
                              (bridge-cancel/cancelled? session-name))
                     {:session-id session-name :cancelled true}))]
    (g/should-not-be-nil marker)
    (doseq [row (:rows table)]
      (let [row-map  (if (map? row) row (zipmap (:headers table) row))
            path     (or (get row-map "key") (first row))
            raw      (or (get row-map "value") (second row))
            expected (parse-marker-value raw)]
        (when-not (= ::any expected)
          (if (str/starts-with? (str/trim raw) "#\"")
            (g/should (:match (match/match-value (str/trim raw) (marker-get marker path))))
            (g/should= expected (marker-get marker path))))))))

(defn no-turn-marker [session-name]
  (await-turn!)
  (g/should (nil? (with-feature-fs #(store/get-turn-marker (session-store) session-name)))))

(defn seed-unreadable-turn-marker [session-name]
  "Writes the unpatched writer's shape: pr-str of a reify under :observers,
   which the marker reader has no function for."
  (with-feature-fs
    (fn []
      (let [f    (fs/instance)
            loc  (session-impl-common/resolve-session-loc (root-dir) session-name f)
            path (str (or (:dir loc)
                          (session-impl-common/session-dir (root-dir) (:crew loc) session-name))
                      "/turn.edn")]
        (fs/spit f path
                 (str (pr-str {:suspended true
                               :session-id session-name
                               :observers [(reify Object (toString [_] "not-edn"))]})
                      "\n"))))))

(defn seed-turn-marker [session-name delivery-id]
  (with-feature-fs
    #(store/record-turn-marker! (session-store) session-name
                                {:source :hail :delivery-id delivery-id :started-at 0})))

(defn resumed-turn-driven-with-handle [handle]
  (let [seen (atom nil)]
    (with-feature-fs
      (fn []
        (binding [turn-queue/*root* (root-dir)]
          (with-redefs [bridge/dispatch! (fn [charge] (reset! seen charge) {})
                        store/mark-in-flight! (fn [& _] true)
                        store/clear-in-flight! (fn [& _] nil)]
            (turn-worker/tick! {:now (java.time.Instant/parse "2026-03-01T18:00:01Z")})
            (turn-worker/await-idle!)))))
    (g/should= handle (:turn-id @seen))))

(defn no-orphaned-turn-markers []
  (g/should= [] (with-feature-fs #(store/orphaned-turn-markers (session-store)))))

(defn provider-called-times [n]
  (g/should= (parse-long (str n)) (count (grover/requests))))

(defn child-claimed-for-delivery [id session]
  (with-feature-fs
    (fn []
      (binding [turn-queue/*root* (root-dir)]
        (turn-queue/enqueue! {:id id :session session :input "Continue" :state :queued
                              :origin {:kind :subagent :parent "main"}
                              :observers [[:subagent "main" session "main" "echo"]]})
        (turn-queue/claim! id))))
  (g/assoc! :claimed-child {:id id :session session})
  (g/assoc! :child-deliveries (atom [])))

(defn cancel-claimed-child-before-write [id]
  (when-not (= id (:id (g/get :claimed-child)))
    (throw (ex-info "claimed child handle mismatch" {:id id})))
  (with-feature-fs
    (fn []
      (binding [turn-queue/*root* (root-dir)]
        (turn-queue/transition-turn! id #{:running} {:state :finished :outcome :cancelled})))))

(defn claimed-child-delivery-runs []
  (let [{:keys [id session]} (g/get :claimed-child)
        deliveries (g/get :child-deliveries)]
    (with-feature-fs
      (fn []
        (binding [turn-queue/*root* (root-dir)]
          (with-redefs [turn-submit/submit! (fn [request] (swap! deliveries conj request))]
            (observer/on-turn-ended ((subagent/observer-factory) ["main" session "main" "echo"])
                                    {:request-id id :result {:ended-by :cancelled
                                                            :usage {:requests 1}}} :ok)))))))

(defn child-delivery-count [id n]
  (g/should= id (:id (g/get :claimed-child)))
  (g/should= (parse-long (str n)) (count @(g/get :child-deliveries))))

(defn child-state-is [id state]
  (g/should= (keyword state)
             (with-feature-fs
               #(binding [turn-queue/*root* (root-dir)]
                  (:outcome (turn-queue/read-held id))))))

(defn no-running-child-replacement [id]
  (g/should (empty? (with-feature-fs
                      #(binding [turn-queue/*root* (root-dir)]
                         (filter (fn [record]
                                   (and (= id (:observer-turn-id record))
                                        (= :running (:state record))))
                                 (turn-queue/all-turns)))))))

(defn orphaned-turn-markers-are [table]
  (let [expected (set (map first (:rows table)))
        actual   (set (map :session-id (with-feature-fs #(store/orphaned-turn-markers (session-store)))))]
    (g/should= expected actual)))

;; endregion ^^^^^ Turn markers ^^^^^

;; region ----- Routing -----

;; "an (empty) Isaac root at" / "an empty Isaac state directory" routing
;; moved to isaac.foundation.root-steps.

(defgiven #"the isaac config path \"([^\"]+)\" is \"([^\"]*)\"" isaac.agent.session.session-steps/isaac-config-path-is
  "Persists one dotted config path into config/isaac.edn under the
   current feature root so behavior-resolution scenarios can rewrite
   defaults, crew, model, and provider values incrementally.")

(defgiven "default Grover setup" isaac.agent.session.session-steps/default-grover-setup
  "One-line Background: in-memory state dir at target/test-state plus
   grover provider, echo model, main crew with soul 'You are Atticus.'
   on disk. Use as the baseline for any feature that just needs a
   working crew/model combo; override pieces afterward as needed.")

(defgiven "default Grover setup in {dir:string}" isaac.agent.session.session-steps/default-grover-setup-in
  "Same as 'default Grover setup' but at a custom root path.")

(defgiven "the crew member has tools:" isaac.agent.session.session-steps/crew-has-tools
  "Registers the listed tools with the tool-registry and sets each
   crew member's :tools.allow to the names. Tools not already registered
   get a no-op handler. Table columns: name, description, parameters
   (JSON). Applies to ALL crew in the :crew atom, not just one.")

(defgiven "the tool server {name:string} is unavailable" isaac.agent.session.session-steps/unavailable-tool-server
  "Registers a scenario-local test tool provider reporting this namespace unavailable.")

(defgiven "the crew {crew-id:string} allows tools: {tools:string}" isaac.agent.session.session-steps/crew-tool-allow
  "Patches :tools.allow on an existing crew config. Comma-separated tool
   names; no need to repeat model/soul fields already set by default Grover setup.")

(defgiven "the telly comm module is registered" isaac.agent.session.session-steps/telly-comm-module-registered)

(defgiven "the Ollama server is running" isaac.agent.session.session-steps/ollama-server-running
  "Sets the test 'ollama' provider-config to localhost:11434. Does not
   actually start ollama — assumes a real server is reachable for
   integration tests (or grover is acting as one in the test double).")

(defgiven "model {model:string} is available in Ollama" isaac.agent.session.session-steps/ollama-model-available)

(defgiven "the Ollama server is not running" isaac.agent.session.session-steps/ollama-server-not-running
  "Sets the 'ollama' provider-config to an unreachable port (99999) so
   provider calls fail with connection-refused. Used to test
   connection-failure handling.")

(defgiven "the next Responses stream is:" isaac.agent.session.session-steps/next-responses-stream)

(defgiven "grover holds its next reply for {int} ms" isaac.agent.session.session-steps/grover-holds-next-reply)

(defgiven "the following model responses are queued:" isaac.agent.session.session-steps/responses-queued
  "Clears and re-populates the grover response queue. Each table row is
   one chunk/event the mock will emit in order. Columns: 'type' (text /
   tool_call / error), 'content' or 'tool_call' + 'arguments', 'model'.
   For streaming, enqueue multiple rows; they come out as distinct
   chunks.")

(defgiven "grover returns this raw response:" isaac.agent.session.session-steps/grover-raw-response)

(defgiven "grover's next reply stops with wire reason {reason:string}"
  isaac.agent.session.session-steps/grover-wire-stop-reason)

(defgiven "grover's next reply calls {tool:string} with raw arguments:"
  isaac.agent.session.session-steps/grover-raw-tool-call)

(defthen "the last provider response matches:" isaac.agent.session.session-steps/last-provider-response-matches)

(defgiven "the tool loop max is {n:int}" isaac.agent.session.session-steps/cycle-limit-is)

(defgiven "crew {crew:string} has quarters" isaac.agent.session.session-steps/crew-has-quarters)

(defgiven "the LLM response is delayed by {int} seconds" isaac.agent.session.session-steps/llm-response-delayed)

(defgiven "the LLM throws an exception with message {message:string}" isaac.agent.session.session-steps/llm-throws-exception
  "Queues a grover :type exception response so the next chat call throws
   with that message. Exercises run-turn! closing-error recording.")

(defthen #"a turn marker exists for session \"([^\"]+)\" with:" isaac.agent.session.session-steps/turn-marker-matches
  "Asserts a durable turn marker is present for the session and matches the
   key/value table (values: keywords, ints, strings; #* = present, any).")

(defthen #"no turn marker exists for session \"([^\"]+)\"" isaac.agent.session.session-steps/no-turn-marker
  "Awaits the turn and asserts its durable marker was cleared on completion.")

(defgiven #"session \"([^\"]+)\" has a turn marker the reader rejects" isaac.agent.session.session-steps/seed-unreadable-turn-marker
  "Writes a turn.edn the marker reader rejects: pr-str of a reify under :observers.")

(defgiven #"a turn marker exists for session \"([^\"]+)\" referencing delivery \"([^\"]+)\"" isaac.agent.session.session-steps/seed-turn-marker
  "Seeds an orphan turn marker (no live in-flight entry) referencing a hail delivery.")

(defthen #"the resumed turn is driven with handle \"([^\"]+)\"" isaac.agent.session.session-steps/resumed-turn-driven-with-handle)
(defthen "no orphaned turn markers remain" isaac.agent.session.session-steps/no-orphaned-turn-markers)
(defthen "the provider was called {int} time" isaac.agent.session.session-steps/provider-called-times)

(defgiven #"a child turn \"([^\"]+)\" on session \"([^\"]+)\" is claimed for delivery" isaac.agent.session.session-steps/child-claimed-for-delivery)
(defwhen #"the turn \"([^\"]+)\" is cancelled after it was claimed and before its child writes" isaac.agent.session.session-steps/cancel-claimed-child-before-write)
(defwhen "the claimed delivery runs" isaac.agent.session.session-steps/claimed-child-delivery-runs)
(defthen #"the delivery for \"([^\"]+)\" was made (\d+) times" isaac.agent.session.session-steps/child-delivery-count)
(defthen #"turn \"([^\"]+)\" is \"([^\"]+)\"" isaac.agent.session.session-steps/child-state-is)
(defthen #"no replacement turn for \"([^\"]+)\" is running" isaac.agent.session.session-steps/no-running-child-replacement)

(defthen "the orphaned turn markers are:" isaac.agent.session.session-steps/orphaned-turn-markers-are
  "Asserts the exact set of sessions whose turn markers have no live in-flight entry.")

(defgiven "the following sessions exist:" isaac.agent.session.session-steps/sessions-exist
  "Creates sessions on disk via the file-backed SessionStore (NOT the :crew
    test atom). Columns: name (session key), optionally crew/agent,
    cwd, updated-at, total-tokens, input-tokens, output-tokens,
    compaction-count, compaction.strategy/threshold/tail/async?,
    block.reason/block.at (blank = no block). Writes
    the transcript directory and session index.")

(defgiven #"session \"([^\"]+)\" is in flight" isaac.agent.session.session-steps/session-is-in-flight)

(defwhen #"a session \"([^\"]+)\" is created with explicit ([^ ]+) \"([^\"]*)\"" isaac.agent.session.session-steps/session-created-with-explicit-behavior)

(defgiven #"a session \"([^\"]+)\" exists with ([^ ]+) \"([^\"]*)\"" isaac.agent.session.session-steps/session-exists-with-behavior)

(defthen #"the session \"([^\"]+)\" exists" isaac.agent.session.session-steps/session-exists-quoted)

(defthen #"session \"([^\"]+)\" exists" isaac.agent.session.session-steps/session-exists)

(defthen #"session \"([^\"]+)\" does not exist" isaac.agent.session.session-steps/session-does-not-exist)

(defthen "session {key:string} matches:" isaac.agent.session.session-steps/session-matches)

(defthen "the resolved behavior for {string} matches:" isaac.agent.session.session-steps/resolved-behavior-matches)

(defthen #"the resolved behavior for \"([^\"]+)\" has ([^ ]+) \"([^\"]*)\"" isaac.agent.session.session-steps/resolved-behavior-has)

(defgiven "session {key:string} has transcript:" isaac.agent.session.session-steps/session-has-transcript
  "Appends transcript entries to an existing session. The 'type' column
   picks the entry kind: message (default, role+content), compaction
   (summary+firstKeptEntryId+tokensBefore), toolCall (name+arguments+id),
   toolResult (id+content+isError). Additional columns populate optional
   fields (message.model, message.usage.input, etc.).")

(defgiven #"session \"([^\"]+)\" has an error entry \"([^\"]+)\"" isaac.agent.session.session-steps/session-has-error-entry)

(defwhen "a charge is dispatched with:" isaac.agent.session.session-steps/charge-dispatched-with
  "Builds a charge via charge/build then dispatch! (the skip path Discord/ACP
   use). Table rows are key/value: session-key, crew, input.")

(defwhen "a session is created with a random name" isaac.agent.session.session-steps/session-created-randomly)

(defwhen "a session is created without a name" isaac.agent.session.session-steps/session-created-without-name)

(defwhen #"a session is created with name \"([^\"]+)\"" isaac.agent.session.session-steps/session-created-with-name-quoted)

(defwhen #"a session is created named \"([^\"]+)\"" isaac.agent.session.session-steps/session-created-named)

(defwhen "session {string} is opened" isaac.agent.session.session-steps/session-opened)

(defwhen "entries are appended to session {key:string}:" isaac.agent.session.session-steps/entries-appended)

(defwhen "two large toolResult entries are appended concurrently to session {key:string}"
  isaac.agent.session.session-steps/two-large-tool-results-appended-concurrently
  "Two threads each append a large toolResult via SessionStore/append-message!.
   Exercises the store-level append lock so EDNL lines stay one complete entry.")

(defwhen "compaction is spliced into session {key:string} with:" isaac.agent.session.session-steps/compaction-spliced-into-session
  "Calls the file-backed SessionStore splice directly using transcript indexes from the
   current session. Use in storage-level scenarios that need to exercise the
   exact splice path without running a full turn.")

(defwhen "session {key:string} effective history starts after transcript entry index {n:int}"
  isaac.agent.session.session-steps/effective-history-starts-after-transcript-entry-index
  "Sets :effective-history-offset to the byte position after the indexed transcript
   line (0 = session header). Exercises read-transcript-from-offset without a turn.")

(defwhen #"the user sends \"(.+)\" on session \"([^\"]+)\" without waiting via memory comm"
  isaac.agent.session.session-steps/user-sends-on-session-without-waiting)

(defwhen #"the user sends \"(.+)\" on session \"([^\"]+)\" with coalesce key \"([^\"]+)\" without waiting via memory comm"
  isaac.agent.session.session-steps/user-sends-on-session-with-coalesce-key)

(defwhen #"the delayed response starts on session \"([^\"]+)\""
  isaac.agent.session.session-steps/delayed-response-starts
  "Waits for Grover to receive the first request, before a later send races admission.")

(defwhen #"the turns on session \"([^\"]+)\" finish"
  isaac.agent.session.session-steps/turns-on-session-finish)

(defn attachment-file-exists [name]
  (let [path (str (root-dir) "/" name)]
    (fs/spit (mem-fs) path "PDF!")
    (g/assoc! :attachment-pdf-path path)))

(defn user-sends-with-attachments [names content session]
  (let [image-path (str (root-dir) "/pixel.png")
        pdf-path (g/get :attachment-pdf-path)]
    (g/assoc! :next-attachments [{:path image-path :name "pixel.png" :media-type "image/png" :bytes 68}
                                  {:path pdf-path :name "manual.pdf" :media-type "application/pdf" :bytes 4}])
    (try (user-sends-on-session content session)
         (finally (g/dissoc! :next-attachments)))))

(defgiven "a file {name:string} exists in the session working directory"
  isaac.agent.session.session-steps/attachment-file-exists)
(defwhen #"the attachments \"([^\"]+)\" accompany \"(.+)\" on session \"([^\"]+)\""
  isaac.agent.session.session-steps/user-sends-with-attachments)

(defwhen #"the user sends \"(.+)\" on session \"([^\"]+)\"$" isaac.agent.session.session-steps/user-sends-on-session
  "Drives a full turn via single-turn/run-turn! (in-memory,
   bypasses ACP/HTTP). Runs in a background future; waits 50ms and calls
   record-turn-result! if done, else parks :turn-future and waits until
   turn-start so cancel/suspend see a live turn. Captures :llm-request
   (grover/last-request), :llm-result, :output. Use 'await-turn!' or a
   later step to force completion for async compaction scenarios.")

(defn user-sends-on-session-as-crew [content key-str crew]
  (user-sends-on-session content key-str nil crew))

(defn- send-without-waiting! [content key-str coalesce-key]
  (let [running? (some? (g/get :turn-future))]
    (binding [*finish-unheld-turn?* false]
      (user-sends-on-session content key-str nil nil coalesce-key))
    ;; Only the first send waits for Grover to own the in-flight marker.
    ;; A later send may already be parked while Grover's delay is starting;
    ;; waiting on that delay again can deadlock the waiting room.
    (when (and (not running?) (= 1 (count (or (g/get :turn-futures) []))))
      ;; await-delay-start returns at once while the turn has not reached the
      ;; delay yet; disabling the delay then lets the first turn run undelayed.
      (when (grover/delay-enabled?)
        (let [turn (first (g/get :turn-futures))]
          (helper/await-condition #(or (grover/delay-started?) (realized? turn)) turn-wait-ms)))
      (grover/await-delay-start)
      (grover/disable-delay!))))

(defn delayed-response-starts [key-str]
  (helper/await-condition #(some (fn [request] (= key-str (:session-key request)))
                                 (grover/requests)) 5000)
  (g/should (some (fn [request] (= key-str (:session-key request)))
                  (grover/requests))))

(defn user-sends-on-session-without-waiting [content key-str]
  (send-without-waiting! content key-str nil))

(defn user-sends-on-session-with-coalesce-key [content key-str coalesce-key]
  (send-without-waiting! content key-str coalesce-key))

(defn- await-send! [key-str turn-future]
  (when (and (not (realized? turn-future)) (grover/waiting? key-str))
    (grover/release-wait! key-str))
  (when (= ::timeout (deref turn-future turn-wait-ms ::timeout))
    (throw (ex-info turn-timeout-message {}))))

(defn turns-on-session-finish [key-str]
  (let [turn-futures (or (g/get :turn-futures) [])]
    ;; A queued send may not have parked yet. Do not let the running turn
    ;; release the session and drain its waiting room until all later sends
    ;; have finished admission, or they can become independent turns.
    (doseq [turn-future (rest turn-futures)]
      (await-send! key-str turn-future))
    (grover/release-delay!)
    (doseq [turn-future turn-futures]
      (await-send! key-str turn-future)))
  (g/dissoc! :turn-futures)
  ;; turn-worker/tick! only claims and starts each runnable turn before
  ;; returning (isaac-e9jl); await-idle! waits out that turn (and any it
  ;; chains via a drain-on-release nudge) before the next step runs.
  (turn-worker/tick!)
  (turn-worker/await-idle!))

(defwhen #"the user sends \"(.+)\" on session \"([^\"]+)\" as crew \"([^\"]+)\""
  isaac.agent.session.session-steps/user-sends-on-session-as-crew
  "Same as the two-arg send, with an explicit crew so a second session
   on a named crew can run in one scenario.")

(defwhen #"the turn ends on session \"([^\"]+)\"" isaac.agent.session.session-steps/turn-ends-on-session)

(defwhen #"^the turn is cancelled on session \"([^\"]+)\"$" isaac.agent.session.session-steps/turn-cancelled
  "Cancels the running turn via bridge/cancel! and awaits the turn future.")

(defwhen "in-flight turns are suspended" isaac.agent.session.session-steps/in-flight-turns-suspended
  "Suspends every in-flight turn at the next step boundary with the default cap.")

(defwhen #"in-flight turns are suspended with timeout (\d+)ms"
  isaac.agent.session.session-steps/in-flight-turns-suspended-with-timeout
  "Suspends every in-flight turn, bounding the cooperative wait to N ms.")

(defwhen #"interrupted turns are resumed at \"([^\"]+)\""
  isaac.agent.session.session-steps/interrupted-turns-resumed
  "Runs the startup resume scan at a pinned instant (isaac-vdfc).")

(defgiven #"session \"([^\"]+)\" has a torn trailing transcript line \"(.+)\"$"
  isaac.agent.session.session-steps/torn-trailing-transcript-line
  "Appends raw bytes without a newline — simulates crash mid-append.")

(defwhen "the turn is cancelled on session {key:string} after {n:int} tool call" isaac.agent.session.session-steps/turn-cancelled-after-n-tool-calls
  "Waits for n tool-result events then cancels, used to test mid-loop cancellation.")

(defwhen "the turn is cancelled on session {key:string} after {n:int} tool calls" isaac.agent.session.session-steps/turn-cancelled-after-n-tool-calls
  "Waits for n tool-result events then cancels, used to test mid-loop cancellation.")

(defwhen #"the async compaction for session \"([^\"]+)\" completes" isaac.agent.session.session-steps/async-compaction-completes)

(defwhen #"the prompt for session \"([^\"]+)\" is built for provider \"([^\"]+)\"" isaac.agent.session.session-steps/prompt-built-for-provider
  "Synthetically builds a prompt for an existing session + provider
   (anthropic or prompt/build fallback) and stores it in :built-prompt.
   Does NOT actually run a turn — no LLM is called, no transcript is
   mutated. Use for asserting prompt shape on its own.")


(defgiven #"file \"([^\"]+)\" contains \"([^\"]*)\"" isaac.agent.session.session-steps/given-file-contains)

(defthen #"the file \"([^\"]+)\" contains \"([^\"]*)\"" isaac.agent.session.session-steps/then-file-contains)

(defgiven #"crew \"([^\"]+)\" has file \"([^\"]+)\" with \"([^\"]+)\"" isaac.agent.session.session-steps/crew-has-file)

(defthen #"the error contains \"([^\"]+)\"" isaac.agent.session.session-steps/error-contains-quoted)

(defthen "the session count is {int}" isaac.agent.session.session-steps/session-count-is)

(defthen "the following sessions match:" isaac.agent.session.session-steps/sessions-match)

(defwhen #"the command is run embedded with argv \"([^\"]+)\" and cwd \"([^\"]+)\""
  isaac.agent.session.session-steps/command-run-embedded-with-cwd
  "Embedded dispatch with an explicit host cwd.")

(defwhen #"the command is run embedded with argv \"([^\"]+)\""
  isaac.agent.session.session-steps/command-run-embedded
  "Dispatches argv through host/run-embedded against the live Grover runtime.
   Does not re-install config; a second cold isaac is run with would hide
   finally-nil teardown.")

(defthen #"the session file is \"([^\"]+)\"" isaac.agent.session.session-steps/session-file-is-quoted)

(defthen "the most recent session is {string}" isaac.agent.session.session-steps/most-recent-session-is)

(defthen #"session \"([^\"]+)\" has (\d+) transcript entr(?:y|ies)" isaac.agent.session.session-steps/session-transcript-count)

(defthen "every transcript line of session {key:string} is valid EDN"
  isaac.agent.session.session-steps/every-transcript-line-valid-edn
  "Slurps current.ednl and asserts every non-blank line reads as an EDN map.")

(defthen #"session \"([^\"]+)\" has (\d+) active transcript entr(?:y|ies)" isaac.agent.session.session-steps/session-active-transcript-count)

(defthen #"session \"([^\"]+)\" has compaction" isaac.agent.session.session-steps/session-has-compaction)

(defthen #"an async compaction for session \"([^\"]+)\" is in flight" isaac.agent.session.session-steps/async-compaction-in-flight)

(defthen #"session \"([^\"]+)\" in-flight status is (true|false)" isaac.agent.session.session-steps/session-in-flight-status)

(defthen #"dispatch is refused with reason \"([^\"]+)\"" isaac.agent.session.session-steps/dispatch-refused-with-reason)

(defthen "session {key:string} has transcript matching:" isaac.agent.session.session-steps/session-transcript-matching
  "Awaits both the in-memory turn-future AND any ACP turn, then matches
   table rows against the current (post-splice) transcript. By default
   skips 'session' header entries and uses a column-aware matcher that
   includes compaction summaries unless a 'summary' column is present.
   Use '#index' in any row to force strict positional match.")

(defthen "within {n:int} seconds session {key:string} has transcript matching:"
  isaac.agent.session.session-steps/within-seconds-session-transcript-matching
  "Like 'session {key} has transcript matching:' but polls up to n seconds
   instead of awaiting a specific in-process turn-future — for a turn that
   finishes on a live background scheduler tick (e.g. the production
   turn-queue, isaac-2lc4) rather than one this process is holding a future
   for. Times out with the real mismatch, not a generic timeout error.")

(defthen "session {key:string} has chronicle matching:" isaac.agent.session.session-steps/session-chronicle-transcript-matching
  "Matches against the full chronicle (frozen segments + current). Use
   this when a scenario asserts pre-splice messages that :retain parked
   in a frozen segment.")

(defthen "session {key:string} has active transcript matching:" isaac.agent.session.session-steps/session-active-transcript-matching
  "Matches against the LLM-visible transcript view after any effective
   history offset is applied. Use this when retained history should stay
   on disk but be hidden from the turn path.")

(defthen "session {key:string} has transcript not matching:" isaac.agent.session.session-steps/session-transcript-not-matching)

(defthen "every toolResult in session {key:string} pairs with a toolCall by id" isaac.agent.session.session-steps/tool-results-pair-with-tool-calls-by-id
  "Asserts every toolResult entry references an earlier toolCall id, via message.toolCallId or legacy message.id.")

(defthen "the compaction defaults are:" isaac.agent.session.session-steps/compaction-defaults)

(defthen #"the prompt \"([^\"]+)\" on session \"([^\"]+)\" matches:" isaac.agent.session.session-steps/prompt-on-session-matches
  "Appends a synthetic user message with the given content, rebuilds the
   prompt in-process (via loaded-config + :crew + :models atoms), and
   matches against the table. Does NOT route through production turn
   code — any hot-reload or comm-layer logic is bypassed. Use
   'the system prompt contains' after a real 'the user sends' for
   end-to-end assertions instead.")

(defthen #"the prompt \"([^\"]+)\" on session \"([^\"]+)\" with origin (.+) and guidance \"([^\"]+)\" matches:"
  isaac.agent.session.session-steps/prompt-on-session-with-framing-matches)

(defthen #"the system text of the last (\d+) chat requests on session \"([^\"]+)\" is identical"
  isaac.agent.session.session-steps/last-n-chat-requests-system-text-identical
  "Asserts the last N completed turns on the session produced byte-identical
   system prompt text — i.e. session identity and the rest of the cached prefix
   stay stable across turns (isaac-s0ho). Requires N real 'the user sends' turns.")

(defthen #"the last chat request on session \"([^\"]+)\" used model \"([^\"]+)\""
  isaac.agent.session.session-steps/last-chat-request-on-session-used-model
  "Reads the most recent completed request captured for the named session and
   asserts its resolved :model. Use after real 'the user sends' turns when a
   scenario needs to prove config hot-reload changed the next-turn model.")

(defthen "the session sidecars exist for:" isaac.agent.session.session-steps/session-sidecars-exist-for)

(defthen #"the system prompt contains \"([^\"]+)\"" isaac.agent.session.session-steps/system-prompt-contains
  "Reads :llm-request captured by complete-turn! after a real turn
   (either 'the user sends' or 'isaac is run with'). Asserts the first
   message's content (the system prompt) contains the given substring.
   Use this for end-to-end prompt assertions — unlike
   'the prompt ... matches:', which builds synthetically.")

(defthen #"the system prompt does not contain \"([^\"]+)\"" isaac.agent.session.session-steps/system-prompt-not-contains)

(defthen "the turn result is {string}" isaac.agent.session.session-steps/turn-result-is)

(defthen #"the turn result is unavailable with retry-after-ms (\d+)"
  isaac.agent.session.session-steps/turn-result-is-unavailable-with-retry-after-ms)

(defthen #"the turn result is unavailable with retry-after-ms (\d+) and reason ([\w-]+)"
  isaac.agent.session.session-steps/turn-result-is-unavailable-with-retry-after-ms-and-reason)

(defthen #"session \"([^\"]+)\" has no transcript entries with role \"([^\"]+)\"" isaac.agent.session.session-steps/session-has-no-role)

(defthen "the prompt has {int} tools" isaac.agent.session.session-steps/prompt-has-tool-count)

(defthen "the prompt has tools:" isaac.agent.session.session-steps/prompt-has-tools
  "Reads :llm-request from complete-turn! capture. Asserts the set of
   tool names in the request equals the set in the table's first column.
   Exact set equality — use 'the prompt does not have tools:' to check
   specific exclusions.")

(defthen "the prompt does not have tools:" isaac.agent.session.session-steps/prompt-does-not-have-tools)

(defthen "the prompt messages contain a tool call with:" isaac.agent.session.session-steps/prompt-messages-contain-tool-call
  "Reads :built-prompt (from 'the prompt for session X is built for
   provider Y'). Finds the first message with :tool_calls and matches
   against the table. Pair with the prompt-built-for-provider step.")

(defthen "the prompt messages contain a tool result with:" isaac.agent.session.session-steps/prompt-messages-contain-tool-result)

(defthen #"the prompt messages do not contain key \"([^\"]+)\"" isaac.agent.session.session-steps/prompt-messages-do-not-contain-key)

(defthen #"the prompt messages do not contain role \"([^\"]+)\"" isaac.agent.session.session-steps/prompt-messages-do-not-contain-role)

(defthen "the tool loop request contains messages with:" isaac.agent.session.session-steps/tool-loop-request-contains)

(defn use-file-session-store []
  (alter-var-root #'sidecar-store/create-store (constantly real-sidecar-create-store))
  (store/register-store! (with-feature-fs #(sidecar-store/create-store (root-dir)))))

(defgiven "the session store uses the file implementation" isaac.agent.session.session-steps/use-file-session-store
  "Restores the real file-backed SessionStore for this scenario. Use in scenarios
   that explicitly test sidecar-store behavior such as sidecar files on disk.")

(defthen #"the last compaction request input contains \"([^\"]+)\"" isaac.agent.session.session-steps/last-compaction-request-input-contains)

(defthen "the compaction request matches:" isaac.agent.session.session-steps/compaction-request-matches)

(defgiven "the session {name:string} has effort {effort:string}" isaac.agent.session.session-steps/session-has-effort
  "Updates the named session's :effort field to the given integer. Use in scenarios
   that test session-level effort override without running an /effort command.")

(defthen "the last LLM request matches:" isaac.agent.session.session-steps/last-llm-request-matches
  "Awaits the turn, then matches the Clojure LLM request map (pre-API, as captured
   by grover/last-request) against the table using the match DSL. Use this for
   API-agnostic effort assertions; for wire-shape assertions use
   'the last outbound HTTP request matches:'.")

(defthen #"LLM request (\d+) matches:" isaac.agent.session.session-steps/llm-request-n-matches
  "1-based indexed LLM request match (grover twin of 'outbound HTTP request N matches:').")

(defthen #"LLM request (\d+) has no ([^\s]+)"
  isaac.agent.session.session-steps/llm-request-n-lacks-path
  "1-based absence check on a Grover chat request. Use for keys the drive
   must not forward, such as previous-response-id on a model fallback.")

(defthen "the last LLM request has no effort" isaac.agent.session.session-steps/last-llm-request-has-no-effort
  "Awaits the turn, then asserts that the LLM request map has no :effort key.")

(defn user-sends-on-session-at [content key-str iso]
  (g/assoc! :current-time (java.time.Instant/parse iso))
  (user-sends-on-session content key-str)
  (await-turn!))

(defn seed-suspended-marker [session-name table]
  (with-feature-fs
    (fn []
      (let [rows   (map #(zipmap (:headers table) %) (:rows table))
            parsed (reduce (fn [acc row]
                             (assoc acc (keyword (get row "key")) (parse-marker-value (get row "value"))))
                           {} rows)
            nested (reduce-kv (fn [m k v]
                                (let [parts (str/split (name k) #"\.")]
                                  (if (= 1 (count parts))
                                    (assoc m k v)
                                    (assoc-in m (map keyword parts) v))))
                              {} parsed)
            marker (merge {:session-id    session-name
                           :source        :cli
                           :suspended     true
                           :reason        :wall
                           :suspend-count 1
                           :started-at    0
                           :suspended-at  "2026-04-21T10:00:00Z"}
                          nested)]
        (store/record-turn-marker! (session-store) session-name marker)))))

(defn with-feature-config!
  "Run `f` with the feature's on-disk config committed as the process snapshot,
   then put back whatever was installed before. A step that drives a turn
   outside the nexus scope that loaded the config — the turn queue tick — needs
   this: in production the snapshot is installed once at boot and every worker
   reads it. Install from the caller's scope, not inside a nested nexus, where
   the registration dies with the scope; restore after, so one scenario's config
   never becomes the next one's."
  [reason f]
  ;; Look at the registration directly: loader/snapshot registers a fresh
  ;; [:config] atom when none exists, and that stray registration outlives the
  ;; step and leaks into every later scenario.
  (let [registered (nexus/get :config)
        previous   (some-> registered deref)]
    (try
      (config/dangerously-install-config! (loader/normalize-config (loaded-config)) reason)
      (f)
      (finally
        (if registered
          (config/dangerously-install-config! previous "feature: restore snapshot")
          (nexus/deregister! [:config]))))))

(defn resume-sweep-runs-at [iso]
  (with-feature-fs
    (fn []
      (let [now   (java.time.Instant/parse (if (re-find #"[zZ]|[+-]\\d{2}:?\\d{2}$" iso) iso (str iso "Z")))
            store (session-store)
            cfg   (normalize-feature-config (loaded-config))]
        (g/assoc! :current-time now)
        (config/dangerously-install-config! cfg "weather sweep")
        (with-current-time
          (fn []
            (weather/sweep-weather! {:session-store store :cfg cfg :now now :trigger :sweep})))))))

(defn resume-sweep-starts-at [iso]
  (g/assoc! :turn-future (future (resume-sweep-runs-at iso))))

(defn isaac-edn-file-changes [path table]
  (ffs/isaac-edn-file-exists path table)
  (notify-config-change! path)
  (when-let [store (try (session-store) (catch Exception _ nil))]
    (let [cfg (loader/normalize-config (loaded-config))
          now (or (g/get :current-time) (memory/now))]
      (config/dangerously-install-config! cfg "weather config-reload")
      (weather/sweep-weather! {:session-store store :cfg cfg :now now :trigger :config-reload}))))

(defn exec-tool-executed-n-times [n]
  (let [n (if (string? n) (parse-long n) n)
        events (or (some-> (g/get :channel-events) deref) [])
        count  (count (filter #(and (= "tool-call" (:event %))
                                    (or (= "exec/run" (get-in % [:tool :name]))
                                        (= "exec__run" (get-in % [:tool :name]))
                                        (str/includes? (str (get-in % [:tool :name])) "exec")))
                              events))]
    (g/should= n count)))

(defn llm-request-includes-tool-result [_session-name text]
  (await-turn!)
  (let [request (or (g/get :llm-request) (drive-dispatch/last-request) (grover/last-request))
        blob    (pr-str request)]
    (g/should (str/includes? blob text))))

(defwhen #"the user sends \"(.+)\" on session \"([^\"]+)\" at \"([^\"]+)\""
  isaac.agent.session.session-steps/user-sends-on-session-at
  "Drives a turn with a pinned clock so suspended-at/retry-at are assertable.")

(defgiven #"a suspended turn marker exists for session \"([^\"]+)\" with:"
  isaac.agent.session.session-steps/seed-suspended-marker
  "Writes a :suspended true turn marker with table keys and sane defaults.")

(defwhen #"the resume sweep runs at \"([^\"]+)\""
  isaac.agent.session.session-steps/resume-sweep-runs-at
  "Invokes the weather resume sweep once with a fixed clock.")

(defwhen #"the resume sweep starts at \"([^\"]+)\""
  isaac.agent.session.session-steps/resume-sweep-starts-at
  "Starts the real weather sweep with a fixed clock; the turn-end step awaits it.")

(defwhen #"the isaac EDN file \"([^\"]+)\" changes to:"
  isaac.agent.session.session-steps/isaac-edn-file-changes
  "Rewrites an isaac EDN file then sweeps weather-suspended turns (:config-reload).")

(defthen #"the exec tool is executed (\d+) times"
  isaac.agent.session.session-steps/exec-tool-executed-n-times
  "Counts exec tool-call events on the in-memory channel.")

(defthen #"the llm request for session \"([^\"]+)\" includes the tool result \"(.+)\""
  isaac.agent.session.session-steps/llm-request-includes-tool-result
  "Inspects the recorded outbound LLM request for a persisted tool result.")

;; endregion ^^^^^ Routing ^^^^^

;; endregion ^^^^^ Then ^^^^^

(fcli/register-isaac-run-postflight!
  (fn []
    (session-observer/drain-all!)))

(defn system-one-answers-queued [table]
  (grover/queue-system-one!
    (into {} (map (fn [row]
                    (let [{:strs [question choice probability noul]} (zipmap (:headers table) row)]
                      [(keyword question) (if (seq noul)
                                            {:noul (Double/parseDouble noul)}
                                            {:choice choice :probability (Double/parseDouble probability)})])) (:rows table)))))

(defn system-one-request-matches [table]
  (await-turn!)
  (let [request (->> (grover/provider-requests)
                     (filter #(str/ends-with? (:url %) "/v1/systemone")) last :body)
        result (match/match-object table request)]
    (g/should= [] (:failures result))))

(defgiven "the following System One answers are queued:" isaac.agent.session.session-steps/system-one-answers-queued)
(defthen "the System One request matches:" isaac.agent.session.session-steps/system-one-request-matches)

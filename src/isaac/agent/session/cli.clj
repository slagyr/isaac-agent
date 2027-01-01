(ns isaac.agent.session.cli
  (:require
    [c3kit.apron.schema :as schema]
    [clojure.edn :as edn]
    [clojure.string :as str]
    [clojure.tools.cli :as tools-cli]
    [isaac.agent.config.runtime :as runtime]
    [isaac.agent.bridge.status :as bridge]
    [isaac.agent.bridge.cancellation :as cancellation]
    [isaac.foundation.cli.api :as cli-api]
    [isaac.agent.cli.common :as cli-common]
    [isaac.foundation.cli.host :as host]
    [isaac.foundation.cli.registry :as cli]
    [isaac.foundation.cli.table :as table]
    [isaac.foundation.config.api :as config]
    [isaac.agent.config.defaults :as defaults]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.config.nav :as nav]
    [isaac.foundation.config.root :as root]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]
    [isaac.agent.session.compaction :as compaction]
    [isaac.agent.session.context :as session-ctx]
    [isaac.agent.session.schema :as session-schema]
    [isaac.agent.session.migrate :as migrate]
    [isaac.agent.session.store.impl-common :as store-common]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.tool.builtin :as builtin]
    [isaac.agent.tool.memory :as memory]
    [isaac.agent.tool.registry :as tool-registry]
    [isaac.agent.turn.queue :as turn-queue])
  (:import
    (java.time.format DateTimeFormatter)
    (java.time ZoneOffset)))

(def option-spec
  [["-c" "--crew NAME"          "Filter to a specific crew member"]
   [nil  "--color MODE"         "Color output: auto, always, never" :default "auto"]
   [nil  "--json"               "Output result as JSON"]
   [nil  "--edn"                "Output result as EDN"]
   [nil  "--tag TAG"            "Filter to sessions carrying this tag (repeatable)"
    :assoc-fn (fn [m k v] (update m k (fnil conj []) v))]
   [nil  "--since ISO"         "Only sessions updated at or after this time"]
   [nil  "--until ISO"         "Only sessions updated before this time"]
   [nil  "--in-flight"          "Show only in-flight sessions"]
   [nil  "--not-in-flight"      "Show only idle sessions"]
   [nil  "--no-color"           "Disable color output"]
   ["-h" "--help"               "Show help"]])

(defn- text-tags [tags]
  (if (seq tags)
    (->> tags (sort-by str) (map pr-str) (str/join " "))
    ""))

(defn- parse-option-map [raw-args]
  (let [{:keys [options errors]} (tools-cli/parse-opts raw-args option-spec)]
    {:options (->> options (remove (comp nil? val)) (into {}))
     :errors  errors}))

(defn- help-requested? [args]
  (boolean (some #{"--help" "-h"} args)))

;; region ----- Formatting -----

(defn format-age
  "Format age in milliseconds as a compact relative string."
  [age-ms]
  (let [secs (quot age-ms 1000)
        mins (quot secs 60)
        hrs  (quot mins 60)
        days (quot hrs 24)]
    (cond
      (>= days 1)  (str days "d")
      (>= hrs 1)   (str hrs "h")
      (>= mins 1)  (str mins "m")
      :else        (str secs "s"))))

(defn- parse-iso [ts]
  (try
    (-> (java.time.LocalDateTime/parse ts (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss"))
        (.toInstant ZoneOffset/UTC))
    (catch Exception _ nil)))

(defn age-ms [updated-at]
  (when-let [inst (parse-iso updated-at)]
    (- (System/currentTimeMillis) (.toEpochMilli inst))))

(defn format-context
  "Format token usage as 'tokens / context-window (pct%)'."
  [tokens context-window]
  (let [tokens (or tokens 0)
        pct    (if (pos? context-window)
                 (int (Math/round (* 100.0 (/ tokens context-window))))
                 0)]
    (str (format "%,d" tokens) " / " (format "%,d" context-window) " (" pct "%)")))

(defn- format-size [bytes]
  (let [n (long (or bytes 0))]
    (cond
      (< n 1024) (str n "B")
      (< n 1048576) (let [kb (/ n 1024.0)]
                      (if (>= kb 10)
                        (str (long (Math/floor kb)) "K")
                        (format "%.1fK" kb)))
      :else (let [mb (/ n 1048576.0)]
              (if (>= mb 10)
                (str (long (Math/floor mb)) "M")
                (format "%.1fM" mb))))))

(def ^:private session-columns
  [{:key :name   :header "SESSION" :align :left}
   {:key :age    :header "AGE"     :align :right}
   {:key :size   :header "SIZE"    :align :right
    :format format-size}
   {:key :used   :header "USED"    :align :right
    :format #(format "%,d" (or % 0))}
   {:key :window :header "WINDOW"  :align :right
    :format #(format "%,d" (or % 0))}
   {:key :pct    :header "PCT"     :align :right
    :format #(str (or % 0) "%")
    :color-fn (fn [p]
                (let [p (or p 0)]
                  (cond (> p 100) :red (>= p 80) :yellow :else nil)))}])

(def ^:private default-session-columns
  (conj session-columns
        {:key :crew   :header "CREW"   :align :left}
        {:key :context :header "CONTEXT" :align :left}))

(def ^:private tagged-session-columns
  [{:key :name   :header "Name"    :align :left}
   {:key :age    :header "AGE"     :align :right}
   {:key :size   :header "Size"    :align :right
    :format format-size}
   {:key :used   :header "USED"    :align :right
    :format #(format "%,d" (or % 0))}
   {:key :window :header "WINDOW"  :align :right
    :format #(format "%,d" (or % 0))}
   {:key :pct    :header "PCT"     :align :right
    :format #(str (or % 0) "%")
    :color-fn (fn [p]
                (let [p (or p 0)]
                  (cond (> p 100) :red (>= p 80) :yellow :else nil)))}
   {:key :crew   :header "Crew"    :align :left}
   {:key :context :header "CONTEXT" :align :left}
   {:key :tags   :header "Tags"    :align :left}])

(defn- transcript-size-bytes [entry]
  (let [root (or (nexus/get :root) (loader/root))
        crew (:crew entry)
        path (when (and root (:id entry))
               (or (store-common/current-transcript-path root crew (:id entry))
                   (store-common/current-transcript-path root (:id entry))))]
    (if path
      (or (fs/size (fs/instance) path) 0)
      0)))

(def ^:private drifted-tally-bytes
  "A transcript bigger than this whose tally reads zero is not empty, it is
   drifted; the row pays for one read to tell the truth (isaac-166j)."
  (* 256 1024))

(defn- row-tokens
  "What to report as used. Normally the last provider prompt count. When that
   has drifted to zero under a transcript of real size, fall back to what the
   transcript itself carries, the way the compaction gauge now does — a full
   session must never be listed as empty."
  [entry bytes]
  (let [tally (or (:last-input-tokens entry) 0)]
    (if (and (zero? tally) (>= (or bytes 0) drifted-tally-bytes))
      (or (try
            (let [root (root/current-root)
                  id   (:id entry)]
              (compaction/transcript-floor (store-common/read-transcript-raw root id (fs/instance))))
            (catch Exception _ nil))
          tally)
      tally)))

(defn- session->row [entry context-window running-ids cfg]
  (let [bytes  (transcript-size-bytes entry)
        tokens (row-tokens entry bytes)
        pct    (if (pos? context-window)
                   (int (Math/round (* 100.0 (/ tokens context-window)))) 0)
        session-name (or (:key entry) (:id entry))
        crew-id      (:crew entry)
        crew-cfg     (or (get-in cfg [:crew crew-id])
                         (get-in cfg [:crew (keyword crew-id)])
                         (get-in cfg [:crew (some-> crew-id name)]))
        context      (or (:context-mode entry)
                         (:context-mode crew-cfg)
                         (get-in cfg [:defaults :crew :context-mode])
                         :full)]
    {:name   (str session-name (when (contains? running-ids (:id entry)) " ✈️"))
     :age    (if-let [ms (age-ms (:updated-at entry))] (format-age ms) "-")
     :size   bytes
     :used   tokens
     :window context-window
     :pct    pct
     :crew   (:crew entry)
     :context (clojure.core/name context)
     :title (:title entry)
     :tags   (text-tags (store/tags-of entry))
     :blocked (if-let [reason (get-in entry [:block :reason])]
                (if (keyword? reason) (name reason) (str reason))
                "-")}))

(defn- effective-color? [options]
  (cond
    (:no-color options)            false
    (= "always" (:color options))  true
    (= "never"  (:color options))  false
    :else                          nil))   ; nil → table auto-detects TTY

;; endregion ^^^^^ Formatting ^^^^^

;; region ----- Data -----

(defn- session-store [explicit-store]
  (or explicit-store (nexus/get-in [:sessions :store])))

(defn- session->payload [entry]
  (-> entry
      (assoc :name (or (:key entry) (:id entry)))
      (update :tags store/tags->set)))

(defn list-all
  "Returns a vector of sessions sorted alphabetically by name. When
    crew-filter is provided, only sessions for that crew member are
    included. Sessions without an explicit crew use defaults.crew."
  ([crew-filter]
   (list-all (nexus/get-in [:sessions :store]) crew-filter))
  ([explicit-store crew-filter]
   (let [session-store (session-store explicit-store)]
     (->> (store/list-sessions session-store)
          (filter #(if crew-filter (= crew-filter (:crew %)) true))
          (sort-by #(or (:key %) (:id %)))
          vec))))

;; endregion ^^^^^ Data ^^^^^

;; region ----- Output -----

(defn- resolve-context-window [cfg crew-id]
  (let [cfg       (loader/normalize-config cfg)
        crew      (get-in cfg [:crew crew-id])
        model-id  (or (:model crew) (defaults/model-id cfg))
        model-cfg (get-in cfg [:models model-id])]
    (or (:context-window model-cfg) 32768)))

(defn- print-session-table [sessions cfg crew-filter color? running-ids]
  (let [
        ;; Per-session context-window resolution: each row uses its own
        ;; crew's window. (When a --crew filter is set, every session
        ;; resolves through the same crew, which matches prior behavior.)
        rows          (mapv (fn [entry]
                              (let [cw (resolve-context-window cfg (or (:crew entry) (defaults/crew-id cfg)))]
                                (session->row entry cw running-ids cfg)))
                            sessions)
        columns       (cond
                        (some (comp seq :tags) sessions) tagged-session-columns
                        crew-filter                      session-columns
                        :else                            default-session-columns)
        columns       (cond-> columns
                        (some :block sessions)
                        (conj {:key :blocked :header "BLOCKED" :align :left}))
        columns       (conj columns {:key :title :header "TITLE" :align :left})]
    (println (table/render {:columns columns
                            :rows    rows
                            :zebra?  true
                            :color?  color?}))))

(defn- print-session-data [value opts]
  (cond
    (:json opts) (cli-common/print-json! value)
    (:edn opts)  (cli-common/print-edn! value)
    :else        nil))

;; endregion ^^^^^ Output ^^^^^

(defn- resolve-root [opts]
  (root/default-root opts))

(defn- install-cli!
  "Ensure the process runtime (once) and return {:config :root :store}.
   Embedded hosts skip re-install and keep the live snapshot."
  [opts]
  (let [root (resolve-root opts)
        loaded* (atom nil)]
    (host/ensure-runtime!
      {:install!
       (fn []
         (let [loaded-cfg (loader/load-config! root (fs/instance) "session cli command")]
           (reset! loaded* loaded-cfg)
           (runtime/install! {:config loaded-cfg})))})
    {:config (or @loaded* (loader/snapshot "session cli command") {})
     :root   root
     :store  (store/registered-store)}))

(defn- run-show [opts session-id]
  (if (str/blank? session-id)
    (do (println "Usage: isaac sessions show <session-id>") 1)
    (let [{:keys [root store config]} (install-cli! opts)
          session     (store/get-session store session-id)]
      (if (nil? session)
        (do (println (str "session not found: " session-id)) 1)
        (if (or (:json opts) (:edn opts))
          (do
            (print-session-data (session->payload session) opts)
            0)
          (let [ctx     (assoc (session-ctx/resolve-behavior session-id {})
                               :boot-files (session-ctx/read-boot-files (:cwd session))
                               :root root)
                ;; CLI never boots modules. Register the crew allow-list
                ;; builtins first — session-allowed-tools only sees tools
                ;; already in the registry, so an empty registry used to
                ;; report Tools 0 (isaac-wczf / isaac-zcb9).
                allow   (get-in ctx [:crew-cfg :tools :allow])
                _       (host/ensure-runtime!
                          {:install! (fn [] (when (seq allow) (builtin/register-all! allow)))})
                allowed (bridge/session-allowed-tools ctx)
                _       (when (seq allowed)
                          (tool-registry/tool-definitions allowed (:module-index config)))
                status  (bridge/status-data session-id (assoc ctx :allowed-tools allowed))]
            (println (bridge/format-status status))
            (when-let [title (:title session)]
              (println "Title       " title))
            (when-let [{:keys [reason at]} (:block session)]
              (println "Blocked    " (if (keyword? reason) (name reason) reason) "at" at))
            0))))))

(defn- run-delete [opts session-id]
  (if (str/blank? session-id)
    (do (println "Usage: isaac sessions delete <session-id>") 1)
    (let [{session-store :store root :root} (install-cli! opts)
          session (store/get-session session-store session-id)]
      (if (store/delete-session! session-store session-id)
        (do
          ;; The session's turn records may hold stored replies, a second
          ;; copy of its transcript; they go with it.
          (binding [turn-queue/*root* root]
            (turn-queue/clear-session-replies! (:id session)))
          (println (str "deleted: " session-id))
          0)
        (do (println (str "session not found: " session-id)) 1)))))

(defn- cancel-session! [root session-store session-id]
  (when-let [result (store/request-cancel! session-store session-id)]
    ;; The local CLI may not share the server's process. The marker is the
    ;; durable signal; when embedded, also interrupt its active tool hooks now.
    (when (and (store/in-flight? session-store session-id)
               (= (.pid (java.lang.ProcessHandle/current))
                  (:pid (store/running-turn-entry session-store session-id))))
      (cancellation/cancel! session-id))
    ;; The stamped marker stays for the server to drop; the parked record is
    ;; closed here so nothing waits on it meanwhile.
    (when (true? (:suspended (store/get-turn-marker session-store session-id)))
      (binding [turn-queue/*root* root]
        (turn-queue/finish-parked! session-id (cancellation/cancelled-result))))
    result))

(defn- child-sessions [session-store parent]
  (->> (store/list-sessions session-store)
       (filter #(= parent (:parent %)))
       (map :id)))

(declare print-subcommand-help!)

(def ^:private unblock-help ["Usage: isaac sessions unblock <id>"
                             "Let a blocked session take turns again, with its compaction failures forgotten."])

(defn- run-cancel [opts session-id]
  (cond
    (str/blank? session-id)
    (do (println (str/join "\n" ["Usage: isaac sessions cancel <id>"
                                  ""
                                  "Stamp :cancelled on the session's in-progress turn marker. Fire-and-forget."])) 1)
    :else
    (let [{session-store :store root :root} (install-cli! opts)
          result (when (store/get-session session-store session-id)
                   (cancel-session! root session-store session-id))]
      (cond
        (nil? (store/get-session session-store session-id))
        (do (println (str "session not found: " session-id)) 1)

        result
        (do
          (doseq [child (child-sessions session-store session-id)]
            (cancel-session! root session-store child))
          ;; :unreadable is a turn that was moved aside, not stamped. Saying
          ;; "cancelled" for it tells the operator a stamp happened.
          (println (str (if (= :unreadable (:ended result))
                          "unreadable "
                          "cancelled ")
                        session-id))
          0)

        :else
        (do
          (binding [*out* *err*]
            (println (str "cannot cancel idle session '" session-id "': no turn is in progress.")))
          1)))))

(defn- run-unblock [opts session-id]
  (if (str/blank? session-id)
    (do (apply print-subcommand-help! unblock-help) 1)
    (case (store/unblock! (:store (install-cli! opts)) session-id)
      true  (do (println (str "unblocked " session-id)) 0)
      false (do (println (str "not blocked: " session-id)) 0)
      (do (println (str "session not found: " session-id)) 1))))

(defn- print-mutation-error! [message]
  (binding [*out* *err*]
    (println message))
  1)

(defn- print-rename-reminder! [old-id new-id]
  (println (str "renamed: " old-id " -> " new-id))
  (println "Reminder: update any Discord :discord/channels :session mappings and pinned --session scripts that still reference the old key."))

(defn- print-migrate-result! [{:keys [status id]}]
  (case status
    :migrated (println (str "migrated: " id))
    :skipped  (println (str "already migrated: " id))
    :missing  (println (str "session not found: " id))
    (println (str status ": " id))))

(defn- run-migrate [opts session-id]
  (let [{:keys [root]} (install-cli! opts)
        fs*            (fs/instance)]
    (if (str/blank? session-id)
      (let [results (migrate/migrate-all! root fs*)]
        (if (seq results)
          (doseq [r results] (print-migrate-result! r))
          (println "no leftover jsonl sessions"))
        (if (some #(= :missing (:status %)) results) 1 0))
      (let [result (migrate/migrate-session! root session-id fs*)]
        (print-migrate-result! result)
        (if (= :missing (:status result)) 1 0)))))

(defn- run-rename [opts old-id new-id]
  (cond
    (or (str/blank? old-id) (str/blank? new-id))
    (do (println "Usage: isaac sessions rename <old-id> <new-id>") 1)

    :else
    (let [{session-store :store} (install-cli! opts)]
      (try
        (if-let [renamed (store/rename-session! session-store old-id new-id)]
          (do
            (print-rename-reminder! old-id (or (:key renamed) new-id))
            0)
          (print-mutation-error! (str "session not found: " old-id)))
        (catch clojure.lang.ExceptionInfo e
          (print-mutation-error! (ex-message e)))))))

(defn- parse-mutation-target [raw-path]
  (if-let [dot-index (str/index-of raw-path ".")]
    {:session-id (subs raw-path 0 dot-index)
     :path-str   (subs raw-path (inc dot-index))}
    {:error (str "invalid path: " raw-path)}))

(defn- parse-set-value [_spec raw-value]
  (cond
    (re-matches #"-?\d+" raw-value) (parse-long raw-value)
    (contains? #{"false" "nil" "true"} raw-value) (edn/read-string raw-value)
    (or (str/starts-with? raw-value "[")
        (str/starts-with? raw-value "{")
        (str/starts-with? raw-value "#{")
        (str/starts-with? raw-value ":")
        (str/starts-with? raw-value "\"")) (edn/read-string raw-value)
    :else raw-value))

(defn- set-value-guidance [path-str spec message]
  (if (:set-type? spec)
    (str message "; use `sessions set <id>." path-str
         " #{:tag-1 :tag-2}` to replace the set, or `sessions set <id>."
         path-str ".<keyword>` to add one member")
    message))

(defn- mutable-error [path-str spec]
  (cond
    (:system-managed? spec) (str "system-managed field: " path-str)
    :else                   (str "immutable field: " path-str)))

(defn- path-error [{:keys [error segment]}]
  (if (and segment (str/starts-with? error "unknown path:"))
    (str "no such field: " segment)
    error))

(defn- path-message [path-str result value]
  (let [segments (mapv keyword (str/split path-str #"\."))
        top-key  (first segments)
        message  (or (get-in (schema/message-map result) segments)
                     (get-in (schema/message-map result) [top-key]))]
    (or (when (and (= :crew top-key) message)
          (str message ": " value))
        message
        (first (schema/message-seq result))
        (str "invalid value for " path-str))))

(defn- run-mutation [opts operation raw-path raw-value]
  (let [{session-store :store loaded-cfg :config} (install-cli! opts)
        target                 (parse-mutation-target raw-path)]
    (if-let [error (:error target)]
      (print-mutation-error! error)
      (let [{:keys [session-id path-str]} target
            session (or (store/get-session session-store session-id)
                        (store/open-session! session-store session-id {}))]
        (cond
          (nil? session)
          (print-mutation-error! (str "session not found: " session-id))

          :else
          (let [path-result (nav/path->spec session-schema/Session path-str)]
            (cond
              (not (:ok? path-result))
              (print-mutation-error! (path-error path-result))

              (not (:mutable? (:spec path-result)))
              (print-mutation-error! (mutable-error path-str (:spec path-result)))

              (and (= :set operation) (nil? (:member path-result)) (nil? raw-value))
              (print-mutation-error! "missing value")

              :else
              (let [nav-result (case operation
                                 :set   (nav/set-value session-schema/Session session path-str
                                                       (when-not (:member path-result)
                                                         (parse-set-value (:spec path-result) raw-value)))
                                 :unset (nav/unset-value session-schema/Session session path-str))]
                (if-not (:ok? nav-result)
                  (print-mutation-error! (path-error nav-result))
                  (let [top-key       (keyword (first (str/split path-str #"\.")))
                        updated-value (get-in (:config nav-result) [top-key])
                        current-value (get-in session [top-key])]
                    (if (= current-value updated-value)
                      0
                      (let [conformed (binding [session-schema/*config* loaded-cfg]
                                        (session-schema/conform-read (:config nav-result)))]
                        (if (schema/error? conformed)
                          (print-mutation-error!
                            (set-value-guidance path-str
                                                (:spec path-result)
                                                (path-message path-str conformed updated-value)))
                          (do
                            (store/update-session! session-store session-id {top-key       (get conformed top-key)
                                                                             :updated-at (str (memory/now))})
                            0))))))))))))))

;; region ----- Command -----

(defn run [opts]
  (let [injected-crew (when (map? (:crew opts)) (:crew opts))
        injected-agents (when (map? (:agents opts)) (:agents opts))
        {loaded-cfg :config session-store :store} (install-cli! opts)
        crew-filter   (when (string? (:crew opts)) (:crew opts))
        cfg           (if (or injected-crew injected-agents)
                          (cli-common/build-cfg (or injected-crew injected-agents) (:models opts))
                          loaded-cfg)]
    (if (and (:in-flight opts) (:not-in-flight opts))
      (do
        (binding [*out* *err*]
          (println "--in-flight and --not-in-flight are mutually exclusive"))
        1)
      (if (and crew-filter
               (not (contains? (:crew (loader/normalize-config cfg)) crew-filter)))
        (do
          (binding [*out* *err*]
            (println (str "unknown crew: " crew-filter)))
          1)
        (let [required-tags (set (map keyword (:tag opts)))
              running-ids   (store/running-turn-ids session-store)
              sessions      (->> (store/list-sessions session-store)
                                 (filter #(if crew-filter (= crew-filter (:crew %)) true))
                                 (filter #(if (:since opts) (and (:updated-at %) (not (neg? (compare (:updated-at %) (str/replace (:since opts) #"Z$" ""))))) true))
                                 (filter #(if (:until opts) (and (:updated-at %) (neg? (compare (:updated-at %) (str/replace (:until opts) #"Z$" "")))) true))
                                 (filter #(every? (fn [tag] (store/has-tag? % tag)) required-tags))
                                 (filter #(if (:in-flight opts) (contains? running-ids (:id %)) true))
                                 (filter #(if (:not-in-flight opts) (not (contains? running-ids (:id %))) true))
                                 (sort-by #(or (:key %) (:id %)))
                                 vec)
              color?        (effective-color? opts)]
          (cond
            (or (:json opts) (:edn opts))
            (print-session-data
              (mapv #(session->payload (assoc % :crew (or (:crew %) (defaults/crew-id cfg)))) sessions)
              opts)

            (empty? sessions)
            (println "no sessions found")

            :else
            (print-session-table sessions cfg crew-filter color? running-ids))
          0)))))

(defn- print-help! []
  (println (cli/command-help (cli/get-command "sessions")))
  0)

(defn- subcommand-help-text [usage description]
  (let [options (-> (tools-cli/parse-opts [] option-spec) :summary str/trim-newline)]
    (str/join "\n" [usage "" description "" "Options:" options])))

(defn- print-subcommand-help! [usage description]
  (println (subcommand-help-text usage description))
  0)

(def ^:private set-help    ["Usage: isaac sessions set <id>.<path> <value>" "Set a value on a session field."])
(def ^:private unset-help  ["Usage: isaac sessions unset <id>.<path>" "Clear a value on a session field."])
(def ^:private show-help   ["Usage: isaac sessions show <id>" "Show full detail for one session."])
(def ^:private delete-help ["Usage: isaac sessions delete <id>" "Delete a session."])
(def ^:private rename-help  ["Usage: isaac sessions rename <old-id> <new-id>" "Rename a session key, preserving transcript and metadata."])
(def ^:private migrate-help ["Usage: isaac sessions migrate [session-id]"
                             "Convert leftover jsonl sessions into sessions/<id>/current.ednl. No id migrates every leftover session."])
(def ^:private repair-help ["Usage: isaac sessions repair-index" "Rebuild the sessions index from disk."])
(def ^:private cancel-help ["Usage: isaac sessions cancel <id>"
                            "Stamp :cancelled on the session's in-progress turn marker. Fire-and-forget."])

(defn- run-list [opts list-args]
  (let [{:keys [options errors]} (parse-option-map list-args)]
    (cond
      (:help options)
      (print-help!)

      (seq errors)
      (do
        (doseq [error errors] (println error))
        1)

      :else
      (run (merge (dissoc opts :_raw-args) options)))))

(defn run-fn [{:keys [_raw-args] :as opts}]
  (let [raw-args (or _raw-args [])
        subcmd   (first raw-args)]
    (cond
      (= "show" subcmd)
      (if (help-requested? (rest raw-args))
        (apply print-subcommand-help! show-help)
        (let [{:keys [options errors]} (parse-option-map (drop 2 raw-args))]
          (if (seq errors)
            (do
              (doseq [error errors] (println error))
              1)
            (run-show (merge (dissoc opts :_raw-args) options) (second raw-args)))))

      (= "delete" subcmd)
      (if (help-requested? (rest raw-args))
        (apply print-subcommand-help! delete-help)
        (run-delete opts (second raw-args)))

      (= "rename" subcmd)
      (if (help-requested? (rest raw-args))
        (apply print-subcommand-help! rename-help)
        (run-rename opts (second raw-args) (nth raw-args 2 nil)))

      (= "migrate" subcmd)
      (if (help-requested? (rest raw-args))
        (apply print-subcommand-help! migrate-help)
        (run-migrate opts (second raw-args)))

      (= "repair-index" subcmd)
      (if (help-requested? (rest raw-args))
        (apply print-subcommand-help! repair-help)
        (let [{:keys [root]} (install-cli! opts)]
          (println (str "indexed " (count (store-common/repair-index! (fs/instance) root)) " sessions"))
          0))

      (= "set" subcmd)
      (if (help-requested? (rest raw-args))
        (apply print-subcommand-help! set-help)
        (run-mutation opts :set (second raw-args) (some->> (drop 2 raw-args) seq (str/join " "))))

      (= "unset" subcmd)
      (if (help-requested? (rest raw-args))
        (apply print-subcommand-help! unset-help)
        (run-mutation opts :unset (second raw-args) nil))

      (= "list" subcmd)
      (run-list opts (rest raw-args))

      (= "cancel" subcmd)
      (if (help-requested? (rest raw-args))
        (apply print-subcommand-help! cancel-help)
        (run-cancel opts (second raw-args)))

      (= "unblock" subcmd)
      (if (help-requested? (rest raw-args))
        (apply print-subcommand-help! unblock-help)
        (run-unblock opts (second raw-args)))

      (and subcmd (not (str/starts-with? subcmd "-")))
      (do
        (binding [*out* *err*]
          (println (str "Unknown sessions subcommand: " subcmd)))
        1)

      :else
      (let [{:keys [options errors]} (parse-option-map raw-args)]
        (cond
          (seq errors)
          (do
            (doseq [error errors] (println error))
            1)

          :else
          (print-help!))))))

;; endregion ^^^^^ Command ^^^^^

;; ----- :isaac/cli berth implementation -----

(defmethod cli-api/run :sessions [_id opts]
  (run-fn opts))

(defmethod cli-api/option-spec :sessions [_id]
  option-spec)

(defmethod cli-api/subcommands :sessions [_id]
  [{:name "list"   :summary "List stored sessions"}
   {:name "show"   :summary "Show one session"}
   {:name "set"    :summary "Set a mutable field: sessions set <id>.<path> <value>"}
   {:name "unset"  :summary "Clear a mutable field: sessions unset <id>.<path>"}
   {:name "rename"  :summary "Rename a session key: sessions rename <old-id> <new-id>"}
   {:name "delete"  :summary "Delete a session"}
   {:name "migrate" :summary "Convert leftover jsonl sessions to current.ednl directories"}
   {:name "repair-index" :summary "Rebuild the sessions index from disk"}
   {:name "cancel"  :summary "Cancel an in-progress turn: sessions cancel <id>"}
   {:name "unblock" :summary "Let a blocked session take turns again: sessions unblock <id>"}])

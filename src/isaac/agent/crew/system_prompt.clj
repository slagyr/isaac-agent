(ns isaac.agent.crew.system-prompt
  (:require
    [clojure.string :as str]
    [clojure.tools.cli :as cli]
    [isaac.agent.config.resolve :as resolve]
    [isaac.agent.drive.request :as request]
    [isaac.agent.drive.tools-config :as tools]
    [isaac.agent.llm.prompt.system :as system]
    [isaac.agent.session.context :as context]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.tool.builtin :as builtin]
    [isaac.foundation.cli.host :as host]
    [isaac.foundation.config.cli.common :as config-cli]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.config.root :as root]
    [isaac.foundation.fs :as fs]))

(defn preview
  "Compose an ordinary chat prefix without opening a turn or initializing a session."
  [cfg root crew session]
  (let [member (resolve/resolve-crew cfg crew)
        cwd    (or (:cwd session) (when-not session (:cwd member)) (context/default-cwd root crew))
        charge {:config cfg :crew crew :crew-members (:crew cfg) :module-index (:module-index cfg)
                :session-key (:id session) :cwd cwd}
        {:keys [sections allowed-tools]} (request/prompt-inputs charge root session)]
    (system/compose {:crew crew :session-name (:id session) :nonce "<redacted>"
                     :soul (resolve/resolve-soul member crew {:root root})
                     :sections sections
                     :tools (tools/active-tools nil allowed-tools (:module-index cfg))})))

(defn- config-source [root base field]
  (let [path (str "config/" base "/" field ".md")]
    (if (fs/file? (fs/instance) (str root "/" path))
      path
      (str/replace (str base "/" field) "/" "."))))

(defn- soul-source [cfg root crew]
  (let [base (str "crew/" crew)
        compact (str "config/" base ".md")
        workspace (loader/resolve-workspace crew {:root root})]
    (cond
      (fs/file? (fs/instance) (str root "/" compact)) compact
      (get-in cfg [:crew crew :soul]) (config-source root base "soul")
      (get-in cfg [:defaults :crew :soul]) (config-source root "defaults/crew" "soul")
      (and workspace (fs/file? (fs/instance) (str workspace "/SOUL.md"))) (str workspace "/SOUL.md")
      :else "isaac.agent (default)")))

(defn- source [cfg root {:keys [id origin]}]
  (let [{:keys [kind crew module resource]} origin
        field (str "system-prompt/" (name id))]
    (case kind
      :module (str (name module) (when resource (str " " resource)))
      :defaults (config-source root "defaults/crew" field)
      :crew (if (= :soul id)
              (soul-source cfg root crew)
              (config-source root (str "crew/" crew) field))
      (name kind))))

(defn- inspect! [cfg root crew session sections?]
  (host/ensure-runtime! {:install! builtin/register-all!})
  (let [sections (preview cfg root crew session)
        output (if sections?
                 (str/join "\n" (for [section sections]
                                  (format "%-24s %s" (name (:id section)) (source cfg root section))))
                 (system/render sections))]
    (println (if (seq (:nonce session))
               (str/replace output (:nonce session) "<redacted>")
               output))
    0))

(defn- error! [message]
  (binding [*out* *err*] (println message))
  1)

(defn- run-preview [opts crew {:keys [session sections]}]
  (let [root (root/default-root opts)
        cfg  (loader/normalize-config (:config (config-cli/printable-config (assoc opts :root root) false)))]
    (if-not (contains? (:crew cfg) crew)
      (error! (str "crew not found: " crew))
      (let [entry (when session
                    (store/get-session (or (store/registered-store)
                                           (store/create root (get-in cfg [:sessions :store] :ednl-dir)))
                                       session))]
        (cond
          (and session (nil? entry)) (error! (str "session not found: " session))
          (and entry (not= crew (:crew entry))) (error! (str "session " session " does not belong to " crew))
          :else (inspect! cfg root crew entry sections))))))

(def ^:private options-spec
  [[nil "--session SESSION" "Use the current context of an existing session"]
   [nil "--sections" "List section names and sources in prompt order without their text"]
   ["-h" "--help" "Show help"]])

(defn run [opts args]
  (let [{:keys [options arguments errors summary]} (cli/parse-opts args options-spec)
        usage "Usage: isaac crew system-prompt <crew> [--session SESSION] [--sections]"]
    (cond
      (:help options) (do (println usage)
                          (println "Preview the current system prompt for an ordinary chat.")
                          (println summary)
                          0)
      (or (seq errors) (not= 1 (count arguments)) (str/blank? (first arguments)))
      (error! (str/join "\n" (concat errors [usage])))
      :else (run-preview opts (first arguments) options))))

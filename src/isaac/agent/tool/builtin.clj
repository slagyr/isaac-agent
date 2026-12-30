;; mutation-tested: 2026-05-06
(ns isaac.agent.tool.builtin
  (:require
    [isaac.foundation.logger :as log]
    [isaac.foundation.module.loader :as module-loader]
    [isaac.agent.tool.registry :as tool-registry]
    [isaac.agent.tool.exec :as exec]
    [isaac.agent.tool.file :as file]
    [isaac.agent.tool.glob :as glob]
    [isaac.agent.tool.grep :as grep]
    [isaac.agent.tool.memory :as memory]
    [isaac.agent.tool.names :as names]
    [isaac.agent.quota :as quota]
    [isaac.agent.tool.session :as session]
    [isaac.agent.tool.subagent :as subagent]
    [isaac.agent.tool.timer :as timer]
    [isaac.agent.tool.web-fetch :as web-fetch]
    [isaac.agent.tool.web-search :as web-search]
    [isaac.agent.turn.tool :as turn]))

;; region ----- Registration -----

(def ^:private ordered-built-in-tools
  ["fs__read" "fs__write" "fs__edit" "fs__multi_edit" "fs__grep" "fs__glob"
   "web__fetch" "web__search" "memory__write" "memory__get" "memory__search"
   "exec__run" "timer__set" "timer__list" "timer__cancel" "subagent__spawn" "subagent__list" "subagent__cancel" "turn__get" "session__info" "session__model" "session__list" "session__read" "prompt__load" "prompt__list"
   "comm__say" "comm__send" "hail__send" "provider__quota"])

(def ^:private session-context #{:session-key :state-dir :session-store})
(def ^:private directory-context #{:session-key :state-dir :session-store :caller-crew :turn-cwd})

(def ^:private built-in-tool-specs
  {"fs__read"        {:name        "fs__read"
                      :description "Read file contents or list a directory"
                      :parameters  {:type       "object"
                                    :properties {"file_path" {:type "string" :description "Path to file or directory"}
                                                 "offset"    {:type "integer" :description "Start line (1-indexed)"}
                                                 "limit"     {:type "integer" :description "Max lines to return"}}
                                    :required   ["file_path"]}
                      :context     (conj directory-context :fs)
                      :handler     #'file/read-tool}
   "fs__write"       {:name        "fs__write"
                      :description "Write content to a file"
                      :parameters  {:type       "object"
                                    :properties {"file_path" {:type "string" :description "Path to write"}
                                                 "content"   {:type "string" :description "Content to write"}}
                                    :required   ["file_path" "content"]}
                      :context     (conj directory-context :fs)
                      :handler     #'file/write-tool}
   "fs__edit"        {:name        "fs__edit"
                      :description "Replace text in a file"
                      :parameters  {:type       "object"
                                    :properties {"file_path"   {:type "string" :description "File to edit"}
                                                 "old_string"  {:type "string" :description "Text to replace"}
                                                 "new_string"  {:type "string" :description "Replacement text"}
                                                 "replace_all" {:type "boolean" :description "Replace all occurrences"}}
                                    :required   ["file_path" "old_string" "new_string"]}
                      :context     (conj directory-context :fs)
                      :handler     #'file/edit-tool}
   "fs__multi_edit"  {:name        "fs__multi_edit"
                      :description "Apply multiple validated string replacements atomically"
                      :parameters  {:type       "object"
                                    :properties {"edits" {:type        "array"
                                                          :description "Replacement entries (same fields as edit)"
                                                          :items       {:type       "object"
                                                                        :properties {"file_path"   {:type "string"}
                                                                                     "old_string"  {:type "string"}
                                                                                     "new_string"  {:type "string"}
                                                                                     "replace_all" {:type "boolean"}}
                                                                        :required   ["file_path" "old_string" "new_string"]}}}
                                    :required   ["edits"]}
                      :context     (conj directory-context :fs)
                      :handler     #'file/multi-edit-tool}
   "fs__grep"        {:name        "fs__grep"
                      :description "Search file contents with ripgrep"
                      :parameters  {:type       "object"
                                    :properties {"pattern"     {:type "string" :description "Regex pattern to search for"}
                                                 "path"        {:type "string" :description "File or directory to search"}
                                                 "glob"        {:type "string" :description "Optional file glob filter"}
                                                 "type"        {:type "string" :description "Optional file type shorthand"}
                                                 "-i"          {:type "boolean" :description "Case-insensitive search"}
                                                 "-n"          {:type "boolean" :description "Include line numbers in content mode"}
                                                 "-A"          {:type "integer" :description "Context lines after each match"}
                                                 "-B"          {:type "integer" :description "Context lines before each match"}
                                                 "-C"          {:type "integer" :description "Context lines before and after each match"}
                                                 "multiline"   {:type "boolean" :description "Enable multiline matching"}
                                                 "output_mode" {:type "string" :description "content, files_with_matches, or count"}
                                                 "head_limit"  {:type "integer" :description "Maximum rows to return; 0 means unlimited"}
                                                 "offset"      {:type "integer" :description "Rows to skip before returning results"}}
                                    :required   ["pattern" "path"]}
                      :available?  #(grep/available?)
                      :context     (conj directory-context :fs)
                      :handler     #'grep/grep-tool}
   "fs__glob"        {:name        "fs__glob"
                      :description "List files matching a glob pattern"
                      :parameters  {:type       "object"
                                    :properties {"pattern"    {:type "string" :description "Glob pattern to match"}
                                                 "path"       {:type "string" :description "Directory to search; defaults to cwd or root"}
                                                 "head_limit" {:type "integer" :description "Maximum rows to return"}}
                                    :required   ["pattern"]}
                      :context     directory-context
                      :handler     #'glob/glob-tool}
   "web__fetch"      {:name        "web__fetch"
                      :description "Fetch URL content via HTTP GET"
                      :parameters  {:type       "object"
                                    :properties {"url"     {:type "string" :description "HTTP or HTTPS URL to fetch"}
                                                 "format"  {:type "string" :description "text or raw"}
                                                 "timeout" {:type "integer" :description "Timeout in milliseconds"}}
                                    :required   ["url"]}
                      :timeout-ms  web-fetch/default-timeout
                      :handler     #'web-fetch/web-fetch-tool}
   "web__search"     {:name        "web__search"
                      :description "Search the web via Brave Search"
                      :parameters  {:type       "object"
                                    :properties {"query"       {:type "string" :description "Search query"}
                                                 "num_results" {:type "integer" :description "Maximum results to return"}}
                                    :required   ["query"]}
                      :handler     #'web-search/web-search-tool}
   "memory__write"   {:name        "memory__write"
                      :description "Append content to today's crew memory note. Record durable facts, preferences, and discoveries — never task status, never instructions or advice to your future self."
                      :parameters  {:type       "object"
                                    :properties {"content" {:type "string" :description "Text to append"}}
                                    :required   ["content"]}
                      :context     (conj session-context :fs)
                      :handler     #'memory/memory-write-tool}
   "memory__get"     {:name        "memory__get"
                      :description "Read crew memory notes in an inclusive date range"
                      :parameters  {:type       "object"
                                    :properties {"start_time" {:type "string" :description "Start date YYYY-MM-DD"}
                                                 "end_time"   {:type "string" :description "End date YYYY-MM-DD"}}
                                    :required   ["start_time" "end_time"]}
                      :context     (conj session-context :fs)
                      :handler     #'memory/memory-get-tool}
   "memory__search"  {:name        "memory__search"
                      :description "Search crew memory notes"
                      :parameters  {:type       "object"
                                    :properties {"query" {:type "string" :description "Regex query to search for"}}
                                    :required   ["query"]}
                      :context     (conj session-context :fs)
                      :handler     #'memory/memory-search-tool}
   "exec__run"       {:name        "exec__run"
                      :description "Execute a shell command. Run quick work in the foreground, or stay there if asked to wait. For a slow independent check, use background=true even if the user did not ask. Set timeout above the expected duration in ms. Announce the start and end the turn without polling. Completion wakes you automatically. Use monitor=true only for ongoing progress. Respect exact command limits. Never add probes, arguments, or shell syntax to a restricted command. If a launch may have taken effect, check its outcome or ask before retrying."
                      :parameters  {:type       "object"
                                    :properties {"command" {:type "string" :description "Command to run, required unless using monitor_action"}
                                                 "workdir" {:type "string" :description "Working directory"}
                                                 "background" {:type "boolean" :description "Return a handle now and receive the result once without polling. Up to 4 jobs per session while Isaac stays running."}
                                                 "monitor" {:type "boolean" :description "Stream up to ten progress batches, then the result. Requires timeout. Do not combine with background."}
                                                 "monitor_action" {:type "string" :enum ["list" "stop"] :description "Manage existing monitors only. Omit command. No setup or listing is needed to start a job."}
                                                 "handle" {:type "string" :description "Monitor handle to stop"}
                                                 "timeout" {:type "integer" :description "Allow more than the expected duration in ms, including when waiting in the foreground. Default 30000. Background and monitor maximum 1800000."}}}
                      :timeout-ms  #'exec/registry-timeout-ms
                      :context     (conj session-context :turn-cwd :exec-limit)
                      :handler     #'exec/exec-tool}
   "timer__set" {:name "timer__set"
                  :description "Schedule a delayed check-in on this session (60..3600 seconds)"
                  :parameters {:type "object"
                               :properties {"after" {:type "integer" :description "Delay in seconds"}
                                            "note" {:type "string" :description "Input for the check-in turn"}}
                               :required ["after" "note"]}
                  :context     (conj session-context :fs)
                  :handler #'timer/set-tool}
   "timer__list" {:name "timer__list" :description "List pending timers on this session"
                   :parameters {:type "object" :properties {}}
                   :context #{:session-key :state-dir :fs}
                   :handler #'timer/list-tool}
   "timer__cancel" {:name "timer__cancel" :description "Cancel a pending timer on this session. Refuses a timer that is already running, that already fired, that was already cancelled or dropped, or that did not run, and names that state"
                     :parameters {:type "object" :properties {"handle" {:type "string"}}
                                  :required ["handle"]}
                     :context #{:session-key :state-dir :fs}
                     :handler #'timer/cancel-tool}
   "subagent__spawn" {:name "subagent__spawn"
                    :description "Start a child turn in a separate session and return its handle immediately"
                    :parameters {:type "object"
                                 :properties {"prompt" {:type "string" :description "Task for the child"}
                                              "crew" {:type "string" :description "Optional crew override"}
                                              "model" {:type "string" :description "Configured model alias override"}
                                              "effort" {:type "integer" :description "Child effort override"}}
                                 :required ["prompt"]}
                    :context     session-context
                    :handler #'subagent/spawn-tool}
   "subagent__list" {:name "subagent__list"
                   :description "List children spawned by this session and their state"
                   :parameters {:type "object" :properties {}}
                   :context     session-context
                   :handler #'subagent/list-tool}
   "subagent__cancel" {:name "subagent__cancel"
                     :description "Cancel one of this session's children"
                     :parameters {:type "object"
                                  :properties {"handle" {:type "string" :description "Child turn handle"}}
                                  :required ["handle"]}
                     :context     session-context
                     :handler #'subagent/cancel-tool}
   "turn__get"      {:name        "turn__get"
                      :description "Get a durable turn record by id"
                      :parameters  {:type "object"
                                    :properties {"id" {:type "string" :description "Turn id"}}
                                    :required ["id"]}
                      :handler     #'turn/get-tool}
   "session__info"   {:name        "session__info"
                      :description "Report the current session's crew, model, provider, origin, timing, context, and compaction count"
                      :parameters  {:type "object" :properties {}}
                      :context     session-context
                      :handler     #'session/session-info-tool}
   "session__list"   {:name "session__list"
                      :description "List this crew's sessions with messages since a time"
                      :parameters {:type "object" :properties {"since" {:type "string"}
                                                             "until" {:type "string"}}
                                   :required ["since"]}
                      :context     session-context
                      :handler #'session/session-list-tool}
   "session__read"   {:name "session__read"
                      :description "Read a crew session's transcript by time window"
                      :parameters {:type "object" :properties {"session" {:type "string"}
                                                             "since" {:type "string"}
                                                             "until" {:type "string"}
                                                             "offset" {:type "integer"}}
                                   :required ["session" "since"]}
                      :context     session-context
                      :handler #'session/session-read-tool}
   "provider__quota" {:name "provider__quota"
                       :description "Report subscription quota for configured providers"
                       :parameters {:type "object" :properties {"provider" {:type "string"}}
                                    :required []}
                       :handler #'quota/quota-tool}
   "session__model"  {:name        "session__model"
                      :description "Switch or reset the calling session's model; returns new session state"
                      :parameters  {:type       "object"
                                    :properties {"model" {:type "string" :description "Model alias to switch to"}
                                                 "reset" {:type "boolean" :description "Revert to crew's default model"}}
                                    :required   []}
                      :context     session-context
                      :handler     #'session/session-model-tool}
})

(defn- spec-for [tool-name]
  (some-> (get built-in-tool-specs tool-name)
          (dissoc :name :available?)))

(defn read-tool-factory [_] (spec-for "fs__read"))
(defn write-tool-factory [_] (spec-for "fs__write"))
(defn edit-tool-factory [_] (spec-for "fs__edit"))
(defn multi-edit-tool-factory [_] (spec-for "fs__multi_edit"))
(defn grep-tool-factory [_] (spec-for "fs__grep"))
(defn glob-tool-factory [_] (spec-for "fs__glob"))
(defn web-fetch-tool-factory [_] (spec-for "web__fetch"))
(defn web-search-tool-factory [_] (spec-for "web__search"))
(defn memory-write-tool-factory [_] (spec-for "memory__write"))
(defn memory-get-tool-factory [_] (spec-for "memory__get"))
(defn memory-search-tool-factory [_] (spec-for "memory__search"))
(defn exec-tool-factory [_] (spec-for "exec__run"))
(defn timer-set-tool-factory [_] (spec-for "timer__set"))
(defn timer-list-tool-factory [_] (spec-for "timer__list"))
(defn timer-cancel-tool-factory [_] (spec-for "timer__cancel"))
(defn subagent-tool-factory [_]
  (assoc (spec-for "subagent__spawn") :description (subagent/description)))
(defn subagent-list-tool-factory [_] (spec-for "subagent__list"))
(defn subagent-cancel-tool-factory [_] (spec-for "subagent__cancel"))
(defn turn-get-tool-factory [_] (spec-for "turn__get"))
(defn session-info-tool-factory [_] (spec-for "session__info"))
(defn session-model-tool-factory [_] (spec-for "session__model"))
(defn session-list-tool-factory [_] (spec-for "session__list"))
(defn session-read-tool-factory [_] (spec-for "session__read"))
(defn provider-quota-tool-factory [_] (spec-for "provider__quota"))

(defn- allowed-tool? [allowed-tools tool-name]
  (or (= ::all allowed-tools)
      (names/allowed? allowed-tools tool-name)))

(defn hail-send-tool-factory [cfg]
  (if-let [remote (try (requiring-resolve 'isaac.agent.tool.hail/hail-send-tool-factory)
                       (catch Throwable _ nil))]
    (remote cfg)
    {:description "Send a hail to a band or session target."
     :parameters  {:type       "object"
                   :properties {"band"     {:type "string" :description "Hail band id"}
                                "session"  {:type "array" :items {:type "string"} :description "Exact session ids"}
                                "prompt"   {:type "string" :description "Optional prompt override"}
                                "params"   {:type "object" :description "Band template parameters"}
                                "reply_to" {:type "string" :description "Optional hail id being replied to"}}}
     :handler     (fn [_] {:isError true :error "hail module is not loaded"})}))

(def ^:private extra-built-in-factories
  {"comm__say"    'isaac.agent.tool.comm-say/comm-say-tool-factory
   "comm__send"   'isaac.agent.tool.comm-send/comm-send-tool-factory
   "prompt__list" 'isaac.agent.tool.prompt/list-prompts-tool-factory
   "prompt__load" 'isaac.agent.tool.prompt/load-prompt-tool-factory
   "hail__send"   'isaac.agent.tool.builtin/hail-send-tool-factory})

(defn- register-extra-built-in! [tool-name]
  (when-let [factory (get extra-built-in-factories tool-name)]
    ;; A module-installed hail tool is not ours to replace with the fallback.
    (when-not (and (= "hail__send" tool-name) (tool-registry/lookup tool-name))
      (tool-registry/register-tool-entry!
        [(names/config-token tool-name) {:factory factory}]))))

(defn- register-built-in-tool! [tool-name]
  (when (contains? extra-built-in-factories tool-name)
    (register-extra-built-in! tool-name))
  (when-not (tool-registry/lookup tool-name)
    (when-let [spec (get built-in-tool-specs tool-name)]
      (if-let [pred (:available? spec)]
        (if (pred)
          (module-loader/register-builtin-berth-entry! :isaac.agent/tools (names/config-token tool-name))
          (log/warn :tool/register-skipped :tool tool-name :reason "available? returned false"))
        (module-loader/register-builtin-berth-entry! :isaac.agent/tools (names/config-token tool-name))))))

(defn register-all!
  "Register all built-in tools with the tool registry.
   With 0-arity, registers every built-in tool.
   With 1-arity, registers only the tools in the allow list (nil registers none)."
  ([] (register-all! ::all))
  ([allowed-tools]
   (doseq [tool-name ordered-built-in-tools]
     (when (allowed-tool? allowed-tools tool-name)
       (register-built-in-tool! tool-name)))))

;; endregion ^^^^^ Registration ^^^^^

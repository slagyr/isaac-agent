(ns isaac.agent.config.checks
  (:require
    [clojure.string :as str]
    [clojure.java.io :as io]
    [c3kit.apron.schema :as cs]
    [isaac.agent.comm.registry :as comm-registry]
    [isaac.agent.config.defaults :as defaults]
    [isaac.foundation.config.schema-base :as schema-base]
    [isaac.foundation.config.schema-compose :as schema-compose]
    [isaac.foundation.config.root :as root]
    [isaac.foundation.config.validation :as validation]
    [isaac.agent.session.context-mode :as context-mode]
    [isaac.agent.session.session-observer :as session-observer]
    [isaac.agent.llm.auth.device-code :as device-code]
    [isaac.agent.resource-pool :as pool]
    [isaac.agent.spelling :as spelling]
    [isaac.agent.system-sections :as system-sections]
    [isaac.agent.tool.fs-bounds :as fs-bounds]
    [isaac.agent.tool.names :as names]))

(defn- ->id [value]
  (schema-base/->id value))

(def ^:private manifest-schema-kinds
  [:isaac.agent/comm :isaac.agent/provider-template :isaac.agent/slash-commands :isaac.agent/tools :isaac.agent/resource-pool-types])

(defn- verify-manifest-schema-fragment [module-id field-schema]
  (try
    (cs/verify-schema-lexes field-schema)
    []
    (catch Throwable t
      [{:key   (str "modules." (->id module-id))
        :value (if-let [ref (or (:ref (ex-data t))
                                (:lex (ex-data t)))]
                 (str "unregistered ref " ref)
                 (.getMessage t))}])))

(defn- manifest-ref-errors [module-index]
  (mapcat (fn [[module-id entry]]
            (mapcat (fn [kind]
                      (mapcat (fn [[_ extension]]
                                (when-let [field-schema (or (:extra-schema extension)
                                                             (:send-schema extension)
                                                             (:schema extension))]
                                  (verify-manifest-schema-fragment module-id field-schema)))
                              (get-in entry [:manifest kind])))
                    manifest-schema-kinds))
          module-index))

(defn- comm-reserved-schema-errors [module-index]
  (mapcat (fn [[module-id entry]]
            (keep (fn [[extension-id extension]]
                    (when (or (contains? (:extra-schema extension) :type)
                              (contains? (:send-schema extension) :type))
                      {:key   (str "modules." (->id module-id))
                       :value (str ":type is the slot discriminator, not a field"
                                   " (comm " (name extension-id) ")")}))
                  (get-in entry [:manifest :isaac.agent/comm])))
          module-index))

(defn check-resolved-providers
  [{:keys [config raw-providers effective-schema]}]
  (let [resolve-provider (requiring-resolve 'isaac.agent.config.resolve/resolve-provider)
        provider-schema  (schema-compose/provider-entity-schema effective-schema)]
    {:errors (vec
               (mapcat (fn [[provider-id provider-cfg]]
                         (when (or (:type provider-cfg) (:from provider-cfg))
                           (when-let [resolved (resolve-provider config provider-id)]
                             (validation/annotation-errors* nil ["providers" (->id provider-id)] provider-schema resolved resolved nil))))
                       raw-providers))
     :warnings []}))

(defn check-oauth-descriptors
  "An OpenAI-style oauth-device provider has to say how to log in. Without it
   the turns work only until the stored token is due for a refresh."
  [{:keys [config raw-providers]}]
  (let [resolve-provider (requiring-resolve 'isaac.agent.config.resolve/resolve-provider)]
    {:errors (vec
               (for [[provider-id raw] raw-providers
                     :let [id       (->id provider-id)
                           provider (or (resolve-provider config provider-id) raw)]
                     :when (and (= "oauth-device" (:auth provider))
                                (contains? #{"responses" "chat-completions"} (some-> (:api provider) ->id))
                                (nil? (device-code/configured-descriptor id provider)))]
                 {:key   (str "providers." id ".oauth")
                  :value "is required with :auth \"oauth-device\": give an :oauth descriptor, or :type chatgpt or grok"}))
     :warnings []}))

(defn check-manifest-refs
  [{:keys [module-index]}]
  {:errors (vec (manifest-ref-errors module-index))
   :warnings []})

(defn- prompt-errors [prefix settings]
  (let [prompt (:system-prompt settings)]
    (when (map? prompt)
      (for [[id text] prompt
            :let [problem (cond
                            (not (simple-keyword? id)) "expected an unqualified section name"
                            (system-sections/protected-ids id) "protected system section"
                            (not (string? text)) "expected a string")]
            :when problem]
        {:key (str prefix ".system-prompt." (if (keyword? id) (subs (str id) 1) id))
         :value problem}))))

(defn- section-names [settings]
  (let [entries (:system-prompt settings)]
    (when (map? entries)
      (for [[id text] entries
            :when (and (simple-keyword? id) (string? text) (not (system-sections/protected-ids id)))]
        (name id)))))

(defn- suggest-sections [prefix candidates known]
  (for [candidate (sort candidates)
        :let [suggestion (spelling/suggest candidate known)]
        :when suggestion]
    {:key (str prefix ".system-prompt." candidate)
     :suggestion suggestion
     :value (str "Did you mean \"" suggestion "\"? Both names are valid sections.")}))

(defn prompt-suggestions
  "Advisory only. Foundation calls this exclusively from config validate."
  [{:keys [config]}]
  (let [registered (system-sections/customizable-names (:module-index config))
        defaults (section-names (get-in config [:defaults :crew]))
        inherited (into registered defaults)]
    (into (vec (suggest-sections "defaults.crew" defaults registered))
          (mapcat (fn [[id settings]]
                    (suggest-sections (str "crew." (name id)) (section-names settings) inherited)))
          (sort-by (comp str key) (when (map? (:crew config)) (:crew config))))))

(defn check-system-sections [{:keys [module-index config]}]
  {:errors (vec (concat (system-sections/name-errors module-index)
                        (prompt-errors "defaults.crew" (get-in config [:defaults :crew]))
                        (mapcat (fn [[crew settings]] (prompt-errors (str "crew." (name crew)) settings))
                                (:crew config))))
   :warnings []})

(defn check-comm-reserved-schema
  [{:keys [module-index]}]
  {:errors (vec (comm-reserved-schema-errors module-index))
   :warnings []})

(defn- contributed-comm-types [module-index]
  (->> module-index
       vals
       (mapcat #(keys (get-in % [:manifest :isaac.agent/comm])))
       (map ->id)
       set))

(defn check-default-frequencies
  [{:keys [config result]}]
  (let [frequencies (or (get-in result [:root :defaults :frequencies])
                        (get-in config [:defaults :frequencies]))]
    {:errors (vec (for [key (keys frequencies)
                        :when (not (contains? @(requiring-resolve 'isaac.agent.frequencies/frequencies-keys) key))]
                    {:key (str "defaults.frequencies." (name key))
                     :value (str "unknown frequency " key)}))
     :warnings []}))

(defn check-approval-notify-comm [{:keys [config]}]
  (let [comm (get-in config [:approvals :notify :comm])]
    {:errors (if (and (some? comm)
                      (not (and (or (keyword? comm) (string? comm))
                                (some #(= (->id comm) (->id %)) (keys (:comms config))))))
               [{:key "approvals.notify.comm" :value "references undefined comm slot"}]
               [])
     :warnings []}))

(defn check-comm-types
  [{:keys [config module-index]}]
  (let [known (into (contributed-comm-types module-index)
                    (comm-registry/registered-names))]
    {:errors   (vec
                 (keep (fn [[slot slice]]
                         (when-let [comm-type (some-> (:type slice) ->id)]
                           (when-not (contains? known comm-type)
                             {:key   (str "comms." (->id slot))
                              :path  (str "comms." (->id slot))
                              :value (str "unknown :type " (pr-str comm-type))})))
                       (:comms config)))
     :warnings []}))

(defn- broad-directory-warning [crew-id directory {:keys [root]}]
  (when (string? directory)
    (let [user-home (root/user-home)]
      (cond
        (and user-home (= directory user-home))
        {:key   (str "crew." crew-id ".tools.directories")
         :value (str "grants the entire user home (" user-home ") — use :cwd for the session workspace")}

        (and root (fs-bounds/path-inside? root directory))
        {:key   (str "crew." crew-id ".tools.directories")
         :value (str "includes the Isaac state directory (" root ") — use :cwd for the session workspace")}

        (and user-home (fs-bounds/path-inside? directory user-home)
             (not= (fs-bounds/canonical-path user-home)
                   (fs-bounds/canonical-path directory)))
        {:key   (str "crew." crew-id ".tools.directories")
         :value (str "grants a parent of the user home (" directory ") — use :cwd for the session workspace")}))))

(defn known-crew-ids
  "Crew member ids known to this config. Contributed to foundation's
   :isaac.config/validation-ref berth as :crew-exists?'s :known fn — foundation
   names no other module's concept (isaac-h2oo)."
  [config]
  (->> (keys (:crew config)) (keep ->id) distinct sort vec))

(defn known-model-ids+aliases
  "Model ids plus each registered model's provider :model string. Contributed
   to foundation's :isaac.config/validation-ref berth as :model-exists?'s
   :known fn (isaac-h2oo)."
  [config]
  (let [models (:models config)]
    (->> (concat (keys models)
                 (map :model (vals models)))
         (keep ->id)
         distinct
         sort
         vec)))

(defn- model-ref-error [path-prefix entity-id model-id]
  {:key       (str path-prefix "." (->id entity-id) ".model")
   :value     "references undefined model"
   :bad-value (->id model-id)})

(defn- undefined-model-errors [path-prefix entities known-ids]
  (keep (fn [[entity-id entity]]
          (when-let [model-id (:model entity)]
            (when-not (contains? known-ids (->id model-id))
              (model-ref-error path-prefix entity-id model-id))))
        entities))

(defn- tag-selection? [selection]
  (and (map? selection) (= #{:tags} (set (keys selection)))
       (vector? (:tags selection)) (every? keyword? (:tags selection))))

(defn- candidate-errors [prefix selection known]
  (cond
    (vector? selection)
    (keep-indexed (fn [idx model-id]
                    (when-not (contains? known (->id model-id))
                      {:key (str prefix ".candidates[" idx "]")
                       :value "references undefined model" :bad-value (->id model-id)}))
                  selection)
    (or (nil? selection) (= :all selection) (tag-selection? selection)) []
    :else [{:key (str prefix ".candidates")
            :value "must be a vector of model ids, {:tags [keyword ...]}, or :all"}]))

(defn- dispatch-model-errors [config known]
  (mapcat (fn [[crew-id {:keys [dispatch]}]]
            (let [prefix (str "crew." (->id crew-id) ".dispatch")]
              (concat (when (and (:dispatcher dispatch) (not (contains? known (->id (:dispatcher dispatch)))))
                        [{:key (str prefix ".dispatcher") :value "references undefined model"
                          :bad-value (->id (:dispatcher dispatch))}])
                      (candidate-errors prefix (:candidates dispatch) known))))
          (:crew config)))

(defn- dispatch-tag-warnings [config]
  (for [[crew-id {:keys [dispatch]}] (:crew config)
        :let [selection (:candidates dispatch)]
        :when (and (tag-selection? selection)
                   (not-any? (fn [model]
                               (some (set (:tags model)) (:tags selection)))
                             (vals (:models config))))]
    {:key (str "crew." (->id crew-id) ".dispatch.candidates")
     :value "no configured model carries any of the requested tags"}))

(defn- router-edges [config alias]
  (let [dispatch (get-in config [:models alias :dispatch])]
    (when dispatch
      (concat (when (:dispatcher dispatch) [(->id (:dispatcher dispatch))])
              ((requiring-resolve 'isaac.agent.bridge.dispatch/resolve-candidates)
               config (:candidates dispatch))))))

(defn- router-cycle [config start]
  (letfn [(walk [alias path]
            (when (get-in config [:models alias :dispatch])
              (if (some #{alias} path)
                (conj (vec (drop-while #(not= alias %) path)) alias)
                (some #(walk % (conj path alias)) (router-edges config alias)))))]
    (walk start [])))

(defn- concrete-end? [config alias visited]
  (cond
    (contains? visited alias) false
    (nil? (get-in config [:models alias :dispatch])) (boolean (get-in config [:models alias :provider]))
    :else (some #(concrete-end? config % (conj visited alias)) (router-edges config alias))))

(defn- concrete-model-errors [config]
  (mapcat (fn [[alias model]]
            (when (and (not (:dispatch model)) (or (:provider model) (:model model)))
              (for [field [:provider :model] :when (nil? (get model field))]
                {:key (str "models." (->id alias) "." (name field))
                 :value "is required"})))
          (:models config)))

(defn- router-errors [config known]
  (mapcat (fn [[alias model]]
            (let [alias (->id alias)
                  dispatch (:dispatch model)
                  prefix (str "models." alias)]
              (when dispatch
                (concat
                  (when (:provider model) [{:key (str prefix ".provider") :value "a router has no provider"}])
                  (when (:model model) [{:key (str prefix ".model") :value "a router has no model"}])
                  (when-not (contains? known (->id (:dispatcher dispatch)))
                    [{:key (str prefix ".dispatch.dispatcher") :value "references undefined model"}])
                  (candidate-errors (str prefix ".dispatch") (:candidates dispatch) known)
                  (when-let [cycle (router-cycle config alias)]
                    [{:key (str prefix ".dispatch")
                      :value (str "router loop: " (str/join " → " cycle))}])
                  (when (and (nil? (router-cycle config alias))
                             (not (concrete-end? config alias #{})))
                    [{:key (str prefix ".dispatch") :value "router chain has no concrete model"}])))))
          (:models config)))

(defn- router-account-warnings [config]
  (for [[alias model] (:models config)
        :let [dispatch (:dispatch model)
              dispatcher (->id (:dispatcher dispatch))
              dispatcher-provider (get-in config [:models dispatcher :provider])
              candidates ((requiring-resolve 'isaac.agent.bridge.dispatch/resolve-candidates)
                          config (:candidates dispatch))]
        :when (and dispatch dispatcher-provider
                   (some (fn [candidate]
                           (let [provider (get-in config [:models candidate :provider])]
                             (and provider (not= provider dispatcher-provider))))
                         candidates))]
    {:key (str "models." (->id alias) ".dispatch")
     :value "dispatcher and candidates use different provider accounts"}))

(defn- system-one-role-errors [config]
  (let [decision-only? (fn [alias] (= :system-one (get-in config [:models (->id alias) :api])))
        indexed-candidates (fn [selection] (map-indexed vector (if (vector? selection) selection [])))]
    (concat
      (for [[crew-id crew] (:crew config)
            :when (decision-only? (:model crew))]
        {:key (str "crew." (->id crew-id) ".model") :value "System One model cannot serve turns"})
      (for [[crew-id crew] (:crew config)
            [index candidate] (indexed-candidates (get-in crew [:dispatch :candidates]))
            :when (decision-only? candidate)]
        {:key (str "crew." (->id crew-id) ".dispatch.candidates[" index "]")
         :value "System One model cannot be a candidate"})
      (for [[alias model] (:models config)
            [index candidate] (indexed-candidates (get-in model [:dispatch :candidates]))
            :when (decision-only? candidate)]
        {:key (str "models." (->id alias) ".dispatch.candidates[" index "]")
         :value "System One model cannot be a candidate"}))))

(defn check-crew-model-aliases
  "Accept a crew (or defaults) model that matches either a registered model id
   or another model's :model provider string. Reject true ghosts."
  [{:keys [config]}]
  (let [known (set (known-model-ids+aliases config))]
    {:errors   (vec (concat
                      (undefined-model-errors "crew" (:crew config) known)
                      (dispatch-model-errors config known)
                      (router-errors config known)
                      (concrete-model-errors config)
                      (system-one-role-errors config)
                      (when-let [defaults-model (defaults/model-id config)]
                        (when-not (contains? known (->id defaults-model))
                          [{:key       "defaults.crew.model"
                            :value     "references undefined model"
                            :bad-value (->id defaults-model)}]))))
     :warnings (vec (concat (router-account-warnings config)
                            (dispatch-tag-warnings config)
                            (for [[crew-id {:keys [dispatch]}] (:crew config) :when dispatch]
                              {:key (str "crew." (->id crew-id) ".dispatch")
                               :value "crew :dispatch is deprecated; migrate to :model :<router>"})))}))

(defn check-crew-broad-directories
  [{:keys [config root]}]
  (let [isaac-root (or (:root config)
                       (some-> root io/file .getParent .getPath))]
    {:errors   []
     :warnings (vec
                 (mapcat (fn [[crew-id {:keys [tools]}]]
                           (let [directories (:directories tools)
                                 tokens      (if (map? directories)
                                               (concat (:allow directories) (:deny directories))
                                               directories)]
                             (if (:acknowledge-broad? directories)
                               []
                               (mapcat (fn [directory]
                                         (when-let [warning (broad-directory-warning (->id crew-id) directory {:root isaac-root})]
                                           [warning]))
                                       (or tokens [])))))
                         (or (:crew config) {})))}))


(defn- policy-path [prefix field]
  (str prefix "." (name field)))

(defn- policy-token-error [path idx token]
  {:key   (str path "[" idx "]")
   :value (str "must be a namespaced keyword (ns/name or ns/*); got " (pr-str token))})

(defn- policy-all-as-item-error [path]
  {:key   path
   :value ":all is the list, not a list item — use :allow :all, never [:all]"})

(defn- check-policy-field [path value]
  (cond
    (nil? value) []
    (= names/POLICY_ALL value) []
    (sequential? value)
    (if (some #(= names/POLICY_ALL %) value)
      [(policy-all-as-item-error path)]
      (vec (keep-indexed
             (fn [idx token]
               (when-not (names/config-token? token)
                 (policy-token-error path idx token)))
             value)))
    :else
    [{:key   path
      :value (str "must be :all or a vector of namespaced keywords; got " (pr-str value))}]))

(defn- check-tools-policies [prefix tools]
  (when (map? tools)
    (concat (check-policy-field (policy-path prefix :allow) (:allow tools))
            (check-policy-field (policy-path prefix :deny) (:deny tools)))))

(defn check-tool-allow-tokens
  "Reject unqualified allow/deny tokens. :all is the list, not a list item.
   Namespaced tokens and ns/* globs need not name a live tool (MCP may be down)."
  [{:keys [config]}]
  {:errors (vec
             (concat
               (check-tools-policies "defaults.crew.tools" (defaults/tools config))
               (mapcat
                 (fn [[crew-id crew]]
                   (check-tools-policies (str "crew." (->id crew-id) ".tools")
                                         (:tools crew)))
                 (or (:crew config) {}))))
   :warnings []})

(defn check-session-berths
  [{:keys [config module-index]}]
  (let [modes (context-mode/known module-index)
        observers (session-observer/known module-index)]
    {:errors (vec (mapcat
                   (fn [[crew-id crew]]
                     (let [path (str "crew." (->id crew-id))
                           mode (or (:context-mode crew) (defaults/context-mode config) :full)
                           required (get-in (context-mode/requirement mode module-index) [:observers])
                           selected (or (:observers crew) (get-in config [:defaults :crew :observers]) [])]
                       (concat
                         (when-not (some #{(name mode)} modes)
                           [{:key (str path ".context-mode")
                             :value (str "references undefined context mode (got \"" (name mode)
                                         "\"); known: " (str/join ", " modes))}])
                         (for [observer selected :when (not (some #{(name observer)} observers))]
                           {:key (str path ".observers")
                            :value (str "references undefined session observer (got \"" (name observer)
                                        "\"); known: " (str/join ", " observers))})
                         (for [observer required :when (not (some #{observer} selected))]
                           {:key (str path ".context-mode")
                            :value (str "context mode :" (name mode) " requires observer " observer
                                        "; crew has " (if (seq selected) (pr-str selected) "none"))}))))
                   (:crew config)))
     :warnings []}))

(defn- cycle-limit-error [prefix entity msg]
  (when (and (map? entity) (contains? entity :cycle-limit))
    {:key (str prefix ".cycle-limit") :value msg}))

(defn check-retired-cycle-limit
  "The retired :cycle-limit key is a hard error. Name :cycle {:limit ...}."
  [{:keys [config result]}]
  (let [msg            "retired — use :cycle {:limit ...}"
        raw-defaults   [(get-in result [:root :defaults :crew]) (defaults/crew-template config)]
        raw-crews      [(get-in result [:root :crew])
                        (get-in result [:raw :crew])
                        (:crew config)]
        default-errors (keep #(cycle-limit-error "defaults.crew" % msg) raw-defaults)
        crew-errors    (mapcat (fn [crews]
                                 (when (map? crews)
                                   (keep (fn [[crew-id crew]]
                                           (cycle-limit-error (str "crew." (->id crew-id)) crew msg))
                                         crews)))
                               raw-crews)]
    {:errors (vec (distinct (concat default-errors crew-errors))) :warnings []}))

(defn check-resource-pools
  "Validate named pool instances against registered and module-contributed types."
  [{:keys [config module-index]}]
  (pool/ensure-builtins!)
  (let [known (into (pool/registered-names)
                    (mapcat #(keys (get-in % [:manifest :isaac.agent/resource-pool-types])))
                    (vals module-index))]
    {:errors (vec
               (mapcat (fn [[pool-name instance]]
                         (let [path (str "resource-pools." (->id pool-name))
                               type (:type instance)]
                           (cond
                             (not (contains? known type))
                             [{:key path :value (str "unknown resource pool type " (pr-str type))}]
                             (and (= :tide type) (not (pool/valid-window? (:window instance))))
                             [{:key (str path ".window") :value "window must be HH:mm-HH:mm"}]
                             :else [])))
                       (:resource-pools config)))
     :warnings []}))

(ns isaac.agent.system-sections
  "Provider-neutral, ordered sections of a turn's cached system prefix."
  (:require
    [clojure.string :as str]
    [isaac.agent.llm.prompt.system :as prompt-system]
    [isaac.agent.session.context :as context]
    [isaac.agent.throwable :as throwable]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.foundation.module.loader :as module-loader]))

(defn register-entry!
  "Berth activation validates the factory; the turn reads the current module index."
  [[_ {:keys [factory]}]]
  (requiring-resolve factory))

(defn- builtins []
  [[:boot-files 100 #(when-let [text (context/read-boot-files (:cwd %) (:fs %))] {:text text})]
   [:rules 200 #(when-let [text (context/read-rules-text (:config %) (:root %) (:cwd %) (:fs %))] {:text text})]
   [:skill-menu 300 #(when-let [disclosure (context/read-skill-disclosure (:config %) (:root %) (:cwd %) (:fs %))]
                       {:text (:menu-text disclosure) :tools (:tool-names disclosure)})]])

(defn- module-entries [module-index]
  (for [[module {:keys [manifest]}] module-index
        [id {:keys [factory order]}] (:isaac.agent/system-sections manifest)]
    {:id id :order (or order 500) :factory factory :module module
     :origin {:kind :module :module module}}))

(defn- entries [module-index]
  (concat (for [[id order f] (builtins)]
            {:id id :order order :factory f :module :isaac.agent :origin {:kind :workspace}})
          (module-entries module-index)))

(defn- invoke-contributor [factory facts]
  (let [result ((if (symbol? factory) (requiring-resolve factory) factory) facts)]
    (when-not (or (nil? result)
                  (and (map? result) (or (nil? (:text result)) (string? (:text result)))))
      (throw (ex-info "System section contributor must return a map with optional text" {})))
    result))

(defn resolve-sections
  "Call each contributor once with crew, session-key, cwd, config, root and fs. Bad contributors are skipped."
  [{:keys [module-index] :as facts}]
  (let [facts (assoc facts :fs (or (:fs facts) (fs/instance)))]
    (->> (entries module-index)
         (sort-by (juxt :order (comp str :id)))
         (keep (fn [{:keys [id factory module origin]}]
                 (let [work (future
                              (try
                                (when (and (not= module :isaac.agent) module-index)
                                  (module-loader/activate! module module-index))
                                {:result (invoke-contributor factory facts)}
                                (catch Throwable e {:error e})))
                       outcome (deref work 500 ::timed-out)]
                   (when (= ::timed-out outcome)
                     (future-cancel work))
                   (if (or (= ::timed-out outcome) (:error outcome))
                     (do (log/warn :system-section/failed
                                   (merge {:section id :module (name module)}
                                          (if (= ::timed-out outcome)
                                            {:error "timeout"}
                                            (throwable/log-fields (:error outcome)))))
                         nil)
                     (when-let [result (:result outcome)]
                       (assoc result :id id :origin origin))))))
         vec)))

(defn name-errors
  "Report collisions on public (unqualified) section names without loading factories."
  [module-index]
  (let [reserved (into prompt-system/reserved-ids (map first) (builtins))]
    (->> (module-entries module-index)
         (group-by (comp name :id))
         (sort-by key)
         (keep (fn [[public-name entries]]
                 (let [owners (cond-> (mapv (comp name :module) entries)
                                (reserved (keyword public-name)) (conj "isaac.agent (built-in)"))]
                   (when (< 1 (count owners))
                     {:key (str "system-sections." public-name)
                      :value (str "Duplicate system section " public-name " declared by "
                                  (str/join ", " (sort owners)))}))))
         vec)))

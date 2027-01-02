(ns isaac.agent.approval.registry
  "Resolve module-owned approval sources and relay their decisions without logging request content."
  (:require
    [c3kit.apron.schema :as schema]
    [isaac.agent.approval.source :as source]
    [isaac.foundation.logger :as log]
    [isaac.foundation.module.berths :as berths]
    [isaac.foundation.module.loader :as module-loader]))

(defn sources
  "Index the current manifest contributions by CLI-facing source id. Factories are called on demand."
  [module-index]
  (let [contributions (into {} (berths/contributions-to-berth module-index :isaac.agent/approval-sources))]
    (into (sorted-map)
          (for [module (module-loader/topological-order module-index)
                [id {:keys [factory]}] (get contributions module)
                :let [source-id (subs (str id) 1)]]
            [source-id {:source source-id :factory factory}]))))

(defn- relay! [{:keys [source factory]} id operation]
  (try
    (operation ((requiring-resolve factory)))
    (catch Throwable _
      ;; A source exception (including its message, data and causes) may contain a proof.
      (log/warn :approval/source-failed (cond-> {:source source} id (assoc :id id)))
      :source-failed)))

(def ^:private request-schema
  {:id      {:type :string :validate some?}
   :summary {:type :string :validate some?}
   :message {:type :string}
   :link    {:type :string}
   :quiet   {:type :boolean}})

(defn- read-requests [approval-source]
  (mapv #(schema/validate! request-schema %) (source/pending approval-source)))

(defn pending-from
  "Realize and validate one source's requests. The caller owns failure handling."
  [{:keys [factory]}]
  (read-requests ((requiring-resolve factory))))

(defn pending
  "List requests from every healthy source. Realize each list inside its own failure boundary."
  [sources]
  (into []
        (mapcat (fn [[source entry]]
                  (let [requests (relay! entry nil read-requests)]
                    (when-not (= :source-failed requests)
                      (map #(assoc % :source source) requests)))))
        sources))

(defn approve!
  "Relay the proof unchanged. Only an explicit :approved result means success."
  [{:keys [source] :as entry} id proof]
  (let [result (relay! entry id #(if (= :approved (source/approve % id proof)) :approved :refused))]
    (case result
      :approved (log/info :approval/approved :source source :id id)
      :refused (log/warn :approval/refused :source source :id id)
      :source-failed nil)
    result))

(defn deny!
  "Relay a denial without a proof."
  [entry id]
  (relay! entry id #(do (source/deny % id) :denied)))

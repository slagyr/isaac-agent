(ns isaac.agent.tool.subagent
  "Spawn a child session and deliver its final turn to its parent."
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [isaac.agent.bridge.cancellation :as cancellation]
    [isaac.agent.config.defaults :as defaults]
    [isaac.agent.drive.observer :as observer]
    [isaac.agent.session.context :as context]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.tool.fs-bounds :as bounds]
    [isaac.agent.turn.queue :as queue]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.logger :as log]))

(defn description []
  (let [aliases (->> (keys (:models (loader/snapshot "subagent model aliases")))
                     (map name) sort (str/join ", "))]
    (str "Start a child turn in a separate session and return its handle immediately. "
         "Configured model aliases: " aliases)))

(defn- deliver! [parent child crew model {:keys [content result request-id cycles for]}]
  (let [submit! (requiring-resolve 'isaac.agent.turn.submit/submit!)
        cycles  (max 1 (or cycles (get-in result [:usage :requests]) 0))
        usage   (:usage result)
        tokens  (+ (or (:prompt-tokens usage) 0) (or (:output-tokens usage) 0))
        stats   (str "crew: " crew " model: " model " cycles: " cycles
                     " tokens: " tokens " session: " child
                     (when (= :cycle-limit (:ended-by result)) " exhausted: true"))]
    ;; This internal report belongs to the child, not the tool call that happened to wake or cancel it.
    (binding [queue/*delegator* nil]
      (submit! {:frequencies {:session [parent] :create :never}
                :origin {:kind :subagent :session child}
                :from {:kind :subagent :id child}
                :for for
                :id (str "subagent-" child "-" request-id)
                :prompt (str (or content (:message result) "") "\n" stats)}))))

(defn- completable? [record]
  (and (or (not= :finished (:state record)) (#{:interrupted :dropped} (:outcome record)))
       (not (and (:resumed-by record)
                 (= :cancelled (:outcome (queue/read-held (:resumed-by record))))))))

(defn- replacement-for? [id session record]
  (and (= id (:observer-turn-id record))
       (= :resume (get-in record [:origin :kind]))
       (= (store/canonical-session-key session)
          (store/canonical-session-key (:session record)))))

(defn- finish-replacement! [id session outcome]
  (when-let [replacement (->> (queue/all-turns)
                              (filter #(and (replacement-for? id session %)
                                            (= :running (:state %))))
                              (sort-by (juxt :created-at :id))
                              last)]
    (queue/transition-turn! (:id replacement) #{:running}
                            {:state :finished :outcome outcome})))

(defn observer-factory []
  (fn [[parent child crew model]]
    (reify observer/TurnObserver
      (on-turn-started [_ _]
        (log/info :subagent/started :parent parent :session child :crew crew :model model))
      (on-turn-ended [_ ctx outcome]
        (let [result  (:result ctx)
              cycles  (max 1 (or (get-in result [:usage :requests]) 0)
                           (if (= :resume (get-in result [:origin :kind]))
                             (reduce max 0 (keep :cycles
                                                 (filter #(or (= (:request-id ctx) (:id %))
                                                              (replacement-for? (:request-id ctx) child %))
                                                         (queue/all-turns))))
                              0))
              usage   (:usage result)
              tokens  (+ (or (:prompt-tokens usage) 0) (or (:output-tokens usage) 0))
              status  (if (= :cancelled (:ended-by result)) :cancelled
                          (if (= :ok outcome) :ok :failed))]
          (if (or (= :suspended outcome) (= "suspended" (:stopReason result)))
            (when-not (= :resume (get-in result [:origin :kind]))
              (queue/transition-turn! (:request-id ctx) completable? {:state :suspended}))
            (when-let [finished (queue/transition-turn! (:request-id ctx) completable?
                                                       {:state :finished :cycles cycles :tokens tokens :outcome status})]
              (when (= :resume (get-in result [:origin :kind]))
                (finish-replacement! (:request-id ctx) child status))
              (log/info :subagent/ended :parent parent :session child :crew crew :model model
                        :cycles cycles :tokens tokens :outcome (name status))
              (deliver! parent child crew model
                        (cond-> (assoc ctx :cycles cycles :for (:for finished))
                          (= :cancelled status) (assoc :content "Child cancelled.")))))))
      (on-turn-died [_ ctx reason]
        (when-let [finished (queue/transition-turn! (:request-id ctx) completable?
                                                    {:state :finished :outcome :failed})]
          (finish-replacement! (:request-id ctx) child :failed)
          (log/info :subagent/ended :parent parent :session child :crew crew :model model
                    :cycles 0 :tokens 0 :outcome "failed")
          (deliver! parent child crew model (assoc ctx :content (str "Child failed: " reason) :for (:for finished))))))))

(defn- children [parent]
  (let [records (queue/all-turns)
        originals (into {} (map (juxt :id identity)
                                (filter #(= :subagent (get-in % [:origin :kind])) records)))
        replacements (->> records
                          (filter #(and (not= :finished (:state %))
                                        (when-let [original (get originals (:observer-turn-id %))]
                                          (and (replacement-for? (:id original) (:session original) %)
                                               (or (not= :finished (:state original))
                                                   (= :interrupted (:outcome original)))))))
                          (sort-by (juxt :created-at :id))
                          (map (juxt :observer-turn-id identity))
                          (into {}))]
    (->> records
         (filter #(and (= :subagent (get-in % [:origin :kind]))
                       (= parent (get-in % [:origin :parent]))))
         (map #(if-let [replacement (get replacements (:id %))]
                 (cond-> (assoc % :state (:state replacement)
                                  :replacement-id (:id replacement)
                                  :started-at (:started-at replacement)
                                  :finished-at (:finished-at replacement))
                   (or (some? (:cycles %)) (some? (:cycles replacement)))
                   (assoc :cycles (max (or (:cycles %) 0) (or (:cycles replacement) 0))))
                 %)))))

(defn- unfinished? [turn]
  (not= :finished (:state turn)))

(defn- child-state [turn]
  (if (= :finished (:state turn))
    (case (:outcome turn) :cancelled "cancelled" :ok "done" "failed")
    (case (:state turn) :running "running" :suspended "suspended" "queued")))

(defn- elapsed-ms [{:keys [started-at finished-at]}]
  (let [end (if finished-at (java.time.Instant/parse finished-at) (java.time.Instant/now))]
    (max 0 (- (.toEpochMilli end) (.toEpochMilli (java.time.Instant/parse started-at))))))

(defn- live-without-count? [turn]
  (and (:started-at turn) (unfinished? turn) (nil? (:cycles turn))))

(defn- child-view [ss turn]
  (let [session (store/get-session ss (:session turn))
        model   (or (:model session) (some #(when (= :subagent (first %)) (nth % 4)) (:observers turn)))]
    (cond-> {:handle (:id turn) :crew (:crew session) :model model
             :state (child-state turn)}
      (not (live-without-count? turn)) (assoc :cycles (or (:cycles turn) 0))
      (:started-at turn)               (assoc :elapsed (elapsed-ms turn)))))

(defn list-tool [raw-args]
  (let [args (bounds/string-key-map raw-args)
        ss   (bounds/session-store args)]
    (binding [queue/*root* (bounds/root args)]
      {:result (json/generate-string
                 {:children (mapv #(child-view ss %) (children (get args "session_key")))})})))

(def ^:private cancellable-states #{:queued :held :waiting-session :suspended})

(defn- finish-cancelled! [id]
  (queue/transition-turn! id cancellable-states {:state :finished :outcome :cancelled}))

(defn cancel-tool [raw-args]
  (let [args   (bounds/string-key-map raw-args)
        parent (get args "session_key")
        handle (get args "handle")
        ss     (bounds/session-store args)]
    (binding [queue/*root* (bounds/root args)]
      (queue/with-turn-lock
        (fn []
          (if-let [turn (some #(when (= handle (:id %)) %) (children parent))]
            (let [replacement-id (:replacement-id turn)
                  cancelled (when (cancellable-states (:state turn))
                              (if replacement-id
                                (finish-cancelled! replacement-id)
                                (finish-cancelled! handle)))]
              (cond
                cancelled
                (let [closed (if replacement-id
                               (queue/transition-turn! handle #(= :interrupted (:outcome %))
                                                       {:state :finished :outcome :cancelled})
                               cancelled)]
                  (if closed
                    (do
                      (when (= :suspended (:state turn))
                        (store/clear-turn-marker! ss (:session turn)))
                      (deliver! parent (:session turn) (:crew (store/get-session ss (:session turn)))
                                (:model (store/get-session ss (:session turn)))
                                {:request-id handle :content "Child cancelled." :for (:for closed)})
                      {:result "Child cancelled."})
                    {:isError true :error "child already finished"}))
                (or (= :running (:state turn))
                    (when replacement-id (= :running (:state (queue/read-held replacement-id))))
                    (and (not replacement-id)
                         (not= :finished (:state turn))
                         (= :running (:state (queue/read-held handle)))))
                (do (cancellation/cancel! (:session turn)) {:result "Child cancellation requested."})
                :else {:isError true :error "child already finished"}))
            {:isError true :error "child handle not found"}))))))

(defonce ^:private parent-locks (atom {}))

(defn- parent-lock [root parent]
  (get (swap! parent-locks update [root parent] #(or % (Object.))) [root parent]))

(defn spawn-tool [raw-args]
  (let [args    (bounds/string-key-map raw-args)
        cfg     (loader/snapshot "subagent spawn")
        ss      (bounds/session-store args)
        parent  (store/get-session ss (get args "session_key"))
        crew    (or (get args "crew") (:crew parent) (defaults/crew-id cfg))
        model   (get args "model")
        effort  (when-let [n (get args "effort")]
                  (if (string? n) (parse-long n) n))]
    (cond
      (nil? parent) {:isError true :error "parent session not found"}
      (:parent parent) {:isError true :error "subagents cannot spawn children"}
      (not (contains? (:crew cfg) crew)) {:isError true :error (str "unknown crew: " crew)}
      (and model (not (contains? (:models cfg) model)))
      {:isError true :error (str "unknown model: " model "; available: "
                                  (str/join ", " (sort (map name (keys (:models cfg))))))}
      :else
      (binding [queue/*root* (bounds/root args)]
        (locking (parent-lock (bounds/root args) (:id parent))
          (let [limit (or (get-in cfg [:crew crew :max-subagents])
                          (get-in cfg [:defaults :crew :max-subagents]) 4)
                running (filter unfinished? (children (:id parent)))]
            (if (>= (count running) limit)
              {:isError true :error (str "subagent limit reached (" limit " running): "
                                          (str/join ", " (map :id running)))}
              (let [child (store/mint-name (bounds/root args))
            opts  (cond-> {:config cfg :session-store ss :crew crew :parent (:id parent)
                           :cwd (:cwd parent) :origin {:kind :subagent}}
                    model (assoc :model model)
                    (some? effort) (assoc :effort effort))]
        (context/create-with-resolved-behavior! child opts)
        (observer/ensure-builtins!)
        (let [submit! (requiring-resolve 'isaac.agent.turn.submit/submit!)
              turn    (submit! {:frequencies {:session [child] :create :never}
                                :prompt (get args "prompt")
                                :crew crew
                                :origin {:kind :subagent :parent (:id parent)}
                                :observers [[:subagent (:id parent) child crew
                                             (or model (get-in cfg [:crew crew :model])
                                                 (defaults/model-id cfg))]]
                                :effort effort})]
                {:result (json/generate-string {:handle (:id turn) :session child})})))))))))

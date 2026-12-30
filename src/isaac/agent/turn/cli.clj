(ns isaac.agent.turn.cli
  "isaac turns list | drop — inspect and evict the turn-request waiting room."
  (:require
    [isaac.foundation.cli.api :as cli-api]
    [clojure.string :as str]
    [clojure.tools.cli :as tools-cli]
    [isaac.foundation.cli.registry :as cli]
    [isaac.foundation.cli.host :as host]
    [isaac.foundation.cli.table :as table]
    [isaac.foundation.config.root :as root]
    [isaac.agent.turn.queue :as queue]
    [isaac.agent.tool.memory :as memory]
    [isaac.agent.drive.observer :as observer]))

(def option-spec
  [["-h" "--help" "Show help"]
   [nil "--all" "Include finished turns"]])

(defn- derive-root [opts]
  (root/default-root opts))

(defn- format-resource-pools [names]
  (str/join " " (map name names)))

(defn- target-label [record]
  (let [{:keys [crew session-tags session]} (:frequencies record)]
    (cond
      (:session record) (:session record)
      (seq session) (first session)
      crew (str "crew " crew)
      (seq session-tags) (str "tags " (str/join " " (map name session-tags)))
      :else "")))

(defn- held-duration [record now]
  (when (and (#{:queued :held :waiting-session} (:state record)) (:created-at record))
    (try
      (let [seconds (max 0 (.getSeconds (java.time.Duration/between
                                   (java.time.Instant/parse (:created-at record)) now)))
            minutes (quot seconds 60)
            hours   (quot minutes 60)
            days    (quot hours 24)]
        (cond
          (pos? days) (str days "d " (mod hours 24) "h")
          (pos? hours) (str hours "h " (mod minutes 60) "m")
          (pos? minutes) (str minutes "m " (mod seconds 60) "s")
          :else (str seconds "s")))
      (catch Exception _ ""))))

(defn- held->row [now record]
  {:id         (:id record)
   :target     (target-label record)
   :session    (or (:session record) "")
   :held-for   (or (held-duration record now) "")
   :resource-pools (format-resource-pools (:resource-pools record))
   :input      (or (:input record) "")
   :merged-into (or (:merged-into record) "")
   :outcome    (if-let [outcome (:outcome record)] (name outcome) "")
   :state      (name (if (= :waiting-session (:state record)) :held (or (:state record) :held)))})

(defn- format-held [rows]
  (table/render {:columns [{:key :id         :header "ID"         :align :left}
                           {:key :session    :header "SESSION"    :align :left}
                           {:key :target     :header "TARGET"     :align :left}
                           {:key :input :header "INPUT" :align :left}
                           {:key :resource-pools :header "RESOURCE-POOLS" :align :left}
                           {:key :state      :header "STATE"      :align :left}
                           {:key :held-for   :header "HELD FOR"   :align :left}
                           {:key :outcome :header "OUTCOME" :align :left}
                           {:key :merged-into :header "MERGED-INTO" :align :left}]
                 :rows    rows
                 :zebra?  true
                 :color?  false}))

(defn- with-queue-root [opts f]
  (host/ensure-runtime! {})
  (binding [queue/*root* (derive-root opts)]
    (f)))

(defn- run-list [opts]
  (with-queue-root opts
    (fn []
      (let [all     (queue/all-turns)
            records (if (:all opts) all (queue/list-held))
            rows    (mapv (partial held->row (memory/now)) records)]
        (when (seq rows)
          (println (format-held rows))
          (doseq [{:keys [id state merged-into]} records]
            (when (= :waiting-session state)
              (println (str "waiting: " id)))
            (when (seq merged-into)
              (println (str "merged-into: " merged-into)))))
        ;; A resumed turn's record (isaac-ziqg) names the record it replaced
        ;; even after both have finished, so `turns list` with no --all still
        ;; shows the link — unlike merged-into, which rides the main table.
        (doseq [{:keys [resumes]} all]
          (when resumes
            (println (str "resumes: " resumes))))
        0))))

(defn- run-drop [opts id]
  (if (str/blank? id)
    (do (println "Usage: isaac turns drop <id>") 1)
    (with-queue-root opts
      (fn []
        (if-let [record (queue/transition-turn! id #{:queued :held :waiting-session}
                                                 {:state :finished :outcome :dropped})]
          (do
            (let [resolved   (observer/resolve-submitted (:observers record))
                  request-id (or (:observer-turn-id record) id)]
              (observer/notify! (observer/for-turn (:observers resolved))
                                :on-turn-died {:session-key (:session record) :request-id request-id} "dropped"))
            (println (str "dropped " id))
            0)
          (do
            (println (str "held turn not found: " id))
            1))))))

(defn- display-value [value]
  (cond
    (keyword? value) (name value)
    (nil? value) ""
    (string? value) value
    :else (pr-str value)))

(defn- print-record! [record]
  (doseq [field [:id :session :frequencies :input :resource-pools :state :outcome
                 :reason :created-at :started-at :finished-at :merged-into
                 :resumes :resumed-by]
          :when (contains? record field)]
    (println (str (name field) ": " (display-value (get record field)))))
  (doseq [[key value] (sort-by (fn [[k _]] [(case k :thread-id 0 :reply-to 1 2) (str k)]) (:origin record))]
    (println (str "origin." (name key) ": " (display-value value))))
  (doseq [field [:from :for]
          [key value] (sort-by (comp str key) (get record field))]
    (println (str (name field) "." (name key) ": " (display-value value)))))

(defn- run-show [opts id]
  (with-queue-root opts
    (fn []
      (if-let [record (queue/read-held id)]
        (do (print-record! record) 0)
        (do (binding [*out* *err*] (println (str "turn not found: " id))) 1)))))

(defn- print-help! []
  (println (cli/command-help (cli/get-command "turns")))
  0)

(defn run-fn [{:keys [_raw-args] :as opts}]
  (let [raw-args (or _raw-args [])
        subcmd   (first raw-args)]
    (cond
      (= "list" subcmd)
      (let [{:keys [options errors]} (tools-cli/parse-opts (rest raw-args) option-spec)]
        (cond
          (:help options) (print-help!)
          (seq errors)    (do (doseq [e errors] (println e)) 1)
          :else           (run-list (merge (dissoc opts :_raw-args) options))))

      (= "show" subcmd)
      (let [{:keys [options arguments errors]} (tools-cli/parse-opts (rest raw-args) option-spec)]
        (cond
          (:help options) (print-help!)
          (seq errors)    (do (doseq [e errors] (println e)) 1)
          :else           (run-show (merge (dissoc opts :_raw-args) options) (first arguments))))

      (= "drop" subcmd)
      (let [{:keys [options arguments errors]} (tools-cli/parse-opts (rest raw-args) option-spec)]
        (cond
          (:help options) (print-help!)
          (seq errors)    (do (doseq [e errors] (println e)) 1)
          :else           (run-drop (merge (dissoc opts :_raw-args) options) (first arguments))))

      (and subcmd (not (str/starts-with? subcmd "-")))
      (do
        (binding [*out* *err*]
          (println (str "Unknown turns subcommand: " subcmd)))
        1)

      :else
      (let [{:keys [options errors]} (tools-cli/parse-opts raw-args option-spec)]
        (cond
          (:help options) (print-help!)
          (seq errors)    (do (doseq [e errors] (println e)) 1)
          :else           (print-help!))))))

(defmethod cli-api/run :turns [_id opts]
  (run-fn opts))

(defmethod cli-api/option-spec :turns [_id]
  option-spec)

(defmethod cli-api/subcommands :turns [_id]
  [{:name "show" :summary "Show one durable turn record"}
   {:name "list" :summary "List held turn requests"}
   {:name "drop" :summary "Drop a held turn request by id"}])

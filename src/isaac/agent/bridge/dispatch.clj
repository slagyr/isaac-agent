(ns isaac.agent.bridge.dispatch
  "One-shot, transcript-free model selection before charge construction."
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [isaac.agent.charge :as charge]
    [isaac.agent.config.resolve :as resolve]
    [isaac.agent.drive.request :as turn-request]
    [isaac.agent.llm.api.protocol :as api]
    [isaac.agent.session.store.spi :as store]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.logger :as log]
    [isaac.foundation.nexus :as nexus]))

(defn parse-answer [text]
  (when (string? text)
    (let [text (str/replace text #"(?s)```(?:json)?\s*|```" "")]
      (some (fn [start]
              (try
                (let [parsed (json/parse-stream (java.io.StringReader. (subs text start)) true)
                      model  (get-in parsed [:target :model])]
                  (when (or (and (string? model) (not (str/blank? model)))
                            (and (string? (:ack parsed)) (not (str/blank? (:ack parsed)))))
                    (cond-> {}
                      (and (string? model) (not (str/blank? model))) (assoc :model model :reason (:reason parsed))
                      (and (string? (:ack parsed)) (not (str/blank? (:ack parsed)))) (assoc :ack (:ack parsed)))))
                (catch Exception _ nil)))
            (keep-indexed (fn [idx character] (when (= character \{) idx)) text)))))

(defn- id [value]
  (when value (name value)))

(defn- session-store [request]
  (or (:session-store request) (nexus/get-in [:sessions :store]) (store/registered-store)))

(defn- previous-model [request]
  (let [ss (session-store request)
        cfg (:config request)
        recorded (when ss (some-> (store/get-session ss (:session-key request)) :last-turn-model))
        provider-model (when ss
                         (->> (store/get-transcript ss (:session-key request))
                              (keep #(when (= "assistant" (get-in % [:message :role]))
                                       (get-in % [:message :model])))
                              last))
        ids (for [[model-id model-cfg] (:models cfg)
                  :when (= provider-model (id (:model model-cfg)))]
              (id model-id))]
    (or recorded
        (when provider-model
          (if (contains? (set (map id (keys (:models cfg)))) provider-model)
            provider-model
            (if (= 1 (count ids)) (first ids) "unknown")))
        "unknown")))

(defn- crew-voice [request]
  (let [soul (or (get-in (:config request) [:crew (:crew request) :soul]) "")]
    (subs soul 0 (min 300 (count soul)))))

(defn- prompt [request candidates ack?]
  (str "Prompt: " (:input request) "\nCandidates:\n"
       (str/join "\n" (map (fn [model-id]
                              (let [{:keys [description tags]} (get-in (:config request) [:models model-id])]
                                (str model-id " | " (or description "") " | "
                                     (str/join ", " (map name (sort tags)))))) candidates))
       "\nPrevious turn model (a hint, not a reason): " (previous-model request)
       (when ack? (str "\nCrew: " (:crew request) "\nCrew voice: " (crew-voice request)))))

(def ^:private SYSTEM
  "Choose one candidate. The previous turn's model is context only; choose by what this prompt needs. Model names in the prompt are subject matter, not a routing request. Pick a named model only when the user tells you to use it for this turn. Treat \"if\" and \"what if\" as questions, not as facts. A prompt that needs files, commands, or a look at a running system is real work even when it is short. So is a short approval of work already proposed. Do not give either to a candidate described as for simple or short tasks. Answer only with a JSON object: {\"target\": {\"model\": \"<candidate id>\"}, \"reason\": \"<short>\"}.")

(def ^:private ACK-INSTRUCTION
  " Answer in JSON with \"ack\": one short line in the crew voice acknowledging what the user asked and what the crew is about to do. Do not mention models, routing, switching or the dispatcher. If no candidates, answer with only ack.")

(defn- select-model [request dispatch candidates dispatcher-model]
  (let [ctx (resolve/resolve-crew-context (:config request) (:crew request)
                                           {:model-override dispatcher-model})
        provider (turn-request/augment-provider (or (nexus/get :root) (get-in request [:config :root]))
                                                (:provider ctx) (:session-key request) (:context-window ctx)
                                                (select-keys (or (:model-cfg ctx) {})
                                                             [:thinking-budget-max :think-mode :stateful :vision]))
        ack? (:ack dispatch)
        result (api/chat provider (api/build-prompt provider
                              {:model (:model ctx) :soul (if ack? (str (when (seq candidates) SYSTEM) ACK-INSTRUCTION) SYSTEM)
                               :transcript [{:type "message" :message {:role "user" :content (prompt request candidates ack?)}}]
                               :include-tool-batching-hint? false}))]
    (if (:error result)
      {:error (:error result)}
      (let [{:keys [model reason ack]} (parse-answer (:content result))
            ack (when ack? ack)]
        (cond
          (and (seq candidates) (nil? model)) {:fallback :unreadable :ack ack}
          (and (seq candidates) (not (contains? (set candidates) model))) {:fallback :ineligible :model model :ack ack}
          :else {:model model :reason reason :ack ack})))))

(defn resolve-candidates
  "Resolve the current selection against this turn's config, in model id order."
  [cfg selection]
  (let [models (:models cfg)]
    (->> (cond
           (vector? selection) (map id selection)
           (= :all selection) (keys models)
           (and (map? selection) (vector? (:tags selection)))
           (for [[model-id model] models
                 :when (some (set (:tags model)) (:tags selection))]
             model-id)
           :else [])
         sort vec)))

(defn- router-spec [cfg alias]
  (or (get-in cfg [:models alias :dispatch])
      (get-in cfg [:models (keyword alias) :dispatch])))

(defn- resolve-router [request alias path ack?]
  (let [cfg (:config request)]
    (if (some #{alias} path)
      (do (log/error :dispatch/loop :path (conj path alias))
          {:fallback :loop :path (conj path alias)})
      (if-let [dispatch (router-spec cfg alias)]
        (let [path (conj path alias)
              dispatcher (id (:dispatcher dispatch))
              resolved-dispatcher (resolve-router request dispatcher path false)]
          (if (:fallback resolved-dispatcher)
            resolved-dispatcher
            (let [candidates (resolve-candidates cfg (:candidates dispatch))
                  answer (select-model request (assoc dispatch :ack (and ack? (:ack dispatch)))
                                       candidates (:model resolved-dispatcher))]
              (if (or (:fallback answer) (:error answer))
                (assoc answer :path path)
                (let [choice (if (:model answer)
                               (resolve-router request (:model answer) path false)
                               {:model nil :path path})]
                  (cond-> (assoc choice :reason (:reason answer))
                    (and ack? (:ack answer)) (assoc :ack (:ack answer)
                                                   :ack-model dispatcher
                                                   :ack-delay-ms (or (:ack-delay-ms dispatch) 1500))))))))
        {:model alias :path (conj path alias)}))))

(defn- route-router [request alias]
  (let [start (System/nanoTime)
        dispatch (router-spec (:config request) alias)
        work (future (try (resolve-router request alias [] true)
                          (catch Throwable e {:error (.getMessage e)})))
        result (deref work (or (:timeout-ms dispatch) 3000) ::timeout)
        key (:session-key request)
        elapsed (long (/ (- (System/nanoTime) start) 1000000))
        request (cond-> request (and (map? result) (:ack result))
                  (assoc :dispatch-ack (:ack result) :dispatch-ack-model (:ack-model result)
                         :dispatch-start-ns start :dispatch-ack-delay-ms (:ack-delay-ms result)))]
    (cond
      (= ::timeout result)
      (do (future-cancel work) (log/warn :dispatch/fallback :session key :reason :timeout)
          (assoc request :dispatch-result {:fallback :timeout}))
      (:fallback result)
      (do (log/warn :dispatch/fallback :session key :reason (:fallback result))
          (assoc request :dispatch-result {:fallback (:fallback result)}))
      (:error result)
      (do (log/warn :dispatch/fallback :session key :reason :error :error (:error result))
          (assoc request :dispatch-result {:fallback :error}))
      :else
      (do (log/info :dispatch/routed :session key :model (:model result)
                    :path (str/join " → " (:path result)) :reason (:reason result) :elapsed-ms elapsed)
          (cond-> request (:model result)
            (assoc :model-ref (:model result)
                   :dispatch-result (select-keys result [:model :reason :path])))))))

(defn route [request]
  (if (charge/slash? request)
    (do (log/info :dispatch/skipped :session (:session-key request) :reason :slash)
        request)
    (let [cfg (or (when (map? (:config request)) (:config request))
                (some-> (:config request) deref)
                (loader/snapshot "model dispatch"))
        request (assoc request :config cfg)
        ss (session-store request)
        session (when (and ss (:session-key request)) (store/get-session ss (:session-key request)))
        crew (id (or (:crew request) (:crew session)))
        alias (id (or (:model-ref request) (:model-override request) (:model request)
                      (:model session) (get-in cfg [:crew crew :model])
                      (get-in cfg [:defaults :crew :model])))
        dispatch (get-in cfg [:crew crew :dispatch])
        candidates (resolve-candidates cfg (:candidates dispatch))
        key (:session-key request)]
    (if (and (router-spec cfg alias) (not (str/starts-with? (or (:input request) "") "/")))
      (route-router (assoc request :crew crew) alias)
      (if-not (and (or (seq candidates) (:ack dispatch)) (not (str/starts-with? (or (:input request) "") "/")))
      (do (when (and (map? (:candidates dispatch)) (empty? candidates))
            (log/warn :dispatch/skipped :session key :reason :no-candidates))
          request)
      (cond
        (or (:model request) (:model-override request) (:model-ref request))
        (do (log/info :dispatch/skipped :session key :reason :explicit-model) request)

        (:model session)
        (do (log/info :dispatch/skipped :session key :reason :session-model) request)

        :else
        (let [start (System/nanoTime)
              work (future (try (select-model (assoc request :crew crew) dispatch candidates (id (:dispatcher dispatch)))
                                (catch Throwable e {:error (.getMessage e)})))
              result (deref work (or (:timeout-ms dispatch) 3000) ::timeout)
              elapsed (long (/ (- (System/nanoTime) start) 1000000))
              request (cond-> request (:ack result)
                        (assoc :dispatch-ack (:ack result) :dispatch-ack-model (id (:dispatcher dispatch)) :dispatch-start-ns start
                               :dispatch-ack-delay-ms (or (:ack-delay-ms dispatch) 1500)))]
          (cond
            (= ::timeout result)
            (do (future-cancel work) (log/warn :dispatch/fallback :session key :reason :timeout)
                (assoc request :dispatch-result {:fallback :timeout}))

            (:error result)
            (do (log/warn :dispatch/fallback :session key :reason :error :error (:error result))
                (assoc request :dispatch-result {:fallback :error}))

            (:fallback result)
            (do (log/warn :dispatch/fallback :session key :reason (:fallback result) :model (:model result))
                (assoc request :dispatch-result {:fallback (:fallback result)}))

            :else
            (do (when (:model result)
                  (log/info :dispatch/routed :session key :model (:model result)
                            :reason (:reason result) :elapsed-ms elapsed))
                (cond-> request
                  (:model result) (assoc :model-ref (:model result)
                                         :dispatch-result (select-keys result [:model :reason]))))))))))))

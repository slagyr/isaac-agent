(ns isaac.agent.bridge.dispatch
  "One-shot, transcript-free model selection before charge construction."
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [isaac.agent.config.resolve :as resolve]
    [isaac.foundation.config.loader :as loader]
    [isaac.agent.llm.api.protocol :as api]
    [isaac.foundation.logger :as log]
    [isaac.foundation.nexus :as nexus]
    [isaac.agent.session.store.spi :as store]))

(defn parse-answer [text]
  (when (string? text)
    (let [text (str/replace text #"(?s)```(?:json)?\s*|```" "")]
      (some (fn [start]
              (try
                (let [parsed (json/parse-stream (java.io.StringReader. (subs text start)) true)
                      model  (get-in parsed [:target :model])]
                  (when (and (string? model) (not (str/blank? model)))
                    {:model model :reason (:reason parsed)}))
                (catch Exception _ nil)))
            (keep-indexed (fn [idx character] (when (= character \{) idx)) text)))))

(defn- id [value]
  (when value (name value)))

(defn- session-store [request]
  (or (:session-store request) (nexus/get-in [:sessions :store]) (store/registered-store)))

(defn- previous-model [request]
  (when-let [ss (session-store request)]
    (->> (store/get-transcript ss (:session-key request))
         (keep #(when (= "assistant" (get-in % [:message :role]))
                  (get-in % [:message :model])))
         last)))

(defn- prompt [request candidates]
  (str "Prompt: " (:input request) "\nCandidates:\n"
       (str/join "\n" (map (fn [model-id]
                              (let [{:keys [description tags]} (get-in (:config request) [:models model-id])]
                                (str model-id " | " (or description "") " | "
                                     (str/join ", " (map name (sort tags)))))) candidates))
       "\nPrevious turn model: " (or (previous-model request) "none")))

(def ^:private SYSTEM
  "Choose one candidate. Answer only with a JSON object: {\"target\": {\"model\": \"<candidate id>\"}, \"reason\": \"<short>\"}.")

(defn- select-model [request dispatch candidates]
  (let [ctx (resolve/resolve-crew-context (:config request) (:crew request)
                                           {:model-override (id (:dispatcher dispatch))})
        provider (:provider ctx)
        result (api/chat provider (api/build-prompt provider
                              {:model (:model ctx) :soul SYSTEM
                               :transcript [{:type "message" :message {:role "user" :content (prompt request candidates)}}]
                               :include-tool-batching-hint? false}))]
    (if (:error result)
      {:error (:error result)}
      (let [{:keys [model reason]} (parse-answer (:content result))]
        (cond
          (nil? model) {:fallback :unreadable}
          (not (contains? (set candidates) model)) {:fallback :ineligible :model model}
          :else {:model model :reason reason})))))

(defn route [request]
  (let [cfg (or (when (map? (:config request)) (:config request))
                (some-> (:config request) deref)
                (loader/snapshot "model dispatch"))
        request (assoc request :config cfg)
        ss (session-store request)
        session (when (and ss (:session-key request)) (store/get-session ss (:session-key request)))
        crew (id (or (:crew request) (:crew session)))
        dispatch (get-in cfg [:crew crew :dispatch])
        candidates (mapv id (:candidates dispatch))
        key (:session-key request)]
    (if-not (and (seq candidates) (not (str/starts-with? (or (:input request) "") "/")))
      request
      (cond
        (or (:model request) (:model-override request) (:model-ref request))
        (do (log/info :dispatch/skipped :session key :reason :explicit-model) request)

        (:model session)
        (do (log/info :dispatch/skipped :session key :reason :session-model) request)

        :else
        (let [start (System/nanoTime)
              work (future (try (select-model (assoc request :crew crew) dispatch candidates)
                                (catch Throwable e {:error (.getMessage e)})))
              result (deref work (or (:timeout-ms dispatch) 3000) ::timeout)
              elapsed (long (/ (- (System/nanoTime) start) 1000000))]
          (cond
            (= ::timeout result)
            (do (future-cancel work) (log/warn :dispatch/fallback :session key :reason :timeout) request)

            (:error result)
            (do (log/warn :dispatch/fallback :session key :reason :error :error (:error result)) request)

            (:fallback result)
            (do (log/warn :dispatch/fallback :session key :reason (:fallback result) :model (:model result)) request)

            :else
            (do (log/info :dispatch/routed :session key :model (:model result)
                          :reason (:reason result) :elapsed-ms elapsed)
                (assoc request :model-ref (:model result)))))))))

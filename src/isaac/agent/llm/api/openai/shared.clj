(ns isaac.agent.llm.api.openai.shared
  "Shared auth and wire utilities for OpenAI-family providers.
   Used by isaac.agent.llm.api.chat-completions and isaac.agent.llm.api.responses."
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [isaac.foundation.config.loader :as loader]
    [isaac.agent.llm.auth.device-code :as device-code]
    [isaac.agent.llm.auth.store :as auth-store]
    [isaac.agent.llm.followup :as followup]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]))

;; region ----- Auth -----

(defn decode-jwt-payload [token]
  (when (and token (str/includes? token "."))
    (let [[_ payload _] (str/split token #"\." 3)]
      (when payload
        (try
          (let [decoder (java.util.Base64/getUrlDecoder)
                bytes   (.decode decoder payload)]
            (json/parse-string (String. bytes "UTF-8") true))
          (catch Exception _ nil))))))

(defn- extract-account-id [tokens]
  (let [payload (or (decode-jwt-payload (:access tokens))
                    (decode-jwt-payload (:id-token tokens)))
        auth    (or (get payload "https://api.openai.com/auth")
                    (some (fn [[k v]]
                            (when (= "https://api.openai.com/auth" (str/replace (str k) #"^:" ""))
                              v))
                          payload))]
    (or (:chatgpt_account_id auth)
        (get auth "chatgpt_account_id")
        (:chatgpt_account_id payload)
        (get payload "chatgpt_account_id"))))

(defn- auth-mode [auth]
  (when auth
    (let [s (cond
              (keyword? auth) (name auth)
              (string? auth)  auth
              :else           (str auth))]
      (str/replace-first s #"^:" ""))))

(defn- oauth-device-auth? [auth]
  (= "oauth-device" (auth-mode auth)))

(defn- oauth-auth-root [{:keys [auth-dir root]}]
  (when (or auth-dir root)
    (or auth-dir root)))

(defn- oauth-descriptor [config]
  (some-> config :oauth device-code/provider-descriptor!))

(defn- refresh-descriptor [provider-name config]
  (or (oauth-descriptor config)
      (device-code/configured-descriptor provider-name config)))

(defn resolve-oauth-tokens [provider-name {:keys [auth] :as config}]
  (when (oauth-device-auth? auth)
    (when-let [root (oauth-auth-root config)]
      (let [fs*        (fs/instance)
            descriptor (refresh-descriptor provider-name config)
            tokens     (auth-store/load-tokens root provider-name fs*)]
        (cond
          (nil? tokens) nil

          (auth-store/token-needs-refresh? tokens)
          (let [result (auth-store/refresh-oauth-tokens! root provider-name fs* descriptor)]
            (or (:tokens result) result))

          :else tokens)))))

(defn with-oauth-refresh-retry
  "On :auth-failed, force-refresh oauth tokens once and retry f."
  [provider-name config f]
  (let [result (f)]
    (if (and (= :auth-failed (:error result))
             (oauth-device-auth? (:auth config))
             (oauth-auth-root config))
      (let [root         (oauth-auth-root config)
            fs*          (fs/instance)
            descriptor   (refresh-descriptor provider-name config)
            refresh-result (auth-store/refresh-oauth-tokens! root provider-name fs* descriptor {:force? true})]
        (if (:tokens refresh-result)
          (f)
          refresh-result))
      result)))

(defn provider-env-var
  "Conventional environment-variable name for a provider's API key
   (e.g. \"xai\" -> \"XAI_API_KEY\"). Hyphens become underscores."
  [provider-name]
  (when-not (str/blank? provider-name)
    (str (-> provider-name str/upper-case (str/replace "-" "_")) "_API_KEY")))

(defn resolve-api-key
  "Returns the API key for `provider-name`: the explicit :api-key from config
   when present, falling back to the <PROVIDER>_API_KEY env var when blank.
   Returns nil when neither is set."
  [provider-name config]
  (let [explicit (:api-key config)]
    (if-not (str/blank? explicit)
      explicit
      (when-let [env-var (provider-env-var provider-name)]
        (loader/env env-var)))))

(defn- base-provider-name
  "A simulated provider id (\"grover:quantum-anvil\") reads its config from the
   base provider's entry."
  [provider-name]
  (first (str/split provider-name #":" 2)))

(defn api-key-missing-error
  "The :auth-missing error for a provider with no API key, or nil when it has
   one. When the config field is absent because its ${VAR} could not be
   resolved (isaac-rxun), the message names that variable: the conventional
   <PROVIDER>_API_KEY advice would point at the wrong one. The reason travels
   on the provider slice (:unresolved-refs), so nothing ambient is read."
  [provider-name config default-label]
  (when (str/blank? (resolve-api-key provider-name config))
    (let [label     (or provider-name default-label)
          env-var   (provider-env-var provider-name)
          reference (when provider-name
                      (loader/unresolved-ref config (str "providers." (base-provider-name provider-name) ".api-key")))]
      {:error   :auth-missing
       :message (if reference
                  (str "No API key for " label ". :api-key references ${" reference "}, "
                       "which is not set in this environment.")
                  (str "No API key for " label "."
                       (when env-var (str " Set " env-var " in the environment"))
                       (when provider-name (str " or :api-key in providers/" provider-name ".edn"))
                       "."))})))

(defn missing-auth-error [provider-name {:keys [auth] :as config}]
  (cond
    (:simulate-provider config)
    nil

    (oauth-device-auth? auth)
    (let [result (resolve-oauth-tokens provider-name config)]
      (cond
        (:unavailable? result) result
        (:access result)       nil
        :else                  {:error   :auth-missing
                                :message (str "Missing OAuth login for " provider-name ". Run `isaac auth login --provider " provider-name "` first.")}))

    :else
    (api-key-missing-error provider-name config "provider")))

(defn provider-base-url [config]
  (or (:base-url config) "http://localhost:11434/v1"))

(defn llm-http-opts [config]
  (cond-> {}
    (:session-key config)            (assoc :session-key (:session-key config))
    (:simulate-provider config)      (assoc :simulate-provider (:simulate-provider config))
    (:timeout config)                (assoc :timeout (:timeout config))
    (:stream-idle-timeout-ms config) (assoc :stream-idle-timeout-ms (:stream-idle-timeout-ms config))
    (:retry-after-ms config)         (assoc :retry-after-ms (:retry-after-ms config))))

(defn auth-headers [provider-name config]
  (let [descriptor   (oauth-descriptor config)
        oauth-tokens (resolve-oauth-tokens provider-name config)
        oauth-token  (:access oauth-tokens)
        account-id   (when (or (:chatgpt-account-id? descriptor)
                               (= "chatgpt" (:simulate-provider config)))
                       (or (extract-account-id oauth-tokens)
                           (when (= "chatgpt" (:simulate-provider config)) "grover-account")))
        api-key      (resolve-api-key provider-name config)
        token        (or oauth-token api-key)]
    (cond-> {"content-type" "application/json"}
      token           (assoc "Authorization" (str "Bearer " token))
      account-id      (assoc "ChatGPT-Account-Id" account-id)
      (:originator descriptor) (assoc "originator" (:originator descriptor)))))

;; endregion ^^^^^ Auth ^^^^^

(defn parse-usage [usage]
  (let [prompt-tokens    (or (:prompt_tokens usage) (:input_tokens usage) 0)
        output-tokens    (or (:completion_tokens usage) (:output_tokens usage) 0)
        cache-read       (or (get-in usage [:prompt_tokens_details :cached_tokens])
                             (get-in usage [:input_tokens_details :cached_tokens]))
        reasoning-tokens (get-in usage [:output_tokens_details :reasoning_tokens])]
    (cond-> {:prompt-tokens prompt-tokens :output-tokens output-tokens}
      (some? cache-read)       (assoc :cache-read-tokens cache-read)
      (some? reasoning-tokens) (assoc :reasoning-tokens reasoning-tokens))))

(defn followup-messages
  "Build the next iteration's :messages vector. Assistant message carries
   tool_calls in OpenAI function-call wire format; tool replies are role=tool."
  [request response tool-calls tool-results]
  (let [assistant-msg {:role       "assistant"
                       :content    (:content response)
                       :tool_calls (mapv (fn [tc]
                                           {:id       (:id tc)
                                            :type     "function"
                                            :function {:name      (:name tc)
                                                       :arguments (json/generate-string (:arguments tc))}})
                                         tool-calls)}
        result-msgs   (followup/map-tool-results tool-calls tool-results
                                                 (fn [tc result]
                                                   {:role         "tool"
                                                    :tool_call_id (:id tc)
                                                    :content      (if (followup/image? result) (followup/image-note result) result)}))]
    (followup/append-followup-messages
      request assistant-msg
      (concat result-msgs (keep #(followup/image-followup %
                                     (fn [image] [{:type "image_url"
                                                   :image_url {:url (followup/image-url image)}}]))
                                tool-results)))))

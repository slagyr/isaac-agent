(ns isaac.agent.drive.provider-wall
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [isaac.agent.config.defaults :as defaults]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log])
  (:import
    (java.security MessageDigest)
    (java.time Instant)))

(def default-provider-retry-after-ms 1800000)
(def default-provider-auth-retry-ms 300000)

(defn provider-retry-after-ms
  [cfg]
  (or (defaults/retry-after-ms cfg)
      default-provider-retry-after-ms))

(defn provider-auth-retry-after-ms
  [cfg]
  (or (defaults/auth-retry-ms cfg)
      default-provider-auth-retry-ms))

(defn- wall-message? [message]
  (let [lower (some-> message str/lower-case)]
    (and (seq lower)
         (or (str/includes? lower "usage_limit_reached")
             (str/includes? lower "credit balance")
             (str/includes? lower "insufficient_credit")
             (str/includes? lower "billing hard limit")))))

(defn- response-message [result]
  (or (:message result)
      (let [body       (:body result)
            body-error (:error body)]
        (cond
          (map? body-error) (str (or (:type body-error) (name (:error result)))
                                 ": "
                                 (or (:message body-error) body-error))
          (string? body-error) body-error
          (map? body) (pr-str body)))))

(defn- wall-response? [result]
  (or (= :rate-limited (:error result))
      (= 429 (:status result))
      (= 503 (:status result))
      (wall-message? (response-message result))))

(def refusal-identifiers
  #{"content_filter" "content_policy_violation" "policy_violation" "safety_refusal" "refusal" "refused"})

(defn- refusal-response? [result]
  (and (= 403 (:status result))
       (let [body-error (get-in result [:body :error])]
         (some refusal-identifiers
               [(:code result) (:code (:body result))
                (when (map? body-error) (:code body-error))
                (when (map? body-error) (:type body-error))]))))

(defn- auth-response? [result]
  (and (not (refusal-response? result))
       (or (= :auth-failed (:error result))
           (contains? #{401 403} (:status result)))))

(defn- stall-response? [result]
  (contains? #{:stream-stalled :stream-ended-early :overloaded :server-error :connection-lost} (:error result)))

(defn- overflow-message? [message]
  (let [lower (some-> message str/lower-case)]
    (and (seq lower)
         (or (str/includes? lower "maximum prompt length")
             (str/includes? lower "prompt is too long")
             (str/includes? lower "prompt too long")
             (str/includes? lower "context_length_exceeded")
             (str/includes? lower "context length exceeded")
             (str/includes? lower "request contains")))))

(defn prompt-too-long? [result]
  (= :context-overflow (:error result)))

(defn- retry-after-secs [value]
  (cond
    (nil? value) nil
    (number? value) (long value)
    :else (some-> (not-empty (str/trim (str value))) parse-long)))

(defn- retry-after-ms [result]
  (or (:retry-after-ms result)
      (when-let [secs (retry-after-secs (or (:retry-after result)
                                            (get-in result [:body :retry_after])
                                            (get-in result [:body :retry-after])))]
        (when (pos? secs)
          (* secs 1000)))))

(defn- classify-wall
  [result cfg provider]
  (when (wall-response? result)
    (let [retry-ms (or (retry-after-ms result)
                       (when (wall-message? (response-message result))
                         (provider-retry-after-ms cfg)))]
      (log/warn :chat/provider-walled
                :provider provider
                :status (:status result)
                :retry-after-ms retry-ms)
      (cond-> {:unavailable?      true
               :reason            :wall
               :provider          provider
               :provider-response result}
        retry-ms (assoc :retry-after-ms retry-ms)))))

(defn- classify-auth
  [result cfg provider]
  (when (auth-response? result)
    (let [retry-ms (provider-auth-retry-after-ms cfg)]
      (log/warn :chat/provider-auth-rejected
                :provider provider
                :status (:status result)
                :retry-after-ms retry-ms)
      (cond-> {:unavailable? true
               :retry-after-ms retry-ms
               :reason       :auth
               :provider     provider}
        (seq (response-message result)) (assoc :message (response-message result))))))

(defn- classify-stall
  [result cfg provider]
  (when (stall-response? result)
    (let [retry-ms (or (:retry-after-ms result)
                       (when (= :stream-stalled (:error result))
                         (provider-retry-after-ms cfg)))]
      (log/warn :chat/provider-stream-stalled
                :provider provider
                :retry-after-ms retry-ms)
      (cond-> {:unavailable? true
               :reason (:error result)
               :provider provider}
        retry-ms (assoc :retry-after-ms retry-ms)))))

(defn- classify-overflow
  [result]
  (when (prompt-too-long? result)
    {:reason :overflow}))

(defn classify
  "Classify provider weather into {:unavailable? true :retry-after-ms N :reason ...}.
   Overflow 400s return {:reason :overflow} (not weather, not broken).
   Returns nil when the response is a genuine failure."
  [result cfg provider]
  (or (when (refusal-response? result) {:reason :refused})
      (classify-auth result cfg provider)
      (classify-wall result cfg provider)
      (classify-stall result cfg provider)
      (classify-overflow result)))

(defn normalize
  "Pass through pre-classified unavailable results; classify auth, wall, and stall errors."
  [result cfg provider]
  (cond
    (:unavailable? result)
    (cond-> result
      (nil? (:reason result)) (assoc :reason (if (stall-response? result) (:error result) :wall))
      (nil? (:provider result)) (assoc :provider provider))

    (:error result)
    (if-let [classified (classify result cfg provider)]
      (if (= :refused (:reason classified))
        (assoc result :reason :refused)
        (if (:unavailable? classified) classified result))
      result)

    :else result))

;; region ----- Provider wall clock -----

(def fallback-reasons
  "Unavailable reasons that advance a crew's model chain. A contract
   :api-error and context overflow are not in this set."
  #{:wall :auth :stream-stalled :stream-ended-early :overloaded :server-error :connection-lost})

(defonce ^:private walls* (atom {}))

(defn clear-walls!
  "Test hook — forget every provider's retry-after."
  []
  (reset! walls* {}))

(defn- clock [now]
  (or now (Instant/now)))

(defn- stored-credential
  "The provider's entry in auth.json, or nil when there is no store to read.
   A missing file is itself an identity: the wall was recorded against nothing."
  [{:keys [root fs]}]
  (when (and root fs)
    (let [path (str root "/auth.json")]
      (if (fs/exists? fs path)
        (json/parse-string (fs/slurp fs path) true)
        {}))))

(defn- credential-identity [auth provider]
  (when auth
    (get auth (keyword provider))))

(defn credential-mark
  "A digest of the provider's stored credential, or nil when none is stored.
   A parked turn's marker keeps it to notice a later login: the marker outlives
   the process, and the tokens themselves must not be copied into it."
  [provider opts]
  (when-let [credential (credential-identity (stored-credential opts) provider)]
    (->> (.digest (MessageDigest/getInstance "SHA-256")
                  (.getBytes (pr-str (into (sorted-map) credential)) "UTF-8"))
         (map #(format "%02x" %))
         (apply str))))

(defn- credential-changed?
  "True when the provider's stored tokens are no longer the ones the wall was
   recorded against. A wall must not outlive the credential that earned it:
   `isaac auth login` writes auth.json from a separate process and cannot
   reach this atom, so the next read is what forgets the wall."
  [wall opts]
  (when-let [auth (stored-credential opts)]
    (not= (:credential wall) (credential-identity auth (:provider wall)))))

(defn forget-wall!
  "Drop one provider's wall. Nil provider is a no-op."
  [provider]
  (when (seq provider)
    (swap! walls* dissoc provider)
    nil))

(defn record-wall!
  "Remember that `provider` (display name) is unusable until `retry-after-ms`
   has passed. A later model on the same provider is not a way around it.
   When opts carry :root and :fs, the wall also remembers the stored
   credential it was recorded against."
  ([provider reason retry-after-ms now]
   (record-wall! provider reason retry-after-ms now nil))
  ([provider reason retry-after-ms now opts]
   (when (seq provider)
     (let [now*  (clock now)
           ms    (long (or retry-after-ms 0))
           until (.plusMillis ^Instant now* ms)
           wall  {:until          until
                  :reason         (or reason :wall)
                  :retry-after-ms ms
                  :provider       provider
                  :credential     (credential-identity (stored-credential opts) provider)}]
       (swap! walls* assoc provider wall)
       wall))))

(defn active-wall
  "The recorded wall for `provider`, or nil once its retry-after has passed
   or the stored credential it was recorded against has changed."
  ([provider now]
   (active-wall provider now nil))
  ([provider now opts]
   (when-let [wall (get @walls* provider)]
     (if (credential-changed? wall opts)
       (forget-wall! provider)
       (when (.isBefore ^Instant (clock now) ^Instant (:until wall))
         wall)))))

(defn fallback-weather
  "Normalized unavailable result when the provider wall says to leave this
   model. Nil for a genuine :api-error and for context overflow."
  [result cfg provider]
  (let [normalized (normalize result cfg provider)]
    (when (and (:unavailable? normalized)
               (contains? fallback-reasons (:reason normalized)))
      normalized)))

;; endregion ^^^^^ Provider wall clock ^^^^^
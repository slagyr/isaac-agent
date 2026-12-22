(ns isaac.agent.drive.weather
  "Provider-weather suspend: stamp a durable turn marker and release the thread."
  (:require
    [isaac.agent.attention :as attention]
    [isaac.agent.charge :as charge]
    [isaac.agent.drive.observer :as observer]
    [isaac.agent.bridge.cancellation :as cancellation]
    [isaac.agent.bridge.suspend :as suspend]
    [isaac.agent.comm.null :as null-comm]
    [isaac.agent.drive.provider-wall :as provider-wall]
    [isaac.agent.llm.api.protocol :as api]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.foundation.nexus :as nexus]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.tool.memory :as memory]
    [isaac.agent.turn.queue :as queue])
  (:import
    (java.time Instant)))

(def default-attention-ms (* 6 60 60 1000))
(def default-backoff-ms 30000)
(def max-backoff-ms 1800000)

(defn weather-reason [result]
  (cond
    ;; Silence is weather (isaac-f3hq). An expired provider login looks exactly
    ;; like a model that answers nothing, even after the one continuation nudge
    ;; (isaac-k4mf): park it for the sweep instead of recording a failure the
    ;; operator has to read as "the model said nothing".
    (= :empty-terminal-response (:error result))
    :silence

    (:unavailable? result)
    (case (:reason result)
      :wall :wall
      :auth :auth
      :stream-stalled :stall
      :stream-ended-early :stream-ended-early
      :mcp-unavailable :mcp-unavailable
      :launch-failed :launch-failed
      :overloaded :overloaded
      :server-error :server-error
      :connection-lost :connection-lost
      nil)))

(defn backoff-ms
  ([result]
   (backoff-ms result 1))
  ([result suspend-count]
   (let [n (max 1 (or suspend-count 1))
         exponential (long (* default-backoff-ms (Math/pow 2 (dec n))))]
     (min max-backoff-ms
          (max exponential (or (:retry-after-ms result) 0))))))

(defn- iso [instant]
  (str instant))

(defn- plus-ms [instant ms]
  (.plusMillis ^Instant instant (long ms)))

(defn- clock [now]
  (or now memory/*now* (memory/now) (Instant/now)))

(defn- notify-auth-park!
  "An :auth park posts attention the moment it parks (isaac-f3hq). A wall clears
   itself and a stall retries; only a human can re-login, so waiting out
   :suspended-attention-ms before saying so wastes the whole park. Throttled in
   isaac.agent.attention, so a park that keeps re-parking notifies at most hourly."
  [cfg session-key reason provider message now]
  (when (= :auth reason)
    (attention/maybe-notify-turn-parked! cfg session-key
                                         {:reason reason :provider provider :message message}
                                         (.toEpochMilli ^Instant now))))

(def ^:private login-cannot-clear
  "Parks caused by this machine, not by the provider's answer to a credential."
  #{:mcp-unavailable :launch-failed})

(defn- suspended-on
  "Where the turn parked. :routed is the provider the session resolved to, which
   differs from :provider when a fallback model was the last one tried."
  [existing reason {:keys [provider model routed credential-store]}]
  (let [provider (or provider (:provider existing))]
    (cond-> {:provider provider
             :model    (or model (:model existing))}
      (and credential-store (not (login-cannot-clear reason)))
      (assoc :routed     routed
             :credential (provider-wall/credential-mark provider credential-store)))))

(defn stamp-weather!
  "Merge weather fields onto the session's turn marker and return a suspended result."
  [store session-key result {:keys [cfg provider now model-override observers turn-id] :as opts}]
  (let [reason        (or (weather-reason result) :wall)
        existing      (store/get-turn-marker store session-key)
        suspend-count (inc (or (:suspend-count existing) 0))
        now*          (clock now)
        wait-ms       (backoff-ms result suspend-count)
        retry-at      (plus-ms now* wait-ms)
        provider*     (or provider (get-in existing [:suspended-on :provider]))
        notified?     (or (notify-auth-park! cfg session-key reason provider* (:message result) now*)
                          (when (and (#{:mcp-unavailable :launch-failed} reason)
                                     (>= suspend-count 2)
                                     (>= (- (.toEpochMilli ^Instant now*)
                                            (.toEpochMilli (Instant/parse (:suspended-at existing))))
                                         (or (get-in cfg [:turn :suspended-attention-ms]) default-attention-ms)))
                            (attention/maybe-notify-turn-parked!
                              cfg session-key {:reason reason :provider provider* :message (:message result)}
                              (.toEpochMilli ^Instant now*))))
        marker        (cond-> (assoc (or existing {})
                                :session-id     session-key
                                :suspended      true
                                :reason         reason
                                :message        (:message result)
                                :suspended-on   (suspended-on (:suspended-on existing) reason opts)
                                :suspended-at   (or (:suspended-at existing) (iso now*))
                                :retry-at       (iso retry-at)
                                :suspend-count  suspend-count)
                        (or observers (:observers existing))
                        ;; Refs only. A resolved observer is a reify; pr-str writes that as
                        ;; #object[...], the tag the marker reader has no function for.
                        (assoc :observers (into [] (filter #(or (keyword? %) (sequential? %)))
                                                (or observers (:observers existing))))
                        (or turn-id (:turn-id existing))
                        (assoc :turn-id (or turn-id (:turn-id existing)))
                        (or model-override (:model-override existing))
                        (assoc :model-override (or model-override (:model-override existing)))
                        (or notified? (:attention-posted existing))
                        (assoc :attention-posted true))]
    (store/record-turn-marker! store session-key marker)
    (log/warn :turn/suspended
              :session session-key
              :reason reason
              :retry-at (iso retry-at)
              :suspend-count suspend-count)
    (cond-> {:stopReason    "suspended"
             :ended-by      :suspended
             :reason        reason
             :retry-at      (iso retry-at)
             :unavailable?  true}
      (:retry-after-ms result) (assoc :retry-after-ms (:retry-after-ms result))
      (seq (:message result)) (assoc :message (:message result)))))

(defn- retry-due? [marker now]
  (let [retry (:retry-at marker)]
    (or (nil? retry)
        (not (.isBefore now (Instant/parse retry))))))

(defn- attention-due? [marker now attention-ms]
  (when-let [at (:suspended-at marker)]
    (and (not (:attention-posted marker))
         (>= (- (.toEpochMilli ^Instant now) (.toEpochMilli (Instant/parse at)))
             attention-ms))))

(defn- post-attention! [store session-id marker cfg now]
  (attention/maybe-notify-turn-parked!
    cfg session-id
    {:reason   (:reason marker)
     :provider (get-in marker [:suspended-on :provider])
     :message  (:message marker)}
    (.toEpochMilli ^Instant now))
  (store/record-turn-marker! store session-id (assoc marker :attention-posted true)))

(defn- resume-charge [session-id marker]
  (charge/build {:config         (or (loader/snapshot "weather resume") {})
                 :session-key    session-id
                 :input          "interrupted by provider weather; continue from the transcript."
                 :comm           null-comm/channel
                 :from-queue?    true
                 :model-override (:model-override marker)
                 :observers      (let [refs (:observers marker)]
                                   (if (every? #(satisfies? observer/TurnObserver %) refs)
                                     refs
                                     (:observers (observer/resolve-submitted refs))))
                 :turn-id        (:turn-id marker)}))

(defn- credential-store []
  {:root (or (nexus/get :root) (loader/root))
   :fs   (or (nexus/get :fs) (fs/instance))})

(defn- login-due?
  "True when the provider this turn parked on has a new stored credential and
   the session still resolves to the provider it was routed to. A turn moved
   elsewhere has nothing to gain from the old provider's login."
  [session-id marker]
  (let [{:keys [provider routed credential] :as on} (:suspended-on marker)]
    (boolean
      (and (contains? on :credential)
           (when-let [current (provider-wall/credential-mark provider (credential-store))]
             (not= credential current))
           (= routed (some-> (resume-charge session-id marker) :provider api/display-name))))))

(defn- resume-suspended! [store session-id marker now trigger]
  (let [suspended-ms (when-let [at (:suspended-at marker)]
                       (- (.toEpochMilli ^Instant now) (.toEpochMilli (Instant/parse at))))]
    (log/info :turn/resumed
              :session session-id
              :trigger trigger
              :suspended-ms suspended-ms)
    (binding [memory/*now* now]
      (let [result ((requiring-resolve 'isaac.agent.drive.turn/run-turn!)
                    (resume-charge session-id marker))]
        (if (= "suspended" (:stopReason result))
          (suspend/release-turn-marker! store session-id)
          (do (queue/finish-parked! session-id result)
              (store/clear-turn-marker! store session-id)))
        result))))

(defn- drive-parked!
  "Resumes the session's parked turn at most once. The session's in-flight
   reservation is the claim every driver takes (sweep, login wake, boot resume,
   queue tick, direct input), and the marker is read again under it, so a
   driver that lost the race finds no parked marker. trigger-for returns why
   the marker is due, or nil."
  [store session-id now trigger-for]
  (when (store/mark-in-flight! store session-id)
    (try
      (let [marker (store/get-turn-marker store session-id)]
        (cond
          (not (true? (:suspended marker))) nil

          (true? (:cancelled marker))
          (do (store/clear-turn-marker! store session-id)
              (queue/finish-parked! session-id (cancellation/cancelled-result))
              nil)

          :else
          (when-let [trigger (trigger-for marker)]
            (resume-suspended! store session-id marker now trigger)
            true)))
      (finally
        (store/clear-in-flight! store session-id)
        (cancellation/discard-pending! session-id)))))

(defn wake-on-login!
  "Resumes the session's parked turn now if a fresh login cleared what it parked
   on. Input arriving after a login calls this rather than wait for the sweep,
   which a process without the turn worker never runs."
  [store session-id]
  (when (and (store/parked? store session-id)
             (login-due? session-id (store/get-turn-marker store session-id)))
    (drive-parked! store session-id (clock nil)
                   #(when (login-due? session-id %) :login))))

(defn sweep-weather!
  "Re-drive suspended turns whose :retry-at has passed or whose provider has a
   fresh login. Posts one attention notice when a park exceeds
   :turn :suspended-attention-ms."
  [{:keys [session-store cfg now trigger]
    :or   {trigger :sweep}}]
  (when session-store
    (let [now*         (clock now)
          attention-ms (or (get-in cfg [:turn :suspended-attention-ms]) default-attention-ms)
          trigger-for  (fn [session-id marker]
                         (cond (retry-due? marker now*)        trigger
                               (login-due? session-id marker) :login))]
      ;; Orphaned markers only: a session whose turn is in flight is already
      ;; being driven — by the turn queue after boot resume handed it over, or
      ;; by a previous tick that is still running — and must not be driven a
      ;; second time (isaac-f3hq).
      (doseq [marker (store/orphaned-turn-markers session-store)
              :when (true? (:suspended marker))
              :let [session-id (or (:session-id marker) (:session marker))]]
        ;; Per record: one marker that throws (bad :retry-at, a resume failure)
        ;; must not stop the sweep from reaching the records after it.
        (try
          (when (or (true? (:cancelled marker))
                    (attention-due? marker now* attention-ms)
                    (trigger-for session-id marker))
            (drive-parked! session-store session-id now*
                           (fn [marker]
                             (when (attention-due? marker now* attention-ms)
                               (post-attention! session-store session-id marker cfg now*))
                             (trigger-for session-id marker))))
          (catch Exception e
            (log/error :turn/sweep-record-failed
                       :session-id (str session-id)
                       :ex-class (.getName (class e)))))))))

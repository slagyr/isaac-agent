(ns isaac.agent.session.store.spi
  (:require
    [clojure.string :as str]
    [isaac.foundation.naming :as naming]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]))

;; session.store is a dependency of config.install, so it reads the config
;; snapshot directly from nexus rather than requiring isaac.agent.config.
(defn- config-snapshot []
  (some-> (nexus/get :config) deref))

(defprotocol SessionStore
  (open-session! [this name opts])
  (delete-session! [this name])
  (rename-session! [this old-name new-name])
  ;; Listings and queries are index-backed; never open individual session files or transcripts.
  (list-sessions [this])
  (query-sessions [this opts])
  (list-sessions-by-agent [this agent])
  (most-recent-session [this])
  (get-session [this name])
  (get-transcript [this name])
  (active-transcript [this name])
  (chronicle-transcript [this name])
  (update-session! [this name updates])
  (append-message! [this name message])
  (append-ack! [this name ack])
  (append-error! [this name error])
  (append-compaction! [this name compaction])
  (append-reckoning! [this name reckoning])
  (append-checkpoint! [this name checkpoint])
  (rotate-transcript! [this name])
  (splice-compaction! [this name compaction])
  (truncate-after-compaction! [this name])
  ;; Durable turn markers (isaac-7li9): resume ROUTING for an in-flight turn,
  ;; kept at sessions/turns/<session-id>.edn (a store-private detail). The bridge
  ;; is the only writer. `turn-markers` returns each marker map (including its
  ;; :session-id).
  (record-turn-marker! [this session-id marker])
  (clear-turn-marker! [this session-id])
  (get-turn-marker [this session-id])
  ;; Polling path: a missing id must not walk every session directory.
  (get-cancellation-marker [this session-id])
  (claim-running-turn! [this session-id crew turn-id])
  (clear-running-turn! [this session-id])
  (running-turn-entry [this session-id])
  (running-turn-entries [this])
  (prune-running-turns! [this])
  (turn-markers [this])
  (default-session [this crew opts])
  (repair-transcript! [this session-id])
  ;; Operator cancel (isaac-jejt): stamp :cancelled on an existing marker.
  ;; No marker → false, create nothing.
  (request-cancel! [this session-id]))

(defn- name->id
  "Convert a display name to a session ID slug, matching the store's key format."
  [s]
  (let [slug (-> (or s "")
                 str/lower-case
                 (str/replace #"[^a-z0-9]+" "-")
                 (str/replace #"^-+|-+$" ""))]
    (if (str/blank? slug) "session" slug)))

(defn canonical-session-key
  "The store's identity for a session name or id. Leave absent keys alone;
   a missing name must never address a session literally named 'session'."
  [key]
  (if (and (string? key) (not (str/blank? key)))
    (name->id key)
    key))

(defonce ^:private in-flight* (atom {}))

(defn mark-in-flight!
  ([store session-id] (mark-in-flight! store session-id nil))
  ([store session-id turn-id]
   (let [session-id (name->id session-id)
        crew-name (:crew (get-session store session-id))
        [old new] (swap-vals! in-flight*
                              update store
                              (fn [state]
                                (let [state    (or state {})
                                      sessions (or (:sessions state) {})]
                                  (if (contains? sessions session-id)
                                    state
                                    (assoc state :sessions (assoc sessions session-id crew-name))))))]
    (if (and (not (contains? (get-in old [store :sessions] {}) session-id))
               (contains? (get-in new [store :sessions] {}) session-id))
      (if (claim-running-turn! store session-id crew-name turn-id)
        true
        (do (swap! in-flight* update-in [store :sessions] dissoc session-id) false))
      false))))

(defn clear-in-flight! [store session-id]
  (let [session-id (name->id session-id)]
    (when (contains? (get-in @in-flight* [store :sessions] {}) session-id)
      (clear-running-turn! store session-id))
    (swap! in-flight*
           update store
           (fn [state]
             (let [sessions (dissoc (or (:sessions state) {}) session-id)]
               (when (seq sessions)
                 (assoc (or state {}) :sessions sessions)))))))

(defn in-flight? [store session-id]
  (contains? (get-in @in-flight* [store :sessions] {}) (name->id session-id)))

(defn parked-marker?
  "A marker that holds its session for an interrupted turn. A cancelled one
   holds nothing: its turn never resumes."
  [marker]
  (and (true? (:suspended marker)) (not (true? (:cancelled marker)))))

(defn parked?
  "True while a parked turn holds the session."
  [store session-id]
  (and (satisfies? SessionStore store)
       (parked-marker? (get-turn-marker store session-id))))

(defn claim-unparked!
  "Reserves the session for new input. Refused while a parked turn holds it.
   The marker is read under the reservation: a turn parks before it releases
   the session, so a check made first could miss the park."
  [store session-id]
  (and (mark-in-flight! store session-id)
       (or (not (parked? store session-id))
           (do (clear-in-flight! store session-id) false))))

(defn unblock!
  "Lets a session whose compaction kept failing take turns again, with its whole
   budget of compaction attempts: the block alone would return at the next failure.
   True when it was blocked, false when it was not, nil when there is no such session."
  [store session-id]
  (when-let [{:keys [id block]} (get-session store session-id)]
    (if block
      (do (update-session! store id {:block nil :compaction {:consecutive-failures 0}}) true)
      false)))

(defn running-turn?
  "Operator-visible activity, including a turn owned by another process.
   The local reservation remains separate: only the owning process can release it."
  [store session-id]
  (boolean (running-turn-entry store (name->id session-id))))

(defn running-turn-ids [store]
  (into #{} (keep :session) (running-turn-entries store)))

(defn in-flight-anywhere?
  "True when session-id is in flight in any store. For callers that hold no
   store reference, e.g. a cancel arriving from a comm."
  [session-id]
  (boolean (some #(contains? (:sessions %) (name->id session-id)) (vals @in-flight*))))

(defn in-flight-sessions [store]
  (vec (keys (get-in @in-flight* [store :sessions] {}))))

(defn orphaned-turn-markers
  "Turn markers with no live in-memory in-flight entry for their session (D4):
   after a restart the atom is empty so every surviving marker is an orphan; at
   runtime a live turn always has its atom entry so it can never be an orphan."
  [store]
  (remove #(in-flight? store (:session-id %)) (turn-markers store)))

(defn in-flight-count [store crew-name]
  (->> (vals (get-in @in-flight* [store :sessions] {}))
       (filter #(= crew-name %))
       count))

(defn can-dispatch? [store session-id]
  (not (in-flight? store session-id)))

(defn- keyword-tag [tag]
  (cond
    (keyword? tag) tag
    (string? tag) (keyword tag)))

(defn tags->set
  "Nil becomes #{}. A set, vector, list, or seq becomes the set of its
   members as keywords: strings become keywords and keywords stay.
   Anything else is returned unchanged so a caller can refuse it."
  [tags]
  (cond
    (nil? tags) #{}
    (or (set? tags) (sequential? tags))
    (let [members (map keyword-tag tags)]
      (if (every? keyword? members)
        (set members)
        tags))
    :else tags))

(defn tags-of [session]
  (tags->set (:tags session)))

(defn has-tag? [session tag]
  (contains? (tags-of session) tag))

(defn by-tags [store tag-set]
  (->> (list-sessions store)
       (filter (fn [session]
                 (every? #(has-tag? session %) tag-set)))))

;; ----- Impl factory registry -----
;; Each impl namespace (memory/file/index) implements SessionStore (so requires
;; this ns) and registers its create-store fn at load time. We can't require
;; them from here without forming a cycle.
(defonce ^:private factories* (atom {}))

(defn register-factory!
  "Each session store impl namespace calls this at load time."
  [impl-kw factory]
  (swap! factories* assoc impl-kw factory))

(def ^:private default-impl :ednl-dir)
(def ^:private impl->ns
  {:memory            'isaac.agent.session.store.memory
   default-impl       'isaac.agent.session.store.sidecar
   :jsonl-edn-sidecar 'isaac.agent.session.store.sidecar})

(defn create
  "Create a SessionStore for the given state directory and impl keyword.
   :memory   — in-memory store (ephemeral, fast)
   :ednl-dir — directory store with current.ednl (default)"
  ([root] (create root default-impl))
  ([root impl]
    (let [factory (or (get @factories* impl)
                      (when-let [ns-sym (get impl->ns impl)]
                        ;; Lazy-load the impl ns only when no test/runtime
                        ;; factory was registered first.
                        (require ns-sym)
                        (get @factories* impl)))]
      (if factory
        (factory root)
        (throw (ex-info (str "no session store factory for impl " impl)
                        {:impl impl :registered (vec (sort (keys @factories*)))}))))))

(defrecord SessionDomain [session-store]
  naming/NamedDomain
  (name-taken? [_ name]
    (some? (get-session session-store (name->id name)))))

(defn- naming-strategy-kw [cfg]
  (let [value (get-in cfg [:sessions :naming-strategy])]
    (cond (keyword? value) value
          (string? value)  (keyword value)
          :else            :adjective-noun)))

(defn make-naming-strategy
  "Build a long-lived NameStrategy record from config, root, a live session store, and fs."
  [cfg root session-store fs*]
  (case (naming-strategy-kw cfg)
    :sequential (naming/->SequentialStrategy root "sessions" "session-" fs*)
    (naming/->AdjectiveNounStrategy (->SessionDomain session-store) naming/adjectives naming/nouns)))

(defn registered-store
  "Returns the session store registered in the system, or nil."
  []
  (nexus/get-in [:sessions :store]))

(defn ensure-naming-strategy!
  "Returns the registered naming strategy, building and caching it from config if not yet present."
  [root fs*]
  (or (nexus/get-in [:sessions :naming-strategy])
      (let [cfg   (or (config-snapshot) {})
            strat (make-naming-strategy cfg root (registered-store) fs*)]
        (nexus/register! [:sessions :naming-strategy] strat)
        strat)))

(defn mint-name
  "A fresh session name from the configured naming strategy. The agent owns
   session naming: every path that opens a session without a caller-supplied
   identifier mints here, so a policy is only ever handed a name it was given."
  ([] (mint-name (nexus/get :root)))
  ([root]
   (naming/generate (ensure-naming-strategy! root (or (nexus/get :fs) (fs/instance))))))

(defn register-store!
  "Registers store in the system under [:sessions :store], preserving other :sessions values."
  [store]
  (nexus/register! [:sessions :store] store))


(defn register!
  "Create a store and naming strategy from config and register them in the system under :sessions.
   Reads :sessions :store and :sessions :naming-strategy from cfg."
  [cfg root]
  (let [impl     (get-in cfg [:sessions :store] default-impl)
        fs*      (fs/instance)
        store    (create root impl)
        strategy (make-naming-strategy cfg root store fs*)]
    (nexus/register! [:sessions] {:store store :naming-strategy strategy})
    store))

(ns isaac.agent.turn.queue
  "Durable waiting room for held turn requests. Mirrors comm.delivery.queue
   (edn under the isaac root) without sharing its store."
  (:require
    [clojure.edn :as edn]
    [clojure.pprint :as pprint]
    [clojure.string :as str]
    [isaac.agent.identifiers :as identifiers]
    [isaac.agent.tool.memory :as memory]
    [isaac.agent.turn.store :as store]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log])
  (:import
    (java.time Instant)
    (java.util UUID)))

(defn- write-edn [value]
  (binding [*print-namespace-maps* false]
    (with-out-str (pprint/pprint value))))

(def ^:dynamic *root* nil)

;; Bound only while a crew's tool executes; carry-over enqueues happen outside this scope.
(def ^:dynamic *delegator* nil)

(defn- runtime-root []
  (or *root* (loader/root) (throw (ex-info "turn queue requires :root" {}))))

(defn- filesystem []
  (or (fs/instance) (throw (ex-info "turn.queue requires :fs in system" {}))))

(defn- held-dir []
  (str (runtime-root) "/turns"))

(defn- held-path [id]
  (str (held-dir) "/" id ".edn"))

(defn- new-id []
  (-> (str (UUID/randomUUID))
      (str/replace "-" "")
      (subs 0 8)))

(defn- normalize-record [record]
  (let [sender (or (:from record) {:kind :submit})]
    (-> record
      (assoc :from sender)
      (cond-> (and (= :handle (:kind sender)) (nil? (:for record))) (assoc :for sender))
      (update :id #(or % (new-id)))
      (update :state #(or % :held))
      (update :created-at #(or % (str (memory/now)))))))

;; A live comm channel cannot be written to an EDN record, but a turn parked
;; by a still-running process (a continuation, isaac-xpkf) should wake on the
;; channel that asked for it. The channel is a process-local attachment keyed
;; by record id: present while this process lives, gone after a restart, when
;; the turn wakes comm-less exactly like a resumed one.
(defonce ^:private live-comms* (atom {}))

(defn live-comm [id]
  (get @live-comms* id))

(defn forget-live-comm! [id]
  (swap! live-comms* dissoc id))

(defn- read-record [path]
  (let [fs* (filesystem)]
    (when (fs/exists? fs* path)
      (let [record (edn/read-string (fs/slurp fs* path))]
        (if (map? record)
          (into {} (map (fn [[k v]] [(if (keyword? k) k (keyword k)) v]) record))
          record)))))

(defn enqueue! [record]
  (let [fs*    (filesystem)
        comm   (:comm record)
        record (normalize-record (if *delegator*
                                   (cond-> (assoc (dissoc record :comm :for)
                                                  :from {:kind :crew :id (:crew *delegator*)})
                                     (:for *delegator*) (assoc :for (:for *delegator*)))
                                   (dissoc record :comm)))
        index  (:module-index (loader/snapshot "turn enqueue"))
        record (cond-> record
                 (:from record) (update :from #(identifiers/identify index %))
                 (:for record) (update :for #(identifiers/identify index %)))
        path   (held-path (:id record))]
    (fs/mkdirs fs* (fs/parent path))
    (let [accepted (store/submit! (store/file-store fs* (runtime-root)) record)]
      (when comm
        (swap! live-comms* assoc (:id accepted) comm))
      (log/info :turn.queue/held
                :id (:id accepted)
                :session (:session accepted))
      accepted)))

(defn read-held [id]
  (read-record (held-path id)))

(defn delete-held! [id]
  (forget-live-comm! id)
  (store/update-turn! (store/file-store (filesystem) (runtime-root)) id {:state :finished :outcome :ok}))

(defn list-held []
  (let [fs* (filesystem)
        dir (held-dir)]
    (if-let [children (fs/children fs* dir)]
      (->> children
           (filter #(str/ends-with? % ".edn"))
           (map #(read-record (str dir "/" %)))
           (filter #(contains? #{:queued :held :waiting-session} (:state %)))
           (sort-by :created-at)
           vec)
      [])))


(defn waiting-groups
  "Waiting requests for one session, coalesced by their non-nil grouping key.
   Groups retain the first request's arrival position; requests with no key each
   remain a separate group."
  [session]
  (let [waiting (filter #(and (= session (:session %))
                              (= :waiting-session (:state %)))
                        (list-held))]
    (reduce (fn [groups record]
              (let [key (:coalesce-key record)]
                (if key
                  (if-let [i (first (keep-indexed #(when (= key (:coalesce-key (first %2))) %1) groups))]
                    (update groups i conj record)
                    (conj groups [record]))
                  (conj groups [record]))))
            []
            waiting)))

;; A running turn that can take input while its model works (a provider-driven
;; loop) listens here. The announcement is process-local and carries no record:
;; the store stays the source of truth, and nobody has to poll it (isaac-vsed).
(defonce ^:private waiting-listeners* (atom {}))

(defn on-waiting!
  "Calls f, with no arguments, each time a request starts waiting on session.
   Returns a function that stops the calls."
  [session f]
  (let [token (Object.)]
    (swap! waiting-listeners* assoc-in [session token] f)
    (fn []
      (swap! waiting-listeners*
             (fn [listeners]
               (let [left (dissoc (get listeners session) token)]
                 (if (seq left) (assoc listeners session left) (dissoc listeners session)))))
      nil)))

(defn announce-waiting!
  "Tells the session's running turn that a request now waits on it."
  [session]
  (doseq [f (vals (get @waiting-listeners* session))]
    (try
      (f)
      (catch Exception e
        (log/warn :turn/waiting-listener-failed :session session :ex-class (.getName (class e)))))))

(defn all-turns []
  (store/list-turns (store/file-store (filesystem) (runtime-root))))

(declare transition-turn!)

(defn join-waiting!
  "Lets everything now waiting on session join its running turn, whatever each
   request or the crew chose. A request that started meanwhile is left alone.
   Returns how many will join."
  [session]
  (let [joined (->> (waiting-groups session)
                    (mapcat identity)
                    (keep #(transition-turn! (:id %) #{:waiting-session} {:mid-turn-input :join}))
                    count)]
    (when (pos? joined)
      (log/info :turn/joining :session session :count joined)
      (announce-waiting! session))
    joined))

(defn with-turn-lock [f]
  (store/with-turn-lock (runtime-root) f))

(defn update-turn! [id attrs]
  (store/update-turn! (store/file-store (filesystem) (runtime-root)) id attrs))

(defn transition-turn! [id from-states attrs]
  (store/transition-turn! (store/file-store (filesystem) (runtime-root)) id from-states attrs))

(def reply-limit
  "Most characters of a turn's final reply kept on its record."
  32768)

(defn reply-attrs
  "The final reply of a turn that ended well, for its record. The live comm
   that would carry it is process-local; after a restart the record is the
   only place a later reader (a cron tick) can find it."
  [result]
  (let [text (or (:content result) (get-in result [:response :content]))]
    (when (and (string? text)
               (not (:error result))
               (not= "suspended" (:stopReason result))
               (not (str/blank? text)))
      (if (> (count text) reply-limit)
        {:reply (subs text 0 reply-limit) :reply-truncated? true :reply-chars (count text)}
        {:reply text}))))

(defn parked?
  "A queued record parked on provider weather. Subagent records are closed by
   their own observer, so they never count."
  [record]
  (and (= :suspended (:state record))
       (not= :subagent (get-in record [:origin :kind]))))

(defn parked-record
  "The session's latest weather-parked record: the one its turn marker carries.
   all-turns is already ordered by :created-at."
  [session]
  (->> (all-turns)
       (filter #(and (= session (:session %)) (parked? %)))
       last))

(defn- ended-attrs [result]
  (cond
    (= "cancelled" (:stopReason result)) {:outcome :cancelled}
    (:error result) {:outcome :error :reason (or (:message result) (name (:error result)))}
    :else (merge {:outcome :ok} (reply-attrs result))))

(defn finish-parked!
  "Closes the session's parked record once its weather resume ends or it is
   cancelled, as process-record! would have. The resume runs on the null comm, so nobody got
   the reply: it is kept on the record for a later reader (a cron tick)."
  [session result]
  (when-let [record (parked-record session)]
    (transition-turn! (:id record) #{:suspended}
                      (assoc (ended-attrs result) :state :finished))))

(defn claim! [id]
  (store/claim! (store/file-store (filesystem) (runtime-root)) id))

;; region ----- Stored replies -----

;; A comm-less woken turn keeps its final reply on its record (:reply) so a
;; later reader can deliver it. That is a second copy of transcript text, so
;; it is dropped once delivered, when its session is deleted, and after
;; reply-ttl-ms. The record keeps why and when (:reply-cleared,
;; :reply-cleared-at) and the reply's length (:reply-chars), never the text.

(def reply-ttl-ms
  "How long an undelivered stored reply outlives its turn: eight days, one
   weekly cron interval plus a day, so a weekly job's next tick still finds it."
  (* 8 24 60 60 1000))

(defn- without-reply [record reason now]
  (-> record
      (dissoc :reply)
      (assoc :reply-cleared reason
             :reply-cleared-at (str now)
             :reply-chars (or (:reply-chars record) (count (:reply record))))))

(defn clear-reply!
  "Drops a record's stored reply text. reason is :delivered, :session-deleted
   or :expired. A record with no stored reply is left untouched (nil)."
  [id reason]
  (let [now (memory/now)]
    (store/swap-turn! (store/file-store (filesystem) (runtime-root)) id
                      #(when (contains? % :reply) (without-reply % reason now)))))

(defn- clear-replies! [pred reason]
  (let [cleared (->> (all-turns)
                     (filter pred)
                     (keep #(clear-reply! (:id %) reason))
                     count)]
    (when (pos? cleared)
      (log/info :turn.queue/replies-cleared :reason reason :count cleared))
    cleared))

(defn clear-session-replies!
  "Drops the stored replies of a deleted session's turns. Returns the count."
  [session]
  (clear-replies! #(= session (:session %)) :session-deleted))

(defn- epoch-ms [iso]
  (try (.toEpochMilli (Instant/parse iso)) (catch Exception _ nil)))

(defn expire-replies!
  "Drops stored replies of turns that finished more than reply-ttl-ms before
   now. Returns the count."
  [^Instant now]
  (let [cutoff (- (.toEpochMilli now) reply-ttl-ms)]
    (clear-replies! #(when-let [at (epoch-ms (:finished-at %))] (< at cutoff)) :expired)))

;; endregion ^^^^^ Stored replies ^^^^^

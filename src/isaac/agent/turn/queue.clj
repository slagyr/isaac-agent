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

(defn all-turns []
  (store/list-turns (store/file-store (filesystem) (runtime-root))))

(defn with-turn-lock [f]
  (store/with-turn-lock (runtime-root) f))

(defn update-turn! [id attrs]
  (store/update-turn! (store/file-store (filesystem) (runtime-root)) id attrs))

(defn transition-turn! [id from-states attrs]
  (store/transition-turn! (store/file-store (filesystem) (runtime-root)) id from-states attrs))

(defn claim! [id]
  (store/claim! (store/file-store (filesystem) (runtime-root)) id))

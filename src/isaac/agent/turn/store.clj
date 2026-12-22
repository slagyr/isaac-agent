(ns isaac.agent.turn.store
  "Durable turn records. File writers serialize across processes on a root."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.pprint :as pprint]
    [clojure.string :as str]
    [isaac.agent.tool.memory :as memory]
    [isaac.foundation.fs :as fs])
  (:import (java.nio.channels FileChannel)
           (java.nio.file Paths StandardOpenOption)))

(defprotocol TurnStore
  (submit! [store record])
  (read-turn [store id])
  (list-turns [store])
  (update-turn! [store id attrs])
  (transition-turn! [store id from-states attrs])
  (swap-turn! [store id f]
    "Replaces a record with (f record) under the store's lock. When f returns
     nil the record is left as it was. Returns the written record or nil.")
  (claim! [store id]))

(defn- write-edn [record]
  (binding [*print-namespace-maps* false]
    (with-out-str (pprint/pprint record))))

(defn- path [root id] (str root "/turns/" id ".edn"))

(defonce ^:private locks* (atom {}))

(defn- lock-for [root]
  (get (swap! locks* update root #(or % (Object.))) root))

(def ^:dynamic *held-roots* #{})

;; turns/.store.lock is the cross-process lock file and is left on disk on
;; purpose: deleting it would race a process about to open it.
(defn- with-os-lock [root f]
  (let [dir (Paths/get (str root "/turns") (make-array String 0))]
    (java.nio.file.Files/createDirectories dir (make-array java.nio.file.attribute.FileAttribute 0))
    (with-open [channel (FileChannel/open (.resolve dir ".store.lock")
                                     (into-array java.nio.file.OpenOption
                                                 [StandardOpenOption/CREATE StandardOpenOption/WRITE]))
                lock (.lock channel)]
      (f))))

(defn- writable-dir? [dir]
  (and (.isDirectory dir) (.canWrite dir)))

(defn- real-root?
  "The OS lock lives in the directory that holds the lock file, root/turns, so
   the decision is made on that directory and not on the root. A turns/
   directory that does not exist yet still qualifies when its nearest existing
   ancestor is writable, so the first write on a new root locks too. A turns/
   that exists and is not writable does not: the write then fails with the
   filesystem's own error instead of proceeding unlocked. Both arities call
   this, so they cannot disagree."
  [root]
  (try
    (let [dir (io/file (str root "/turns"))]
      (or (writable-dir? dir)
          (and (not (.exists dir))
               (writable-dir? (loop [parent (.getParentFile dir)]
                                (cond (nil? parent) nil
                                      (.exists parent) parent
                                      :else (recur (.getParentFile parent))))))))
    (catch Throwable _ false)))

(defn- os-lock? [filesystem root]
  (and (instance? isaac.foundation.fs.RealFs filesystem) (real-root? root)))

(defn- active-os-lock?
  "The one-arity path has no filesystem of its own, so it resolves the one the
   nexus holds, the way queue/filesystem does. No filesystem installed is an
   error, not a reason to skip the lock: the throw propagates. A nexus holding
   RealFs takes the OS lock exactly when turns/ is a real writable directory (or
   will be, under a writable ancestor); any other filesystem stays JVM-local."
  [root]
  (os-lock? (fs/instance) root))

(defn with-turn-lock
  ([root f] (with-turn-lock root (active-os-lock? root) f))
  ([root real-fs? f]
   (locking (lock-for root)
     (if (contains? *held-roots* root)
       (f)
       (binding [*held-roots* (conj *held-roots* root)]
         (if real-fs? (with-os-lock root f) (f)))))))

(deftype FileStore [fs root lock]
  TurnStore
  (read-turn [_ id]
    (when-let [s (fs/slurp fs (path root id))]
      (let [record (edn/read-string s)]
        (into {} (map (fn [[k v]] [(if (keyword? k) k (keyword k)) v]) record)))))
  (list-turns [this]
    (->> (fs/children fs (str root "/turns"))
         (filter #(str/ends-with? % ".edn"))
         (keep #(read-turn this (subs % 0 (- (count %) 4))))
         (sort-by :created-at)
         vec))
  (submit! [this record]
    (with-turn-lock root (os-lock? fs root)
      (fn []
        (if-let [existing (when-let [key (:key record)]
                            (first (filter #(= key (:key %)) (list-turns this))))]
          (assoc existing :already-accepted? true)
          (do
            (fs/mkdirs fs (str root "/turns"))
            (fs/spit fs (path root (:id record)) (write-edn record))
            record)))))
  (update-turn! [this id attrs]
    (with-turn-lock root (os-lock? fs root)
      (fn []
        (when-let [record (read-turn this id)]
          (let [updated (cond-> (merge record attrs)
                          (and (= :finished (:state attrs)) (nil? (:finished-at record)))
                          (assoc :finished-at (str (memory/now))))]
            (fs/spit fs (path root id) (write-edn updated))
            updated)))))
  (transition-turn! [this id from-states attrs]
    (with-turn-lock root (os-lock? fs root)
      (fn []
        (when-let [record (read-turn this id)]
          (when (if (set? from-states) (contains? from-states (:state record)) (from-states record))
            (update-turn! this id attrs))))))
  (swap-turn! [this id f]
    (with-turn-lock root (os-lock? fs root)
      (fn []
        (when-let [updated (some-> (read-turn this id) f)]
          (fs/spit fs (path root id) (write-edn updated))
          updated))))
  (claim! [this id]
    (transition-turn! this id #{:queued :held :waiting-session}
                      {:state :running :started-at (str (memory/now))})))

(defn file-store [fs root]
  (->FileStore fs root (lock-for root)))

(deftype MemoryStore [state]
  TurnStore
  (read-turn [_ id] (get @state id))
  (list-turns [_] (->> (vals @state) (sort-by :created-at) vec))
  (submit! [this record]
    (locking state
      (if-let [existing (when-let [key (:key record)]
                          (first (filter #(= key (:key %)) (list-turns this))))]
        (assoc existing :already-accepted? true)
        (do (swap! state assoc (:id record) record) record))))
  (update-turn! [this id attrs]
    (locking state
      (when (read-turn this id)
        (swap! state update id merge attrs)
        (read-turn this id))))
  (swap-turn! [this id f]
    (locking state
      (when-let [updated (some-> (read-turn this id) f)]
        (swap! state assoc id updated)
        updated)))
  (transition-turn! [this id from-states attrs]
    (locking state
      (when-let [record (read-turn this id)]
        (when (if (set? from-states) (contains? from-states (:state record)) (from-states record))
          (update-turn! this id attrs)))))
  (claim! [this id]
    (transition-turn! this id #{:queued :held :waiting-session}
                      {:state :running :started-at (str (memory/now))})))

(defn memory-store [] (->MemoryStore (atom {})))

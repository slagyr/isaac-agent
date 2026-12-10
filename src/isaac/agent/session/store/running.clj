(ns isaac.agent.session.store.running
  "Cross-process, ephemeral running-turn ownership. Durable turn markers remain the resume source."
  (:require
    [clojure.edn :as edn]
    [clojure.string :as str]
    [isaac.foundation.fs :as fs])
  (:import
    (java.lang ProcessHandle)
    (java.net InetAddress)
    (java.nio.file FileAlreadyExistsException Files Paths StandardOpenOption)
    (java.time Instant)
    (java.util UUID)))

(defn directory [root] (str root "/sessions/.running"))

(defn path [root id] (str (directory root) "/" id ".edn"))

(defn- host [] (try (.getHostName (InetAddress/getLocalHost)) (catch Exception _ "unknown")))

(defn- live? [entry]
  (and (map? entry) (:session entry) (number? (:pid entry))
       (or (not= (host) (:host entry))
           (try (boolean (some-> (ProcessHandle/of (long (:pid entry))) (.isPresent)))
                (catch Exception _ false)))))

(defn- read-entry [fs* root name]
  (when (str/ends-with? name ".edn")
    (try
      (let [entry (edn/read-string (fs/slurp fs* (str (directory root) "/" name)))]
        (when (and (= (str (:session entry) ".edn") name) (live? entry)) entry))
      (catch Exception _ nil))))

(defn entries [root fs*]
  (->> (fs/children fs* (directory root))
       (keep #(read-entry fs* root %))
       vec))

(defn entry [root id fs*]
  (when (fs/exists? fs* (path root id))
    (read-entry fs* root (str id ".edn"))))

(defn prune! [root fs*]
  (doseq [name (fs/children fs* (directory root))
          :when (str/ends-with? name ".edn")
          :let [path (str (directory root) "/" name)
                text (fs/slurp fs* path)]
          :when (and text (not (read-entry fs* root name)))]
    ;; Recheck before deletion: another process may have claimed the same id
    ;; since the stale entry was read.
    (when (= text (fs/slurp fs* path))
      (fs/delete fs* path))))

(defn- create! [fs* path content]
  (if (some? (fs/cache-token fs*))
    (locking fs*
      (when-not (fs/exists? fs* path)
        (fs/spit fs* path content)
        true))
    (try
      (Files/writeString (Paths/get path (make-array String 0)) content
                         (into-array java.nio.file.OpenOption [StandardOpenOption/CREATE_NEW StandardOpenOption/WRITE]))
      true
      (catch FileAlreadyExistsException _ false))))

(defn claim! [root id crew turn-id fs*]
  (let [entry {:session id :crew crew :pid (.pid (ProcessHandle/current))
               :host (host) :started-at (str (Instant/now)) :turn-id (or turn-id (str (UUID/randomUUID)))}
        target (path root id)]
    (fs/mkdirs fs* (directory root))
    (when (create! fs* target (pr-str entry))
      entry)))

(defn clear! [root id turn-id fs*]
  ;; The same process can own consecutive turns. A delayed cleanup from the
  ;; first turn must not delete the second turn's claim.
  (when-let [current (entry root id fs*)]
    (when (and (= (.pid (ProcessHandle/current)) (:pid current))
               (= (host) (:host current))
               (= turn-id (:turn-id current)))
      (fs/delete fs* (path root id)))))

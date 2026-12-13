;; mutation-tested: 2026-05-06
(ns isaac.agent.session.store.sidecar
  "The default SessionStore: one session.edn + EDNL transcript per session,
   nested under sessions/<crew>/<id>/. `write-sidecar!` is the sole writer
   of that sidecar file, and is where a crew change relocates the directory
   (isaac-2jjb) — see isaac.agent.session.store.impl-common's docstring for the
   relocate-vs-resolve-by-id rationale."
  (:require
    [isaac.foundation.fs :as fs]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.session.store.running :as running]
    [isaac.agent.session.store.impl-common :as c]
    [isaac.agent.tool.memory :as memory])
  (:import
    (java.time Instant ZoneOffset)
    (java.time.format DateTimeFormatter)))

;; region ----- Impl-specific -----

(def ^:private ts-formatter
  (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss"))

(defn- now-iso []
  (.format ts-formatter (.atOffset (memory/now) ZoneOffset/UTC)))

(defn- ms->iso [ms]
  (.format ts-formatter (.atOffset (Instant/ofEpochMilli ms) ZoneOffset/UTC)))

(defn- normalize-timestamp [ts] (c/normalize-timestamp ms->iso ts))

(defn- runtime-fs! []
  (or (fs/instance) (throw (ex-info "sidecar session store requires explicit fs or installed runtime :fs" {}))))

;; endregion ^^^^^ Impl-specific ^^^^^

;; region ----- Helpers -----

(defn session-id [identifier] (c/session-id identifier))

(defn- with-session-defaults [entry]
  (c/with-session-defaults now-iso normalize-timestamp entry))

(defn- read-sidecar-store [root fs]
  (c/read-sidecar-store with-session-defaults root fs))

;; endregion ^^^^^ Helpers ^^^^^

;; region ----- Storage -----

(defn- write-sidecar! [root {:keys [id] :as entry} fs]
  (let [loc         (c/resolve-session-loc root id fs)
        old-crew    (:crew loc)
        old-dir     (:dir loc)
        crew        (or (:crew entry) old-crew)
        ;; A crew change (isaac-2jjb) relocates the directory before the
        ;; record is (re)written, so the write below always lands the entry
        ;; where it now belongs — never in the old crew's folder with a new
        ;; :crew value pointing somewhere that was never created.
        relocating? (and old-dir old-crew (not= (name crew) (name old-crew)))
        target-dir  (c/session-dir root crew id)
        _           (when relocating?
                      (c/relocate-session-dir! fs old-dir target-dir))
        dir         (if relocating? target-dir (or old-dir target-dir))
        path        (str dir "/session.edn")]
    (c/atomic-spit! fs path
                    (c/write-edn (dissoc entry :session-file :effective-history-offset)))
    (c/upsert-index-row! fs root id
                         (cond-> (assoc (c/listing-row entry) :crew crew)
                           (some? (get-in (c/read-index fs root) [id :preview]))
                           (assoc :preview (get-in (c/read-index fs root) [id :preview]))))))

(defn- read-session-store [root fs]
  (read-sidecar-store root fs))

(defn- update-sidecar-entry! [root identifier updater fs]
  (when-let [current (c/read-session-entry-for with-session-defaults root identifier fs)]
    (let [entry (c/conform-session! (updater current))]
      (write-sidecar! root entry fs)
      entry)))

;; endregion ^^^^^ Storage ^^^^^

;; region ----- Public API -----

(defn create-session!
  ([root identifier]
   (create-session! root identifier {} (runtime-fs!)))
  ([root identifier opts]
   (create-session! root identifier opts (runtime-fs!)))
  ([root identifier opts fs]
   (c/create-session! read-session-store
                      (fn [_store _id entry] (write-sidecar! root entry fs))
                      now-iso normalize-timestamp
                      root identifier opts fs)))

(defn- get-session [root identifier fs]
  (c/read-session-entry-for with-session-defaults root identifier fs))

(defn- get-transcript [root identifier fs]
  (c/get-transcript get-session root identifier fs))

(defn- delete-session! [root identifier fs]
  (let [store (read-session-store root fs)]
    (when-let [id (c/resolve-entry-id store identifier)]
      (let [loc  (c/resolve-session-loc root id fs)
            crew (or (:crew loc) (:crew (get store id)))
            dir  (or (:dir loc) (c/session-dir root crew id))]
        (c/delete-tree! fs dir)
        (let [idx (c/read-index fs root)]
          (c/write-index! fs root (dissoc idx id)))
        true))))

(defn- rename-session! [this root old-name new-name fs]
  (c/rename-session!
    read-session-store
    (fn [_store _old-id renamed]
      (write-sidecar! root renamed fs))
    now-iso
    #(store/in-flight? this %)
    root old-name new-name fs))

(defn update-tokens!
  ([root identifier updates]
   (update-tokens! root identifier updates (runtime-fs!)))
  ([root identifier {:keys [cache-read cache-write] :as updates} fs]
   (let [input-tokens      (:input-tokens updates)
         turn-input-tokens (or (:turn-input-tokens updates) input-tokens)
         last-input-tokens (:last-input-tokens updates)
         output-tokens     (:output-tokens updates)]
     (update-sidecar-entry! root identifier
                            (fn [entry]
                              (cond-> (-> entry
                                          (update :input-tokens + (or input-tokens 0))
                                          (assoc :turn-input-tokens (or turn-input-tokens 0))
                                          (update :output-tokens + (or output-tokens 0))
                                          (assoc :total-tokens (+ (+ (:input-tokens entry) (or input-tokens 0))
                                                                  (+ (:output-tokens entry) (or output-tokens 0)))))
                                (some? last-input-tokens) (assoc :last-input-tokens last-input-tokens)
                                cache-read                (update :cache-read (fnil + 0) cache-read)
                                cache-write               (update :cache-write (fnil + 0) cache-write)))
                            fs))))

;; endregion ^^^^^ Public API ^^^^^

;; region ----- Store type -----

(deftype SidecarSessionStore [root fs claims]
  store/SessionStore
  (open-session! [_ name opts]
    (create-session! root name opts fs))
  (delete-session! [_ name]
    (delete-session! root name fs))
  (rename-session! [this old-name new-name]
    (rename-session! this root old-name new-name fs))
  (list-sessions [_]
    (c/list-sessions read-sidecar-store root nil fs))
  (query-sessions [_ opts]
    (c/query-sessions read-sidecar-store root opts fs))
  (list-sessions-by-agent [_ agent]
    (c/list-sessions read-sidecar-store root agent fs))
  (most-recent-session [_]
    (c/most-recent-session read-sidecar-store root nil fs))
  (get-session [_ name]
    (get-session root name fs))
  (get-transcript [_ name]
    (get-transcript root name fs))
  (active-transcript [_ name]
    (c/active-transcript get-session root name fs))
  (chronicle-transcript [_ name]
    (c/chronicle-transcript get-session root name fs))
  (update-session! [_ name updates]
    (c/update-session! update-sidecar-entry! normalize-timestamp root name updates fs))
  (append-message! [_ name message]
    (c/append-message! get-session update-sidecar-entry! now-iso root name message fs))
  (append-ack! [_ name ack]
    (c/append-ack! get-session update-sidecar-entry! now-iso root name ack fs))
  (append-error! [_ name error]
    (c/append-error! get-session update-sidecar-entry! now-iso root name error fs))
  (append-compaction! [_ name compaction]
    (c/append-compaction! get-session update-sidecar-entry! now-iso root name compaction fs))
  (append-reckoning! [_ name reckoning]
    (c/append-reckoning! get-session update-sidecar-entry! now-iso root name reckoning fs))
  (append-checkpoint! [_ name checkpoint]
    (c/append-checkpoint! get-session update-sidecar-entry! now-iso root name checkpoint fs))
  (rotate-transcript! [_ name]
    (c/rotate-transcript! get-session update-sidecar-entry! now-iso root name fs))
  (splice-compaction! [_ name compaction]
    (c/splice-compaction! get-session update-sidecar-entry! now-iso root name compaction fs))
  (truncate-after-compaction! [_ name]
    (c/truncate-after-compaction! get-session root name fs))

  (record-turn-marker! [_ session-id marker]
    (c/record-turn-marker!* root session-id marker fs))
  (clear-turn-marker! [_ session-id]
    (c/clear-turn-marker!* root session-id fs))
  (get-turn-marker [_ session-id]
    (c/get-turn-marker* root session-id fs))
  (claim-running-turn! [_ session-id crew turn-id]
    (when-let [entry (running/claim! root session-id crew turn-id fs)]
      (swap! claims assoc session-id (:turn-id entry))
      true))
  (clear-running-turn! [_ session-id]
    (when-let [turn-id (get @claims session-id)]
      (running/clear! root session-id turn-id fs)
      (swap! claims dissoc session-id)))
  (running-turn-entry [_ session-id]
    (running/entry root session-id fs))
  (running-turn-entries [_]
    (running/entries root fs))
  (prune-running-turns! [_]
    (running/prune! root fs))
  (get-cancellation-marker [_ session-id]
    (c/get-cancellation-marker* root session-id fs))
  (turn-markers [_]
    (c/turn-markers* root fs))
  (default-session [_ crew _opts]
    (let [crew-id (when crew (if (keyword? crew) (name crew) (str crew)))
          recent  (or (when crew-id
                        (c/most-recent-session read-sidecar-store root crew-id fs))
                      (c/most-recent-session read-sidecar-store root nil fs))]
      (:id recent)))
  (repair-transcript! [_ session-id]
    (boolean (c/repair-torn-transcript!* root (c/session-id session-id) fs)))
  (request-cancel! [_ session-id]
    ;; boolean of {:ended :unreadable} is true, and the CLI prints "cancelled"
    ;; for exactly that. A turn whose marker was moved aside was not stamped
    ;; :cancelled, so the map is returned as it is.
    (let [result (c/request-cancel!* root session-id fs)]
      (if (map? result) result (boolean result)))))

(defn create-store
  ([root]
   (create-store root (runtime-fs!)))
  ([root fs*]
   (->SidecarSessionStore root fs* (atom {}))))

(store/register-factory! :ednl-dir #'create-store)
(store/register-factory! :jsonl-edn-sidecar #'create-store)

;; endregion ^^^^^ Store type ^^^^^

(ns isaac.agent.session.store.impl-common
  "Shared layout/persistence helpers behind every isaac.agent.session.store.*
   implementation. A session's directory is `sessions/<crew>/<id>/`
   (`session-dir`); the crew segment is a physical partition of the
   filesystem, not just a field on the record.

   Crew relocation (isaac-2jjb): `isaac sessions set <id>.crew <new>`
   changes the `:crew` field on the record. The store relocates the
   directory to match — moving the whole tree (`relocate-session-dir!`,
   wired into sidecar's `write-sidecar!`) — rather than leaving the record
   pointing at a crew whose folder was never created. Relocation was chosen
   over 'resolve session dirs by id regardless of crew' because the physical
   partition is otherwise meaningful (crew-scoped listing, disk layout,
   backup/rsync boundaries) and a resolve-only fix would leave every session
   permanently split between an old and new folder. `locate-session`'s
   scan fallback still repairs a *stale index row* pointing at the right
   folder; it does not, and must not, treat two different folders holding
   the same id as equally valid — see `add-scan-entry` /
   `:session/split-directory`, which the id being physically split reports
   as a warning instead of silently picking one out of the two."
  (:require
    [clojure.edn :as edn]
    [clojure.set :as set]
    [clojure.string :as str]
    [clojure.walk :as walk]
    [isaac.foundation.config.loader :as loader]
    [isaac.agent.config.resolve :as resolve]
    [isaac.foundation.fs :as fs]
    [isaac.agent.llm.prompt.builder :as prompt-builder]
    [isaac.foundation.logger :as log]
    [isaac.foundation.naming :as naming]
    [isaac.agent.session.schema :as session-schema]
    [isaac.agent.session.store.spi :as session-store]
    [isaac.agent.session.transcript :as transcript]
    [isaac.agent.tool.output-cap :as output-cap])
  (:import
    (java.nio.file Files FileAlreadyExistsException NoSuchFileException)
    (java.util UUID)))

;; region ----- Helpers -----

(defn new-id []
  (subs (str (UUID/randomUUID)) 0 8))

(defn new-nonce []
  (str "N0NCE-" (subs (str (UUID/randomUUID)) 0 12)))

(defn parse-long-safe [s]
  (try
    (when (string? s) (Long/parseLong s))
    (catch Exception _ nil)))

(defn normalize-timestamp [ms->iso-fn ts]
  (cond
    (number? ts) (ms->iso-fn ts)
    (string? ts) (if-let [n (parse-long-safe ts)] (ms->iso-fn n) ts)
    :else        ts))

(defn write-edn [v]
  (binding [*print-namespace-maps* false]
    (str (pr-str v) "\n")))

;; tonsky/fast-edn is JSON-speed on the JVM (Java parser). Native bb has no
;; EdnParser class — fall back to clojure.edn there.
(def ^:private fast-read-string
  (try (requiring-resolve 'fast-edn.core/read-string)
       (catch Throwable _ nil)))

(def ^:private fast-parser
  (try (requiring-resolve 'fast-edn.core/parser)
       (catch Throwable _ nil)))

(def ^:private fast-read-next
  (try (requiring-resolve 'fast-edn.core/read-next)
       (catch Throwable _ nil)))

(defn read-edn-line [s]
  (if fast-read-string
    (fast-read-string s)
    (binding [*read-eval* false]
      (edn/read-string s))))

(defn read-object-tag
  "The writer is `pr-str`. It prints a reify (a turn observer) as
  `#object[some.class ...]` because reify has no print-method, and neither
  reader knows the `object` tag: clojure.edn has no :default, and fast-edn's
  1-arity read-string uses only default-data-readers. That is the tag the live
  sweep dies on (\"No reader function for tag object\", one live turn.edn).
  The class name is not a value we can reconstruct, and a marker must not
  resume with a value it does not have, so the tag is rejected by name."
  [_value]
  (throw (ex-info "no reader function for tag object"
                  {:reason :session/turn-marker-unreadable
                   :tag    "object"})))

(defn- marker-read-opts []
  {:readers {'object read-object-tag}})

(defn read-turn-marker [s]
  (if fast-read-string
    (fast-read-string (marker-read-opts) s)
    (binding [*read-eval* false]
      (edn/read-string (marker-read-opts) s))))

(defn keywordize-map [m]
  (into {} (map (fn [[k v]] [(if (keyword? k) k (keyword k)) v]) m)))

(defn- text-blocks? [content]
  (and (vector? content)
       (every? map? content)
       (every? #(contains? % :type) content)))

(def text-content-roles #{"user"})

(defn normalize-message-content [role content]
  (if (contains? text-content-roles role)
    (cond
      (string? content) [{:type "text" :text content}]
      (text-blocks? content) content
      :else content)
    content))

(defn normalize-message [message]
  (let [role (:role message)]
    (cond-> (assoc message :content (normalize-message-content role (:content message)))
      (keyword? (:error message)) (update :error str))))

(defn ceil-chars->tokens [chars]
  (long (Math/ceil (/ (double (max 0 (long chars))) 4.0))))

(defn- text-tokens [text]
  (when (and (string? text) (not (str/blank? text)))
    (ceil-chars->tokens (count text))))

(defn- tool-call-args-text [content]
  (when (vector? content)
    (some->> content
             (filter #(= "toolCall" (:type %)))
             seq
             (map :arguments)
             (map pr-str)
             (str/join "\n"))))

(defn message-tokens [message]
  (let [role    (:role message)
        content (:content message)
        text    (text-tokens (transcript/content->text content))
        calls   (when (= "assistant" role)
                  (text-tokens (tool-call-args-text content)))]
    (if (or text calls)
      (+ (or text 0) (or calls 0))
      (when (= "toolResult" role)
        (text-tokens (str content))))))

(defn compaction-tokens [{:keys [summary turnRequest] :as compaction}]
  (text-tokens (prompt-builder/compaction-summary-text {:summary summary :turnRequest turnRequest})))

(defn stamp-message-tokens [message]
  (cond-> message
    (nil? (:tokens message)) (assoc :tokens (or (message-tokens message) 0))))

(defn slugify [s]
  (let [slug (-> (or s "")
                 str/lower-case
                 (str/replace #"[^a-z0-9]+" "-")
                 (str/replace #"^-+|-+$" ""))]
    (if (str/blank? slug) "session" slug)))

(defn session-id [identifier]
  (slugify identifier))

(defn blank-identifier?
  "True for nil or a blank string. A blank identifier means 'no id given' —
   it must never be handed to `slugify`/`session-id`, whose blank-input
   fallback (\"session\") would otherwise collide with an unrelated session
   literally named \"session\" (isaac-j95x)."
  [identifier]
  (or (nil? identifier)
      (and (string? identifier) (str/blank? identifier))))

(declare effective-config)

(defn entry-defaults [opts]
  (let [config (effective-config (:config opts))]
    (merge {:crew      (or (:crew opts) (resolve/default-crew config))
            :chat-type (or (:chat-type opts) (:chatType opts))}
           (into {} (remove (comp nil? val) opts)))))

(defn effective-config [passed-config]
  (or passed-config
      (loader/snapshot "session store config — ambient fallback when caller passes no :config")
      {}))

(defn resolve-history-retention [opts]
  (let [config (effective-config (:config opts))]
    (resolve/resolve-history-retention config
                                       (or (:crew opts) (resolve/default-crew config))
                                       (:history-retention opts))))

(defn conform-session-read [entry]
  (-> entry
      session-schema/conform-read
      session-schema/conform-read))

(defn conform-session! [entry]
  (session-schema/conform! entry))

(defn exists?* [fs path] (fs/exists? fs path))
(defn slurp* [fs path] (fs/slurp fs path))
(defn spit*! [fs path content & options] (apply fs/spit fs path content options))
(defn children* [fs path] (fs/children fs path))
(defn mkdirs*! [fs path] (fs/mkdirs fs path))
(defn delete*! [fs path] (fs/delete fs path))

;; A marker the reader rejects is renamed aside, never deleted. The bytes stay
;; on disk as <path>.unreadable-<epoch-ms> (then -<n> while that name is taken)
;; so they can be inspected, and the sweep only reads files named turn.edn, so
;; the record is logged once and then never seen again.
;;
;; No placeholder is reserved and nothing is deleted but the source, and only
;; after the destination already names the source's bytes. On the real
;; filesystem that is a hard link: Files/createLink fails atomically with
;; FileAlreadyExistsException when the destination exists, and otherwise the
;; destination names the source's inode before the source is unlinked. Files/move
;; is not used: without REPLACE_EXISTING it is check-then-rename, and with
;; ATOMIC_MOVE on POSIX it is rename(2), which replaces. A name that is taken is
;; retried with a fresh unique name. A hard link that is impossible (cross-device,
;; or a filesystem that does not support it) leaves the record where it is and
;; remembers the path, so it is logged once and not retried. There is no fallback
;; that copies, and no fallback that deletes.
(def ^:private unwritable-quarantines (atom #{}))

(defn- real-disk?
  "True when fs is the real filesystem, so a move can use java.nio. MemFs and
   any other Fs stay on fs/move: java.nio does not see their files, and a spec
   that plants a marker there would otherwise report a quarantine that never
   happened."
  [fs]
  (nil? (fs/cache-token fs)))

(defn- link-refused?
  "A link that cannot be made on this filesystem at all, as opposed to a name
   that is merely taken. Cross-device and unsupported filesystems have no
   no-clobber atomic move, so the record stays where it is."
  [e]
  (or (instance? java.lang.UnsupportedOperationException e)
      (let [m (or (.getMessage e) "")]
        (or (.contains m "cross-device")
            (.contains m "Cross-device")
            (.contains (.toLowerCase m) "not supported")))))

(defn- file-move!
  "Move source onto destination without replacing and without deleting anything
   but the source, and only after the destination already holds the source's
   bytes. On the real filesystem that is a hard link followed by an unlink of
   the source: createLink fails atomically when destination exists, so a taken
   name is refused and left byte for byte. On any other Fs the move goes
   through fs/move, which is the only place those bytes live, and a destination
   that already exists is refused first. true when the file landed at
   destination. false otherwise, and both files that still exist are left byte
   for byte as they were."
  [fs source destination]
  (if (real-disk? fs)
    (try
      (Files/createLink (java.nio.file.Paths/get destination (make-array String 0))
                        (java.nio.file.Paths/get source (make-array String 0)))
      (Files/delete (java.nio.file.Paths/get source (make-array String 0)))
      true
      (catch FileAlreadyExistsException _ false)
      (catch NoSuchFileException _ false)
      (catch java.io.IOException e
        (if (link-refused? e)
          (throw (ex-info "quarantine link impossible" {:reason :link-impossible} e))
          (throw e))))
    (if (exists?* fs destination)
      false
      (try
        (fs/move fs source destination)
        (and (not (exists?* fs source)) (exists?* fs destination))
        (catch Exception _ false)))))

(defn quarantine-name
  "A name beside path that no file occupies: <path>.unreadable-<epoch>, then
   <path>.unreadable-<epoch>-<n>. now-ms is the clock reading, so two calls in
   one millisecond still get two names. The name is only a string. Nothing is
   created here: the move claims the name atomically, and a move that never
   lands leaves no file behind."
  [fs path now-ms]
  (let [base (str path ".unreadable-" now-ms)]
    (loop [n 0]
      (let [candidate (if (zero? n) base (str base "-" n))]
        (if (exists?* fs candidate)
          (recur (inc n))
          candidate)))))

(defn quarantine-marker!
  "Rename path aside. Returns the new path, or nil when the file could not be
   moved. A vanished source, a taken name, and a directory this process cannot
   write all leave every surviving file untouched, and no new file is created
   unless the move landed. A directory that cannot be written, and a path whose
   link is impossible, are remembered, so a later call for the same path returns
   nil without trying again."
  [fs path]
  (cond
    (contains? @unwritable-quarantines path) nil
    (not (exists?* fs path)) nil
    :else
    (try
      ;; A taken name is refused and left untouched, so try the next free name
      ;; rather than reporting the quarantine failed and leaving the poisoned
      ;; record where the next sweep will see it.
      (loop [tries 8]
        (let [dest (quarantine-name fs path (System/currentTimeMillis))
              landed (when (file-move! fs path dest) dest)]
          (or landed
              (when (and (pos? tries) (exists?* fs path))
                (recur (dec tries))))))
      ;; Caught by name: babashka's analyzer cannot resolve
      ;; java.nio.file.AccessDeniedException, which is the class a directory
      ;; this process cannot write throws. Matching the name keeps the catch
      ;; on both hosts. A link that cannot be made at all is the same shape:
      ;; the record stays, and the path is remembered so it is logged once.
      (catch Exception e
        (let [cause (or (.getCause e) e)]
          (if (or (= "java.nio.file.AccessDeniedException" (.getName (class cause)))
                  (= "java.nio.file.AccessDeniedException" (.getName (class e)))
                  (= :link-impossible (:reason (ex-data e)))
                  (and (real-disk? fs)
                       (not (.canWrite (.getParentFile (java.io.File. path))))))
            (do (swap! unwritable-quarantines conj path) nil)
            (throw e)))))))

(defn reset-unwritable-quarantines!
  "Test seam. The set is process-lifetime state; a spec that plants an
   unwritable directory must start from empty or it sees the last run."
  []
  (reset! unwritable-quarantines #{}))

(defn release-running-claim!
  "Drop the cross-process running-turn claim for a session whose marker was
   just quarantined. The claim lives at <root>/sessions/.running/<id>.edn and
   is what running-turn? reads; leaving it after the marker is gone keeps the
   session in flight with nothing left to resume it. A claim is not a turn
   marker, so deleting it loses no record. root is the store root, not a path
   derived from the marker: a flat sessions/<id>/turn.edn and a nested
   sessions/<crew>/<id>/turn.edn do not share a parent count, and walking
   '..' off a flat marker lands outside the store."
  [fs root id]
  (let [claim (str root "/sessions/.running/" id ".edn")]
    (when (exists?* fs claim)
      (delete*! fs claim))))

(defonce ^:private persist-locks* (atom {}))

(defn- persist-lock [session-key]
  (get (swap! persist-locks* update session-key #(or % (Object.))) session-key))

(defn with-persist-lock
  "Serialize every persist and read of a session-key's backing files."
  [session-key f]
  (if session-key
    (locking (persist-lock session-key)
      (f))
    (f)))

(defn- session-key-from-path [path]
  (let [s (str path)]
    (or (when-let [[_ _id] (re-find #"/sessions/[^/]+/([^/]+)/" s)]
          ;; Nested layout: sessions/<crew>/<sid>/... — skip reserved names.
          (when-not (#{"recall" "turns" "index.edn"} _id)
            (when-not (re-matches #".*\.(edn|ednl|jsonl|tmp)$" _id)
              _id)))
        (when-let [[_ id] (re-find #"/sessions/([^/]+)/" s)]
          (when-not (#{"turns" "index.edn"} id)
            (when-not (re-matches #".*\.(edn|ednl|jsonl|tmp)$" id)
              id))))))

(defn atomic-spit!
  "Crash-safe whole-file rewrite: write to path.tmp then rename into place."
  [fs path content]
  (let [write (fn []
                (let [tmp (str path ".tmp")]
                  (mkdirs*! fs (fs/parent path))
                  (spit*! fs tmp content)
                  (fs/move fs tmp path)))]
    (if-let [k (session-key-from-path path)]
      (with-persist-lock k write)
      (write))))

(defn unreadable-session [session-id]
  (ex-info (str "session '" session-id "' is unreadable")
           {:reason :session/unreadable :id session-id}))

(defn delete-tree! [fs path]
  (when (exists?* fs path)
    (doseq [child (or (children* fs path) [])]
      (delete-tree! fs (str path "/" child)))
    (delete*! fs path)))

(defn move-tree! [fs source destination]
  (when (exists?* fs source)
    (if-let [kids (seq (or (children* fs source) []))]
      (do
        (mkdirs*! fs destination)
        (doseq [child kids]
          (move-tree! fs (str source "/" child) (str destination "/" child)))
        (delete-tree! fs source))
      (fs/move fs source destination))))

(defn relocate-session-dir!
  "Moves a session's whole directory (session.edn, transcript segments,
   turn marker, episodes — everything under it) from `old-dir` to `new-dir`
   for a crew reassignment (isaac-2jjb). A no-op when the two paths are the
   same.

   Refuses when `new-dir` already exists and is non-empty, throwing an
   ex-info naming both paths *before* touching either tree — the caller
   (sidecar `write-sidecar!`) runs this first, so a refusal leaves the
   session's record (and both directories) exactly as they were; nothing
   partially applies."
  [fs old-dir new-dir]
  (when (not= old-dir new-dir)
    (when (and (exists?* fs new-dir) (seq (children* fs new-dir)))
      (throw (ex-info (str "cannot relocate session: target directory already exists and is not empty: "
                           old-dir " -> " new-dir)
                      {:reason :session/relocate-collision :from old-dir :to new-dir})))
    (move-tree! fs old-dir new-dir)))

;; endregion ^^^^^ Helpers ^^^^^

;; region ----- Paths -----

(defn sessions-dir [root]
  (str root "/sessions"))

(defn crew-sessions-dir [root crew]
  (str (sessions-dir root) "/" (name crew)))

(defn session-dir
  "Session directory. 3-arity is the nested product layout
   sessions/<crew>/<sid>/. 2-arity is the pre-b6w0 flat layout
   sessions/<sid>/ (legacy reads, unit fixtures, jsonl migrate)."
  ([root session-id]
   (str (sessions-dir root) "/" session-id))
  ([root crew session-id]
   (str (crew-sessions-dir root crew) "/" session-id)))

(defn session-edn-path
  ([root session-id]
   (str (session-dir root session-id) "/session.edn"))
  ([root crew session-id]
   (str (session-dir root crew session-id) "/session.edn")))

(defn sidecar-path
  ([root session-id]
   (session-edn-path root session-id))
  ([root crew session-id]
   (session-edn-path root crew session-id)))

(defn current-transcript-path
  ([root session-id]
   (str (session-dir root session-id) "/current.ednl"))
  ([root crew session-id]
   (str (session-dir root crew session-id) "/current.ednl")))

(defn frozen-transcript-path
  ([root session-id n]
   (str (session-dir root session-id) "/" n ".ednl"))
  ([root crew session-id n]
   (str (session-dir root crew session-id) "/" n ".ednl")))

(defn transcript-path
  ([root session-id]
   (current-transcript-path root session-id))
  ([root crew session-id]
   (current-transcript-path root crew session-id)))

(defn index-path [root]
  (str (sessions-dir root) "/index.edn"))

(def ^:private reserved-session-names #{"turns" "index.edn" "recall"})

(defn- ->index-key [k]
  (if (keyword? k) (name k) (str k)))

(defn- keywordize-index-row [row]
  (let [m (if (map? row) (keywordize-map row) {})]
    (cond-> m

      (and (contains? m :crew) (keyword? (:crew m)))
      (update :crew name))))

(defonce ^:private index-cache (atom {}))

(defn- index-stamp [fs path]
  [(fs/modified fs path) (fs/size fs path)])

(defn- parse-index [fs path]
  (let [raw (try (some-> (slurp* fs path) edn/read-string)
                 (catch Exception _ nil))]
    (if (map? raw)
      (reduce-kv (fn [acc k v]
                   (assoc acc (->index-key k) (keywordize-index-row v))) {} raw)
      {})))

(defn read-index
  "sessions/index.edn as {id {:crew :updated-at ...}}. Cached per filesystem and root."
  [fs root]
  (let [path  (index-path root)
        key   [fs path]
        stamp (index-stamp fs path)]
    (if (and (contains? @index-cache key) (= stamp (:stamp (get @index-cache key))))
      (:index (get @index-cache key))
      (locking index-cache
        (if (and (contains? @index-cache key) (= stamp (:stamp (get @index-cache key))))
          (:index (get @index-cache key))
          (let [index (parse-index fs path)]
            (swap! index-cache assoc key {:stamp (index-stamp fs path) :index index})
            index))))))

(defn write-index!
  "Atomic rewrite of sessions/index.edn (temp + rename)."
  [fs root index]
  (let [path (index-path root)]
    (locking index-cache
      (atomic-spit! fs path (write-edn index))
      (swap! index-cache assoc [fs path] {:stamp (index-stamp fs path) :index index}))))

(defn upsert-index-row!
  [fs root session-id row]
  (let [id  (str session-id)
        idx (read-index fs root)]
    (write-index! fs root (assoc idx id (merge (get idx id) row {:id id})))))

(defn- reserved-name? [name]
  (or (contains? reserved-session-names name)
      (str/starts-with? (str name) ".")
      (re-matches #".*\.(edn|ednl|jsonl|tmp)$" (str name))))

(defn- session-edn-at [fs path]
  (when (exists?* fs path)
    (try
      (let [raw (edn/read-string (or (slurp* fs path) ""))]
        (when (map? raw) (keywordize-index-row (keywordize-map raw))))
      (catch Exception _ nil))))

(defn- add-scan-entry
  "Adds `loc` (a scanned session location) to `acc` under `id`. When `id` is
   already present under a *different* crew, the session directory is split
   across two crew folders (isaac-2jjb) — this is a defect (crew relocation
   is meant to be atomic; see `relocate-session-dir!`), not a valid layout.
   Rather than silently pick a winner (or let a later scan pass overwrite an
   earlier one nondeterministically), warn once per scan and keep the first
   location found; `sessions list` therefore shows the id exactly once."
  [acc id loc]
  (if-let [existing (get acc id)]
    (if (= (:crew existing) (:crew loc))
      (assoc acc id loc)
      (do
        (log/warn :session/split-directory :id id :crews [(:crew existing) (:crew loc)])
        acc))
    (assoc acc id loc)))

(defn scan-session-dirs
  "Walk sessions/<crew>/<sid>/session.edn (and leftover flat sessions/<sid>/session.edn).
   Returns {id {:crew :updated-at :dir}}."
  [fs root]
  (let [dir (sessions-dir root)]
    (if-not (exists?* fs dir)
      {}
      (reduce
        (fn [acc name]
          (if (reserved-name? name)
            acc
            (let [nested-edn (str dir "/" name)
                  ;; name is either a crew dir or a leftover flat session id
                  kids       (or (children* fs nested-edn) [])]
              (if (exists?* fs (str nested-edn "/session.edn"))
                ;; leftover flat sessions/<sid>/session.edn
                (let [entry (session-edn-at fs (str nested-edn "/session.edn"))
                      id    (or (:id entry) name)
                      crew  (or (:crew entry) (resolve/default-crew (effective-config (:config entry))))]
                  (add-scan-entry acc id (merge {:crew crew :dir nested-edn :id id} entry)))
                ;; nested sessions/<crew>/<sid>/
                (reduce
                  (fn [acc2 sid]
                    (if (reserved-name? sid)
                      acc2
                      (let [sdir (str nested-edn "/" sid)
                            edn-path (str sdir "/session.edn")]
                        (if-let [entry (session-edn-at fs edn-path)]
                          (let [id   (or (:id entry) sid)
                                crew (or (:crew entry) name)]
                            (add-scan-entry acc2 id (merge {:crew crew :dir sdir :id id} entry)))
                          acc2))))
                  acc
                  kids)))))
        {}
        (or (children* fs dir) [])))))

(def listing-fields [:id :crew :updated-at :created-at :name :title :parent :origin :tags :preview])

(defn listing-row [entry]
  (let [row (select-keys entry (concat listing-fields [:key :sessionId :nonce :cwd :channel :comms :chat-type
                                                       :session-policy :history-retention :compaction-count
                                                       :segment :input-tokens :turn-input-tokens :last-input-tokens
                                                       :last-output-tokens :output-tokens :total-tokens :cache-read :cache-write]))]
    (merge (zipmap listing-fields (repeat nil)) row)))

(defn preview-text [entry]
  (when (and (= "message" (:type entry)) (= "user" (get-in entry [:message :role])))
    (some-> (transcript/content->text (get-in entry [:message :content]))
            str/split-lines first
            (str/replace #"[\uFFFC\p{Cf}\p{Cc}]" "") str/trim not-empty
            (#(subs % 0 (min 120 (count %)))))))

(declare read-chronicle)

(defn repair-index!
  "Rebuild the derived index from a requested full disk scan."
  [fs root]
  (let [scanned (scan-session-dirs fs root)
        current (read-index fs root)
        rebuilt (reduce-kv (fn [m id loc]
                             (assoc m id (merge (zipmap listing-fields (repeat nil))
                                                (select-keys (get current id) [:updated-at])
                                                (listing-row loc)
                                                (when-let [preview (or (:preview (get current id))
                                                                       (some preview-text (read-chronicle root id fs)))]
                                                  {:preview preview}))))
                           {}
                           scanned)]
    (write-index! fs root rebuilt)
    rebuilt))

(defn- probe-session-dirs [fs root id]
  (let [dir (sessions-dir root)]
    (some (fn [crew]
            (when (and (not (reserved-name? crew))
                       (exists?* fs (session-edn-path root crew id)))
              {:id id :crew crew :dir (session-dir root crew id)}))
          (children* fs dir))))

(defn locate-session
  "Resolve an indexed path or probe one path per crew on a miss; never read unrelated sessions."
  [root session-id fs]
  (when-not (or (nil? session-id) (str/blank? (str session-id)))
    (let [id          (str session-id)
          indexed     (get (read-index fs root) id)
          indexed-loc (when indexed
                        (when-let [crew (:crew indexed)]
                          (assoc indexed :id id :crew crew :dir (session-dir root crew id))))
          confirmed?  (and indexed-loc
                           (exists?* fs (str (:dir indexed-loc) "/session.edn")))
          found       (if confirmed?
                        indexed-loc
                        (probe-session-dirs fs root id))]
      (when found
        (when (or (not indexed)
                  (not= (:crew found) (:crew indexed)))
          (upsert-index-row! fs root id (select-keys found [:crew :updated-at :id])))
        found))))

(defn assert-unique-session-id!
  "Throw when session-id is already indexed (or on disk) under a different crew."
  [root session-id crew fs]
  (when-let [found (locate-session root session-id fs)]
    (let [want (name crew)
          have (name (:crew found))]
      (when (not= want have)
        (throw (ex-info (str "session " session-id " belongs to crew " have)
                        {:reason :crew-collision :id session-id
                         :crew have :wanted-crew want}))))))

(defn flat-jsonl-path [root session-id]
  (str (sessions-dir root) "/" session-id ".jsonl"))

(defn flat-sidecar-path [root session-id]
  (str (sessions-dir root) "/" session-id ".edn"))

(defn turns-dir [root]
  (str (sessions-dir root) "/turns"))

(defn turn-marker-path
  ([root session-id]
   (str (session-dir root session-id) "/turn.edn"))
  ([root crew session-id]
   (str (session-dir root crew session-id) "/turn.edn")))

(defn legacy-turn-marker-path [root session-id]
  (str (turns-dir root) "/" session-id ".edn"))

;; endregion ^^^^^ Paths ^^^^^

;; region ----- Turn markers -----

(declare resolve-session-loc)

(defn- turn-marker-path-for [root session-key fs]
  (let [id (session-id session-key)]
    (if-let [loc (and fs (resolve-session-loc root id fs))]
      (str (or (:dir loc) (session-dir root (:crew loc) id)) "/turn.edn")
      (turn-marker-path root id))))

(defn record-turn-marker!* [root session-key marker fs]
  (let [id (session-id session-key)]
    (when-let [loc (and fs (resolve-session-loc root id fs))]
      (let [path (str (or (:dir loc) (session-dir root (:crew loc) id)) "/turn.edn")]
        (with-persist-lock id
          (fn []
            (atomic-spit! fs path (write-edn (assoc marker :session-id id)))))))))

(defn request-cancel!* [root session-key fs]
  (let [id (session-id session-key)]
    (with-persist-lock id
      (fn []
        ;; Crew-aware resolution, exactly like record/get/clear (isaac-3mtu):
        ;; live markers live at sessions/<crew>/<id>/turn.edn since isaac-b6w0;
        ;; the 2-arity path is only the legacy fallback.
        (let [path (turn-marker-path-for root id fs)]
          (when (exists?* fs path)
            (let [marker (try (read-turn-marker (slurp* fs path))
                             (catch Exception _ ::unreadable))]
              (if (= ::unreadable marker)
                ;; Stamping :cancelled would mean writing a marker the record
                ;; does not have. End the turn instead: quarantine the bytes
                ;; (nothing is deleted), drop the running-turn claim so the
                ;; session is not left in flight, and report the turn ended
                ;; as unreadable rather than cancelled.
                (do (when (quarantine-marker! fs path)
                      (release-running-claim! fs root id))
                    (log/error :session/turn-marker-unreadable
                               :session-id (str id)
                               :ended :unreadable)
                    {:ended :unreadable})
                (do (atomic-spit! fs path (write-edn (assoc marker :cancelled true
                                                            :session-id id)))
                    true)))))))))

(defn clear-turn-marker!* [root session-key fs]
  (let [id (session-id session-key)]
    (with-persist-lock id
      (fn []
        (doseq [path [(turn-marker-path-for root id fs)
                      (turn-marker-path root id)
                      (legacy-turn-marker-path root id)]]
          (delete*! fs path))))))

(defn get-turn-marker* [root session-key fs]
  (let [id (session-id session-key)]
    (with-persist-lock id
      (fn []
        (let [path (turn-marker-path-for root id fs)]
          (when (exists?* fs path)
            (try (read-turn-marker (slurp* fs path))
                 (catch Exception _ nil))))))))

(defn get-cancellation-marker*
  "Index-only marker lookup for the high-frequency cancellation poll. An
   unindexed id is not a known session; recovery of missing index entries
   remains the job of locate-session on the regular store paths."
  [root session-key fs]
  (let [id (session-id session-key)]
    (when-let [crew (get-in (read-index fs root) [id :crew])]
      (with-persist-lock id
        (fn []
          (let [path (turn-marker-path root crew id)]
            (when (exists?* fs path)
              (try (read-turn-marker (slurp* fs path))
                   (catch Exception _ nil)))))))))

(defn- read-marker [root fs path session-id]
  ;; One record must not abort the sweep that reads every record. A marker the
  ;; reader cannot parse (unknown tag, truncated) is quarantined and logged
  ;; once with its session id; the rest of the sweep continues, and the next
  ;; sweep does not see the file.
  (with-persist-lock session-id
    (fn []
      (when (and (exists?* fs path)
                 (not (contains? @unwritable-quarantines path)))
        (try
          (some-> (read-turn-marker (slurp* fs path))
                  (assoc :session-id (str session-id)))
          (catch Exception e
            (let [moved (quarantine-marker! fs path)]
              ;; Even if linking fails or the source vanishes, do not log and
              ;; retry the same poisoned path on every sweep.
              (when-not moved
                (swap! unwritable-quarantines conj path))
              (log/error :session/turn-marker-unreadable
                         :session-id (str session-id)
                         :ex-class (.getName (class e)))
              (when moved
                (release-running-claim! fs root session-id)))
            nil))))))

(defn turn-markers* [root fs]
  (let [indexed      (read-index fs root)
        nested       (->> indexed
                          (keep (fn [[id loc]]
                                  (let [dir (or (:dir loc) (session-dir root (:crew loc) id))]
                                    (read-marker root fs (str dir "/turn.edn") id))))
                          vec)
        nested-ids   (set (map :session-id nested))
        dir          (sessions-dir root)
        leftover     (if-let [children (children* fs dir)]
                       (->> children
                            (remove reserved-name?)
                            (keep (fn [name]
                                    (when-not (contains? nested-ids name)
                                      (read-marker root fs (turn-marker-path root name) name))))
                            vec)
                       [])
        product      (into nested leftover)
        product-ids  (set (map :session-id product))
        turns-dir    (turns-dir root)
        legacy       (if-let [children (children* fs turns-dir)]
                       (->> children
                            (keep (fn [name]
                                    (when (str/ends-with? name ".edn")
                                      (let [id (subs name 0 (- (count name) 4))]
                                        (when-not (contains? product-ids id)
                                          (read-marker root fs (legacy-turn-marker-path root id) id))))))
                            vec)
                       [])]
    (into product legacy)))

;; endregion ^^^^^ Turn markers ^^^^^

;; region ----- Transcript -----

(defn- parse-forms [s]
  (if (and fast-parser fast-read-next)
    (let [eof ::eof
          p   (fast-parser {:eof eof} s)]
      (into [] (take-while #(not= eof %) (repeatedly #(fast-read-next p)))))
    (read-edn-line (str "[" s "\n]"))))

(defn- parse-transcript-line
  "The entries on one line, or nil when it does not hold entries and nothing else."
  [line]
  (let [forms (try (parse-forms line) (catch Exception _ nil))]
    (when (and (seq forms) (every? map? forms))
      forms)))

(defn- numbered-lines [s]
  (->> (str/split-lines s)
       (map-indexed (fn [i line] [(inc i) line]))
       (remove (comp str/blank? second))))

(defn- line-count [^String s]
  (loop [from 0 n 0]
    (let [i (.indexOf s "\n" (int from))]
      (if (neg? i)
        (if (< from (count s)) (inc n) n)
        (recur (inc i) (inc n))))))

(defn- parse-whole
  "Every entry of a sound transcript in one pass, or nil when a line needs a
   closer look. Damage can swallow the lines after it and still parse, so a
   sound transcript is one entry to a line."
  [s]
  (let [forms (try (parse-forms s) (catch Exception _ nil))]
    (when (and forms (every? map? forms) (= (count forms) (line-count s)))
      forms)))

(defn- log-unreadable-line!
  "The entry's :file and :line are the damaged line's, not this source line's."
  [path n]
  (let [[file session] (reverse (str/split (str path) #"/"))]
    (log/log* :warn :transcript/line-unreadable path n :session session :transcript file)))

(defn- read-ednl-unlocked [fs path]
  (let [s (when (exists?* fs path) (slurp* fs path))]
    (if (str/blank? s)
      []
      (or (parse-whole s)
          (into []
                (mapcat (fn [[n line]]
                          (or (parse-transcript-line line)
                              (do (log-unreadable-line! path n) nil))))
                (numbered-lines s))))))

(defn- unreadable-lines
  "The raw lines a read of path steps over."
  [fs path]
  (let [s (when (exists?* fs path) (slurp* fs path))]
    (when-not (or (str/blank? s) (parse-whole s))
      (->> (numbered-lines s) (map second) (remove parse-transcript-line) vec))))

(defn read-ednl [fs path]
  (if-let [k (session-key-from-path path)]
    (with-persist-lock k #(read-ednl-unlocked fs path))
    (read-ednl-unlocked fs path)))

(defn- readable-keyword? [k]
  (or (re-matches #":[A-Za-z*!_?<>=$&%+.-][A-Za-z0-9*!_?<>=$&%+.'#-]*" (str k))
      (= [k] (try (parse-forms (str k)) (catch Exception _ nil)))))

(defn- writable-keywords
  "A garbled tool call can leave a keyword holding spaces or quotes, which
   prints bare and spoils the whole line. Such a keyword is saved as a string."
  [entry]
  (walk/postwalk #(if (and (keyword? %) (not (readable-keyword? %))) (subs (str %) 1) %) entry))

(defn- write-entry [entry]
  (write-edn (writable-keywords entry)))

(defn write-ednl!
  "Replaces the transcript at path. raw-lines are unreadable lines to keep; they
   go first, so crash repair never takes one for a torn last line."
  ([fs path entries]
   (write-ednl! fs path entries nil))
  ([fs path entries raw-lines]
   (atomic-spit! fs path (apply str (concat (map #(str % "\n") raw-lines)
                                            (map write-entry entries))))))

(defn archive-transcript!
  "Sets archived aside in segment-path and leaves kept in current-path.
   Unreadable lines go with the archive, or stay in current when there is none
   (segment-path nil: history is not retained)."
  [fs current-path segment-path archived kept]
  (let [raw-lines (unreadable-lines fs current-path)]
    (when segment-path
      (write-ednl! fs segment-path archived raw-lines))
    (write-ednl! fs current-path kept (when-not segment-path raw-lines))))

(defn- nested-or-flat-current [root session-id fs]
  (if-let [loc (and fs (resolve-session-loc root session-id fs))]
    (str (or (:dir loc) (session-dir root (:crew loc) session-id)) "/current.ednl")
    (current-transcript-path root session-id)))

(defn- elapsed-ms [start-ns]
  (/ (- (System/nanoTime) start-ns) 1000000.0))

(defn- log-transcript-read! [path entries start-ns fs]
  (log/debug :session/transcript-read
             :path path
             :entries (count entries)
             :bytes (or (when (and fs path) (fs/size fs path)) 0)
             :elapsed-ms (elapsed-ms start-ns)))

(defn read-transcript-raw
  ([root session-id fs]
   (let [path    (nested-or-flat-current root session-id fs)
         start-ns (System/nanoTime)
         entries (read-ednl fs path)]
     (log-transcript-read! path entries start-ns fs)
     entries))
  ([root crew session-id fs]
   (let [path    (current-transcript-path root crew session-id)
         start-ns (System/nanoTime)
         entries (read-ednl fs path)]
     (log-transcript-read! path entries start-ns fs)
     entries)))

(defn write-transcript!
  ([root session-id entries fs]
   (write-ednl! fs (nested-or-flat-current root session-id fs) entries))
  ([root crew session-id entries fs]
   (write-ednl! fs (current-transcript-path root crew session-id) entries)))

(defn rewrite-transcript!
  "Replaces the readable entries of the current transcript and keeps the rest."
  ([root session-id entries fs]
   (let [path (nested-or-flat-current root session-id fs)]
     (write-ednl! fs path entries (unreadable-lines fs path))))
  ([root crew session-id entries fs]
   (let [path (current-transcript-path root crew session-id)]
     (write-ednl! fs path entries (unreadable-lines fs path)))))

(defn- parse-edn-line [s]
  (try
    (read-edn-line s)
    (catch Exception _ nil)))

(defn- last-transcript-entry-unlocked [fs path]
  (when (exists?* fs path)
    (->> (or (slurp* fs path) "")
         str/split-lines
         (remove str/blank?)
         reverse
         (some parse-edn-line))))

(defn last-transcript-entry
  "Last EDNL object, reading only a tail window."
  [fs path]
  (if-let [k (session-key-from-path path)]
    (with-persist-lock k #(last-transcript-entry-unlocked fs path))
    (last-transcript-entry-unlocked fs path)))

(defn append-entry! [root session-id entry fs]
  (let [path (nested-or-flat-current root session-id fs)
        line (write-entry entry)]
    (mkdirs*! fs (fs/parent path))
    (with-persist-lock session-id
      (fn []
        (spit*! fs path line :append true)))))

(defn- session-dir-for [root session-id fs]
  (if-let [loc (resolve-session-loc root session-id fs)]
    (or (:dir loc) (session-dir root (:crew loc) session-id))
    (session-dir root session-id)))

(defn frozen-segment-ns [root session-id fs]
  (->> (or (children* fs (session-dir-for root session-id fs)) [])
       (keep (fn [name]
               (when (re-matches #"\d+\.ednl" name)
                 (Long/parseLong (subs name 0 (- (count name) 5))))))
       sort
       vec))

(defn read-chronicle [root session-id fs]
  (let [dir     (session-dir-for root session-id fs)
        frozen  (mapcat #(read-ednl fs (str dir "/" % ".ednl"))
                        (frozen-segment-ns root session-id fs))
        current (read-transcript-raw root session-id fs)]
    (vec (concat frozen current))))

;; endregion ^^^^^ Transcript ^^^^^

;; region ----- Session defaults & store helpers -----

(defn with-session-defaults [_now-fn normalize-ts-fn entry]
  (let [entry (session-schema/conform-read entry)
        id    (or (:id entry) (:key entry))]
    (conform-session-read
      (-> entry
          (assoc :id id :key (or (:key entry) id))
          (update :name #(or % id))
          (update :cwd #(or % (System/getProperty "user.dir")))
          (update :created-at #(some-> % normalize-ts-fn))
          (update :updated-at #(or (some-> % normalize-ts-fn) (some-> (:created-at entry) normalize-ts-fn)))
          (update :tags session-store/tags->set)
          (update :compaction-count #(or % 0))
          (update :segment #(or % 0))
          (update :input-tokens #(or % 0))
          (update :turn-input-tokens #(or % 0))
          (update :last-input-tokens #(or % 0))
          (update :last-output-tokens #(or % 0))
          (update :output-tokens #(or % 0))
          (update :total-tokens #(or % 0))))))

(defn unmigrated-error [id]
  (ex-info (str "session '" id "' is in the old jsonl layout; run `isaac sessions migrate"
                (when id (str " " id)) "`")
           {:reason :unmigrated :id id}))

(defn leftover-flat? [root session-id fs]
  (or (exists?* fs (flat-jsonl-path root session-id))
      (exists?* fs (flat-sidecar-path root session-id))))

(defn- crew-of
  ([entry] (crew-of entry nil))
  ([entry fallback]
   (name (or (:crew entry) fallback (resolve/default-crew (effective-config (:config entry)))))))

(defn session-edn-for
  "Prefer nested sessions/<crew>/<sid>/session.edn; fall back to leftover flat."
  [root session-id crew fs]
  (let [nested (when crew (session-edn-path root crew session-id))]
    (cond
      (and nested (exists?* fs nested)) nested
      (exists?* fs (session-edn-path root session-id)) (session-edn-path root session-id)
      :else (or nested (session-edn-path root session-id)))))

(defn resolve-session-loc
  "Locate a session by id (index then crew-path probes then leftover flat). Returns
   {:id :crew :dir ...} or nil."
  [root session-id fs]
  (or (locate-session root session-id fs)
      (when (and (not (blank-identifier? session-id))
                 (exists?* fs (session-edn-path root session-id)))
        (when-let [entry (session-edn-at fs (session-edn-path root session-id))]
          (assoc entry :id session-id :dir (session-dir root session-id)
                 :crew (or (:crew entry) (resolve/default-crew (effective-config (:config entry)))))))))

(defn assert-migrated! [root session-id fs]
  (when (and session-id
             (not (or (exists?* fs (session-edn-path root session-id))
                      (some? (resolve-session-loc root session-id fs))))
             (leftover-flat? root session-id fs))
    (throw (unmigrated-error session-id))))

(defn- read-session-entry-at [with-session-defaults-fn root session-id path fs]
  (with-persist-lock session-id
    (fn []
      (let [s (or (slurp* fs path) "")]
        (when (str/blank? s)
          (throw (unreadable-session session-id)))
        (let [raw (try
                    (edn/read-string s)
                    (catch Exception _
                      (throw (unreadable-session session-id))))]
          (when-not (map? raw)
            (throw (unreadable-session session-id)))
          [session-id (with-session-defaults-fn (assoc (keywordize-map raw) :id session-id))])))))

(defn read-session-entry
  ([with-session-defaults-fn root session-id fs]
   (read-session-entry with-session-defaults-fn root session-id nil fs))
  ([with-session-defaults-fn root session-id crew fs]
   (let [loc  (resolve-session-loc root session-id fs)
         crew (or crew (:crew loc))
         path (session-edn-for root session-id crew fs)]
     (read-session-entry-at with-session-defaults-fn root session-id path fs))))

(defn read-session-entry-for
  "Single-session read for the sidecar store: resolve `identifier` to its
   location and read only that session.edn. nil when no such session exists;
   throws :session/unreadable when it exists but cannot be read (never a
   skeleton). Replaces reading every session on the host to answer for one.

   A blank/nil identifier is always nil — never slugified into the literal
   \"session\" and resolved against an unrelated session that happens to be
   named that (isaac-j95x)."
  [with-session-defaults-fn root identifier fs]
  (when-not (blank-identifier? identifier)
    (let [id   (session-id identifier)
          loc  (resolve-session-loc root id fs)
          path (when loc (session-edn-for root id (:crew loc) fs))]
      (if (and path (exists?* fs path))
        (second (read-session-entry-at with-session-defaults-fn root id path fs))
        (do (assert-migrated! root id fs) nil)))))

(defonce ^:private backfilled-indexes (atom #{}))

(defn index-listing-defaults [row]
  (let [id (:id row)]
    (-> row
        (assoc :key (or (:key row) id) :name (or (:name row) id))
        (update :tags session-store/tags->set)
        (update :updated-at #(or % (:created-at row)))
        (update :compaction-count #(or % 0))
        (update :segment #(or % 0))
        (update :input-tokens #(or % 0))
        (update :turn-input-tokens #(or % 0))
        (update :last-input-tokens #(or % 0))
        (update :last-output-tokens #(or % 0))
        (update :output-tokens #(or % 0))
        (update :total-tokens #(or % 0)))))

(defn read-sidecar-store [_with-session-defaults-fn root fs]
  (let [index (read-index fs root)
        key [fs root]]
    (when (and (not (contains? @backfilled-indexes key))
               (some (fn [[_ row]] (not (every? #(contains? row %) listing-fields))) index))
      (locking backfilled-indexes
        (when-not (contains? @backfilled-indexes key)
          (swap! backfilled-indexes conj key)
          (log/info :session/index-backfilled :count (count index))
          (repair-index! fs root))))
    (into {} (map (fn [[id row]] [id (index-listing-defaults (assoc row :id id))])
                  (read-index fs root)))))

(defn normalize-index-store [with-session-defaults-fn raw]
  (if (map? raw)
    (reduce-kv (fn [store key-str entry]
                 (let [id         (if (keyword? key-str) (name key-str) (str key-str))
                       entry      (if (map? entry) (keywordize-map entry) {})
                       normalized (with-session-defaults-fn (assoc entry :id id))]
                   (assoc store id normalized)))
               {}
               raw)
    {}))

(defn resolve-entry-id [store identifier]
  (cond
    (blank-identifier? identifier) nil
    (contains? store identifier) identifier
    :else (let [id (session-id identifier)] (when (contains? store id) id))))

(defn rename-session!
  [read-session-fn commit-fn now-iso-fn in-flight-check root old-name new-name fs]
  (let [store  (read-session-fn root fs)
        old-id (resolve-entry-id store old-name)
        new-id (session-id new-name)
        entry  (when old-id (get store old-id))]
    (cond
      (nil? entry)
      (do (when old-name (assert-migrated! root (session-id old-name) fs))
          nil)

      (in-flight-check old-id)
      (throw (ex-info (str "cannot rename in-flight session '" old-name
                           "': a turn is in progress. Wait for it to finish or cancel it first.")
                      {:reason :in-flight :old-id old-id :new-id new-id}))

      (and (not= old-id new-id) (contains? store new-id))
      (throw (ex-info (str "cannot rename to '" new-name
                           "': a session with that key already exists.")
                      {:reason :collision :old-id old-id :new-id new-id}))

      (= old-id new-id)
      entry

      :else
      (let [crew    (crew-of entry)
            renamed (conform-session!
                      (-> entry
                          (assoc :id new-id
                                 :key new-id
                                 :name (or new-name new-id)
                                 :updated-at (now-iso-fn))
                          (dissoc :session-file :effective-history-offset)))]
        (move-tree! fs (session-dir root crew old-id) (session-dir root crew new-id))
        (let [idx (read-index fs root)]
          (write-index! fs root (-> idx
                                    (dissoc old-id)
                                    (assoc new-id {:crew           crew
                                                   
                                                   :updated-at     (:updated-at renamed)
                                                   :id             new-id}))))
        (commit-fn store old-id renamed)
        renamed))))

(defn create-session! [read-session-fn write-fn now-iso-fn normalize-ts-fn root identifier opts fs]
  (let [explicit-crew (when-let [c (:crew opts)]
                        (let [s (str c)]
                          (when-not (clojure.string/blank? s) s)))
        opts     (entry-defaults opts)
        store    (read-session-fn root fs)
        ;; A blank identifier ("" as well as nil) means "no id given" — mint
        ;; one. Only `or`-ing on nil would let "" survive through to
        ;; `session-id`, whose blank fallback resolves to the literal id
        ;; "session" and can collide with an unrelated session (isaac-j95x).
        name     (if (blank-identifier? identifier)
                   (naming/generate (session-store/ensure-naming-strategy! root fs))
                   identifier)
        id       (session-id name)
        existing (get store id)
        crew     (or (when existing (crew-of existing))
                     (crew-of opts (:crew opts)))]
    (assert-migrated! root id fs)
    (when explicit-crew
      (assert-unique-session-id! root id explicit-crew fs))
    (cond
      (and existing (not= name (:name existing)))
      (throw (ex-info (str "session already exists: " id)
                      {:name name :session-id id}))

      (and existing (let [loc (locate-session root id fs)
                          dir (or (:dir loc) (session-dir root (crew-of existing) id))]
                      (exists?* fs (str dir "/current.ednl"))))
      (do
        (log/info :session/opened :sessionId id)
        existing)

      existing
      ;; Sidecar without transcript: recreate (matches pre-b6w0 sidecar spec).
      (let [now           (or (normalize-ts-fn (:updated-at opts)) (now-iso-fn))
            transcript-id (new-id)
            header        {:type      "session"
                           :id        transcript-id
                           :timestamp now
                           :version   3
                           :cwd       (System/getProperty "user.dir")}
            entry         (assoc existing :sessionId transcript-id :updated-at now)]
        (mkdirs*! fs (session-dir root (crew-of existing) id))
        (write-transcript! root (crew-of existing) id [header] fs)
        (write-fn store id (conform-session! (dissoc entry :session-file :effective-history-offset)))
        (upsert-index-row! fs root id {:crew (crew-of existing)  :updated-at now})
        (log/info :session/created :sessionId id)
        entry)

      :else
      (let [now           (or (normalize-ts-fn (:updated-at opts)) (now-iso-fn))
            retention     (resolve-history-retention opts)
            transcript-id (new-id)
            header        {:type      "session"
                           :id        transcript-id
                           :timestamp now
                           :version   3
                           :cwd       (System/getProperty "user.dir")}
            entry         (with-session-defaults now-iso-fn normalize-ts-fn
                            (cond-> {:id                id
                                     :key               id
                                     :name              name
                                     :title             (:title opts)
                                     :nonce             (or (:nonce opts) (new-nonce))
                                     :sessionId         transcript-id
                                     :origin            (or (:origin opts) {:kind :cli})
                                     :history-retention retention
                                     :created-at        now
                                     :updated-at        now
                                     :cwd               (or (:cwd opts) (System/getProperty "user.dir"))
                                     :crew              crew
                                     :parent            (:parent opts)
                                     
                                     :tags              (session-store/tags->set (:tags opts))
                                     :chat-type         (or (:chat-type opts) (:chatType opts))
                                     :compaction-count  0
                                     :segment           0
                                     :input-tokens      0
                                     :turn-input-tokens 0
                                     :last-input-tokens  0
                                     :last-output-tokens 0
                                     :output-tokens      0
                                     :total-tokens       0}))]
        (mkdirs*! fs (session-dir root crew id))
        (write-transcript! root crew id [header] fs)
        (write-fn store id (conform-session! (dissoc entry :session-file :effective-history-offset)))
        (upsert-index-row! fs root id {:crew crew  :updated-at now})
        (log/info :session/created :sessionId id)
        entry))))

;; endregion ^^^^^ Session defaults & store helpers ^^^^^

;; region ----- Toolcall helpers -----

(defn entry-toolcall-ids [entry]
  (let [message (get entry :message)
        content (:content message)]
    (cond
      (= "toolCall" (:type message))
      (keep :id [message])

      (sequential? content)
      (->> content
           (filter #(= "toolCall" (:type %)))
           (keep :id))

      :else
      nil)))

(defn- tool-result-call-id [entry]
  (when (= "toolResult" (get-in entry [:message :role]))
    (or (get-in entry [:message :toolCallId])
        (get-in entry [:message :id])
        (:id entry))))

(defn drop-orphan-toolresults
  [transcript]
  (let [tool-call-ids (->> transcript
                           (filter #(= "message" (:type %)))
                           (mapcat entry-toolcall-ids)
                           set)]
    (vec (remove (fn [entry]
                   (when-let [call-id (tool-result-call-id entry)]
                     (not (contains? tool-call-ids call-id))))
                 transcript))))

(defn drop-orphan-toolcalls [transcript]
  (let [tool-call-ids   (->> transcript
                             (filter #(= "message" (:type %)))
                             (mapcat entry-toolcall-ids)
                             set)
        tool-result-ids (->> transcript
                             (filter #(= "toolResult" (get-in % [:message :role])))
                             (keep #(or (get-in % [:message :toolCallId])
                                        (get-in % [:message :id])
                                        (:id %)))
                             set)
        orphans         (set/difference tool-call-ids tool-result-ids)]
    (if (empty? orphans)
      transcript
      (let [orphan?     (fn [entry]
                          (and (= "message" (:type entry))
                               (seq (set/intersection orphans (set (entry-toolcall-ids entry))))))
            text-of     #(transcript/content->text (get-in % [:message :content]))
            ;; What was said with the call outlives it (isaac-ihh2).
            transcript  (mapv #(if (and (orphan? %) (not (str/blank? (text-of %))))
                                 (assoc-in % [:message :content] [{:type "text" :text (text-of %)}])
                                 %)
                              transcript)
            remove?     orphan?
            removed-ids (->> transcript (filter remove?) (map :id) set)
            kept        (vec (remove remove? transcript))
            remap       (loop [remaining transcript last-kept nil mapping {}]
                          (if (empty? remaining)
                            mapping
                            (let [e (first remaining)]
                              (if (contains? removed-ids (:id e))
                                (recur (rest remaining) last-kept (assoc mapping (:id e) last-kept))
                                (recur (rest remaining) (:id e) mapping)))))]
        (mapv (fn [entry]
                (if-let [new-parent (get remap (:parentId entry))]
                  (assoc entry :parentId new-parent)
                  entry))
              kept)))))

(defn last-entry-id [transcript]
  (:id (last transcript)))

;; endregion ^^^^^ Toolcall helpers ^^^^^

;; region ----- Shared public API -----

(defn list-sessions [read-store-fn root crew-id fs]
  (let [sessions (->> (vals (read-store-fn root fs))
                      (sort-by :id)
                      vec)]
    (if crew-id
      (->> sessions (filter #(= crew-id (:crew %))) vec)
      sessions)))

(defn query-sessions [read-store-fn root {:keys [crew origin-kind parent exclude-subagents? limit search]} fs]
  (let [q (some-> search str/lower-case)
        matches (->> (vals (read-store-fn root fs))
                     (filter #(or (nil? crew) (= (name crew) (some-> (:crew %) name))))
                     (filter #(or (nil? origin-kind) (= (name origin-kind) (some-> (get-in % [:origin :kind]) name))))
                     (filter #(or (nil? parent) (= parent (:parent %))))
                     (remove #(and exclude-subagents? (= "subagent" (some-> (get-in % [:origin :kind]) name))))
                     (filter #(or (nil? q) (some (fn [v] (str/includes? (str/lower-case (str v)) q))
                                                  ((juxt :id :title :crew :preview) %))))
                     (sort-by (juxt :updated-at :id) #(compare %2 %1))
                     vec)]
    {:sessions (if limit (vec (take limit matches)) matches)
     :count (count matches)
     :more (boolean (and limit (> (count matches) limit)))}))

(defn most-recent-session [read-store-fn root crew-id fs]
  (->> (list-sessions read-store-fn root crew-id fs)
       (sort-by #(or (:updated-at %) ""))
       last))

(defn get-session [read-store-fn root identifier fs]
  (let [store (read-store-fn root fs)]
    (if-let [id (resolve-entry-id store identifier)]
      (get store id)
      (when identifier
        (assert-migrated! root (session-id identifier) fs)
        nil))))

(defn get-transcript [get-session-fn root identifier fs]
  (when-let [entry (get-session-fn root identifier fs)]
    (read-transcript-raw root (:id entry) fs)))

(defn active-transcript [get-session-fn root identifier fs]
  (get-transcript get-session-fn root identifier fs))

(defn chronicle-transcript [get-session-fn root identifier fs]
  (when-let [entry (get-session-fn root identifier fs)]
    (read-chronicle root (:id entry) fs)))

(defn truncate-after-compaction! [get-session-fn root identifier fs]
  (let [entry      (get-session-fn root identifier fs)
        transcript (read-transcript-raw root (:id entry) fs)
        compaction (->> transcript (filter #(= "compaction" (:type %))) last)]
    (when compaction
      (let [first-kept-id  (:firstKeptEntryId compaction)
            compaction-id  (:id compaction)
            removed-ids    (loop [remaining transcript ids #{}]
                             (if (empty? remaining)
                               ids
                               (let [e (first remaining)]
                                 (cond
                                   (= (:id e) compaction-id) ids
                                   (and first-kept-id (= (:id e) first-kept-id)) ids
                                   (= "message" (:type e)) (recur (rest remaining) (conj ids (:id e)))
                                   :else (recur (rest remaining) ids)))))
            remap          (loop [remaining transcript last-kept nil mapping {}]
                             (if (empty? remaining)
                               mapping
                               (let [e (first remaining)]
                                 (if (contains? removed-ids (:id e))
                                   (recur (rest remaining) last-kept (assoc mapping (:id e) last-kept))
                                   (recur (rest remaining) (:id e) mapping)))))
            new-transcript (into []
                                 (keep (fn [e]
                                         (when-not (contains? removed-ids (:id e))
                                           (if-let [new-parent (get remap (:parentId e))]
                                             (assoc e :parentId new-parent)
                                             e))))
                                 transcript)]
        (when (pos? (count removed-ids))
          (rewrite-transcript! root (:id entry) new-transcript fs)
          (count removed-ids))))))

(defn update-session! [update-entry-fn normalize-ts-fn root identifier updates fs]
  (update-entry-fn root identifier
                   (fn [entry]
                     (let [updates (if-let [compaction (:compaction updates)]
                                     (assoc updates :compaction (merge (or (:compaction entry) {}) compaction))
                                     updates)]
                       (-> (merge entry updates)
                           (assoc :key (:id entry))
                           (dissoc :session-file :effective-history-offset)
                           (update :updated-at normalize-ts-fn))))
                   fs))

(defn cap-message [session-id message]
  (let [content   (:content message)
        max-bytes (or (get-in (loader/snapshot "transcript entry cap") [:defaults :transcript :max-bytes]) 262144)
        cap-text  (fn [text]
                    (if (> (alength (.getBytes ^String text "UTF-8")) max-bytes)
                      (do
                        (log/warn :session/entry-truncated :session session-id :role (:role message))
                        (output-cap/cap-result text Long/MAX_VALUE max-bytes))
                      text))]
    (cond
      (string? content) (update message :content cap-text)
      (vector? content) (update message :content
                                (fn [blocks] (mapv (fn [block]
                                                     (if (and (= "text" (:type block)) (string? (:text block)))
                                                       (update block :text cap-text)
                                                       block)) blocks)))
      :else message)))

(defn append-message! [get-session-fn update-entry-fn now-fn root identifier message fs]
  (let [entry            (get-session-fn root identifier fs)
        id               (:id entry)
        parent-id        (:id (last-transcript-entry fs (nested-or-flat-current root id fs)))
        msg-id           (new-id)
        now              (now-fn)
        resolved-agent   (or (:crew message)
                             (when (#{"assistant" "error" "toolResult"} (:role message)) (:crew entry)))
        normalized-msg   (stamp-message-tokens
                           (normalize-message (cap-message id (cond-> message
                                                        resolved-agent (assoc :crew resolved-agent)))))
        transcript-entry {:type      "message"
                          :id        msg-id
                          :parentId  parent-id
                          :timestamp now
                          :message   normalized-msg
                          :cwd       (:cwd message)
                          :tokens    (:tokens normalized-msg)}]
    (append-entry! root id transcript-entry fs)
    (when-let [preview (preview-text transcript-entry)]
      (when-not (:preview (get (read-index fs root) id))
        (upsert-index-row! fs root id {:preview preview})))
    (update-entry-fn root identifier
                     (fn [e]
                       (cond-> (assoc e :updated-at now)
                         resolved-agent     (assoc :crew resolved-agent)))
                     fs)
    transcript-entry))

(defn append-ack! [get-session-fn update-entry-fn now-fn root identifier {:keys [text model]} fs]
  (let [entry     (get-session-fn root identifier fs)
        id        (:id entry)
        parent-id (:id (last-transcript-entry fs (nested-or-flat-current root id fs)))
        now       (now-fn)
        ack       {:type "ack" :id (new-id) :parentId parent-id :timestamp now
                   :text text :model model}]
    (append-entry! root id ack fs)
    (update-entry-fn root identifier #(assoc % :updated-at now) fs)
    ack))

(defn append-error! [get-session-fn update-entry-fn now-fn root identifier error-entry fs]
  (let [entry            (get-session-fn root identifier fs)
        id               (:id entry)
        parent-id        (:id (last-transcript-entry fs (nested-or-flat-current root id fs)))
        error-id         (new-id)
        now              (now-fn)
        transcript-entry (cond-> {:type      "error"
                                  :id        error-id
                                  :parentId  parent-id
                                  :timestamp now
                                  :content   (:content error-entry)
                                  :error     (:error error-entry)
                                  :model     (:model error-entry)
                                  :provider  (:provider error-entry)}
                           (:ex-class error-entry) (assoc :ex-class (:ex-class error-entry)))]
    (append-entry! root id transcript-entry fs)
    (update-entry-fn root identifier #(assoc % :updated-at now) fs)
    transcript-entry))

(defn append-reckoning! [get-session-fn update-entry-fn now-fn root identifier {:keys [text]} fs]
  (let [entry            (get-session-fn root identifier fs)
        id               (:id entry)
        parent-id        (:id (last-transcript-entry fs (nested-or-flat-current root id fs)))
        rec-id           (new-id)
        now              (now-fn)
        transcript-entry {:type      "reckoning"
                          :id        rec-id
                          :parentId  parent-id
                          :timestamp now
                          :text      text}]
    (append-entry! root id transcript-entry fs)
    (update-entry-fn root identifier #(assoc % :updated-at now) fs)
    transcript-entry))

(defn append-checkpoint! [get-session-fn update-entry-fn now-fn root identifier {:keys [cycle]} fs]
  (let [entry            (get-session-fn root identifier fs)
        id               (:id entry)
        parent-id        (:id (last-transcript-entry fs (nested-or-flat-current root id fs)))
        ckpt-id          (new-id)
        now              (now-fn)
        transcript-entry {:type      "checkpoint"
                          :id        ckpt-id
                          :parentId  parent-id
                          :timestamp now
                          :cycle     cycle}]
    (append-entry! root id transcript-entry fs)
    (update-entry-fn root identifier #(assoc % :updated-at now) fs)
    transcript-entry))

(defn append-compaction! [get-session-fn update-entry-fn now-fn root identifier {:keys [summary firstKeptEntryId tokensBefore turnRequest]} fs]
  (let [entry         (get-session-fn root identifier fs)
        id            (:id entry)
        parent-id     (:id (last-transcript-entry fs (nested-or-flat-current root id fs)))
        compaction-id (new-id)
        now           (now-fn)
        compaction    (cond-> {:type             "compaction"
                               :id               compaction-id
                               :parentId         parent-id
                               :timestamp        now
                               :summary          summary
                               :firstKeptEntryId firstKeptEntryId
                               :tokensBefore     tokensBefore}
                        turnRequest (assoc :turnRequest turnRequest)
                        true        (assoc :tokens (or (compaction-tokens {:summary summary :turnRequest turnRequest}) 0)))]
    (append-entry! root id compaction fs)
    (update-entry-fn root identifier
                     (fn [e]
                       (-> e
                           (assoc :updated-at now)
                           (update :compaction-count inc)))
                     fs)
    compaction))

(defn compacted-current
  "New current-view transcript: compaction entry + kept tail."
  ([transcript compactedEntryIds firstKeptEntryId summary tokensBefore now]
   (compacted-current transcript compactedEntryIds firstKeptEntryId summary tokensBefore now nil))
  ([transcript compactedEntryIds firstKeptEntryId summary tokensBefore now turnRequest]
  (let [compacted-ids    (set compactedEntryIds)
        removable-ids    (->> transcript
                              (filter #(and (= "message" (:type %))
                                            (contains? compacted-ids (:id %))))
                              (map :id)
                              set)
        first-kept-index (when firstKeptEntryId
                           (some (fn [[idx e]]
                                   (when (= firstKeptEntryId (:id e)) idx))
                                 (map-indexed vector transcript)))
        insert-at        (or (some (fn [[idx e]]
                                     (when (contains? removable-ids (:id e)) idx))
                                   (map-indexed vector transcript))
                             (or first-kept-index (count transcript)))
        before           (subvec transcript 0 insert-at)
        compaction-id    (new-id)
        compaction-entry (cond-> {:type             "compaction"
                                  :id               compaction-id
                                  :parentId         (:id (last before))
                                  :timestamp        now
                                  :summary          summary
                                  :firstKeptEntryId firstKeptEntryId
                                  :tokensBefore     tokensBefore
                                  :tokens           (or (compaction-tokens {:summary summary :turnRequest turnRequest}) 0)}
                           turnRequest (assoc :turnRequest turnRequest))
        after            (->> (subvec transcript (or first-kept-index (count transcript)))
                              (remove #(contains? removable-ids (:id %)))
                              (mapv (fn [e]
                                      (if (contains? removable-ids (:parentId e))
                                        (assoc e :parentId compaction-id)
                                        e))))]
    [compaction-entry (drop-orphan-toolcalls (into [compaction-entry] after))])))

(defn frozen-segment
  "Pre-splice entries that do not appear in the compacted current.
   Under :retain this is the unique compacted prefix (header + discarded
   messages). The kept tail lives only in the new current."
  [transcript new-current]
  (let [kept-ids (set (map :id new-current))]
    (vec (remove #(contains? kept-ids (:id %)) transcript))))

(defn- history-entries [transcript]
  (remove #(= "session" (:type %)) (or transcript [])))

(defn restart-tally-fields
  "Post-compaction session fields: stamped remaining history, never the
   pre-compaction provider count."
  [transcript]
  (let [entries (vec (history-entries transcript))]
    {:last-input-tokens  (reduce + 0 (map #(or (:tokens %) 0) entries))
     :last-output-tokens 0
     :tally-after-id     (:id (last entries))}))

(defn rotate-transcript! [get-session-fn update-entry-fn now-fn root identifier fs]
  (let [entry      (get-session-fn root identifier fs)
        id         (:id entry)
        transcript (read-transcript-raw root id fs)
        n          (or (:segment entry) 0)
        dir        (session-dir-for root id fs)]
    (archive-transcript! fs (str dir "/current.ednl") (str dir "/" n ".ednl") transcript [])
    (update-entry-fn root identifier
                     #(assoc % :segment (inc n) :updated-at (now-fn)
                             :last-input-tokens 0 :last-output-tokens 0 :tally-after-id nil)
                     fs)
    true))

(defn splice-compaction! [get-session-fn update-entry-fn now-fn root identifier {:keys [compactedEntryIds firstKeptEntryId summary tokensBefore turnRequest]} fs]
  (let [entry      (get-session-fn root identifier fs)
        id         (:id entry)
        transcript (read-transcript-raw root id fs)
        retention  (or (:history-retention entry) resolve/default-history-retention)
        now        (now-fn)
        [compaction-entry new-current] (compacted-current transcript compactedEntryIds firstKeptEntryId summary tokensBefore now turnRequest)
        prefix     (frozen-segment transcript new-current)
        n          (or (:segment entry) 0)
        dir          (session-dir-for root id fs)
        current-path (str dir "/current.ednl")
        tally        (restart-tally-fields new-current)]
    (archive-transcript! fs current-path
                         (when (= :retain retention) (str dir "/" n ".ednl"))
                         prefix new-current)
    (update-entry-fn root identifier
                     (fn [e]
                       (-> e
                           (assoc :updated-at now)
                           (merge tally)
                           (cond-> (= :retain retention) (assoc :segment (inc n)))
                           (dissoc :effective-history-offset :session-file)
                           (update :compaction-count inc)))
                     fs)
    compaction-entry))

;; endregion ^^^^^ Shared public API ^^^^^

(defn repair-torn-transcript!*
  "Drop a torn last line (a crash mid-append) and leave every line before it as
   it is. Returns the surviving entries when a line was dropped, nil when the
   transcript was already whole or absent."
  [root session-id fs]
  (let [path (nested-or-flat-current root session-id fs)]
    (when (exists?* fs path)
      (let [lines (mapv second (numbered-lines (or (slurp* fs path) "")))]
        (when (and (seq lines) (not (parse-transcript-line (peek lines))))
          (log/warn :resume/transcript-repair
                    :session session-id
                    :repair :torn-line
                    :dropped-lines 1)
          (write-ednl! fs path [] (pop lines))
          (read-ednl fs path))))))

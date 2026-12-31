(ns isaac.agent.session.store.impl-common-spec
  (:require
    [clojure.edn :as edn]
    [clojure.string :as str]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.agent.session.store.impl-common :as sut]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer :all]))

(def ^:private test-dir "/test/impl-common")
(def ^:private session-id "sess")
(def ^:private crew-id "cordelia")

(defn- fs* [] (nexus/get :fs))

(def ^:private entries
  [{:type "message" :id "a" :role "user"      :content "first"}
   {:type "message" :id "b" :role "assistant" :content "second reported a CI regression"}
   {:type "message" :id "c" :role "user"      :content "third"}])

(describe "session.edn tag read"

  (it "normalizes vector tags to a keyword set"
    (let [entry (sut/with-session-defaults (constantly "2026-01-01T00:00:00")
                                           identity
                                           {:id "ops-room" :name "ops-room" :tags [:ops]})]
      (should= #{:ops} (:tags entry)))))

(describe "legacy session reads"
  (it "uses the creation time instead of the read time for an old shell"
    (let [entry (sut/with-session-defaults (constantly "2099-01-01T00:00:00") identity
                                           {:id "old-shell" :created-at "2026-06-27T17:49:00"})]
      (should= "2026-06-27T17:49:00" (:updated-at entry))
      (should-be-nil (:origin entry))))

  (it "leaves the time and origin unknown when neither was stored"
    (let [entry (sut/with-session-defaults (constantly "2099-01-01T00:00:00") identity
                                           {:id "empty-shell"})]
      (should-be-nil (:updated-at entry))
      (should-be-nil (:created-at entry))
      (should-be-nil (:origin entry))))

  (it "never chooses a shell with no time over a dated session"
    (let [sessions {"shell" {:id "shell"}
                    "dated" {:id "dated" :updated-at "2026-06-27T17:49:00"}}]
      (should= "dated" (:id (sut/most-recent-session (fn [_ _] sessions) test-dir nil nil))))))

(describe "transcript entry cap"
  (it "caps text blocks as well as plain strings without dropping tool calls"
    (let [result (sut/cap-message "marigold" {:role "assistant"
                                                  :content [{:type "text" :text (str "HEAD" (apply str (repeat 300000 "x")) "TAIL")}
                                                            {:type "toolCall" :id "call-1"}]})]
      (should (str/includes? (get-in result [:content 0 :text]) "bytes truncated; byte cap hit"))
      (should= {:type "toolCall" :id "call-1"} (get-in result [:content 1])))))

(describe "impl-common nested session paths"

  (it "nests a session directory under its crew"
    (should= "/test/impl-common/sessions/cordelia/sess"
             (sut/session-dir test-dir crew-id session-id)))

  (it "session.edn lives under the nested session directory"
    (should= "/test/impl-common/sessions/cordelia/sess/session.edn"
             (sut/session-edn-path test-dir crew-id session-id)))

  (it "current.ednl lives under the nested session directory"
    (should= "/test/impl-common/sessions/cordelia/sess/current.ednl"
             (sut/current-transcript-path test-dir crew-id session-id)))

  (it "index.edn lives at sessions/index.edn"
    (should= "/test/impl-common/sessions/index.edn"
             (sut/index-path test-dir)))

  (it "turn.edn lives under the nested session directory"
    (should= "/test/impl-common/sessions/cordelia/sess/turn.edn"
             (sut/turn-marker-path test-dir crew-id session-id)))
  )

(describe "impl-common sessions index"

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (nexus/-with-nexus {:fs (fs/mem-fs)}
      (example)))

  (it "writes and reads an index row keyed by session id"
    (let [fs* (fs*)]
      (sut/write-index! fs* test-dir
                        {"lantern-room" {:crew "cordelia" 
                                         :updated-at "2026-03-01T10:00:00"}})
      (let [idx (sut/read-index fs* test-dir)]
        (should= "cordelia" (get-in idx ["lantern-room" :crew]))
        (should= "cordelia" (get-in idx ["lantern-room" :crew])))))

  (it "locates a nested session via the index with one existence check"
    (let [fs* (fs*)
          checks (atom [])
          orig fs/exists?]
      (sut/mkdirs*! fs* (sut/session-dir test-dir "cordelia" "lantern-room"))
      (sut/atomic-spit! fs* (sut/session-edn-path test-dir "cordelia" "lantern-room") "{}")
      (sut/write-index! fs* test-dir {"lantern-room" {:crew "cordelia"}})
      (with-redefs [fs/exists? (fn [f path] (swap! checks conj path) (orig f path))]
        (should= "cordelia" (:crew (sut/locate-session test-dir "lantern-room" fs*))))
      (should= [(sut/session-edn-path test-dir "cordelia" "lantern-room")] @checks)))

  (it "scans nested directories when the index does not know the session and repairs the index"
    (let [fs*  (fs*)
          path (sut/session-edn-path test-dir "cordelia" "lantern-room")]
      (sut/mkdirs*! fs* (sut/session-dir test-dir "cordelia" "lantern-room"))
      (sut/atomic-spit! fs* path
                        (sut/write-edn {:id "lantern-room" :name "Lantern Room"
                                        :crew "cordelia" }))
      (sut/write-index! fs* test-dir {"harbor-log" {:crew "main" }})
      (let [loc (sut/locate-session test-dir "lantern-room" fs*)]
        (should= "cordelia" (:crew loc))
        (should= "cordelia" (:crew loc)))
      (let [idx (sut/read-index fs* test-dir)]
        (should= "main" (get-in idx ["harbor-log" :crew]))
        (should= "cordelia" (get-in idx ["lantern-room" :crew]))
        (should= "cordelia" (get-in idx ["lantern-room" :crew])))))

  (it "does not scan session directories when the indexed session is on disk"
    ;; Every get-session/get-transcript/persist goes through locate-session;
    ;; a scan reads+parses every session.edn on the host (456 on zanebot,
    ;; ~700ms) — it is the miss path, never the hit path.
    (let [fs* (fs*)]
      (sut/mkdirs*! fs* (sut/session-dir test-dir "cordelia" "lantern-room"))
      (sut/atomic-spit! fs* (sut/session-edn-path test-dir "cordelia" "lantern-room")
                        (sut/write-edn {:id "lantern-room" :crew "cordelia" }))
      (sut/write-index! fs* test-dir
                        {"lantern-room" {:crew "cordelia" }})
      (with-redefs [sut/scan-session-dirs (fn [& _] (throw (ex-info "scanned on an index hit" {})))]
        (should= (sut/session-dir test-dir "cordelia" "lantern-room")
                 (:dir (sut/locate-session test-dir "lantern-room" fs*))))))

  (it "finds a session as soon as it appears after a miss"
    (let [fs*  (fs*)
          path (sut/session-edn-path test-dir "cordelia" "new-lantern")]
      (should-be-nil (sut/locate-session test-dir "new-lantern" fs*))
      (sut/mkdirs*! fs* (sut/session-dir test-dir "cordelia" "new-lantern"))
      (sut/atomic-spit! fs* path (sut/write-edn {:id "new-lantern" :crew "cordelia"}))
      (should= "cordelia" (:crew (sut/locate-session test-dir "new-lantern" fs*)))
      (should= "cordelia" (get-in (sut/read-index fs* test-dir) ["new-lantern" :crew]))))

  (it "never reads sidecars to find a missing session"
    (let [fs* (fs*)
          reads (atom [])
          checks (atom [])
          original-slurp fs/slurp
          original-exists fs/exists?]
      (doseq [crew ["main" "cordelia"]]
        (sut/mkdirs*! fs* (sut/session-dir test-dir crew "other"))
        (sut/atomic-spit! fs* (sut/session-edn-path test-dir crew "other") "{:id \"other\"}"))
      (with-redefs [fs/slurp (fn [f p] (swap! reads conj p) (original-slurp f p))
                    fs/exists? (fn [f p] (swap! checks conj p) (original-exists f p))]
        (should-be-nil (sut/locate-session test-dir "absent" fs*)))
      (should (every? #(not (str/ends-with? % "session.edn")) @reads))
      (should (<= (count (filter #(str/ends-with? % "/absent/session.edn") @checks)) 2))))

  (it "backfills title, origin and the first user line from a legacy session"
    (let [fs* (fs*)
          dir (sut/session-dir test-dir "cordelia" "legacy")]
      (sut/mkdirs*! fs* dir)
      (sut/atomic-spit! fs* (sut/session-edn-path test-dir "cordelia" "legacy")
                        (sut/write-edn {:id "legacy" :name "legacy" :crew "cordelia"
                                        :title "Beacon" :origin {:kind :discord}}))
      (sut/write-transcript! test-dir "cordelia" "legacy"
                             [{:type "message" :message {:role "user" :content "  First light\nSecond"}}] fs*)
      (sut/write-index! fs* test-dir {"legacy" {:crew "cordelia"}})
      (let [row (get (sut/repair-index! fs* test-dir) "legacy")]
        (should= "Beacon" (:title row))
        (should= {:kind :discord} (:origin row))
        (should= "First light" (:preview row)))))

  (it "rebuilds the index only on explicit repair"
    (let [fs* (fs*)]
      (sut/mkdirs*! fs* (sut/session-dir test-dir "cordelia" "lantern-room"))
      (sut/atomic-spit! fs* (sut/session-edn-path test-dir "cordelia" "lantern-room")
                        (sut/write-edn {:id "lantern-room" :crew "cordelia"}))
      (sut/write-index! fs* test-dir {"deleted-room" {:crew "main"}})
      (should= {"lantern-room" {:crew "cordelia" :id "lantern-room"}}
               (update-vals (sut/repair-index! fs* test-dir) #(select-keys % [:crew :id])))
      (should= "cordelia" (get-in (sut/read-index fs* test-dir) ["lantern-room" :crew]))
      (should-be-nil (get (sut/read-index fs* test-dir) "deleted-room"))))

  (it "lists two thousand indexed sessions with one index parse"
    (let [fs* (fs*)
          path (sut/index-path test-dir)
          reads (atom 0)
          original-slurp fs/slurp
          entries (into {} (map (fn [n] [(str "session-" n) {:crew "main"}]) (range 2000)))]
      (fs/spit fs* path (sut/write-edn entries))
      (let [started (System/nanoTime)]
        (with-redefs [fs/slurp (fn [f p]
                                (when (= path p) (swap! reads inc))
                                (original-slurp f p))]
          (should= 2000 (count (sut/read-index fs* test-dir)))
          (dotimes [_ 2000] (sut/read-index fs* test-dir)))
        (should= 1 @reads)
        (should (< (/ (- (System/nanoTime) started) 1e9) 1.0)))))

  (it "parses the index once for repeated indexed lookups, then reloads after disk changes"
    (let [fs* (fs*)
          path (sut/index-path test-dir)
          session (sut/session-edn-path test-dir "main" "beacon")
          reads (atom 0)
          original-slurp fs/slurp]
      (sut/mkdirs*! fs* (sut/session-dir test-dir "main" "beacon"))
      (fs/spit fs* session "{:id \"beacon\" :crew \"main\"}")
      (fs/spit fs* path "{\"beacon\" {:crew \"main\"}}")
      (with-redefs [fs/slurp (fn [f p]
                              (when (= path p) (swap! reads inc))
                              (original-slurp f p))]
        (dotimes [_ 50]
          (should= "main" (:crew (sut/locate-session test-dir "beacon" fs*))))
        (should= 1 @reads)
        (fs/spit fs* path "{\"beacon\" {:crew \"main\" :updated-at \"later\"}}")
        (should= "later" (:updated-at (sut/locate-session test-dir "beacon" fs*)))
        (should= 2 @reads))))

  (it "reuses an unchanged index and reloads it after an external write"
    (let [fs* (fs*)
          reads (atom 0)
          original-slurp fs/slurp
          path (sut/index-path test-dir)]
      (sut/write-index! fs* test-dir {"one" {:crew "main"}})
      (with-redefs [fs/slurp (fn [f p]
                              (when (= path p) (swap! reads inc))
                              (original-slurp f p))]
        (dotimes [_ 20] (sut/read-index fs* test-dir))
        (should= 0 @reads)
        (fs/spit fs* path "{\"two\" {:crew \"main\"}}")
        (should= "main" (get-in (sut/read-index fs* test-dir) ["two" :crew]))
        (should= 1 @reads))))

  (it "repairs a stale index row when the session lives under another crew"
    (let [fs* (fs*)]
      (sut/mkdirs*! fs* (sut/session-dir test-dir "cordelia" "lantern-room"))
      (sut/atomic-spit! fs* (sut/session-edn-path test-dir "cordelia" "lantern-room")
                        (sut/write-edn {:id "lantern-room" :crew "cordelia" }))
      (sut/write-index! fs* test-dir
                        {"lantern-room" {:crew "main" }})
      (let [loc (sut/locate-session test-dir "lantern-room" fs*)]
        (should= "cordelia" (:crew loc))
        (should= (sut/session-dir test-dir "cordelia" "lantern-room") (:dir loc)))
      (should= "cordelia" (get-in (sut/read-index fs* test-dir) ["lantern-room" :crew]))
      (with-redefs [sut/scan-session-dirs (fn [& _] (throw (ex-info "scanned after repair" {})))]
        (should= "cordelia" (:crew (sut/locate-session test-dir "lantern-room" fs*))))))

  (it "refuses a create when the id already belongs to another crew"
    (let [fs* (fs*)]
      (sut/mkdirs*! fs* (sut/session-dir test-dir "cordelia" "lantern-room"))
      (sut/atomic-spit! fs* (sut/session-edn-path test-dir "cordelia" "lantern-room") "{}")
      (sut/write-index! fs* test-dir {"lantern-room" {:crew "cordelia"}})
      (try
        (sut/assert-unique-session-id! test-dir "lantern-room" "main" fs*)
        (should-fail "expected collision")
        (catch clojure.lang.ExceptionInfo e
          (should= :crew-collision (:reason (ex-data e)))))))

  (it "warns :session/split-directory once when a session id exists under two crew folders (isaac-2jjb)"
    (let [fs* (fs*)]
      (sut/mkdirs*! fs* (sut/session-dir test-dir "main" "lantern-room"))
      (sut/atomic-spit! fs* (sut/session-edn-path test-dir "main" "lantern-room")
                        (sut/write-edn {:id "lantern-room" :crew "main" }))
      (sut/mkdirs*! fs* (sut/session-dir test-dir "cordelia" "lantern-room"))
      (sut/atomic-spit! fs* (sut/session-edn-path test-dir "cordelia" "lantern-room")
                        (sut/write-edn {:id "lantern-room" :crew "cordelia" }))
      (log/capture-logs
        (let [scanned (sut/scan-session-dirs fs* test-dir)
              warnings (filter #(= :session/split-directory (:event %)) @log/captured-logs)]
          (should (contains? scanned "lantern-room"))
          (should= 1 (count warnings))
          (should= :warn (:level (first warnings)))
          (should= "lantern-room" (:id (first warnings)))
          (should= #{"main" "cordelia"} (set (:crews (first warnings))))))))
  )

(describe "impl-common resolve-entry-id"

  (it "returns nil for a nil identifier even when a session named 'session' exists"
    (should= nil (sut/resolve-entry-id {"session" {:id "session"}} nil)))

  (it "returns nil for a blank identifier even when a session named 'session' exists"
    (should= nil (sut/resolve-entry-id {"session" {:id "session"}} "")))

  (it "still resolves a literal 'session' identifier"
    (should= "session" (sut/resolve-entry-id {"session" {:id "session"}} "session"))))

(describe "impl-common ednl transcript"

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (nexus/-with-nexus {:fs (fs/mem-fs)}
      (sut/write-transcript! test-dir session-id entries (fs*))
      (example)))

  (it "round-trips EDN maps as one object per line"
    (should= entries (sut/read-transcript-raw test-dir session-id (fs*))))

  (it "read-edn-line reads a keyword map from pr-str"
    (should= {:type "message" :id "a"}
             (sut/read-edn-line (pr-str {:type "message" :id "a"}))))

  (it "reads the last EDNL object from a tail window"
    (should= (last entries)
             (sut/last-transcript-entry (fs*) (sut/current-transcript-path test-dir session-id))))

  (it "grows the tail window when the last object is larger than the first probe"
    (let [big {:type "message" :id "z" :content (apply str (repeat 5000 "x"))}
          all (conj entries big)]
      (sut/write-transcript! test-dir session-id all (fs*))
      (should= big (sut/last-transcript-entry (fs*) (sut/current-transcript-path test-dir session-id)))))

  (it "still finds the last object when read-bytes returns at most 8192 bytes"
    (let [payload (apply str "690: :on-change (fn [_])\n"
                             (repeat 400 ":value (or (:title footer) \"\")\n"))
          big     {:type "message" :id "z" :content payload}
          path    (sut/current-transcript-path test-dir session-id)
          orig    fs/read-bytes]
      (sut/write-transcript! test-dir session-id (conj entries big) (fs*))
      (with-redefs [fs/read-bytes (fn [fs path off len]
                                    (orig fs path off (min (long len) 8192)))]
        (should= "z" (:id (sut/last-transcript-entry (fs*) path))))))

  (it "skips a torn trailing line and returns the previous object"
    (let [path (sut/current-transcript-path test-dir session-id)]
      (fs/spit (fs*) path "{:type \"message\", :id \"torn\", :content \"unterminated\n" :append true)
      (should= "c" (:id (sut/last-transcript-entry (fs*) path)))))

  (it "returns nil when the transcript file is missing"
    (should-be-nil (sut/last-transcript-entry (fs*) (sut/current-transcript-path test-dir "missing")))))

(describe "impl-common write-edn"

  (it "serializes a session header with pr-str"
    (should= "{:type \"session\", :id \"abc12345\", :cwd \"/tmp\"}\n"
             (sut/write-edn {:type "session" :id "abc12345" :cwd "/tmp"})))

  (it "write-transcript! persists EDN lines"
    (nexus/-with-nexus {:fs (fs/mem-fs)}
      (sut/write-transcript! test-dir session-id [{:type "session" :id "abc12345"}] (fs*))
      (should= ["{:type \"session\", :id \"abc12345\"}"]
               (str/split-lines (fs/slurp (fs*) (sut/current-transcript-path test-dir session-id)))))))

(describe "impl-common concurrent append-entry!"

  (it "keeps one complete EDN object per line when two threads append at the same instant"
    (nexus/-with-nexus {:fs (fs/mem-fs)}
      (let [fs*     (fs*)
            orig    sut/spit*!
            done    (java.util.concurrent.CountDownLatch. 2)
            errors  (atom [])
            payload (apply str (repeat 80 "See [the TDD skill] "))
            port    {:type "message" :id "port" :content payload}
            star    {:type "message" :id "starboard" :content payload}]
        (sut/write-transcript! test-dir session-id [{:type "session" :id "hdr"}] fs*)
        (with-redefs [sut/spit*! (fn [fs path content & options]
                                   (doseq [ch (str content)]
                                     (apply orig fs path (str ch) options)))]
          (future
            (try (sut/append-entry! test-dir session-id port fs*)
                 (catch Throwable t (swap! errors conj t))
                 (finally (.countDown done))))
          (future
            (try (sut/append-entry! test-dir session-id star fs*)
                 (catch Throwable t (swap! errors conj t))
                 (finally (.countDown done))))
          (.await done))
        (should= [] (map str @errors))
        (let [text  (fs/slurp fs* (sut/current-transcript-path test-dir session-id))
              lines (vec (remove str/blank? (str/split-lines text)))]
          (should= 3 (count lines))
          (doseq [line lines]
            (let [parsed (try (sut/read-edn-line line) (catch Exception e e))]
              (should (map? parsed)))))))))

(describe "impl-common turn markers"

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (nexus/-with-nexus {:fs (fs/mem-fs)}
      (example)))

  (it "reads a legacy sessions/turns/<id>.edn marker when the product path is absent"
    (let [fs*    (fs*)
          marker {:source :comm :started-at "2026-04-21T09:59:30Z"}]
      (fs/mkdirs fs* (str test-dir "/sessions/turns"))
      (fs/spit fs* (sut/legacy-turn-marker-path test-dir session-id) (pr-str marker))
      (let [found (sut/turn-markers* test-dir fs*)]
        (should= 1 (count found))
        (should= :comm (:source (first found)))
        (should= session-id (:session-id (first found))))))

  (it "prefers the product sessions/<id>/turn.edn marker over the legacy path"
    (let [fs*     (fs*)
          product {:source :hail :started-at "2026-04-21T10:00:00Z"}
          legacy  {:source :comm :started-at "2026-04-21T09:00:00Z"}]
      (fs/mkdirs fs* (str test-dir "/sessions/" session-id))
      (fs/mkdirs fs* (str test-dir "/sessions/turns"))
      (fs/spit fs* (sut/turn-marker-path test-dir session-id) (pr-str product))
      (fs/spit fs* (sut/legacy-turn-marker-path test-dir session-id) (pr-str legacy))
      (let [found (sut/turn-markers* test-dir fs*)]
        (should= 1 (count found))
        (should= :hail (:source (first found)))))))

(describe "impl-common one unreadable turn marker"

  ;; A marker the EDN reader rejects must not abort the read of every marker:
  ;; the weather sweep reads them all in one pass, and one bad record was
  ;; stopping it for every record.

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (log/capture-logs
      (nexus/-with-nexus {:fs (fs/mem-fs)}
        (example))))

  (it "skips a turn.edn the reader rejects and still returns the readable one"
    (let [fs* (fs*)]
      (fs/mkdirs fs* (str test-dir "/sessions/good"))
      (fs/mkdirs fs* (str test-dir "/sessions/bad"))
      (fs/spit fs* (sut/turn-marker-path test-dir "good")
               (pr-str {:suspended true :retry-at "2026-04-21T10:00:00Z"}))
      (fs/spit fs* (sut/turn-marker-path test-dir "bad")
               "{:suspended true :observers [#object[isaac.agent.tool.subagent$observer_factory$fn$reify 0x1 \"not-edn\"]]}")
      (let [found (sut/turn-markers* test-dir fs*)
            ids   (set (map :session-id found))
            logged (filter #(= :session/turn-marker-unreadable (:event %)) @log/captured-logs)
            bad    (sut/turn-marker-path test-dir "bad")
            asides (filter #(re-find #"turn\.edn\.unreadable-\d+" %)
                           (or (fs/children fs* (fs/parent bad)) []))]
        (should= #{"good"} ids)
        (should= ["bad"] (mapv :session-id logged))
        (should= 1 (count logged))
        (should (every? :ex-class logged))
        ;; Quarantine, not deletion: the bytes move aside and a second read
        ;; neither sees the record nor logs it again.
        (should-not (fs/exists? fs* bad))
        (should= 1 (count asides))
        (should (re-find #"#object" (fs/slurp fs* (str (fs/parent bad) "/" (first asides)))))
        (sut/turn-markers* test-dir fs*)
        (should= 1 (count (filter #(= :session/turn-marker-unreadable (:event %))
                                  @log/captured-logs))))))
  )

(describe "impl-common chronicle-transcript"

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (nexus/-with-nexus {:fs (fs/mem-fs)}
      (example)))

  (it "concatenates the frozen compacted prefix then compacted current"
    (let [fs*     (fs*)
          header  {:type "session" :id "hdr"}
          m1      {:type "message" :id "m1" :message {:role "user" :content "First"}}
          m2      {:type "message" :id "m2" :message {:role "assistant" :content "Second"}}
          m3      {:type "message" :id "m3" :message {:role "user" :content "Third"}}
          compact {:type "compaction" :id "c1" :summary "Summary"}]
      (sut/write-ednl! fs* (sut/frozen-transcript-path test-dir session-id 0)
                       [header m1 m2])
      (sut/write-transcript! test-dir session-id [compact m3] fs*)
      (let [chronicle (sut/read-chronicle test-dir session-id fs*)
            types     (mapv :type chronicle)]
        ;; retain freezes only the compacted prefix; kept tail lives only
        ;; in the new current.
        (should= ["session" "message" "message" "compaction" "message"] types)
        (should= 5 (count chronicle))
        (should= "m3" (:id (last chronicle)))))))

(defn- valid-sidecar [id]
  {:id         id
   :crew       "main"
   :key        id
   :name       id
   :origin     {:kind :cli}
   :created-at "2026-09-05T04:00:00"
   :updated-at "2026-09-05T04:00:00"
   :tags       #{}})

(describe "impl-common conversation persist lock"

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (nexus/-with-nexus {:fs (fs/mem-fs)}
      (example)))

  (it "serializes persist and read of the same session-key so a reader never sees a blank sidecar"
    (let [fs*       (fs*)
          path      (sut/session-edn-path test-dir session-id)
          orig-spit sut/spit*!
          errors    (atom [])
          blanks    (atom [])
          done      (java.util.concurrent.CountDownLatch. 2)
          identity-defaults (fn [entry] entry)]
      (sut/mkdirs*! fs* (sut/session-dir test-dir session-id))
      (sut/atomic-spit! fs* path (sut/write-edn (valid-sidecar session-id)))
      (with-redefs [sut/spit*! (fn [fs p content & options]
                                 (when-not (:append (apply hash-map options))
                                   (apply orig-spit fs p "" options))
                                 (apply orig-spit fs p content options))]
        (future
          (try
            (dotimes [_ 8]
              (sut/with-persist-lock session-id
                (fn []
                  (sut/spit*! fs* path (sut/write-edn (valid-sidecar session-id))))))
            (catch Throwable t (swap! errors conj t))
            (finally (.countDown done))))
        (future
          (try
            (dotimes [_ 20]
              (let [[_ entry] (sut/read-session-entry identity-defaults test-dir session-id fs*)]
                (when (or (nil? (:name entry)) (str/blank? (:name entry)))
                  (swap! blanks conj :skeleton))))
            (catch Throwable t (swap! errors conj t))
            (finally (.countDown done))))
        (.await done))
      (should= [] (map str @errors))
      (should= [] @blanks))))

(describe "impl-common crash-safe whole-file writes"

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (nexus/-with-nexus {:fs (fs/mem-fs)}
      (example)))

  (it "leaves the previous ednl intact when a rewrite crashes after writing the temp file"
    (let [fs*     (fs*)
          path    (sut/current-transcript-path test-dir session-id)
          orig    sut/spit*!
          crashed (atom false)]
      (sut/write-ednl! fs* path entries)
      (with-redefs [sut/spit*! (fn [fs p content & options]
                                 (apply orig fs p content options)
                                 (when (str/includes? (str p) ".tmp")
                                   (reset! crashed true)
                                   (throw (ex-info "crash mid-write" {:path p}))))]
        (try
          (sut/write-ednl! fs* path [{:type "message" :id "z"}])
          (catch clojure.lang.ExceptionInfo e
            (should= "crash mid-write" (ex-message e)))))
      (should @crashed)
      (should= entries (sut/read-ednl fs* path))))

  (it "leaves the previous session.edn intact when a sidecar rewrite crashes after writing the temp file"
    (let [fs*  (fs*)
          path (sut/session-edn-path test-dir session-id)
          orig sut/spit*!
          prior (valid-sidecar session-id)]
      (sut/mkdirs*! fs* (sut/session-dir test-dir session-id))
      (sut/atomic-spit! fs* path (sut/write-edn prior))
      (with-redefs [sut/spit*! (fn [fs p content & options]
                                 (apply orig fs p content options)
                                 (when (str/includes? (str p) ".tmp")
                                   (throw (ex-info "crash mid-write" {:path p}))))]
        (try
          (sut/atomic-spit! fs* path (sut/write-edn (assoc prior :name "mutated")))
          (catch clojure.lang.ExceptionInfo _)))
      (should= prior (edn/read-string (fs/slurp fs* path))))))

(describe "impl-common unreadable existing session"

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (nexus/-with-nexus {:fs (fs/mem-fs)}
      (example)))

  (it "throws :session/unreadable when an existing session.edn is blank"
    (let [fs*  (fs*)
          path (sut/session-edn-path test-dir session-id)]
      (sut/mkdirs*! fs* (sut/session-dir test-dir session-id))
      (sut/spit*! fs* path "")
      (try
        (sut/read-session-entry identity test-dir session-id fs*)
        (should-fail "expected unreadable")
        (catch clojure.lang.ExceptionInfo e
          (should= :session/unreadable (:reason (ex-data e)))))))

  (it "throws :session/unreadable when an existing session.edn is unparseable"
    (let [fs*  (fs*)
          path (sut/session-edn-path test-dir session-id)]
      (sut/mkdirs*! fs* (sut/session-dir test-dir session-id))
      (sut/spit*! fs* path "{:id \"sess\" :name")
      (try
        (sut/read-session-entry identity test-dir session-id fs*)
        (should-fail "expected unreadable")
        (catch clojure.lang.ExceptionInfo e
          (should= :session/unreadable (:reason (ex-data e)))))))
  )

(describe "impl-common request-cancel!*"

  (around [example]
    (nexus/-with-nexus {:fs (fs/mem-fs)}
      (example)))

  (defn- make-crew-session! []
    (let [fs* (fs*)]
      (sut/mkdirs*! fs* (sut/session-dir test-dir crew-id session-id))
      (sut/atomic-spit! fs* (sut/session-edn-path test-dir crew-id session-id)
                        (sut/write-edn {:id session-id :crew crew-id}))))

  (defn- make-flat-session! []
    (let [fs* (fs*)]
      (sut/mkdirs*! fs* (sut/session-dir test-dir session-id))
      (sut/atomic-spit! fs* (sut/session-edn-path test-dir session-id)
                        (sut/write-edn {:id session-id}))))

  (it "stamps :cancelled on a crew-nested session's marker (isaac-3mtu)"
    (make-crew-session!)
    (let [fs*         (fs*)
          marker-path (sut/turn-marker-path test-dir crew-id session-id)]
      (sut/record-turn-marker!* test-dir session-id {:source :cli} fs*)
      (should (sut/exists?* fs* marker-path))
      (should (sut/request-cancel!* test-dir session-id fs*))
      (should= true (:cancelled (edn/read-string (fs/slurp fs* marker-path))))
      (should= session-id (:session-id (edn/read-string (fs/slurp fs* marker-path))))))

  (it "polls a named session's cancellation marker through the slug index"
    (let [fs* (fs*)
          id "quiet-llama"]
      (sut/mkdirs*! fs* (sut/session-dir test-dir crew-id id))
      (sut/atomic-spit! fs* (sut/session-edn-path test-dir crew-id id)
                        (sut/write-edn {:id id :crew crew-id}))
      (sut/record-turn-marker!* test-dir "Quiet Llama" {:source :cli :cancelled true} fs*)
      (should= true (:cancelled (sut/get-cancellation-marker* test-dir "Quiet Llama" fs*)))))

  (it "returns nil and writes nothing when the session has no marker"
    (make-crew-session!)
    (let [fs* (fs*)]
      (should-be-nil (sut/request-cancel!* test-dir session-id fs*))
      (should-not (sut/exists?* fs* (sut/turn-marker-path test-dir crew-id session-id)))
      (should-not (sut/exists?* fs* (sut/turn-marker-path test-dir session-id)))))

  (it "still stamps a flat-layout session's marker at the legacy location"
    (make-flat-session!)
    (let [fs*         (fs*)
          marker-path (sut/turn-marker-path test-dir session-id)]
      (sut/atomic-spit! fs* marker-path (sut/write-edn {:source :cli}))
      (should (sut/request-cancel!* test-dir session-id fs*))
      (should= true (:cancelled (edn/read-string (fs/slurp fs* marker-path))))))

  (it "ends a turn whose marker the reader rejects instead of throwing"
    (log/capture-logs
      (make-crew-session!)
      (let [fs*         (fs*)
            marker-path (sut/turn-marker-path test-dir crew-id session-id)
            poisoned    (str (pr-str {:suspended true
                                      :observers [(reify Object (toString [_] "not-edn"))]})
                             "\n")]
        (fs/spit fs* marker-path poisoned)
        (should= {:ended :unreadable} (sut/request-cancel!* test-dir session-id fs*))
        (should-be-nil (sut/get-turn-marker* test-dir session-id fs*))
        (should-be-nil (sut/get-cancellation-marker* test-dir session-id fs*))
        (let [asides (filter #(re-find #"turn\.edn\.unreadable-\d+" %)
                            (or (fs/children fs* (fs/parent marker-path)) []))]
          (should-not (fs/exists? fs* marker-path))
          (should= 1 (count asides))
          (should= poisoned (fs/slurp fs* (str (fs/parent marker-path) "/" (first asides))))))))

  )

(describe "impl-common quarantine keeps both records"

  ;; RealFs -move deletes a destination that already exists before renameTo.
  ;; Two quarantines that land on one name must not: each record's bytes
  ;; survive, and a move whose source is gone deletes nothing.

  (it "keeps both records when two quarantines share one millisecond"
    (let [dir  (str (System/getProperty "java.io.tmpdir") "/quarantine-both-" (System/currentTimeMillis))
          path (str dir "/turn.edn")
          text "{:suspended true :observers [#object[some.class 0x1 \"poison\"]]}\n"]
      (.mkdirs (java.io.File. dir))
      (spit path text)
      ;; The first call is forced onto one name. The second asks for that same
      ;; name, finds it taken, and must take the next free name instead of
      ;; overwriting. Forcing both calls onto one name is what v2 did, and it
      ;; destroyed the first record. The taken name is an empty reservation,
      ;; which is the state two calls produce when they read one millisecond.
      ;; The second record does not land on the forced name: v2's move deletes
      ;; the first file and then fails, so it keeps the bare turn.edn name,
      ;; while a fix picks the next free suffix. Either way both byte copies
      ;; must survive, so every aside is counted, not only the forced name.
      (let [calls (atom 0)
            real-name sut/quarantine-name]
        (with-redefs [sut/quarantine-name
                      (fn [fs* p now]
                        (if (< (first (swap-vals! calls inc)) 2)
                          (str p ".unreadable-1000")
                          (real-name fs* p now)))]
          (should (sut/quarantine-marker! (fs/real-fs) path))
          (spit path text)
          (should (sut/quarantine-marker! (fs/real-fs) path))))
      (let [asides (->> (.listFiles (java.io.File. dir))
                        (filter #(re-find #"turn\.edn\.unreadable-" (.getName %)))
                        vec)]
        (should= 2 (count asides))
        (should (every? #(= text (slurp %)) asides))
        (should-not (.exists (java.io.File. path))))))

  (it "deletes nothing when the source has already vanished"
    (let [dir  (str (System/getProperty "java.io.tmpdir") "/quarantine-gone-" (System/currentTimeMillis))
          dest (str dir "/turn.edn.unreadable-1000")
          kept "{:suspended true :observers [#object[some.class 0x1 \"earlier\"]]}\n"]
      (.mkdirs (java.io.File. dir))
      (spit dest kept)
      (should-be-nil (sut/quarantine-marker! (fs/real-fs) (str dir "/turn.edn")))
      (should (.exists (java.io.File. dest)))
      (should= kept (slurp dest))))

  (it "drops its own empty reservation when the move does not land"
    ;; v5 reserves nothing, so there is no empty file to drop. A name that
    ;; already holds bytes is not ours to replace: the move is refused, both
    ;; files survive byte for byte, and no empty file is created. The title is
    ;; the bean scenario, kept so the acceptance maps.
    (let [dir  (str (System/getProperty "java.io.tmpdir") "/quarantine-collision-" (System/currentTimeMillis))
          path (str dir "/turn.edn")
          text "{:suspended true :observers [#object[some.class 0x1 \"poison\"]]}\n"
          kept "{:suspended true :observers [#object[some.class 0x1 \"kept\"]]}\n"]
      (.mkdirs (java.io.File. dir))
      (spit path text)
      (let [taken (sut/quarantine-name (fs/real-fs) path 1000)]
        (spit taken kept)
        (with-redefs [sut/quarantine-name (fn [_ _ _] taken)]
          (should-be-nil (sut/quarantine-marker! (fs/real-fs) path)))
        (should= kept (slurp taken))
        (should= text (slurp path))
        (should= 0 (count (filter #(zero? (.length %)) (.listFiles (java.io.File. dir))))))))

  (it "leaves the source untouched and creates no empty file when the move is refused"
    ;; Every name the move would take is occupied, so the move never lands.
    ;; The source stays byte for byte and no new file appears.
    (let [dir  (str (System/getProperty "java.io.tmpdir") "/quarantine-refused-" (System/currentTimeMillis))
          path (str dir "/turn.edn")
          text "{:suspended true :observers [#object[some.class 0x1 \"poison\"]]}\n"]
      (.mkdirs (java.io.File. dir))
      (spit path text)
      (with-redefs [sut/quarantine-name (fn [_ p _] (str p ".unreadable-taken"))]
        (spit (str path ".unreadable-taken") "{:kept true}\n")
        (should-be-nil (sut/quarantine-marker! (fs/real-fs) path))
        (should= text (slurp path))
        (should= "{:kept true}\n" (slurp (str path ".unreadable-taken")))
        (should= 0 (count (filter #(zero? (.length %)) (.listFiles (java.io.File. dir)))))
        (should= 2 (count (.listFiles (java.io.File. dir)))))))

  (it "logs an unreadable marker once when a hard link cannot be made"
    (log/capture-logs
      (nexus/-with-nexus {:fs (fs/real-fs)}
        (let [dir  (str (System/getProperty "java.io.tmpdir") "/quarantine-impossible-" (random-uuid))
              path (str dir "/sessions/bad/turn.edn")]
          (.mkdirs (java.io.File. (str dir "/sessions/bad")))
          (spit path "#object[unreadable]")
          (with-redefs [sut/quarantine-marker! (fn [_ _] nil)]
            (sut/turn-markers* dir (fs/real-fs))
            (sut/turn-markers* dir (fs/real-fs)))
          (should= 1 (count (filter #(= :session/turn-marker-unreadable (:event %))
                                    @log/captured-logs)))))))

  (it "creates no file when the source has already vanished"
    ;; Nothing is reserved before the move, so a source that is already gone
    ;; leaves the directory exactly as it was.
    (let [dir  (str (System/getProperty "java.io.tmpdir") "/quarantine-empty-" (System/currentTimeMillis))
          path (str dir "/turn.edn")]
      (.mkdirs (java.io.File. dir))
      (should-be-nil (sut/quarantine-marker! (fs/real-fs) path))
      (should= 0 (count (.listFiles (java.io.File. dir))))))

  (it "deletes only the source, and only after the link landed"
    ;; The quarantine path may delete the source and nothing else. A collision
    ;; deletes nothing; a landing deletes exactly the source. The real delete is
    ;; counted through a file-tree snapshot, because babashka cannot redef a
    ;; java interop var.
    (let [dir  (str (System/getProperty "java.io.tmpdir") "/quarantine-deletes-" (System/currentTimeMillis))
          path (str dir "/turn.edn")
          text "{:suspended true}\n"
          names (fn [] (set (map #(.getName %) (.listFiles (java.io.File. dir)))))]
      (.mkdirs (java.io.File. dir))
      (spit path text)
      (with-redefs [sut/quarantine-name (fn [_ p _] (str p ".unreadable-taken"))]
        (spit (str path ".unreadable-taken") "{:kept true}\n")
        (let [before (names)]
          (should-be-nil (sut/quarantine-marker! (fs/real-fs) path))
          (should= before (names))
          (should= text (slurp path))
          (should= "{:kept true}\n" (slurp (str path ".unreadable-taken")))))
      (.delete (java.io.File. (str path ".unreadable-taken")))
      (let [before (names)]
        (should (sut/quarantine-marker! (fs/real-fs) path))
        (should-not (.exists (java.io.File. path)))
        (should= (disj before "turn.edn") (disj (names) (first (filter #(.startsWith % "turn.edn.unreadable-") (names))))))))


  )

(describe "message-tokens"

  (it "counts the text and the tool call it came with"
    (let [text {:type "text" :text "The bilge is dry."}
          call {:type "toolCall" :id "c1" :name "exec__run" :arguments {:command "echo hello from the hold"}}
          size #(sut/message-tokens {:role "assistant" :content %})]
      (should= (+ (size [text]) (size [call])) (size [text call])))))

(describe "a transcript line that cannot be read"

  (around [it] (nexus/-with-nexus {:fs (fs/mem-fs)} (log/capture-logs (it))))

  (it "is never written: a garbled argument name is saved as a string"
    (let [path  (sut/current-transcript-path test-dir crew-id session-id)
          names [" in scenarios 1-2. " "Bean:" "say \"dry" "" "x)"]
          entry (fn [f] {:type "message" :message {:arguments (into {} (map (juxt f count)) names)}})]
      (sut/write-ednl! (fs*) path [(entry keyword)])
      (should= [(entry identity)] (sut/read-ednl (fs*) path))))

  (it "leaves readable names and awkward values exactly as they were"
    (let [path  (sut/current-transcript-path test-dir crew-id session-id)
          entry {:type "message" :a-b? 1 :isaac.comm/text "git log \"a\\\\\"b\" \\\n\ttab\r" :kind :end-turn}]
      (sut/write-ednl! (fs*) path [entry entry])
      (should= [entry entry] (sut/read-ednl (fs*) path))
      (should= [] @log/captured-logs)))

  (it "does not hide the lines after it, even when the damage reads as something else"
    (let [path (sut/current-transcript-path test-dir crew-id session-id)]
      (sut/spit*! (fs*) path "{:id \"a\"}\n\"stray\" words\n{:id \"b\"}\n\n{:id \"c\"} {:id \"d\"}\n{:id \"e\n")
      (should= ["a" "b" "c" "d"] (map :id (sut/read-ednl (fs*) path)))
      (should= [2 6] (keep :line @log/captured-logs))))

  (it "stays in the current transcript when no history is set aside"
    (let [path (sut/current-transcript-path test-dir crew-id session-id)]
      (sut/spit*! (fs*) path "{:id \"a\"}\n{:id \"torn\n{:id \"b\"}\n")
      (sut/archive-transcript! (fs*) path nil [{:id "a"}] [{:id "b"}])
      (should= "{:id \"torn\n{:id \"b\"}\n" (fs/slurp (fs*) path)))))

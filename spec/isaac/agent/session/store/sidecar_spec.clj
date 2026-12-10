(ns isaac.agent.session.store.sidecar-spec
  (:require
    [clojure.string :as str]
    [isaac.foundation.fs :as fs]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.session.store.sidecar :as sut]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer [describe it should should-fail should-not should-not= should-throw should=]]))

(def test-dir "/test/sidecar-store")

(describe "sidecar session store"

  (it "marks a named session in flight under its slug"
    (let [mem (fs/mem-fs)]
      (nexus/-with-nexus {:fs mem}
        (let [s (sut/create-store test-dir)]
          (store/open-session! s "Quiet Llama" {:crew "zane"})
          (try
            (should (store/mark-in-flight! s "Quiet Llama"))
            (should= ["quiet-llama"] (store/in-flight-sessions s))
            (finally (store/clear-in-flight! s "Quiet Llama")))))))

  (it "clears a slugged session's in-flight state by display name"
    (let [mem (fs/mem-fs)]
      (nexus/-with-nexus {:fs mem}
        (let [s (sut/create-store test-dir)]
          (store/open-session! s "Quiet Llama" {:crew "zane"})
          (store/mark-in-flight! s "quiet-llama")
          (try
            (store/clear-in-flight! s "Quiet Llama")
            (should= [] (store/in-flight-sessions s))
            (finally (store/clear-in-flight! s "quiet-llama")))))))

  (it "recognizes a slugged in-flight session by display name"
    (let [mem (fs/mem-fs)]
      (nexus/-with-nexus {:fs mem}
        (let [s (sut/create-store test-dir)]
          (store/open-session! s "Quiet Llama" {:crew "zane"})
          (try
            (store/mark-in-flight! s "quiet-llama")
            (should (store/in-flight? s "Quiet Llama"))
            (should-not (store/can-dispatch? s "Quiet Llama"))
            (finally (store/clear-in-flight! s "quiet-llama")))))))

  (it "recognizes a slugged in-flight session across stores by display name"
    (let [mem (fs/mem-fs)]
      (nexus/-with-nexus {:fs mem}
        (let [s (sut/create-store test-dir)]
          (store/open-session! s "Quiet Llama" {:crew "zane"})
          (try
            (store/mark-in-flight! s "quiet-llama")
            (should (store/in-flight-anywhere? "Quiet Llama"))
            (finally (store/clear-in-flight! s "quiet-llama")))))))

  (it "publishes a claimed turn to a second store and removes it on release"
    (let [mem (fs/mem-fs)
          path (str test-dir "/sessions/.running/deckhand.edn")]
      (nexus/-with-nexus {:fs mem}
        (let [owner (sut/create-store test-dir)
              reader (sut/create-store test-dir)]
          (store/open-session! owner "deckhand" {:crew "scrapper"})
          (try
            (should (store/mark-in-flight! owner "deckhand" "turn-7"))
            (should= "turn-7" (:turn-id (read-string (fs/slurp mem path))))
            (should (fs/exists? mem path))
            (should= #{:session :crew :pid :host :started-at :turn-id}
                     (set (keys (read-string (fs/slurp mem path)))))
            (should (store/running-turn? reader "deckhand"))
            (should= #{"deckhand"} (set (store/running-turn-ids reader)))
            (finally (store/clear-in-flight! owner "deckhand")))
          (should-not (fs/exists? mem path))
          (should-not (store/running-turn? reader "deckhand"))))))

  (it "a turn with no request id still owns a running entry"
    (nexus/-with-nexus {:fs (fs/mem-fs)}
      (let [owner (sut/create-store test-dir)]
        (store/open-session! owner "deckhand" {:crew "scrapper"})
        (store/mark-in-flight! owner "deckhand")
        (should (some? (:turn-id (store/running-turn-entry owner "deckhand"))))
        (store/clear-in-flight! owner "deckhand"))))

  (it "a stale local claim cannot delete a later claim from this process"
    (let [mem (fs/mem-fs)
          path (str test-dir "/sessions/.running/deckhand.edn")]
      (nexus/-with-nexus {:fs mem}
        (let [first-owner (sut/create-store test-dir)
              next-owner (sut/create-store test-dir)]
          (store/open-session! first-owner "deckhand" {:crew "scrapper"})
          (store/mark-in-flight! first-owner "deckhand" "first-turn")
          (fs/delete mem path)
          (should (store/mark-in-flight! next-owner "deckhand" "next-turn"))
          (store/clear-in-flight! first-owner "deckhand")
          (should= "next-turn" (:turn-id (store/running-turn-entry next-owner "deckhand")))
          (store/clear-in-flight! next-owner "deckhand")))))

  (it "does not let a second process claim or clear another owner's running turn"
    (nexus/-with-nexus {:fs (fs/mem-fs)}
      (let [owner (sut/create-store test-dir)
            other (sut/create-store test-dir)]
        (store/open-session! owner "deckhand" {:crew "scrapper"})
        (try
          (should (store/mark-in-flight! owner "deckhand"))
          (should-not (store/mark-in-flight! other "deckhand"))
          (store/clear-in-flight! other "deckhand")
          (should (store/running-turn? other "deckhand"))
          (finally (store/clear-in-flight! owner "deckhand"))))))

  (it "keeps the running entry until the matching turn has finished"
    (nexus/-with-nexus {:fs (fs/mem-fs)}
      (let [owner (sut/create-store test-dir)]
        (store/open-session! owner "deckhand" {:crew "scrapper"})
        (store/mark-in-flight! owner "deckhand")
        (store/record-turn-marker! owner "deckhand" {:source :hail})
        (store/clear-turn-marker! owner "deckhand")
        (should (store/running-turn? owner "deckhand"))
        (store/clear-in-flight! owner "deckhand")
        (should-not (store/running-turn? owner "deckhand")))))

  (it "does not overwrite an existing entry when two owners race"
    (nexus/-with-nexus {:fs (fs/mem-fs)}
      (let [owner (sut/create-store test-dir)
            other (sut/create-store test-dir)]
        (store/open-session! owner "deckhand" {:crew "scrapper"})
        (should (store/mark-in-flight! owner "deckhand"))
        (try
          (should-not (store/mark-in-flight! other "deckhand"))
          (should= "scrapper" (:crew (store/running-turn-entry other "deckhand")))
          (finally (store/clear-in-flight! owner "deckhand"))))))

  (it "does not treat a live process with an expired pid as its owner"
    (let [mem (fs/mem-fs)
          target (str test-dir "/sessions/.running/deckhand.edn")]
      (nexus/-with-nexus {:fs mem}
        (let [owner (sut/create-store test-dir)]
          (store/open-session! owner "deckhand" {:crew "scrapper"})
          (store/mark-in-flight! owner "deckhand")
          (let [entry (read-string (fs/slurp mem target))]
            (fs/spit mem target (pr-str (assoc entry :pid 999999999)))
            (should-not (store/running-turn? owner "deckhand"))
            (store/clear-in-flight! owner "deckhand")
            (should (fs/exists? mem target)))))))

  (it "does not reclaim a dead owner's entry during a live claim until boot cleanup"
    (let [mem (fs/mem-fs)
          target (str test-dir "/sessions/.running/deckhand.edn")]
      (nexus/-with-nexus {:fs mem}
        (let [owner (sut/create-store test-dir)]
          (store/open-session! owner "deckhand" {:crew "scrapper"})
          (fs/mkdirs mem (str test-dir "/sessions/.running"))
          (fs/spit mem target (pr-str {:session "deckhand" :pid 999999999
                                       :host (.getHostName (java.net.InetAddress/getLocalHost))}))
          (should-not (store/mark-in-flight! owner "deckhand"))
          (store/prune-running-turns! owner)
          (should (store/mark-in-flight! owner "deckhand"))
          (store/clear-in-flight! owner "deckhand")))))

  (it "does not erase a newly claimed turn while pruning a stale listing"
    (let [mem (fs/mem-fs)
          path (str test-dir "/sessions/.running/deckhand.edn")]
      (nexus/-with-nexus {:fs mem}
        (let [owner (sut/create-store test-dir)
              original-slurp fs/slurp
              original-delete fs/delete
              reads (atom 0)]
          (store/open-session! owner "deckhand" {:crew "scrapper"})
          (fs/mkdirs mem (str test-dir "/sessions/.running"))
          (fs/spit mem path (pr-str {:session "deckhand" :pid 999999999
                                     :host (.getHostName (java.net.InetAddress/getLocalHost))}))
          (with-redefs [fs/slurp (fn [fs* target & opts]
                                   (when (and (= target path) (= 3 (swap! reads inc)))
                                     (original-delete fs* path)
                                     (store/mark-in-flight! owner "deckhand" "new-turn"))
                                   (apply original-slurp fs* target opts))]
            (store/prune-running-turns! owner))
          (should= "new-turn" (:turn-id (store/running-turn-entry owner "deckhand")))
          (store/clear-in-flight! owner "deckhand")))))

  (it "ignores a dead local pid and prunes it at boot"
    (let [mem (fs/mem-fs)
          path (str test-dir "/sessions/.running/ghost.edn")]
      (nexus/-with-nexus {:fs mem}
        (fs/mkdirs mem (str test-dir "/sessions/.running"))
        (fs/spit mem path (pr-str {:session "ghost" :pid 999999999 :host
                                   (.getHostName (java.net.InetAddress/getLocalHost))}))
        (let [reader (sut/create-store test-dir)]
          (should-not (store/running-turn? reader "ghost"))
          (should= #{} (store/running-turn-ids reader))
          (store/prune-running-turns! reader)
          (should-not (fs/exists? mem path))))))

  (it "uses the installed runtime fs without binding a thread-local fs"
    (let [mem (fs/mem-fs)]
      (nexus/-with-nexus {:fs mem}
        (let [fs-store (sut/create-store test-dir)]
          (store/open-session! fs-store "friday-debug" {:crew "main"})
          (should= "friday-debug" (:id (store/get-session fs-store "friday-debug")))
          (should (fs/exists? mem (str test-dir "/sessions/main/friday-debug/session.edn")))
          (should (fs/exists? mem (str test-dir "/sessions/main/friday-debug/current.ednl")))))))

  (it "reads another process's running entry for a sub-agent on a non-default crew"
    (nexus/-with-nexus {:fs (fs/mem-fs)}
      (let [owner (sut/create-store test-dir)
            cli (sut/create-store test-dir)]
        (store/open-session! owner "deckhand" {:crew "scrapper" :parent "captain"})
        (store/mark-in-flight! owner "deckhand")
        (store/record-turn-marker! owner "deckhand" {:source :subagent})
        (should (store/running-turn? cli "deckhand"))
        (should (store/request-cancel! cli "deckhand"))
        (should= true (:cancelled (store/get-turn-marker owner "deckhand"))))))

  (it "persists a title on open and update across store reloads"
    (let [mem (fs/mem-fs)]
      (nexus/-with-nexus {:fs mem}
        (let [fs-store (sut/create-store test-dir)]
          (should= "Beacon maintenance"
                   (:title (store/open-session! fs-store "joe" {:crew "main" :title "Beacon maintenance"})))
          (should= "Beacon maintenance" (:title (store/get-session (sut/create-store test-dir) "joe")))
          (store/update-session! fs-store "joe" {:title "Harbor repair"})
          (let [reloaded (store/get-session (sut/create-store test-dir) "joe")]
            (should= "Harbor repair" (:title reloaded))
            (should= "joe" (:name reloaded)))))))

  (it "updates a leftover flat session without creating a nested twin"
    (let [mem      (fs/mem-fs)
          flat-dir (str test-dir "/sessions/engine-room")]
      (nexus/-with-nexus {:fs mem}
        (fs/mkdirs mem flat-dir)
        (fs/spit mem (str flat-dir "/session.edn")
                 (pr-str {:id "engine-room" :key "engine-room" :name "Engine Room"
                          :crew "scrapper" :created-at "2026-09-11T03:00:00"
                          :updated-at "2026-09-11T03:00:00" :origin {:kind :cli} :tags #{}}))
        (fs/spit mem (str flat-dir "/current.ednl")
                 (str (pr-str {:type "message" :id "old"}) "\n"))
        (let [fs-store (sut/create-store test-dir)]
          (store/update-session! fs-store "engine-room" {:updated-at "2026-09-11T04:07:00"})
          (store/append-message! fs-store "engine-room" {:role "user" :content "Seal the leak."})
          (store/record-turn-marker! fs-store "engine-room" {:source :hail})
          (should (fs/exists? mem (str flat-dir "/session.edn")))
          (should (fs/exists? mem (str flat-dir "/current.ednl")))
          (should (fs/exists? mem (str flat-dir "/turn.edn")))
          (let [ids (->> (fs/slurp mem (str flat-dir "/current.ednl"))
                         str/split-lines
                         (map read-string)
                         (map :id)
                         vec)]
            (should= "old" (first ids))
            (should= 2 (count ids)))
          (should-not (fs/exists? mem (str test-dir "/sessions/scrapper/engine-room")))))))

  (it "reads one session without reading every session on the host"
    ;; get-session/get-transcript/update-session! run on every turn cycle;
    ;; the sidecar store used to read+conform EVERY session.edn under the
    ;; root to answer for one id (456 files on zanebot, ~650ms, twice per
    ;; compaction check). The scan is the tell: a single-session read never
    ;; needs it once the index knows the session.
    (let [mem (fs/mem-fs)]
      (nexus/-with-nexus {:fs mem}
        (let [fs-store (sut/create-store test-dir)]
          (store/open-session! fs-store "friday-debug" {:crew "main"})
          (store/append-message! fs-store "friday-debug" {:role "user" :content "hi"})
          (with-redefs [isaac.agent.session.store.impl-common/scan-session-dirs
                        (fn [& _] (throw (ex-info "scanned the host to read one session" {})))]
            (should= "friday-debug" (:id (store/get-session fs-store "friday-debug")))
            (should (some #(= "message" (:type %)) (store/get-transcript fs-store "friday-debug")))
            (store/update-session! fs-store "friday-debug" {:updated-at "2026-09-17T20:00:00"})
            (should= "2026-09-17T20:00:00" (:updated-at (store/get-session fs-store "friday-debug"))))))))

  (it "get-session is nil for an unknown id and still throws for an unreadable existing one"
    (let [mem (fs/mem-fs)]
      (nexus/-with-nexus {:fs mem}
        (let [fs-store (sut/create-store test-dir)]
          (should= nil (store/get-session fs-store "never-made"))
          (store/open-session! fs-store "torn" {:crew "main"})
          (fs/spit mem (str test-dir "/sessions/main/torn/session.edn") "")
          (should-throw clojure.lang.ExceptionInfo
            (store/get-session fs-store "torn"))))))

  (it "get-session never resolves a blank or nil identifier to the literal 'session' entry"
    (let [mem (fs/mem-fs)]
      (nexus/-with-nexus {:fs mem}
        (let [fs-store (sut/create-store test-dir)]
          (store/open-session! fs-store "session" {:crew "main"})
          (should= nil (store/get-session fs-store ""))
          (should= nil (store/get-session fs-store nil))))))

  (it "open-session! with a blank identifier mints a fresh session instead of colliding with 'session'"
    (let [mem (fs/mem-fs)]
      (nexus/-with-nexus {:fs mem}
        (let [fs-store (sut/create-store test-dir)]
          (store/register-store! fs-store)
          (let [main-session (store/open-session! fs-store "session" {:crew "main"})
                opened       (store/open-session! fs-store "" {:crew "marvin"})]
            (should-not= (:id main-session) (:id opened))
            (should= "marvin" (:crew opened)))))))

  (it "does not create a flat marker directory for an unpersisted session"
    (let [mem (fs/mem-fs)]
      (nexus/-with-nexus {:fs mem}
        (let [fs-store (sut/create-store test-dir)]
          (store/record-turn-marker! fs-store "hook:sleep" {:source :hook :crew "scrapper"})
          (should-not (fs/exists? mem (str test-dir "/sessions/hook:sleep")))))))

  (it "relocates the whole session directory when its crew changes (isaac-2jjb)"
    (let [mem (fs/mem-fs)]
      (nexus/-with-nexus {:fs mem}
        (let [fs-store (sut/create-store test-dir)]
          (store/open-session! fs-store "joe" {:crew "main"})
          (store/append-message! fs-store "joe" {:role "user" :content "first"})
          (store/record-turn-marker! fs-store "joe" {:source :hail})
          (store/update-session! fs-store "joe" {:crew "alice"})
          (should= "alice" (:crew (store/get-session fs-store "joe")))
          (should-not (fs/exists? mem (str test-dir "/sessions/main/joe/session.edn")))
          (should-not (fs/exists? mem (str test-dir "/sessions/main/joe/current.ednl")))
          (should-not (fs/exists? mem (str test-dir "/sessions/main/joe/turn.edn")))
          (should (fs/exists? mem (str test-dir "/sessions/alice/joe/session.edn")))
          (should (fs/exists? mem (str test-dir "/sessions/alice/joe/current.ednl")))
          (should (fs/exists? mem (str test-dir "/sessions/alice/joe/turn.edn")))
          (should (some #(= "message" (:type %)) (store/get-transcript fs-store "joe")))))))

  (it "refuses to relocate crew when the target already holds a non-empty session with the same id, leaving the record unchanged (isaac-2jjb)"
    (let [mem (fs/mem-fs)]
      (nexus/-with-nexus {:fs mem}
        (let [fs-store (sut/create-store test-dir)]
          (store/open-session! fs-store "joe" {:crew "main"})
          (store/append-message! fs-store "joe" {:role "user" :content "first"})
          (fs/mkdirs mem (str test-dir "/sessions/alice/joe"))
          (fs/spit mem (str test-dir "/sessions/alice/joe/session.edn") "{:id \"joe\" :crew \"alice\"}")
          (try
            (store/update-session! fs-store "joe" {:crew "alice"})
            (should-fail "expected a relocate collision")
            (catch clojure.lang.ExceptionInfo e
              (should (str/includes? (ex-message e) (str test-dir "/sessions/main/joe")))
              (should (str/includes? (ex-message e) (str test-dir "/sessions/alice/joe")))))
          (should= "main" (:crew (store/get-session fs-store "joe")))
          (should (fs/exists? mem (str test-dir "/sessions/main/joe/session.edn")))
          (should (fs/exists? mem (str test-dir "/sessions/main/joe/current.ednl")))))))

  (it "repair-transcript! truncates a torn trailing line and reports it"
    (let [mem (fs/mem-fs)]
      (nexus/-with-nexus {:fs mem}
        (let [fs-store (sut/create-store test-dir)
              path     (str test-dir "/sessions/main/torn/current.ednl")]
          (store/open-session! fs-store "torn" {:crew "main"})
          (store/append-message! fs-store "torn" {:role "user" :content "Begin"})
          (fs/spit mem path (str (fs/slurp mem path) "{:type \"mess"))
          (should (store/repair-transcript! fs-store "torn"))
          (should= ["Begin"] (->> (store/get-transcript fs-store "torn")
                                  (filter #(= "message" (:type %)))
                                  (map #(get-in % [:message :content 0 :text]))))
          (should-not (store/repair-transcript! fs-store "torn")))))))

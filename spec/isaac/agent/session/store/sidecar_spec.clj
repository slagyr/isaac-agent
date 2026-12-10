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

  (it "uses the installed runtime fs without binding a thread-local fs"
    (let [mem (fs/mem-fs)]
      (nexus/-with-nexus {:fs mem}
        (let [fs-store (sut/create-store test-dir)]
          (store/open-session! fs-store "friday-debug" {:crew "main"})
          (should= "friday-debug" (:id (store/get-session fs-store "friday-debug")))
          (should (fs/exists? mem (str test-dir "/sessions/main/friday-debug/session.edn")))
          (should (fs/exists? mem (str test-dir "/sessions/main/friday-debug/current.ednl")))))))

  (it "reads another process's turn marker for a sub-agent on a non-default crew"
    (nexus/-with-nexus {:fs (fs/mem-fs)}
      (let [owner (sut/create-store test-dir)
            cli (sut/create-store test-dir)]
        (store/open-session! owner "deckhand" {:crew "scrapper" :parent "captain"})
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

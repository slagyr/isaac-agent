(ns isaac.agent.tool.exec-spec
  (:require
    [cheshire.core :as json]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [isaac.agent.bridge.cancellation :as bridge]
    [isaac.foundation.config.env :as env]
    [isaac.foundation.config.loader :as loader]
    [isaac.agent.session.spec-helper :as helper]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.turn.queue :as queue]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]
    [isaac.agent.tool.exec :as sut]
    [isaac.agent.tool.support :as support]
    [speclj.core :refer :all]))

(describe "Exec tool"
  (before (support/clean!))

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (helper/with-memory-store
      (nexus/-with-nested-nexus {:root support/test-dir}
        (example))))

  (it "returns a handle and sends one bounded failure report to the busy session"
    (nexus/-with-nested-nexus {:fs (fs/mem-fs)}
      (let [session "crossing"
            ss (store/registered-store)
            notified (promise)
            detach! (queue/on-waiting! session #(deliver notified true))]
        (store/mark-in-flight! ss session)
        (try
          (let [result (sut/exec-tool {"command" "printf '%010000d' 0; echo docked; exit 7"
                                       "state_dir" "/unrelated" "session_key" session "background" true})
                handle (:handle (json/parse-string (:result result) true))]
            (should-not-be-nil handle)
            (should (deref notified 3000 false))
            (binding [queue/*root* support/test-dir]
              (let [[record :as records] (queue/all-turns)]
                (should= 1 (count records))
                (should= {:kind :exec :handle handle} (:origin record))
                (should= :waiting-session (:state record))
                (should= session (:session record))
                (should-contain "exit 7" (:input record))
                (should-contain "docked" (:input record))
                (should (< (count (:input record)) 4500)))))
          (finally
            (detach!)
            (store/clear-in-flight! ss session))))))

  (it "says which background commands and monitors are at work, and when that changes"
    (nexus/-with-nested-nexus {:fs (fs/mem-fs)}
      (let [session  "lookout"
            ss       (store/registered-store)
            release  (promise)
            changes  (atom 0)
            args     {"session_key" session "timeout" 60000 "state_dir" support/test-dir}
            working  #(sut/running-commands support/test-dir)
            settled? (fn [] (loop [n 0] (cond (empty? (working)) true
                                              (= n 300) false
                                              :else (do (Thread/sleep 10) (recur (inc n))))))]
        (store/mark-in-flight! ss session)
        (sut/watch-commands! ::lookout #(swap! changes inc))
        (try
          (with-redefs [sut/start-process     (fn [_] {:output (future "")})
                        sut/process-finished? (fn [_ _] (deref release 3000 false))
                        sut/destroy-process!  (fn [_])]
            (sut/exec-tool (assoc args "command" "bb ci" "background" true))
            (sut/exec-tool (assoc args "command" "tail -f tide.log" "monitor" true))
            (should= [[session "bb ci"] [session "tail -f tide.log"]]
                     (sort-by second (map (juxt :session :command) (working))))
            (should (every? #(and (:handle %) (java.time.Instant/parse (:started-at %))) (working)))
            (should= [] (sut/running-commands "/elsewhere"))
            (should= 2 @changes)
            (deliver release false)
            (should (settled?))
            (should= 4 @changes))
          (finally
            (deliver release false)
            (sut/unwatch-commands! ::lookout)
            (store/clear-in-flight! ss session))))))

  (it "refuses a background job without a return session or with an unbounded duration"
    (with-redefs [sut/start-process (fn [_] (throw (AssertionError. "started")))]
      (doseq [args [{} {"session_key" "bridge" "timeout" 0}
                    {"session_key" "bridge" "timeout" 1800001}]]
        (should (:isError (sut/exec-tool (merge {"command" "true" "background" true} args)))))))

  (it "bounds concurrent jobs, reports timeouts and releases the slots"
    (nexus/-with-nested-nexus {:fs (fs/mem-fs)}
      (let [session "ferry"
            ss (store/registered-store)
            args {"command" "ignored" "background" true "session_key" session "state_dir" support/test-dir}
            release (promise)
            stopped (atom 0)
            done (promise)
            detach! (queue/on-waiting! session #(when (= 4 (count (queue/all-turns))) (deliver done true)))]
        (store/mark-in-flight! ss session)
        (try
          (with-redefs [sut/start-process (fn [_] {:output (future "partial")})
                        sut/process-finished? (fn [_ _] (deref release 3000 false))
                        sut/destroy-process! (fn [_] (swap! stopped inc))]
            (dotimes [_ 4] (should (:result (sut/exec-tool args))))
            (should-contain "4 background" (:error (sut/exec-tool args)))
            (deliver release false)
            (should (deref done 3000 false))
            (should= 4 @stopped)
            (with-redefs [sut/start-process (fn [_] (throw (java.io.IOException. "slot available")))]
              (should= "slot available" (:error (sut/exec-tool args))))
            (binding [queue/*root* support/test-dir]
              (doseq [turn (queue/all-turns)]
                (should-contain "timeout exceeded" (:input turn))
                (should-contain "partial" (:input turn)))))
          (finally
            (deliver release false)
            (detach!)
            (store/clear-in-flight! ss session))))))

  (it "keeps the process PATH ahead of a named dotenv value"
    (let [inherited (System/getenv "PATH")]
      (with-redefs [loader/snapshot (fn [_] {:tools {:exec {:forward-env ["PATH"]}}})
                    env/env (fn [_] "dotenv-path")]
        (let [process (sut/start-process {"command" "printf %s \"$PATH\""})]
          (should (sut/process-finished? process 30000))
          (should= inherited (str/trim (sut/read-process-output process)))
          (should= 0 (sut/process-exit-value process))))))

  (it "forwards only named nonblank keys from the locked dotenv snapshot"
    (with-redefs [loader/snapshot (fn [_] {:tools {:exec {:forward-env ["ISAAC_T2O2_HARBOR" "ISAAC_T2O2_EMPTY"]}}})
                  env/env (fn [name] (get {"ISAAC_T2O2_HARBOR" "tide-pool-7"
                                           "ISAAC_T2O2_EMPTY" ""} name))]
      (let [process (sut/start-process {"command" "printf '%s' \"${ISAAC_T2O2_HARBOR-unset}:${ISAAC_T2O2_EMPTY-unset}:${ISAAC_T2O2_OTHER-unset}\""})]
        (should (sut/process-finished? process 30000))
        (should= "tide-pool-7:unset:unset" (sut/read-process-output process))
        (should= 0 (sut/process-exit-value process)))))

  (it "refuses long foreground sleeps but allows short waits and sleeps within loops"
    (doseq [command ["sleep 45" "sleep 90; echo done" "sleep 5 && echo done"]]
      (let [result (sut/exec-tool {"command" command})]
        (should (:isError result))
        (should-contain "timer__set" (:error result))))
    (with-redefs [sut/start-process (fn [_] ::proc)
                  sut/process-finished? (fn [_ _] true)
                  sut/read-process-output (fn [_] "ok")
                  sut/process-exit-value (fn [_] 0)]
      (should= "ok" (:result (sut/exec-tool {"command" "sleep 4"})))
      (should= "ok" (:result (sut/exec-tool {"command" "while true; do sleep 45; done"})))))

  (it "runs a shell command and returns output"
    (let [result (with-redefs [sut/start-process (fn [_] ::proc)
                               sut/process-finished? (fn [_ _] true)
                               sut/read-process-output (fn [_] "hello world\n")
                               sut/process-exit-value (fn [_] 0)]
                   (sut/exec-tool {"command" "echo hello world"}))]
      (should-be-nil (:isError result))
      (should (str/includes? (:result result) "hello world"))))

  (it "returns error on non-zero exit"
    (let [result (with-redefs [sut/start-process (fn [_] ::proc)
                               sut/process-finished? (fn [_ _] true)
                               sut/read-process-output (fn [_] "boom\n")
                               sut/process-exit-value (fn [_] 1)]
                   (sut/exec-tool {"command" "exit 1"}))]
      (should (:isError result))))

  (it "respects workdir option"
    (let [captured-workdir (atom nil)
          result           (with-redefs [sut/start-process (fn [args]
                                                             (reset! captured-workdir (get args "workdir"))
                                                             ::proc)
                                         sut/process-finished? (fn [_ _] true)
                                         sut/read-process-output (fn [_] "target.txt\n")
                                         sut/process-exit-value (fn [_] 0)]
                              (sut/exec-tool {"command" "ls" "workdir" (str support/test-dir "/subdir")}))]
      (should= (str support/test-dir "/subdir") @captured-workdir)
      (should (str/includes? (:result result) "target.txt"))))

  (it "uses the session cwd as implicit workdir when none is provided"
    (let [captured-workdir (atom nil)
          session-key      "exec-session"
          cwd              (str support/test-dir "/exec-cwd")]
      (helper/create-session! support/test-dir session-key {:crew "main" :cwd cwd})
      (.mkdirs (io/file cwd))
      (let [result (with-redefs [sut/start-process (fn [args]
                                                     (reset! captured-workdir (get args "workdir"))
                                                     ::proc)
                                 sut/process-finished? (fn [_ _] true)
                                 sut/read-process-output (fn [_] "ok\n")
                                 sut/process-exit-value (fn [_] 0)]
                     (sut/exec-tool {"command" "pwd" "session_key" session-key}))]
        (should= cwd @captured-workdir)
        (should= "ok" (:result result)))))

  (it "prefers explicit workdir over the session cwd when it stays inside the role workspace"
    (let [captured-workdir (atom nil)
          session-key      "exec-session-explicit"
          cwd              (str support/test-dir "/exec-cwd")
          explicit         (str cwd "/nested")]
      (helper/create-session! support/test-dir session-key {:crew "main" :cwd cwd})
      (.mkdirs (io/file explicit))
      (let [result (with-redefs [sut/start-process (fn [args]
                                                     (reset! captured-workdir (get args "workdir"))
                                                     ::proc)
                                 sut/process-finished? (fn [_ _] true)
                                 sut/read-process-output (fn [_] "ok\n")
                                 sut/process-exit-value (fn [_] 0)]
                     (sut/exec-tool {"command" "pwd"
                                     "workdir" explicit
                                     "session_key" session-key
                                    }))]
        (should= explicit @captured-workdir)
        (should= "ok" (:result result)))))

  (it "rejects a workdir outside the role workspace"
    (let [session-key "exec-session-outside"
          cwd         (str support/test-dir "/exec-cwd-sandbox")
          outside     (str support/test-dir "/outside-sandbox")]
      (helper/create-session! support/test-dir session-key {:crew "main" :cwd cwd})
      (.mkdirs (io/file cwd))
      (.mkdirs (io/file outside))
      (let [result (sut/exec-tool {"command" "pwd"
                                   "workdir" outside
                                   "session_key" session-key})]
        (should (:isError result))
        (should (re-find #"path outside allowed directories" (:error result))))))

  (it "ignores the session cwd when it is not a directory"
    (let [captured-workdir (atom ::unset)
          session-key      "exec-session-missing-cwd"
          cwd              (str support/test-dir "/missing-dir")]
      (helper/create-session! support/test-dir session-key {:crew "main" :cwd cwd})
      (let [result (with-redefs [sut/start-process (fn [args]
                                                     (reset! captured-workdir (get args "workdir" ::missing))
                                                     ::proc)
                                 sut/process-finished? (fn [_ _] true)
                                 sut/read-process-output (fn [_] "ok\n")
                                 sut/process-exit-value (fn [_] 0)]
                     (sut/exec-tool {"command" "pwd" "session_key" session-key}))]
        (should= ::missing @captured-workdir)
        (should= "ok" (:result result)))))

  (it "resolves workdir \".\" to the session cwd"
    (let [captured-workdir (atom nil)
          session-key      "exec-session-dot"
          cwd              (str support/test-dir "/exec-cwd-dot")]
      (helper/create-session! support/test-dir session-key {:crew "main" :cwd cwd})
      (.mkdirs (io/file cwd))
      (with-redefs [sut/start-process (fn [args]
                                        (reset! captured-workdir (get args "workdir"))
                                        ::proc)
                    sut/process-finished? (fn [_ _] true)
                    sut/read-process-output (fn [_] "ok\n")
                    sut/process-exit-value (fn [_] 0)]
        (sut/exec-tool {"command" "pwd" "workdir" "." "session_key" session-key}))
      (should= cwd @captured-workdir)))

  (it "resolves an empty workdir string to the session cwd"
    (let [captured-workdir (atom nil)
          session-key      "exec-session-empty"
          cwd              (str support/test-dir "/exec-cwd-empty")]
      (helper/create-session! support/test-dir session-key {:crew "main" :cwd cwd})
      (.mkdirs (io/file cwd))
      (with-redefs [sut/start-process (fn [args]
                                        (reset! captured-workdir (get args "workdir"))
                                        ::proc)
                    sut/process-finished? (fn [_ _] true)
                    sut/read-process-output (fn [_] "ok\n")
                    sut/process-exit-value (fn [_] 0)]
        (sut/exec-tool {"command" "pwd" "workdir" "" "session_key" session-key}))
      (should= cwd @captured-workdir)))

  (it "resolves a relative workdir against the session cwd"
    (let [captured-workdir (atom nil)
          session-key      "exec-session-rel"
          cwd              (str support/test-dir "/exec-cwd-rel")]
      (helper/create-session! support/test-dir session-key {:crew "main" :cwd cwd})
      (.mkdirs (io/file cwd "sub"))
      (with-redefs [sut/start-process (fn [args]
                                        (reset! captured-workdir (get args "workdir"))
                                        ::proc)
                    sut/process-finished? (fn [_ _] true)
                    sut/read-process-output (fn [_] "ok\n")
                    sut/process-exit-value (fn [_] 0)]
        (sut/exec-tool {"command" "pwd" "workdir" "sub" "session_key" session-key}))
      (should= (.getCanonicalPath (io/file cwd "sub")) @captured-workdir)))

  (it "falls back to the default timeout when timeout is not an integer"
    (let [polls (atom [])]
      (with-redefs [sut/start-process (fn [_] ::proc)
                     sut/process-finished? (fn [_ wait-ms] (swap! polls conj wait-ms) true)
                     sut/read-process-output (fn [_] "ok\n")
                     sut/process-exit-value (fn [_] 0)]
        (should= "ok" (:result (sut/exec-tool {"command" "pwd" "timeout" "bogus"}))))
      (should= [50] @polls)))

  (it "returns an error when process startup throws"
    (let [result (with-redefs [sut/start-process (fn [_] (throw (ex-info "boom" {})))]
                   (sut/exec-tool {"command" "ignored"}))]
      (should (:isError result))
      (should= "boom" (:error result))))

  (it "captures stderr in the output"
    (let [result (with-redefs [sut/start-process (fn [_] ::proc)
                               sut/process-finished? (fn [_ _] true)
                               sut/read-process-output (fn [_] "err\n")
                               sut/process-exit-value (fn [_] 0)]
                   (sut/exec-tool {"command" "echo err >&2"}))]
      (should (string? (:result result)))))

  (it "returns error on timeout"
    (let [destroyed (atom false)
          result    (with-redefs [sut/start-process (fn [_] ::proc)
                                  sut/process-finished? (fn [_ _] @destroyed)
                                  sut/destroy-process! (fn [_ _] (reset! destroyed true))]
                      (sut/exec-tool {"command" "ignored" "timeout" 1}))]
      (should (:isError result))
      (should (re-find #"(?i)timeout" (:error result)))))

  (it "polls for remote cancellation within the requested timeout window"
    (let [polls  (atom [])
          result (with-redefs [sut/start-process (fn [_] ::proc)
                                sut/process-finished? (fn [_ wait-ms] (swap! polls conj wait-ms) false)
                                sut/destroy-process! (fn [& _] nil)]
                    (sut/exec-tool {"command" "ignored" "timeout" 75}))]
      (should (:isError result))
      (should= [50 25] @polls)))

  (it "uses shortened cleanup grace on timeout"
    (let [destroyed (atom false)
          grace-ms  (atom nil)
          result    (with-redefs [sut/start-process (fn [_] ::proc)
                                  sut/process-finished? (fn [_ _] @destroyed)
                                  sut/destroy-process! (fn [_ ms]
                                                         (reset! grace-ms ms)
                                                         (reset! destroyed true))]
                      (sut/exec-tool {"command" "ignored" "timeout" 1}))]
      (should (:isError result))
      (should= 10 @grace-ms)))

  (it "stops a process when another process stamps its turn marker"
    (let [ss (store/registered-store)
          stopped (atom false)]
      (store/open-session! ss "remote-exec" {:crew "scrapper"})
      (store/record-turn-marker! ss "remote-exec" {:source :subagent})
      (let [result (with-redefs [sut/start-process (fn [_] ::proc)
                                 sut/process-finished? (fn [_ wait-ms]
                                                         (should (<= wait-ms 50))
                                                         (store/request-cancel! ss "remote-exec")
                                                         @stopped)
                                 sut/destroy-process! (fn [& _] (reset! stopped true))]
                     (sut/exec-tool {"command" "ignored" "session_key" "remote-exec" "timeout" 1000}))]
        (should @stopped)
        (should= :cancelled (:error result)))))

  (it "returns cancelled when the session is cancelled mid-command"
    (let [turn       (bridge/begin-turn! "exec-cancel")
          started?   (promise)
          destroyed? (promise)
          result     (future
                       (with-redefs [sut/start-process (fn [_] (deliver started? true) ::proc)
                                     sut/process-finished? (fn [_ _] (deref destroyed? 1000 false))
                                     sut/destroy-process! (fn [& _] (deliver destroyed? true))]
                         (sut/exec-tool {"command" "ignored" "session_key" "exec-cancel"})))]
      @started?
      (bridge/cancel! "exec-cancel")
      (should= :cancelled (:error (deref result 1000 nil)))
      (bridge/end-turn! "exec-cancel" turn))))

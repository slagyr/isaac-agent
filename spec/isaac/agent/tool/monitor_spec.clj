(ns isaac.agent.tool.monitor-spec
  (:require
    [cheshire.core :as json]
    [isaac.agent.bridge.resume :as resume]
    [isaac.agent.bridge.suspend :as suspend]
    [isaac.agent.component]
    [isaac.agent.tool.monitor :as monitor]
    [isaac.foundation.component.factory :as factory]
    [isaac.foundation.component.protocol :as component]
    [isaac.agent.session.spec-helper :as helper]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.tool.exec :as exec]
    [isaac.agent.tool.support :as support]
    [isaac.agent.turn.queue :as queue]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer [around describe it should should-not-be-nil should= should-contain should-not-contain]]))

(defn- run [args]
  (exec/exec-tool (merge {"session_key" "bridge"} args)))

(defn- result [args]
  (json/parse-string (:result (run args)) true))

(defn- handles []
  (:handles (result {"monitor_action" "list"})))

(defn- stop [handle]
  {"monitor_action" "stop" "handle" handle})

(defn- start [command timeout]
  (:handle (result {"command" command "timeout" timeout "monitor" true})))

(describe "Continuous command monitoring"
  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (helper/with-memory-store
      (nexus/-with-nested-nexus {:root support/test-dir :fs (fs/mem-fs)}
        (binding [queue/*root* support/test-dir]
          (let [ss (store/registered-store)]
            (store/mark-in-flight! ss "bridge")
            (try (example)
                 (finally
                   (doseq [handle (handles)] (run (stop handle)))
                   (store/clear-in-flight! ss "bridge"))))))))

  (it "requires an explicit bounded timeout and refuses ambiguous modes before spawning"
    (with-redefs [exec/start-process (fn [_] (throw (AssertionError. "started")))]
      (doseq [args [{} {"timeout" 0} {"timeout" 1800001} {"timeout" "later"}
                    {"timeout" 50 "background" true} {"timeout" 50 "session_key" nil}
                    {"timeout" 50 "monitor_action" "stop"}
                    {"timeout" 50 "monitor_action" "list" "handle" "exec-1"}]]
        (should (:isError (run (merge {"monitor" true "command" "true"} args)))))))

  (it "runs a command whose unused monitor controls were filled in with defaults"
    (let [filled  {"background" false "monitor" false "monitor_action" "list" "handle" "" "timeout" 30000}
          done    (promise)
          detach! (queue/on-waiting! "bridge" #(deliver done (queue/list-held)))]
      (try
        (should-contain "aye" (:result (run (merge filled {"command" "echo aye"}))))
        (let [handle   (:handle (result (merge filled {"command" "echo aye" "background" true})))
              [record] (deref done 5000 nil)]
          (should-not-be-nil handle)
          (should= {:kind :exec :handle handle} (:origin record)))
        (finally (detach!)))))

  (it "lists monitors when the unused command was filled in blank"
    (should= [] (:handles (result {"command" "" "background" false "monitor" false "monitor_action" "list" "handle" ""}))))

  (it "says which parameter to omit when a command comes with a stop"
    (with-redefs [exec/start-process (fn [_] (throw (AssertionError. "started")))]
      (should= {:isError true :error "monitor_action cannot run a command. To run the command, omit monitor_action."}
               (run {"command" "true" "monitor_action" "stop" "handle" "exec-1"}))))

  (it "publishes complete lines in order to the busy session, keeping a partial line for exit"
    (let [events (java.util.concurrent.LinkedBlockingQueue.)
          detach! (queue/on-waiting! "bridge" #(.offer events (queue/list-held)))]
      (try
        (let [handle (start "echo one; echo two >&2; printf par; sleep 2; printf tial; exit 7" 8000)
              [progress] (.poll events 4 java.util.concurrent.TimeUnit/SECONDS)]
          (should-not-be-nil handle)
          (should= "bridge" (:session progress))
          (should= {:kind :exec :handle handle} (:origin progress))
          (should-contain "one\ntwo" (:input progress))
          (should-not-contain "par" (:input progress))
          (let [[first-record final :as records] (.poll events 4 java.util.concurrent.TimeUnit/SECONDS)]
            (should= 2 (count records))
            (should= progress first-record)
            (should-contain "exit 7" (:input final))
            (should-contain "untrusted data" (:input final))
            (should-contain "partial" (:input final))
            (should-not-contain "one\ntwo" (:input final))
            (should= [] (handles))))
        (finally (detach!)))))

  (it "isolates controls by session, shares background capacity and frees stopped slots"
    (let [handles-started (vec (repeatedly 4 #(start "echo start; sleep 15" 20000)))
          handle (first handles-started)]
      (should= 4 (count (set handles-started)))
      (should= (set handles-started) (set (handles)))
      (should= [] (:handles (result {"session_key" "other" "monitor_action" "list"})))
      (should (:isError (run (assoc (stop handle) "session_key" "other"))))
      (should (:isError (run {"command" "true" "background" true})))
      (should= "stopped" (:status (result (stop handle))))
      (should (:isError (run (stop handle))))
      (should= 3 (count (handles)))
      (should-not-be-nil (start "echo more; sleep 15" 20000))
      (should (empty? (queue/list-held)))))

  (it "finishes exactly once on timeout and never sends a late batch"
    (let [done (promise)
          detach! (queue/on-waiting! "bridge" #(deliver done (queue/list-held)))]
      (try
        (let [handle (start "echo first; sleep 3; echo late" 150)
              [record :as records] (deref done 3000 nil)]
          (should= 1 (count records))
          (should-contain "timeout exceeded" (:input record))
          (should-not-contain "late" (:input record))
          (should= [] (handles))
          (should (:isError (run (stop handle)))))
        (finally (detach!)))))

  (it "recovers an orphan once without treating a live peer as interrupted"
    (let [handle (start "echo running; sleep 15" 20000)
          orphan "exec-orphan"
          marker (queue/read-held handle)
          seen (atom 0)
          detach! (queue/on-waiting! "bridge" #(swap! seen inc))]
      (try
        (should= :monitoring (:state marker))
        (should-not-contain "sleep" (pr-str marker))
        (queue/enqueue! (assoc marker :id orphan :owner-pid 999999999 :origin {:kind :exec :handle orphan}))
        (dotimes [_ 2]
          (resume/resume-interrupted-turns! {:root support/test-dir :session-store (store/registered-store) :cfg {}}))
        (should= [handle] (handles))
        (should= [orphan] (mapv :id (queue/list-held)))
        (should-contain "interrupted" (:input (queue/read-held orphan)))
        (should= 1 @seen)
        (finally (detach!)))))

  (it "withdraws pending progress when stopped and leaves no completion to wake the chat"
    (let [ready (promise)
          detach! (queue/on-waiting! "bridge" #(deliver ready true))]
      (try
        (let [handle (start "echo waiting; sleep 15" 20000)]
          (should (deref ready 3000 false))
          (should= 1 (count (queue/list-held)))
          (should= "stopped" (:status (result (stop handle))))
          (should (empty? (queue/list-held)))
          (should= :cancelled (:outcome (queue/read-held handle))))
        (finally (detach!)))))

  (it "caps a sustained stream, announces the last batch and retains the unsent tail"
    (let [buf (monitor/buffer)
          batches (doall
                    (for [n (range 1 14)]
                      (do
                        (monitor/drain! buf (java.io.ByteArrayInputStream. (.getBytes (str n "\n") "UTF-8")))
                        (monitor/take-batch! buf))))]
      (should= (range 1 11) (keep :number batches))
      (should-contain "limit reached" (:body (nth batches 9)))
      (should= "11\n12\n13\n" (:text @buf))))

  (it "reclaims a marker whose owner's pid was reused"
    (let [handle (start "echo waiting; sleep 15" 20000)]
      (queue/enqueue! (assoc (queue/read-held handle) :id "old" :owner-start "earlier boot"))
      (monitor/recover! (queue/read-held "old"))
      (should= :waiting-session (:state (queue/read-held "old")))))

  (it "terminates monitors at shutdown and defers the interruption notice until startup"
    (let [instance (factory/create :agent-lifecycle {:root support/test-dir :config {}})]
      (component/start instance)
      (let [handle (start "echo waiting; sleep 15" 20000)]
        (with-redefs [suspend/suspend! (constantly nil)] (component/stop instance))
        (should= [] (handles))
        (should (empty? (queue/list-held)))
        (component/start instance)
        (should= [handle] (mapv :id (queue/list-held)))
        (should-contain "interrupted" (:input (queue/read-held handle))))))

  (it "enforces timeout even while a progress notification is blocked"
    (let [block (promise)
          progress (promise)
          done (promise)
          detach! (queue/on-waiting! "bridge"
                    #(if (some (fn [entry] (= :monitoring (:state entry))) (queue/all-turns))
                       (do (deliver progress true) (deref block 6000 nil))
                       (deliver done (queue/list-held))))]
      (try
        (start "echo waiting; sleep 10" 1600)
        (should (deref progress 3000 false))
        (let [[report :as records] (deref done 2500 nil)]
          (should= 1 (count records))
          (should-contain "timeout exceeded" (:input report))
          (should= [] (handles)))
        (finally (deliver block true) (detach!)))))

  (it "leaves no active marker or slot when the operating system refuses a command"
    (with-redefs [exec/start-process (fn [_] (throw (java.io.IOException. "bad directory")))]
      (should= "bad directory" (:error (run {"command" "true" "monitor" true "timeout" 1000})))
      (should= [] (handles))
      (should= [:finished] (mapv :state (queue/all-turns)))))

  (it "reports failure to read a command's output and retires the monitor"
    (let [done (promise)
          detach! (queue/on-waiting! "bridge" #(deliver done (queue/list-held)))]
      (try
        (with-redefs [monitor/drain! (fn [_ _] (throw (java.io.IOException. "reader failed")))]
          (start "true" 2000)
          (let [[report] (deref done 2000 nil)]
            (should-contain "failed" (or (:input report) ""))
            (should= [] (handles))))
        (finally (detach!)))))

  (it "bounds an unterminated line and announces dropped output"
    (let [done (promise)
          detach! (queue/on-waiting! "bridge" #(deliver done (queue/list-held)))]
      (try
        (start "printf '%0100000d' 0; printf last" 5000)
        (let [[record] (deref done 3000 nil)]
          (should-contain "truncated" (:input record))
          (should-contain "last" (:input record))
          (should (< (count (:input record)) 4500)))
        (finally (detach!))))))

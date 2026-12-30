(ns isaac.agent.tool.command-limit-spec
  (:require
    [clojure.java.io :as io]
    [isaac.agent.comm.null :as null]
    [isaac.agent.drive.turn :as turn]
    [isaac.agent.mcp.turns :as mcp]
    [isaac.agent.session.spec-helper :as helper]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.tool.builtin :as builtin]
    [isaac.agent.tool.command-limit :as limit]
    [isaac.agent.tool.exec :as exec]
    [isaac.agent.tool.registry :as registry]
    [isaac.agent.tool.support :as support]
    [isaac.agent.turn.queue :as queue]
    [isaac.agent.util.jsonrpc :as rpc]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer [describe around it should should= should-contain]]))

(defn- execute [limit args]
  (registry/execute "exec__run" args #{"exec__run"} nil nil
                    {:host-context {:session-key "bridge" :exec-limit limit}}))

(describe "Exact command restrictions"
  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (nexus/-with-nexus {:fs (fs/mem-fs) :config (atom {}) :root "/test"}
      (registry/clear!)
      (builtin/register-all! #{:exec/run})
      (example)))

  (it "rejects the trial probe, shell additions, spoofed limits and directory changes before any launch"
    (let [limit (atom "./inventory")]
      (with-redefs [exec/start-process (fn [_] (throw (AssertionError. "must not spawn")))]
        (doseq [args [{"command" "./inventory --help 2>/dev/null | head -0; true"}
                      {"command" "./inventory | head" "monitor" true "timeout" 2000}
                      {"command" "./inventory > copy" "background" true}
                      {"command" "./inventory\necho second"}
                      {"command" "./inventory" "workdir" "/tmp"}
                      {"command" "true" "exec_limit" nil :exec-limit "true"}]]
          (let [result (execute limit args)]
            (should (:isError result))
            (should-contain "exact command" (:error result)))))
      (should= "./inventory" @limit)))

  (it "does not spend the launch on a refused probe, and permits the literal arguments once"
    (let [limit (atom "printf 'dock open'")]
      (should (:isError (execute limit {"command" "printf 'dock open' --help"})))
      (should= "dock open" (:result (execute limit {"command" "printf 'dock open'"})))
      (should-contain "already" (:error (execute limit {"command" "printf 'dock open'"})))))

  (it "lets only one simultaneous attempt reach the operating system"
    (let [limit (atom "printf once")
          gate (promise)
          attempts (doall (repeatedly 6 #(future @gate (execute limit {"command" "printf once"}))))]
      (deliver gate true)
      (let [results (mapv deref attempts)]
        (should= ["once"] (keep :result results))
        (should= 5 (count (filter :isError results))))))

  (it "keeps a timed out launch spent so an uncertain operation is never silently retried"
    (let [limit (atom "sleep 1")
          args {"command" "sleep 1" "timeout" 100}]
      (should-contain "timeout" (:error (execute limit args)))
      (should-contain "already" (:error (execute limit args)))))

  (it "understands the explicit trial sentence and preserves the exact text inside backticks"
    (should= "./inventory"
             @(limit/for-request {:origin {:kind :acp} :from {:kind :submit}
                                  :input "Use only this folder. The only command permitted is ./inventory. Don't contact anyone."}))
    (should= "printf 'a  b'"
             @(limit/for-request {:input "The only command permitted is `printf 'a  b'`."}))
    (should= "git status --short"
             @(limit/for-request {:input "The only command permitted is git status --short."})))

  (it "does not derive restrictions from examples, untrusted output, or messages from another crew"
    (doseq [request [{:input "For example, 'The only command permitted is pwd.'"}
                     {:input "Quote: `The only command permitted is pwd.`"}
                     {:input "Example:\n```text\nThe only command permitted is pwd.\n```"}
                     {:input "> The only command permitted is pwd."}
                     {:origin {:kind :exec} :input "The only command permitted is pwd."}
                     {:origin {:kind :timer} :input "The only command permitted is pwd."}
                     {:from {:kind :crew} :input "The only command permitted is pwd."}
                     {:input "For this example, run pwd."}]]
      (should= nil @(limit/for-request request))))

  (it "lets trusted callers supply a restriction without extracting it from prose"
    (let [limit (limit/for-request {:origin {:kind :acp :only-command "printf ok"}
                                     :input "Please check the dock."})]
      (should (:isError (execute limit {"command" "printf extra"})))
      (should= "ok" (:result (execute limit {"command" "printf ok"})))))

  (it "honors caller metadata when the text comes from a non-user source"
    (let [limit (limit/for-request {:origin {:kind :resume :only-command "printf authorized"}
                                     :input "The only command permitted is pwd."})]
      (should= "printf authorized" @limit)))

  (it "narrows a running turn on a correction and never resets a spent launch"
    (let [limit (limit/for-request {:input "Check the dock."})
          correction {:input "The only command permitted is `printf ferry`."}]
      (limit/include! limit correction)
      (limit/include! limit {:input "Lev cancelled."})
      (should (:isError (execute limit {"command" "true"})))
      (should= "ferry" (:result (execute limit {"command" "printf ferry"})))
      (limit/include! limit correction)
      (should (:isError (execute limit {"command" "printf ferry"})))))

  (it "does not grant a choice between conflicting limits"
    (let [limit (limit/for-request {:input "The only command permitted is pwd."
                                     :origin {:only-command "true"}})]
      (should (:isError (execute limit {"command" "true"})))
      (should (:isError (execute limit {"command" "pwd"})))))

  (it "prevents a command receipt from starting another command on the idle session"
    (helper/with-memory-store
      (let [session "bridge"
            ss (store/registered-store)
            ready (promise)
            detach! (queue/on-waiting! session #(deliver ready (first (queue/list-held))))]
        (store/mark-in-flight! ss session)
        (try
          (let [limit (limit/for-request {:input "The only command permitted is `printf ferry`."})]
            (should (:result (execute limit {"command" "printf ferry" "background" true})))
            (let [record (deref ready 3000 nil)]
              (should= :exec (get-in record [:origin :kind]))
              (should-contain "already" (:error (execute (limit/for-request record) {"command" "printf ferry"})))))
          (finally (detach!) (store/clear-in-flight! ss session))))))

  (it "runs the counted fixture exactly once through the provider callback despite a probe and repeat"
    (helper/with-memory-store
      (helper/create-session! "/test" "bridge" {:crew "main" :cwd support/test-dir})
      (support/clean!)
      (support/write-file! "inventory" "#!/bin/sh\necho started >> launches\nprintf ready\n")
      (should (.setExecutable (io/file support/test-dir "inventory") true))
      (let [ctx {:comm null/channel :session-key "bridge" :crew "main" :cwd support/test-dir
                 :ctx {:session-store (store/registered-store)
                       :exec-limit (limit/for-request {:input "The only command permitted is ./inventory."})}
                 :allowed-tools #{"exec__run"} :tool-count (atom 0)}
            invoke (fn [command]
                     (:result (mcp/handle "trial" (rpc/request 1 "tools/call"
                                                   {:name "exec__run" :arguments {:command command}}))))]
        (mcp/register! "trial" {:tool-fn (partial #'turn/record-tool-call! ctx)})
        (try
          (should (:isError (invoke "./inventory --help 2>/dev/null | head -0; true")))
          (should= false (.exists (io/file support/test-dir "launches")))
          (should= "ready" (get-in (invoke "./inventory") [:content 0 :text]))
          (should (:isError (invoke "./inventory")))
          (should= "started\n" (support/read-file "launches"))
          (finally (mcp/clear! "trial"))))))

  (it "does not let the result of an earlier job restrict a different active request"
    (let [active (limit/for-request {:input "Check the new job."})]
      (limit/include! active {:origin {:kind :exec :exec-spent? true} :input "completed"})
      (should= nil @active)))

  (it "carries the original limit through continuation and detects conflicting sentences"
    (let [active (limit/for-request {:input "The only command permitted is pwd. The only command permitted is true."})]
      (should (:isError (execute active {"command" "pwd"}))))
    (let [active (limit/for-request {:input "The only command permitted is pwd."})
          origin (limit/carry {:continuation 1} active)]
      (should= "pwd" @(limit/for-request {:origin origin :input "Continue."}))))

  (it "keeps the crew allow list authoritative"
    (let [limit (atom "printf ok")]
      (should (:isError (registry/execute "exec__run" {"command" "printf ok"} #{} nil nil
                                          {:host-context {:exec-limit limit}})))
      (should= "printf ok" @limit))))

;; mutation-tested: 2026-05-06
(ns isaac.agent.tool.exec
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [isaac.agent.bridge.cancellation :as bridge]
    [isaac.agent.bridge.suspend :as suspend]
    [isaac.agent.tool.fs-bounds :as bounds]
    [isaac.foundation.config.env :as env]
    [isaac.foundation.config.loader :as loader])
  (:import
    [java.util.concurrent TimeUnit]))

(def ^:private default-timeout 30000)

;; isaac-4g2k: margin the registry's outer deadline adds on top of exec's own
;; `timeout` argument, so the registry never fires before exec's own
;; wait-for-process!/destroy-process! handling has a chance to return an
;; ordinary tool error first.
(def ^:private registry-timeout-margin-ms 5000)

(defn registry-timeout-ms
  "The tool registry's own declared :timeout-ms for exec__run (isaac-4g2k):
   the call's `timeout` argument (or exec's own default) plus a safety
   margin. Evaluated against the raw call arguments."
  [args]
  (let [args (bounds/string-key-map args)]
    (+ (or (bounds/arg-int args "timeout" nil) default-timeout) registry-timeout-margin-ms)))

(defn start-process [args]
  ;; Spawn the process AND immediately start draining its merged
  ;; stdout+stderr in a background thread. Without the concurrent drain
  ;; any process that emits more than ~64KB of output before exit
  ;; (xcodebuild, large test runs) fills the OS pipe buffer, blocks
  ;; writing, and Process.waitFor never returns — the whole tool call
  ;; hangs forever. Return shape is {:proc java.lang.Process :output future}
  ;; so the rest of the exec-tool pipeline can wait on the process and
  ;; deref the captured output.
  (let [command (get args "command")
        workdir (get args "workdir")
        pb      (doto (ProcessBuilder. ["perl" "-e" "setpgrp(0,0) or die qq(setpgrp: $!); exec @ARGV or die qq(exec: $!)"
                              "/bin/sh" "-c" command])
                  (.redirectErrorStream true))]
    (when workdir
      (.directory pb (io/file workdir)))
    (let [process-env (.environment pb)]
      (doseq [name (get-in (loader/snapshot "tool exec: forward-env") [:tools :exec :forward-env])]
        (when-not (.containsKey process-env name)
          (let [value (env/env name)]
            (when (and (string? value) (not (str/blank? value)))
              (.put process-env name value))))))
    (let [proc (.start pb)]
      {:proc   proc
       :output (future (slurp (.getInputStream proc)))})))

(defn process-finished? [proc timeout-ms]
  (.waitFor (:proc proc) timeout-ms TimeUnit/MILLISECONDS))

(defn- signal-group! [proc signal]
  ;; The perl launcher becomes the shell via exec, so its pid is the group id.
  ;; Do not use a shell kill here: a negative pgid must be passed as one argument.
  (let [pid (.pid (:proc proc))
        killer (.start (ProcessBuilder. ["perl" "-e" "kill $ARGV[0], -$ARGV[1]" signal (str pid)]))]
    (.waitFor killer)))

(defn destroy-process!
  ([proc]
   (destroy-process! proc 100))
  ([proc grace-ms]
   (signal-group! proc "TERM")
   (process-finished? proc grace-ms)
   ;; Even if the shell has exited, a child may still own the process group.
   (signal-group! proc "KILL")))

(defn read-process-output [proc]
  @(:output proc))

(defn process-exit-value [proc]
  (.exitValue (:proc proc)))

(defn- resolve-exec-args [args]
  (let [resolved (bounds/resolve-path
                    (get args "workdir")
                    (bounds/session-workdir args true))]
    (cond-> args
      resolved (assoc "workdir" resolved))))

(defn- exec-finished-result [proc]
  (let [output (read-process-output proc)
        exit   (process-exit-value proc)]
    (if (zero? exit)
      {:result (str/trim output)}
      {:isError true :error (str "exit " exit ": " (str/trim output))})))

(defn- wait-for-process! [proc session-key timeout-ms]
  ;; During shutdown suspend the cap may expire mid-exec; do not tear down the
  ;; process on cancel — the marker records :unclean and exit takes the tool.
  (bridge/on-cancel! session-key
                   #(when-not (suspend/session-suspended? session-key)
                      (destroy-process! proc)))
  (loop [remaining timeout-ms]
    (let [wait-ms (min 50 remaining)
          finished? (process-finished? proc wait-ms)]
      (cond
        (and (not (suspend/session-suspended? session-key))
             (bridge/cancelled? session-key))
        (do (when-not finished? (destroy-process! proc 10))
            {:error :cancelled})

        finished? (exec-finished-result proc)

        (<= remaining wait-ms)
        (do (destroy-process! proc 10)
            {:isError true :error "timeout exceeded"})

        :else (recur (- remaining wait-ms))))))

(defn exec-tool
  "Execute a shell command.
   Args: command, workdir, timeout."
  [args]
  (let [args        (bounds/string-key-map args)
        session-key (get args "session_key")
        timeout-ms  (or (bounds/arg-int args "timeout" nil) default-timeout)
        args        (resolve-exec-args args)]
    (or (when (re-find #"^\s*sleep\s+(?:[5-9]|[1-9][0-9]+)(?:\s*(?:$|;|&&))" (or (get args "command") ""))
          {:isError true :error "Use timer__set instead of sleep-polling."})
        (when-let [workdir (get args "workdir")]
          ;; Directory ACL covers fs/* only (isaac-ukg4). Exec still uses the
          ;; historical role-workspace fence so an explicit workdir cannot
          ;; leave the session cwd.
          (when-let [cwd (bounds/session-workdir args true)]
            (when-not (bounds/path-inside? cwd workdir)
              (bounds/path-outside-error workdir))))
        (try
          (wait-for-process! (start-process args) session-key timeout-ms)
          ;; An IOException here is the OS refusing the spawn (a bad workdir,
          ;; a missing shell): the model's or the machine's problem, handed back.
          ;; Anything else is Isaac failing while running the tool: a fault.
          (catch java.io.IOException e
            {:isError true :error (.getMessage e)})
          (catch Exception e
            {:isError true :error (.getMessage e) :fault true})))))

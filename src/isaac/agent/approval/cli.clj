(ns isaac.agent.approval.cli
  (:require
    [isaac.agent.approval.registry :as registry]
    [isaac.foundation.cli.api :as cli-api]
    [isaac.foundation.cli.host :as host]))

(def USAGE "approvals [approve <source> <id> | deny <source> <id>]")

(defn- list-requests! [sources]
  (doseq [{:keys [source id summary]} (registry/pending sources)]
    (println (str source "  " id "  " summary)))
  0)

(defn- relay-decision! [sources action source id]
  (if-let [entry (get sources source)]
    (let [result (case action
                   "approve" (registry/approve! entry id (slurp (host/in)))
                   "deny"    (registry/deny! entry id))]
      (println (name result) source id)
      (if (#{:approved :denied} result) 0 1))
    (do (println (str "unknown approval source: " source)) 1)))

(defmethod cli-api/run :approvals [_ {:keys [_raw-args config]}]
  (let [[action source id] _raw-args]
    (cond
      (empty? _raw-args) (list-requests! (registry/sources (:module-index config)))
      (and (#{"approve" "deny"} action) (= 3 (count _raw-args)))
      (relay-decision! (registry/sources (:module-index config)) action source id)
      :else (do (println (str "Usage: isaac " USAGE)) 1))))

(defmethod cli-api/subcommands :approvals [_]
  [{:name "approve" :summary "Relay an approval proof from stdin (read to EOF, without trimming)"}
   {:name "deny" :summary "Deny a pending request"}])

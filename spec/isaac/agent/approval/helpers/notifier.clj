(ns isaac.agent.approval.helpers.notifier
  (:require
    [gherclj.core :as g]
    [isaac.agent.approval.notifier :as notifier]
    [isaac.approvals.lockbox :as lockbox]
    [isaac.foundation.config.loader :as loader]))

(defn- request [headers row]
  (let [{:keys [message] :as fields} (zipmap (map keyword headers) row)]
    (cond-> (assoc fields :summary message)
      (contains? fields :quiet) (update :quiet #(= "true" %)))))

(defn set-lockbox-requests! [{:keys [headers rows]}]
  (g/assoc! :lockbox-requests (mapv #(request headers %) rows)))

(defn tick! []
  (let [worker (or (g/get :approval-notifier) (notifier/create))
        config (:config (loader/load-config-result {:root (g/get :root) :fs (g/get :mem-fs)}))]
    (g/assoc! :approval-notifier worker)
    (binding [lockbox/*requests* (g/get :lockbox-requests)]
      (doseq [done (notifier/tick! worker config)]
        (when-not (= :done (deref done 2000 :timed-out))
          (throw (ex-info "Lockbox poll did not finish" {})))))))

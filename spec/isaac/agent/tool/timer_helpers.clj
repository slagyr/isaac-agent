(ns isaac.agent.tool.timer-helpers
  (:require
    [gherclj.core :as g]
    [isaac.agent.tool.timer :as timer]
    [isaac.agent.turn.queue :as queue]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]))

(defn- with-timer-store [f]
  (nexus/-with-nested-nexus {:fs (or (g/get :mem-fs) (fs/mem-fs))}
    (binding [queue/*root* (g/get :root)]
      (f))))

(defn queued-timer! []
  (with-timer-store
    #(let [turn (queue/enqueue! {:session (g/get :current-session-key)
                                :input "Check." :origin {:kind :timer} :state :queued})]
       (g/assoc! :timer-handle (:id turn)))))

(defn claimed-timer! []
  (queued-timer!)
  (with-timer-store #(queue/claim! (g/get :timer-handle))))

(defn finished-timer! [outcome]
  (queued-timer!)
  (with-timer-store #(queue/update-turn! (g/get :timer-handle)
                                         {:state :finished :outcome (keyword outcome)})))

(defn finished-without-outcome! []
  (queued-timer!)
  (with-timer-store #(queue/update-turn! (g/get :timer-handle) {:state :finished :outcome nil})))

(defn absorbed-timer! []
  (queued-timer!)
  (with-timer-store #(queue/update-turn! (g/get :timer-handle) {:state :absorbed})))

(defn unknown-timer! [handle]
  (g/assoc! :timer-handle handle))

(defn cancel-timer! []
  (with-timer-store
    #(g/assoc! :cancel-result
               (timer/cancel-tool {"session_key" (g/get :current-session-key)
                                   "state_dir" (g/get :root)
                                   "handle" (g/get :timer-handle)}))))

(defn cancel-after-claim! []
  (with-timer-store
    #(let [list-held queue/list-held]
       (with-redefs [queue/list-held (fn [] (let [snapshot (list-held)]
                                             (queue/claim! (g/get :timer-handle))
                                             snapshot))]
         (cancel-timer!)))))

(defn cancel-handle! [handle]
  (g/assoc! :timer-handle handle)
  (cancel-timer!))

(defn cancel-reports [message]
  (g/should= message (:error (g/get :cancel-result))))

(defn turn-stays-running []
  (with-timer-store
    #(g/should= :running (:state (queue/read-held (g/get :timer-handle))))))

(require '[clojure.java.io :as io]
         '[isaac.agent.turn.store :as store]
         '[isaac.foundation.fs :as fs])

(let [[root count role] *command-line-args*
      turn (store/file-store (fs/real-fs) root)
      wait-for (fn [path]
                 (let [deadline (+ (System/currentTimeMillis) 15000)]
                   (loop []
                     (when-not (.exists (io/file root path))
                       (when (> (System/currentTimeMillis) deadline)
                         (throw (ex-info "turn race barrier timed out" {:path path})))
                       (Thread/yield)
                       (recur)))))
      operation (if (= role "claim")
                  #(store/claim! turn %)
                  #(store/transition-turn! turn % #{:queued}
                                           {:state :finished :outcome :cancelled}))]
  (doseq [i (range (Long/parseLong count))]
    (wait-for (str "go-" i))
    (let [id (str i)
          real-slurp fs/slurp
          result (with-redefs [fs/slurp (fn [filesystem path]
                                         (let [data (real-slurp filesystem path)]
                                           (when (= path (str root "/turns/" id ".edn"))
                                             (Thread/sleep 8))
                                           data))]
                   (operation id))]
      (spit (io/file root (str role "-" i)) (if result "1" "0")))))

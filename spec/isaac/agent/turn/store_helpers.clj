(ns isaac.agent.turn.store-helpers
  (:require
    [babashka.process :as proc]
    [clojure.java.io :as io]
    [gherclj.core :as g]
    [isaac.agent.turn.queue :as queue]
    [isaac.agent.turn.store :as store]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]))

(defn- temp-root! []
  (let [base (str (java.nio.file.Files/createTempDirectory
                    "turn-store-feature" (make-array java.nio.file.attribute.FileAttribute 0)))
        root (str base "/root")]
    (g/assoc! :turn-store-base base)
    (g/assoc! :turn-store-root root)
    root))

(defn- root [] (g/get :turn-store-root))
(defn- turn-store [] (store/file-store (fs/real-fs) (root)))
(defn- lock-file [] (io/file (root) "turns/.store.lock"))

(defn- chmod! [mode path]
  (let [result (proc/sh ["chmod" mode (str path)] {:err :string})]
    (when-not (zero? (:exit result))
      (throw (ex-info "chmod failed" {:mode mode :path path :err (:err result)})))))

(defn- clean! []
  (when-let [base (g/get :turn-store-base)]
    (when (.exists (io/file (root)))
      (chmod! "755" (root))
      (when (.exists (io/file (root) "turns"))
        (chmod! "755" (io/file (root) "turns"))))
    (doseq [file (reverse (file-seq (io/file base)))] (.delete file))))

(defn- await-file! [file]
  (let [deadline (+ (System/currentTimeMillis) 15000)]
    (loop []
      (when-not (.exists (io/file file))
        (when (> (System/currentTimeMillis) deadline)
          (throw (ex-info "turn store worker timed out" {:file file})))
        (Thread/yield)
        (recur)))))

(defn read-only-root! []
  (let [root (temp-root!)]
    (.mkdirs (io/file root "turns"))
    (chmod! "555" root)))

(defn queued-read-only-root! []
  (read-only-root!)
  (store/submit! (turn-store) {:id "t" :state :queued}))

(defn queued-real-root! []
  (temp-root!)
  (store/submit! (turn-store) {:id "seed" :state :queued}))

(defn missing-turns! [] (temp-root!))

(defn read-only-turns! []
  (let [root (temp-root!)]
    (.mkdirs (io/file root "turns"))
    (chmod! "555" (io/file root "turns"))))

(defn check-locks! []
  (let [file (lock-file)
        one (do
              (io/delete-file file true)
              (nexus/-with-nexus {:root (root) :fs (fs/real-fs)}
                (binding [queue/*root* (root)]
                  (queue/with-turn-lock (fn [] :locked))))
              (.exists file))
        two (do
              (io/delete-file file true)
              (store/update-turn! (turn-store) "probe" {:marker :two})
              ;; Missing records still take the lock before reading.
              (.exists file))]
    (g/assoc! :lock-paths [one two])))

(def ^:private overlapping-writer
  "(require '[isaac.agent.turn.queue :as queue]
            '[isaac.agent.turn.store :as store]
            '[isaac.foundation.fs :as fs]
            '[isaac.foundation.nexus :as nexus])
   (let [[root flag] *command-line-args*
         turn (store/file-store (fs/real-fs) root)]
     (nexus/-with-nexus {:root root :fs (fs/real-fs)}
       (binding [queue/*root* root]
         (queue/with-turn-lock
           (fn []
             (let [seen (store/read-turn turn \"t\")]
               (spit flag \"held\")
               (Thread/sleep 1500)
               (store/update-turn! turn \"t\" (assoc seen :marker :worker))
               (println \"worker-done\")))))))")

(defn race-write-paths! []
  (let [flag (str (g/get :turn-store-base) "/held")
        other (proc/process ["bb" "-e" overlapping-writer (root) flag] {:dir "." :err :string})]
    (try
      (await-file! flag)
      (store/update-turn! (turn-store) "t" {:marker :racer})
      (let [output (slurp (:out @other))]
        (g/assoc! :worker-output output)
        (g/assoc! :final-turn (store/read-turn (turn-store) "t")))
      (finally
        (when (.isAlive (:proc other)) (.destroy (:proc other)))))))

(defn- start-worker [role]
  (let [log (io/file (root) (str role ".log"))]
    (-> (ProcessBuilder. ["bb" "test-resources/turn_store_race.clj" (root) "200" role])
        (.directory (io/file "."))
        (.redirectErrorStream true)
        (.redirectOutput log)
        (.start))))

(defn race-claims! []
  (let [claim (start-worker "claim")
        cancel (start-worker "cancel")]
    (try
      (doseq [i (range 200)]
        (store/submit! (turn-store) {:id (str i) :state :queued})
        (spit (io/file (root) (str "go-" i)) "")
        (await-file! (io/file (root) (str "claim-" i)))
        (await-file! (io/file (root) (str "cancel-" i))))
      ;; A file may exist before its spit finishes. Read results only after
      ;; both workers exit so a partially written marker cannot look like a loss.
      (g/should= 0 (.waitFor claim))
      (g/should= 0 (.waitFor cancel))
      (g/assoc! :race-results
                (mapv (fn [i]
                        (let [id (str i)]
                          {:claim (slurp (io/file (root) (str "claim-" i)))
                           :cancel (slurp (io/file (root) (str "cancel-" i)))
                           :record (store/read-turn (turn-store) id)}))
                      (range 200)))
      (finally
        (doseq [p [claim cancel]]
          (when (.isAlive p) (.destroy p)))))))

(defn write-record! []
  (try
    (g/assoc! :write-result (store/submit! (turn-store) {:id "first" :state :queued}))
    (catch Exception e
      (g/assoc! :write-error e))))

(defn both-lock! []
  (try (g/should= [true true] (g/get :lock-paths)) (finally (clean!))))

(defn one-write! []
  (g/should= :racer (:marker (g/get :final-turn))))

(defn whole-write! []
  (try
    (g/should= {:id "t" :state :queued :marker :racer} (g/get :final-turn))
    (g/should= "worker-done\n" (g/get :worker-output))
    (finally (clean!))))

(defn one-winner! []
  (g/should= 200 (count (filter #(= 1 (+ (if (= "1" (:claim %)) 1 0)
                                       (if (= "1" (:cancel %)) 1 0)))
                                (g/get :race-results)))))

(defn no-mixed-state! []
  (try
    (g/should= 200 (count (filter (fn [{:keys [claim cancel record]}]
                                      (if (= claim "1")
                                        (and (= cancel "0") (= :running (:state record))
                                             (nil? (:outcome record)))
                                        (and (= cancel "1") (= :finished (:state record))
                                             (= :cancelled (:outcome record)))))
                                    (g/get :race-results))))
    (finally (clean!))))

(defn lock-created! [] (g/should (.exists (lock-file))))
(defn record-written! []
  (try
    (g/should= {:id "first" :state :queued} (store/read-turn (turn-store) "first"))
    (finally (clean!))))
(defn write-failed! []
  (g/should (contains? #{"java.nio.file.AccessDeniedException" "java.io.FileNotFoundException"}
                       (some-> (g/get :write-error) class .getName))))
(defn no-lock-created! []
  (try (g/should-not (.exists (lock-file))) (finally (clean!))))

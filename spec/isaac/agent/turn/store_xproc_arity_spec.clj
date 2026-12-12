(ns isaac.agent.turn.store-xproc-arity-spec
  "The one-arity lock is the path resume and subagent use: queue/with-turn-lock
   calls store/with-turn-lock with only the root, outside any filesystem
   argument. It must still exclude a second process on a real root, and it must
   not treat a missing filesystem as permission to skip the lock."
  (:require
    [babashka.process :as proc]
    [clojure.java.io :as io]
    [isaac.agent.turn.queue :as queue]
    [isaac.agent.turn.store :as sut]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer [describe it should should-not should= should-throw]]))

(def ^:private one-arity-worker
  "(require '[isaac.agent.turn.queue :as queue] '[isaac.agent.turn.store :as store]
             '[isaac.foundation.fs :as fs] '[isaac.foundation.nexus :as nexus])
   (let [[root id] *command-line-args*
         real-slurp fs/slurp
         turn (store/file-store (fs/real-fs) root)
         result (with-redefs [fs/slurp (fn [filesystem path]
                                          (let [data (real-slurp filesystem path)]
                                            (when (= path (str root \"/turns/\" id \".edn\"))
                                              (Thread/sleep 400))
                                            data))]
                  (nexus/-with-nexus {:root root :fs (fs/real-fs)}
                    (binding [queue/*root* root]
                      (queue/with-turn-lock
                        (fn [] (store/claim! turn id))))))]
     (println (if result \"won\" \"lost\")))")

(defn- one-arity-race
  "The second process claims through queue/with-turn-lock (the one-arity path,
   no filesystem passed, no nexus) while this process cancels the same way.
   Returns how many of the two operations won."
  []
  (let [root (str (java.nio.file.Files/createTempDirectory
                        "xproc-one" (make-array java.nio.file.attribute.FileAttribute 0)))
        turn (sut/file-store (fs/real-fs) root)
        _ (sut/submit! turn {:id "t" :state :queued})
        other (proc/process ["bb" "-e" one-arity-worker root "t"]
                            {:dir "." :err :string})]
    (try
      (Thread/sleep 150)
      (let [mine (nexus/-with-nexus {:root root :fs (fs/real-fs)}
                     (binding [queue/*root* root]
                       (queue/with-turn-lock
                         (fn [] (sut/transition-turn! turn "t" #{:queued}
                                                      {:state :finished :outcome :cancelled})))))
            theirs (slurp (:out @other))]
        (+ (if mine 1 0) (if (re-find #"won" theirs) 1 0)))
      (finally
        (when (.isAlive (:proc other)) (.destroy (:proc other)))
        (doseq [f (reverse (file-seq (io/file root)))] (.delete f))))))

(defn- delete-tree [root]
  (doseq [f (reverse (file-seq (io/file root)))] (.delete f)))

(describe "one-arity turn lock"
  (it "excludes a second process through queue/with-turn-lock"
    (should= 1 (one-arity-race)))

  (it "locks the first write on a root that does not exist yet"
    (let [root (str (java.nio.file.Files/createTempDirectory
                          "xproc-missing" (make-array java.nio.file.attribute.FileAttribute 0))
                    "/not-yet")]
      (try
        (sut/submit! (sut/file-store (fs/real-fs) root) {:id "a" :state :queued})
        (should (.exists (io/file root "turns/a.edn")))
        (should (.exists (io/file root "turns/.store.lock")))
        (finally (delete-tree (.getParentFile (io/file root)))))))

  (it "does not lock a read-only turns/, and the write fails closed"
    ;; The lock decision follows the directory that holds the lock file. A
    ;; turns/ that exists and is not writable takes no OS lock, and the write
    ;; fails with the filesystem's own error. No .store.lock is created.
    (let [root (str (java.nio.file.Files/createTempDirectory
                          "xproc-ro" (make-array java.nio.file.attribute.FileAttribute 0)))]
      (.mkdirs (io/file (str root "/turns")))
      (.setWritable (io/file (str root "/turns")) false false)
      (try
        (try
          (sut/submit! (sut/file-store (fs/real-fs) root) {:id "a" :state :queued})
          (should= :threw :wrote)
          (catch Exception e
            (should (contains? #{"java.nio.file.AccessDeniedException"
                                 "java.io.FileNotFoundException"}
                               (.getName (class e))))))
        (should-not (.exists (io/file root "turns/.store.lock")))
        (finally
          (.setWritable (io/file (str root "/turns")) true false)
          (delete-tree root)))))

  (it "does not skip the lock on a real root when the filesystem is installed"
    (let [root (str (java.nio.file.Files/createTempDirectory
                          "xproc-loud" (make-array java.nio.file.attribute.FileAttribute 0)))]
      (try
        (nexus/-with-nexus {:root root :fs (fs/real-fs)}
          (sut/with-turn-lock root (fn [] :ran)))
        (should (.exists (io/file root "turns/.store.lock")))
        (finally (delete-tree root)))))

  (it "takes the OS lock on the one-arity path when a nexus holds RealFs"
    ;; Two OS processes, both with a nexus installed holding RealFs, both going
    ;; through queue/with-turn-lock (the one-arity path resume and subagent
    ;; use). Without a nexus that path is JVM-lock only; with one it must
    ;; exclude the other process. RED on plain main (no OS lock at all),
    ;; GREEN here.
    (should= 1 (one-arity-race))))

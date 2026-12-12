(ns isaac.agent.turn.store-xproc-roparent-spec
  "Root mode 0555 with a writable turns/. The lock file lives in turns/, so
   both arities must take the OS lock there, and a one-arity writer must not
   overwrite a two-arity writer's update. RED on v5 (the decision checked the
   root, so the one-arity path skipped the lock and lost a write), GREEN here."
  (:require
    [babashka.process :as proc]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [isaac.agent.turn.queue :as queue]
    [isaac.agent.turn.store :as store]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer [describe it should= should-not]]))

(def ^:private worker
  "(require '[isaac.agent.turn.store :as store]
             '[isaac.agent.turn.queue :as queue]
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
               (Thread/sleep 2500)
               (store/update-turn! turn \"t\" (assoc seen :marker :worker))
               (println \"worker-done\")))))))")

(defn- chmod [mode path]
  (let [r (proc/sh ["chmod" mode path] {:err :string})]
    (when-not (zero? (:exit r))
      (throw (ex-info "chmod failed" {:mode mode :err (:err r)})))))

(defn- created-lock? [turns f]
  (io/delete-file (io/file turns ".store.lock") true)
  (f)
  (.exists (io/file turns ".store.lock")))

(defn- lost-write
  "Root mode 0555, turns/ left writable. A second process reads the record
   through the one-arity path and sleeps inside its body; this process writes
   through the two-arity path during that window. Returns [lost? marker]."
  []
  (let [base (str (java.nio.file.Files/createTempDirectory
                        "xproc-roparent" (make-array java.nio.file.attribute.FileAttribute 0)))
        root (str base "/root")
        flag (str base "/held")
        turns (io/file root "turns")]
    (.mkdirs turns)
    (try
      (store/submit! (store/file-store (fs/real-fs) root) {:id "t" :state :queued})
      (chmod "555" root)
      (let [other (proc/process ["bb" "-e" worker root flag] {:dir "." :err :string})]
        (try
          (while (not (.exists (io/file flag))) (Thread/sleep 50))
          (store/update-turn! (store/file-store (fs/real-fs) root) "t" {:marker :racer})
          (slurp (:out @other))
          (let [final (store/read-turn (store/file-store (fs/real-fs) root) "t")]
            [(= :worker (:marker final)) (:marker final)])
          (finally
            (when (.isAlive (:proc other)) (.destroy (:proc other))))))
      (finally
        (chmod "755" root)
        (doseq [f (reverse (file-seq (io/file base)))] (.delete f))))))

(describe "0555 root, writable turns/"
  (it "takes the OS lock on both arities"
    (let [base (str (java.nio.file.Files/createTempDirectory
                          "xproc-roparent" (make-array java.nio.file.attribute.FileAttribute 0)))
          root (str base "/root")
          turns (io/file root "turns")]
      (.mkdirs turns)
      (try
        (store/submit! (store/file-store (fs/real-fs) root) {:id "t" :state :queued})
        (chmod "555" root)
        (let [one (created-lock? turns
                    #(nexus/-with-nexus {:root root :fs (fs/real-fs)}
                       (binding [queue/*root* root]
                         (queue/with-turn-lock (fn [] :ran)))))
              two (created-lock? turns
                    #(store/update-turn! (store/file-store (fs/real-fs) root) "t" {:probe :two}))]
          (should= true one)
          (should= true two))
        (finally
          (chmod "755" root)
          (doseq [f (reverse (file-seq (io/file base)))] (.delete f))))))

  (it "does not lose the two-arity write to a one-arity writer"
    (let [[lost? marker] (lost-write)]
      (should-not lost?)
      (should= :racer marker))))

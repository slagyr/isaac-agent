(ns isaac.agent.turn.store-xproc-spec
  "Two OS processes share one real root. The turn store's lock is per JVM, so
   claim and cancel can both win unless an OS file lock excludes them."
  (:require
    [babashka.process :as proc]
    [clojure.java.io :as io]
    [isaac.agent.turn.store :as sut]
    [isaac.foundation.fs :as fs]
    [speclj.core :refer [describe it should=]]))

(def ^:private worker
  "(require '[isaac.agent.turn.store :as store] '[isaac.foundation.fs :as fs])
   (let [[role root id] *command-line-args*
         real-slurp fs/slurp
         turn (store/file-store (fs/real-fs) root)
         result (with-redefs [fs/slurp (fn [filesystem path]
                                          (let [data (real-slurp filesystem path)]
                                            (when (= path (str root \"/turns/\" id \".edn\"))
                                              (Thread/sleep 400))
                                            data))]
                  (if (= role \"claim\")
                    (store/claim! turn id)
                    (store/transition-turn! turn id #{:queued}
                                            {:state :finished :outcome :cancelled})))]
     (println (if result \"won\" \"lost\")))")

(defn- race-once
  "One trial: a second bb process claims while this process cancels, both
   reading the queued record inside a forced overlap. Returns how many of the
   two operations won."
  []
  (let [root (str (java.nio.file.Files/createTempDirectory
                        "xproc-turn" (make-array java.nio.file.attribute.FileAttribute 0)))
        turn (sut/file-store (fs/real-fs) root)
        _ (sut/submit! turn {:id "t" :state :queued})
        other (proc/process ["bb" "-e" worker "claim" root "t"]
                            {:dir "." :err :string})]
    (try
      (Thread/sleep 150)
      (let [mine (sut/transition-turn! turn "t" #{:queued}
                                       {:state :finished :outcome :cancelled})
            theirs (slurp (:out @other))]
        (+ (if mine 1 0) (if (re-find #"won" theirs) 1 0)))
      (finally
        (when (.isAlive (:proc other)) (.destroy (:proc other)))
        (doseq [f (reverse (file-seq (io/file root)))] (.delete f))))))

(describe "cross-process turn store"
  (it "lets exactly one of claim and cancel win across two OS processes"
    (should= 1 (race-once))))

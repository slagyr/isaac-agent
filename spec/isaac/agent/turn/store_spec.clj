(ns isaac.agent.turn.store-spec
  (:require
    [isaac.foundation.fs :as fs]
    [isaac.agent.turn.store :as sut]
    [speclj.core :refer :all]))

(describe "TurnStore"
  (it "accepts a key only once in memory"
    (let [store (sut/memory-store)]
      (should= "one" (:id (sut/submit! store {:id "one" :key "tide" :state :queued})))
      (should= "one" (:id (sut/submit! store {:id "two" :key "tide" :state :queued})))
      (should= 1 (count (sut/list-turns store)))))

  (it "returns the accepted file record rather than the attempted duplicate"
    (let [fs* (fs/mem-fs)
          store (sut/file-store fs* "/test/isaac")]
      (sut/submit! store {:id "one" :key "tide" :state :queued})
      (should= {:id "one" :key "tide" :state :queued :already-accepted? true}
               (sut/submit! store {:id "two" :key "tide" :state :queued}))))

  (it "only one of cancellation and claim may change a waiting turn"
    (doseq [store [(sut/memory-store) (sut/file-store (fs/mem-fs) "/test/isaac")]]
      (sut/submit! store {:id "one" :state :queued})
      (let [claimed (sut/claim! store "one")]
        (should= :running (:state claimed))
        (should= nil (sut/transition-turn! store "one" #{:queued} {:state :finished :outcome :cancelled}))
        (should= :running (:state (sut/read-turn store "one"))))
      (sut/submit! store {:id "two" :state :queued})
      (should= :cancelled (:outcome (sut/transition-turn! store "two" #{:queued}
                                                         {:state :finished :outcome :cancelled})))
      (should= nil (sut/claim! store "two"))))

  (it "allows exactly one concurrent claim on a queued file record"
    (let [store (sut/file-store (fs/mem-fs) "/test/isaac")]
      (sut/submit! store {:id "one" :state :queued})
      (should= 1 (count (filter identity (doall (map deref (repeatedly 20 #(future (sut/claim! store "one")))))))))))

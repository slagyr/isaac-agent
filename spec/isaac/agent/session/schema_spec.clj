(ns isaac.agent.session.schema-spec
  (:require
    [c3kit.apron.schema :as schema]
    [isaac.agent.session.schema :as sut]
    [speclj.core :refer :all]))

(describe "Session schema"

  (it "coerces legacy camelCase keys on read"
    (should= {:id          "alpha"
              :name        "Alpha"
              :created-at  "2026-05-08T10:00:00"
              :chat-type   "direct"
              :updated-at  "2026-05-08T10:00:01"}
             (select-keys (sut/conform-read {:id        "alpha"
                                             :name      "Alpha"
                                             :createdAt "2026-05-08T10:00:00"
                                             :chatType  "direct"
                                             :updated-at "2026-05-08T10:00:01"})
                          [:id :name :created-at :chat-type :updated-at])))

  (it "keeps a mutable optional title without changing the session identity"
    (let [entry (sut/conform-read {:id "joe" :key "joe" :name "joe" :title "Beacon maintenance"})]
      (should= "Beacon maintenance" (:title entry))
      (should= "joe" (:id entry))
      (should (:mutable? (get-in sut/Session [:schema :title])))))

  (it "retains the last turn model id across session reads"
    (should= "scholar" (:last-turn-model (sut/conform-read {:id "harbor" :name "Harbor"
                                                             :last-turn-model "scholar"}))))

  (it "accepts a session that never had an origin"
    (should-be-nil (:origin (sut/conform-read {:id "old-shell" :name "Old Shell"}))))

  (it "drops unknown keys on read"
    (should-not (contains? (sut/conform-read {:id "alpha" :name "Alpha" :mystery true}) :mystery)))

  (it "keeps a block map with reason and at"
    (let [conformed (sut/conform! {:id    "alpha"
                                   :name  "Alpha"
                                   :block {:reason :compaction-failed :at "2026-09-04T10:00:00"}})]
      (should= :compaction-failed (get-in conformed [:block :reason]))
      (should= "2026-09-04T10:00:00" (get-in conformed [:block :at]))))

  (it "drops compaction-disabled on read"
    (should-not (contains? (sut/conform-read {:id "alpha" :name "Alpha" :compaction-disabled true})
                           :compaction-disabled)))

  (it "requires id and name on write"
    (should-throw clojure.lang.ExceptionInfo
                  (sut/conform! {:id "alpha"})))

    (it "accepts the observed session metadata fields"
      (should-not-throw
        (sut/conform! {:id                  "alpha"
                      :key                 "alpha"
                      :name                "Alpha"
                     :sessionId           "hdr-1"
                      :origin              {:kind :cli}
                      :crew                "main"
                      :tags                #{:project/chess :wip}
                      :model               "echo"
                      :provider            "grover"
                     :chat-type           "direct"
                     :cwd                 "/tmp/alpha"
                     :created-at          "2026-05-08T10:00:00"
                     :updated-at          "2026-05-08T10:00:01"
                      :compaction-count    0
                      :block               {:reason :compaction-failed :at "2026-09-04T10:00:00"}
                      :compaction          {:consecutive-failures 0}
                      :history-retention   :retain
                      :segment             2
                      :input-tokens        1
                      :output-tokens       2
                     :total-tokens        3
                     :last-input-tokens   1
                     :last-output-tokens  2
                     :tally-after-id      "a1"
                      :cache-read          4
                      :cache-write         5})))

  (it "accepts sessions without tags by default"
    (let [conformed (sut/conform-read {:id "alpha" :name "Alpha"})]
      (should= #{} (:tags conformed))))

  (it "coerces a vector of tags to a keyword set on read"
    (should= #{:ops :wip}
             (:tags (sut/conform-read {:id "alpha" :name "Alpha" :tags [:ops :wip]}))))

  (it "coerces string tags to keywords on read"
    (should= #{:ops :wip}
             (:tags (sut/conform-read {:id "alpha" :name "Alpha" :tags ["ops" "wip"]}))))

  (it "coerces a vector of tags to a keyword set on write"
    (should= #{:ops :wip}
             (:tags (sut/conform! {:id "alpha" :name "Alpha" :tags [:ops :wip]}))))

  (it "refuses a tags value that is not a collection of keywords or strings"
    (let [result (sut/conform-read {:id "alpha" :name "Alpha" :tags "not-a-set"})]
      (should (schema/error? result))
      (should= "must be a set of keywords" (get-in (schema/message-map result) [:tags]))))

  (it "returns readable schema errors for invalid read data"
    (let [result (sut/conform-read {:id "alpha" :name nil})]
      (should (schema/error? result))
      (should= "must be present" (get-in (schema/message-map result) [:name]))))

  (it "marks mutable immutable and system-managed fields"
    (should (:mutable? (get-in sut/Session [:schema :crew])))
    (should-not (:mutable? (get-in sut/Session [:schema :id])))
    (should (:system-managed? (get-in sut/Session [:schema :input-tokens])))))

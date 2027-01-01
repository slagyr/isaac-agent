(ns isaac.agent.session.old-results-spec
  (:require
    [clojure.string :as str]
    [isaac.agent.session.old-results :as sut]
    [speclj.core :refer :all]))

(defn- said [role text] {:type "message" :message {:role role :content text}})
(defn- call [id tool] {:type "message" :message {:role "assistant" :content [{:type "toolCall" :id id :name tool :arguments {}}]}})
(defn- result [id text] {:type "message" :message {:role "toolResult" :toolCallId id :content text}})
(defn- text-of [entry] (get-in entry [:message :content]))

(def ^:private long-text (str (apply str (repeat 1500 "a")) (apply str (repeat 1500 "z"))))

(def ^:private two-turns-later
  [(said "user" "one") (call "c1" "exec__run") (result "c1" long-text) (said "assistant" "done")
   (said "user" "two") (said "assistant" "done")
   (said "user" "three")])

(describe "old tool results"

  (it "keeps the start and end of a long one, 2,000 characters unless told otherwise"
    (let [sent (text-of (nth (sut/shorten-old two-turns-later nil) 2))]
      (should (str/starts-with? sent (str (apply str (repeat 1000 "a")) "\n... [ 1000 characters")))
      (should (str/ends-with? sent (str "...\n" (apply str (repeat 1000 "z")))))))

  (it "leaves one that fits alone"
    (should= two-turns-later (sut/shorten-old two-turns-later 3000)))

  (it "leaves the last whole turn and this one alone"
    (let [sooner (into [(said "user" "zero") (said "assistant" "done")] (take 5 two-turns-later))]
      (should= sooner (sut/shorten-old sooner 40))))

  (it "sends what it shortened the same way on every later turn"
    (let [later (into two-turns-later [(said "assistant" "done") (said "user" "four")])]
      (should= (sut/shorten-old two-turns-later 40)
               (vec (take (count two-turns-later) (sut/shorten-old later 40))))))

  (it "keeps a loaded skill whole, and only that one's result"
    (let [transcript (into [(said "user" "zero") (call "s1" "prompt__load") (result "s1" long-text)] two-turns-later)
          sent       (sut/shorten-old transcript 40)]
      (should= long-text (text-of (nth sent 2)))
      (should (< (count (text-of (nth sent 5))) 200))))

  (it "knows a result stored with its call's id as its own"
    (let [transcript (update-in two-turns-later [2 :message] #(-> % (assoc :id (:toolCallId %)) (dissoc :toolCallId)))]
      (should (< (count (text-of (nth (sut/shorten-old transcript 40) 2))) 200))
      (let [skill (assoc-in transcript [1 :message :content 0 :name] "prompt__load")]
        (should= skill (sut/shorten-old skill 40)))))

  (it "touches only results"
    (let [transcript (assoc two-turns-later 0 (said "user" long-text) 3 {:type "compaction" :summary long-text})]
      (should= (assoc transcript 2 nil) (assoc (sut/shorten-old transcript 40) 2 nil))))

  (it "has nothing to do before there is an earlier turn"
    (should= [] (sut/shorten-old nil nil))
    (should= [(said "user" "one")] (sut/shorten-old [(said "user" "one")] 40))))

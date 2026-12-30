(ns isaac.agent.tool.comm-say-spec
  (:require
    [isaac.agent.tool.comm-say :as sut]
    [speclj.core :refer :all]))

(describe "comm__say"

  (it "speaks the text exactly as given"
    (let [said (atom [])]
      (should= {:result "Said."} (sut/comm-say-tool {"text" " Two  lines.\n" :say! #(swap! said conj %)}))
      (should= [" Two  lines.\n"] @said)))

  (it "refuses when there is nothing to say"
    (doseq [text [nil "" " \n" 7]]
      (should= "text is required" (:error (sut/comm-say-tool {"text" text :say! (fn [_] (should-fail "spoke"))})))))

  (it "tells the crew when nobody is listening"
    (should-contain "nobody is listening" (:error (sut/comm-say-tool {"text" "Ahoy"})))))

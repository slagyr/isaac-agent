(ns isaac.agent.spelling-spec
  (:require [isaac.agent.spelling :as sut]
            [speclj.core :refer [describe it should=]]))

(describe "Name suggestions"
  (it "preserves provider edit distances"
    (should= 3 (sut/levenshtein "kitten" "sitting"))
    (should= 2 (sut/levenshtein "" "ab")))
  (it "suppresses ties, exact matches and short names, allowing two edits only on long names"
    (should= nil (sut/suggest "watched" #{"watcher" "watches"}))
    (should= nil (sut/suggest "watcher" #{"watcher" "watches"}))
    (should= nil (sut/suggest "deck" #{"decks"}))
    (should= nil (sut/suggest "close" #{"clasp"}))
    (should= "background-commands" (sut/suggest "backgrond-comands" #{"background-commands"}))))

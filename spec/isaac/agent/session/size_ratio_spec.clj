(ns isaac.agent.session.size-ratio-spec
  (:require
    [isaac.agent.session.size-ratio :as sut]
    [speclj.core :refer :all]))

(def ^:private on-claude {:provider "claude" :model "opus"})

(describe "size ratio"

  (it "learns how far the guess fell short"
    (should= {:provider "claude" :model "opus" :ratio 1.5}
             (sut/learned on-claude {:estimated-tokens 600 :reported-prompt-tokens 900})))

  (it "never makes a guess smaller"
    (should= 1.0 (:ratio (sut/learned on-claude {:estimated-tokens 1000 :reported-prompt-tokens 800}))))

  (it "learns nothing without both counts"
    (should= nil (sut/learned on-claude nil))
    (should= nil (sut/learned on-claude {:estimated-tokens 0 :reported-prompt-tokens 900}))
    (should= nil (sut/learned on-claude {:estimated-tokens 600 :reported-prompt-tokens 0})))

  (it "holds only for the provider and model it came from"
    (let [entry {:size-ratio (sut/learned on-claude {:estimated-tokens 600 :reported-prompt-tokens 900})}]
      (should= 1.5 (sut/ratio entry "claude" "opus"))
      (should= 1.0 (sut/ratio entry "claude" "haiku"))
      (should= 1.0 (sut/ratio entry "grok" "opus"))
      (should= 1.0 (sut/ratio {} "claude" "opus"))
      (should= 1.0 (sut/ratio nil nil nil))))

  (it "corrects a guess, and finds the largest guess a window holds"
    (should= 900 (sut/scale 1.5 600))
    (should= 600 (sut/window-in-guesses 1.5 900))
    (should= 500 (sut/window-in-guesses 1.0 500))
    (should= nil (sut/window-in-guesses 1.5 nil))))

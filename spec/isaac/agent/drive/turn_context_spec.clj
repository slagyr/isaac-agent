(ns isaac.agent.drive.turn-context-spec
  (:require [isaac.agent.drive.turn-context-fixture :as f]
            [speclj.core :refer [describe it should= should-contain should-not-contain]]))

(describe "Transient module data"
  (it "passes just the trusted turn keys and augments only the current user message"
    (binding [f/*calls* (atom [])]
      (let [messages (:messages (f/build {}))]
        (should= [f/facts] @f/*calls*)
        (should-contain "High tide at noon" (pr-str (last messages)))
        (should-contain "Can we sail?" (pr-str (last messages)))
        (should-not-contain "High tide" (pr-str (butlast messages)))
        (should= "Can we sail?" (get-in f/transcript [2 :message :content])))))

  (it "skips missing turn context, absent tools, previews and tool continuations"
    (binding [f/*calls* (atom [])]
      (doseq [change [{:tools []} {:tools [{:name "tide__other"}]}
                      {:request-id nil} {:session-name ""} {:crew nil}
                      {:transcript []} {:transcript (pop f/transcript)}]]
        (should-not-contain "High tide" (pr-str (f/build change))))
      (should= [] @f/*calls*)))

  (it "drops malformed, oversized, slow and failing contributions"
    (let [none (f/build {:module-index {}})]
      (doseq [factory ['missing.namespace/note (constantly nil) (constantly 5)
                       (constantly (apply str (repeat 1025 "a")))
                       (fn [_] (throw (ex-info "Do not forward this" {})))
                       (fn [_] (Thread/sleep 1000) "Too late")]]
        (should= none (f/build {:module-index (f/index factory)})))))

  (it "preserves existing content blocks and applies user text sanitization"
    (let [items [{:type "text" :text "Sail?"} {:type "text" :text "At noon?"}]
          req (f/build {:transcript (assoc-in f/transcript [2 :message :content] items)
                        :module-index (f/index (constantly "private-nonce tide"))})
          message (pr-str (last (:messages req)))]
      (doseq [term ["Sail?" "At noon?" "tide"]] (should-contain term message))
      (should-not-contain "private-nonce" message))))

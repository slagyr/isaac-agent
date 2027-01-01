(ns isaac.agent.drive.turn-context-helpers
  (:require [gherclj.core :as g]
            [isaac.foundation.root-steps :as root]
            [isaac.agent.drive.turn-context-fixture :as f]
            [speclj.core :refer [should= should-contain should-not-contain]]))

(defn ready! []
  (root/initialize-root! "target/test-state" true)
  (g/assoc! :calls (atom [])))

(defn- ask! [opts]
  (binding [f/*calls* (g/get :calls)]
    (g/assoc! :messages (:messages (f/build opts)))))

(defn offered! [] (ask! {}))
(defn withheld! [] (ask! {:tools []}))

(defn current! []
  (let [messages (g/get :messages)]
    (should= [f/facts] @(g/get :calls))
    (should= "user" (:role (last messages)))
    (should-contain "High tide at noon" (pr-str (last messages)))
    (should-not-contain "High tide" (pr-str (butlast messages)))))

(defn unchanged! []
  (should= "Can we sail?" (get-in f/transcript [2 :message :content]))
  (should= (first (:messages (f/build {:module-index {}}))) (first (g/get :messages))))

(defn absent! []
  (should= [] @(g/get :calls))
  (should-not-contain "High tide" (pr-str (g/get :messages))))

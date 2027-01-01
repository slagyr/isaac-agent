(ns isaac.agent.drive.turn-context-fixture
  (:require [isaac.agent.drive.request :as request]
            [isaac.agent.llm.api.grover :as grover]))

(def ^:dynamic *calls* nil)
(defn tide [facts]
  (when *calls* (swap! *calls* conj facts))
  "High tide at noon")

(def tool {:name "tide__read" :description "Read a tide" :parameters {:type "object"}})
(defn index [factory]
  {:tide {:manifest {:isaac.agent/turn-context
                     {:tide {:factory factory :requires-tool "tide__read"}}}}})

(def facts {:crew "engineer" :request-id "dawn" :session-key "bridge"})
(def transcript [{:type "message" :message {:role "user" :content "Earlier"}}
                 {:type "message" :message {:role "assistant" :content "Fine."}}
                 {:type "message" :message {:role "user" :content "Can we sail?"}}])

(def options {:crew "engineer" :session-name "bridge" :request-id "dawn" :model "test"
              :module-index (index 'isaac.agent.drive.turn-context-fixture/tide)
              :transcript transcript :tools [tool] :nonce "private-nonce"})

(defn build [changes]
  (request/build-chat-request (grover/make "grover" {}) (merge options changes)))

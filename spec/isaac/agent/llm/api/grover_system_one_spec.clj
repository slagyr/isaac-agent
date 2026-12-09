(ns isaac.agent.llm.api.grover-system-one-spec
  (:require
    [isaac.agent.llm.api.grover :as sut]
    [isaac.agent.llm.http :as llm-http]
    [speclj.core :refer [before describe it should=]]))

(describe "System One stub"
  (before (sut/queue-system-one! {:route {:choice "scholar" :probability 0.9}
                                  :needs-tools {:noul 0.93}}))
  (it "returns a probability for every choice and a noul for yes/no"
    (let [result (sut/post-json! "grover" "http://localhost/v1/systemone" {} {:questions {:route {:type "choice" :criteria {:scholar "Deep" :sprint "Fast"}}
                                                                                             :needs-tools {:type "noul"}}})]
      (should= {:type "choice" :choice "scholar" :probabilities {"scholar" 0.9 "sprint" 0.09999999999999998} :confidence 0.9}
               (get-in result [:answers :route]))
      (should= {:type "noul" :noul 0.93} (get-in result [:answers :needs-tools]))))
  (it "delivers keywordized option names to the dispatcher like the real HTTP client"
    (let [result (llm-http/post-json! "http://localhost/v1/systemone" {}
                                      {:questions {:route {:type "choice" :criteria {:scholar "Deep" :sprint "Fast"}}}}
                                      {:simulate-provider "grover"})]
      (should= "scholar" (get-in result [:answers :route :choice]))
      (should= 0.9 (get-in result [:answers :route :probabilities :scholar]))
      (should= nil (get-in result [:answers :route :probabilities "scholar"]))))
  (it "defaults an unqueued noul to no"
    (should= {:type "noul" :noul 0}
             (get-in (sut/post-json! "grover" "http://localhost/v1/systemone" {} {:questions {:go-ahead {:type "noul"}}})
                     [:answers :go-ahead])))
  (it "rejects question types the real endpoint rejects"
    (should= {:error :api-error :status 400 :message "question \"needs-tools\": type must be choice, noul, or score"}
             (sut/post-json! "grover" "http://localhost/v1/systemone" {} {:questions {:needs-tools {:type "yes-no"}}}))))

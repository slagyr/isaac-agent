(ns isaac.agent.llm.api.grover-system-one-spec
  (:require
    [isaac.agent.llm.api.grover :as sut]
    [speclj.core :refer :all]))

(describe "System One stub"
  (before (sut/queue-system-one! {:route {:choice "scholar" :probability 0.9}
                                  :needs-tools {:noul 0.93}}))
  (it "returns a probability for every choice and a noul for yes/no"
    (let [result (sut/post-json! "grover" "http://localhost/v1/systemone" {} {:questions {:route {:type "choice" :criteria {:scholar "Deep" :sprint "Fast"}}
                                                                                             :needs-tools {:type "noul"}}})]
      (should= {:type "choice" :choice "scholar" :probabilities {"scholar" 0.9 "sprint" 0.09999999999999998} :confidence 0.9}
               (get-in result [:answers :route]))
      (should= {:type "noul" :noul 0.93} (get-in result [:answers :needs-tools]))))
  (it "defaults an unqueued noul to no"
    (should= {:type "noul" :noul 0}
             (get-in (sut/post-json! "grover" "http://localhost/v1/systemone" {} {:questions {:go-ahead {:type "noul"}}})
                     [:answers :go-ahead])))
  (it "rejects question types the real endpoint rejects"
    (should= {:error :api-error :status 400 :message "question \"needs-tools\": type must be choice, noul, or score"}
             (sut/post-json! "grover" "http://localhost/v1/systemone" {} {:questions {:needs-tools {:type "yes-no"}}}))))

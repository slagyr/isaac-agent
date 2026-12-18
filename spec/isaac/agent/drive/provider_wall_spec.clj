(ns isaac.agent.drive.provider-wall-spec
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [isaac.agent.drive.provider-wall :as sut]
    [isaac.foundation.fs :as fs]
    [speclj.core :refer :all]))

(describe "provider wall classification"

  (it "classifies 403 permission-denied as auth unavailability with message"
    (let [result {:error :api-error
                  :status 403
                  :body {:code "permission-denied"
                         :error "OAuth2 token missing required scope: api:access"}}
          classified (sut/classify result {} "grok")]
      (should= :auth (:reason classified))
      (should= 300000 (:retry-after-ms classified))
      (should (str/includes? (:message classified) "api:access"))))

  (it "does not retry a 403 whose nested error code identifies a policy refusal"
    (let [result {:error :api-error :status 403
                  :body {:error {:type "content_policy_violation" :code "content_filter"
                                 :message "sensitive user content"}}}
          normalized (sut/normalize result {} "grok")]
      (should= :refused (:reason (sut/classify result {} "grok")))
      (should= :refused (:reason normalized))
      (should= :api-error (:error normalized))
      (should-not (:unavailable? normalized))
      (should-be-nil (sut/fallback-weather result {} "grok"))))

  (it "recognizes a top-level provider error code without relying on the message"
    (let [result {:error :api-error :status 403
                  :body {:code "content_policy_violation" :error "sensitive user text"}}]
      (should= :refused (:reason (sut/normalize result {} "grok")))
      (should-be-nil (sut/fallback-weather result {} "grok"))))

  (it "does not mistake a policy keyword in a 403 message for a refusal"
    (let [result {:error :api-error :status 403
                  :body {:error {:type "permission_denied" :message "policy: credentials revoked"}}}]
      (should= :auth (:reason (sut/classify result {} "grok")))))

  (it "classifies 401 http errors as auth unavailability"
    (let [result {:error :api-error :status 401 :message "Unauthorized"}]
      (should= {:unavailable? true
                :retry-after-ms 300000
                :reason :auth
                :provider "grover"
                :message "Unauthorized"}
               (sut/classify result {} "grover"))))

  (it "classifies auth-failed errors as auth unavailability"
    (let [result {:error :auth-failed :status 401}]
      (should= {:unavailable? true
                :retry-after-ms 300000
                :reason :auth
                :provider "xai"}
               (sut/classify result {} "xai"))))

  (it "classifies 429 walls with reason wall"
    (let [result {:error :rate-limited :status 429 :retry-after-ms 60000 :message "slow down"}]
      (should= {:unavailable? true
                :retry-after-ms 60000
                :reason :wall
                :provider "chatgpt"
                :provider-response result}
               (sut/classify result {} "chatgpt"))))

  (it "uses configured auth retry-after"
    (let [cfg {:defaults {:provider {:auth-retry-ms 120000}}}
          result {:error :api-error :status 401 :message "Unauthorized"}]
      (should= 120000 (:retry-after-ms (sut/classify result cfg "grover")))))

  (it "returns nil for genuine tool errors"
    (should= nil (sut/classify {:error :tool-loop-limit} {} "grover")))

  (it "classifies :stream-stalled as unavailable weather"
    (let [result {:error :stream-stalled :unavailable? true :retry-after-ms 90000}
          classified (sut/classify result {} "chatgpt")]
      (should= true (:unavailable? classified))
      (should= :stream-stalled (:reason classified))
      (should= 90000 (:retry-after-ms classified))
      (should= "chatgpt" (:provider classified))))

  (it "normalizes a pre-classified stream stall as unavailable weather"
    (let [result {:error :stream-stalled :unavailable? true :retry-after-ms 5000}
          normalized (sut/normalize result {} "chatgpt")]
      (should= true (:unavailable? normalized))
      (should= :stream-stalled (:reason normalized))
      (should= 5000 (:retry-after-ms normalized))
      (should= "chatgpt" (:provider normalized))))

  (it "classifies an early stream close as weather with no provider retry-after"
    (let [result {:error :stream-ended-early :message "cut short"}
          weather (sut/fallback-weather result {} "chatgpt")]
      (should= {:unavailable? true :reason :stream-ended-early :provider "chatgpt"} weather)))

  (it "classifies :overloaded as fallback weather like a stall"
    (let [weather (sut/fallback-weather {:error :overloaded :message "busy"} {} "chatgpt")]
      (should= {:unavailable? true :reason :overloaded :provider "chatgpt"} weather)))

  (it "classifies :connection-lost as fallback weather like a stall"
    (let [weather (sut/fallback-weather {:error :connection-lost :message "Connection reset"} {} "chatgpt")]
      (should= {:unavailable? true :reason :connection-lost :provider "chatgpt"} weather)))

  (it "classifies a prompt-too-long 400 as overflow, not weather"
    (let [result {:error :context-overflow
                  :status 400
                  :message "maximum prompt length is 200 but the request contains 250"}
          classified (sut/classify result {} "chatgpt")]
      (should= {:reason :overflow} classified)
      (should (sut/prompt-too-long? result))))

  (it "returns nil for a generic 400 api-error so dispatch can treat it as broken"
    (should-be-nil (sut/classify {:error   :api-error
                                  :status  400
                                  :message "The model is not supported on this account"}
                                 {} "chatgpt")))

  (it "does not rewrite overflow 400s during normalize"
    (let [result {:error :context-overflow :status 400 :message "prompt is too long"}]
      (should= result (sut/normalize result {} "chatgpt"))))

  (it "classifies a 503 as a wall without inventing a retry-after"
    (let [classified (sut/classify {:error :api-error :status 503 :message "unavailable"} {} "chatgpt")]
      (should= true (:unavailable? classified))
      (should= :wall (:reason classified))
      (should-be-nil (:retry-after-ms classified))))

  )

(describe "provider wall clock"
  (before (sut/clear-walls!))
  (after (sut/clear-walls!))

  (it "remembers a provider until its retry-after passes"
    (let [now (java.time.Instant/parse "2026-04-21T10:00:00Z")]
      (sut/record-wall! "chatgpt" :wall 60000 now)
      (should= :wall (:reason (sut/active-wall "chatgpt" (.plusMillis now 30000))))
      (should-be-nil (sut/active-wall "chatgpt" (.plusMillis now 60000)))
      (should-be-nil (sut/active-wall "anthropic" (.plusMillis now 1000)))))

  (it "a wall on a provider covers every model on that provider"
    (let [now (java.time.Instant/parse "2026-04-21T10:00:00Z")]
      (sut/record-wall! "chatgpt" :wall 60000 now)
      (should (sut/active-wall "chatgpt" (.plusMillis now 1000)))))

  (context "a wall does not outlive the credential it was recorded against"
    (with fs (fs/mem-fs))
    (before (fs/spit @fs "/root/auth.json"
                     (json/generate-string {:chatgpt {:type "oauth" :access "old-access" :refresh "old-refresh"}
                                            :grok    {:type "oauth" :access "grok-access" :refresh "grok-refresh"}})))

    (it "forgets the wall when the provider's stored tokens are replaced"
      (let [now (java.time.Instant/parse "2026-04-21T10:00:00Z")]
        (sut/record-wall! "chatgpt" :wall 60000 now {:root "/root" :fs @fs})
        (fs/spit @fs "/root/auth.json"
                 (json/generate-string {:chatgpt {:type "oauth" :access "fresh-access" :refresh "fresh-refresh"}
                                        :grok    {:type "oauth" :access "grok-access" :refresh "grok-refresh"}}))
        (should-be-nil (sut/active-wall "chatgpt" (.plusMillis now 1000) {:root "/root" :fs @fs}))))

    (it "keeps the wall when the stored tokens are rewritten unchanged"
      (let [now (java.time.Instant/parse "2026-04-21T10:00:00Z")]
        (sut/record-wall! "chatgpt" :wall 60000 now {:root "/root" :fs @fs})
        (fs/spit @fs "/root/auth.json"
                 (json/generate-string {:chatgpt {:type "oauth" :access "old-access" :refresh "old-refresh"}
                                        :grok    {:type "oauth" :access "grok-access" :refresh "grok-refresh"}}))
        (should= :wall (:reason (sut/active-wall "chatgpt" (.plusMillis now 1000) {:root "/root" :fs @fs})))))

    (it "keeps the wall when a different provider's tokens are replaced"
      (let [now (java.time.Instant/parse "2026-04-21T10:00:00Z")]
        (sut/record-wall! "chatgpt" :wall 60000 now {:root "/root" :fs @fs})
        (fs/spit @fs "/root/auth.json"
                 (json/generate-string {:chatgpt {:type "oauth" :access "old-access" :refresh "old-refresh"}
                                        :grok    {:type "oauth" :access "fresh-grok" :refresh "fresh-grok-refresh"}}))
        (should= :wall (:reason (sut/active-wall "chatgpt" (.plusMillis now 1000) {:root "/root" :fs @fs})))))
    )

  (it "fallback-weather is wall, auth, and stall — not a contract error or overflow"
    (should= :wall (:reason (sut/fallback-weather {:error :rate-limited :status 429 :retry-after-ms 60000 :message "slow"}
                                                  {} "chatgpt")))
    (should= :auth (:reason (sut/fallback-weather {:error :api-error :status 401 :message "no"}
                                                  {} "chatgpt")))
    (should-be-nil (sut/fallback-weather {:error :api-error :status 400 :message "invalid request: unknown field"}
                                         {} "chatgpt"))
    (should-be-nil (sut/fallback-weather {:error :context-overflow :status 400 :message "prompt is too long"}
                                         {} "chatgpt"))))
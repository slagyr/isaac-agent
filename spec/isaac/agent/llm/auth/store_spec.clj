(ns isaac.agent.llm.auth.store-spec
  (:require
    [cheshire.core :as json]
    [isaac.agent.llm.auth.device-code :as device-code]
    [isaac.agent.llm.auth.store :as sut]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.foundation.marigold :as marigold]
    [speclj.core :refer :all]))

(def ^:private oauth-provider marigold/quantum-anvil)
(def ^:private api-key-provider marigold/helm-systems)

(describe "Auth Store"

  (with fs (fs/mem-fs))
  (with oauth-descriptor {:issuer           "https://auth.openai.com"
                          :token-path       "/oauth/token"
                          :verification-url "https://auth.openai.com/codex/device"
                          :client-id        "chatgpt-client"})

  (describe "save-tokens!"

    (it "creates auth.json with provider tokens"
      (sut/save-tokens! "/auth" oauth-provider {:access_token  "at-123"
                                                 :refresh_token "rt-456"
                                                 :expires_in    3600} @fs)
      (let [saved (json/parse-string (fs/slurp @fs "/auth/auth.json") true)]
        (should= "oauth" (get-in saved [(keyword oauth-provider) :type]))
        (should= "at-123" (get-in saved [(keyword oauth-provider) :access]))
        (should-be-nil (get-in saved [(keyword oauth-provider) :id-token]))
        (should= "rt-456" (get-in saved [(keyword oauth-provider) :refresh]))))

    (it "preserves existing provider tokens"
      (sut/save-tokens! "/auth" api-key-provider {:access_token  "ship-111"
                                                   :refresh_token "ship-222"
                                                   :expires_in    7200} @fs)
      (sut/save-tokens! "/auth" oauth-provider {:access_token  "bridge-333"
                                                 :refresh_token "bridge-444"
                                                 :expires_in    3600} @fs)
      (let [saved (json/parse-string (fs/slurp @fs "/auth/auth.json") true)]
        (should= "ship-111" (get-in saved [(keyword api-key-provider) :access]))
        (should= "bridge-333" (get-in saved [(keyword oauth-provider) :access]))))

    (it "sets expires timestamp from expires_in"
      (let [before (System/currentTimeMillis)]
        (sut/save-tokens! "/auth" oauth-provider {:access_token  "at-x"
                                                   :refresh_token "rt-x"
                                                   :expires_in    3600} @fs)
        (let [saved   (json/parse-string (fs/slurp @fs "/auth/auth.json") true)
              expires (get-in saved [(keyword oauth-provider) :expires])]
          (should (>= expires (+ before 3500000)))
          (should (<= expires (+ before 3700000)))))))

  (describe "save-api-key!"

    (it "creates auth.json with provider api key credentials"
      (sut/save-api-key! "/auth" api-key-provider "sk-helm-123" @fs)
      (let [saved (json/parse-string (fs/slurp @fs "/auth/auth.json") true)]
        (should= "api-key" (get-in saved [(keyword api-key-provider) :type]))
        (should= "sk-helm-123" (get-in saved [(keyword api-key-provider) :apiKey]))))

    (it "preserves existing oauth credentials"
      (sut/save-tokens! "/auth" oauth-provider {:access_token  "at-123"
                                                 :refresh_token "rt-456"
                                                 :expires_in    3600} @fs)
      (sut/save-api-key! "/auth" api-key-provider "sk-helm-999" @fs)
      (let [saved (json/parse-string (fs/slurp @fs "/auth/auth.json") true)]
        (should= "oauth" (get-in saved [(keyword oauth-provider) :type]))
        (should= "at-123" (get-in saved [(keyword oauth-provider) :access]))
        (should= "api-key" (get-in saved [(keyword api-key-provider) :type]))
        (should= "sk-helm-999" (get-in saved [(keyword api-key-provider) :apiKey])))))

  (describe "load-tokens"

    (it "returns nil when auth.json does not exist"
      (should-be-nil (sut/load-tokens "/auth" oauth-provider @fs)))

    (it "returns nil when provider not in auth.json"
      (sut/save-tokens! "/auth" api-key-provider {:access_token  "ship-111"
                                                   :refresh_token "ship-222"
                                                   :expires_in    7200} @fs)
      (should-be-nil (sut/load-tokens "/auth" oauth-provider @fs)))

    (it "returns token map for stored provider"
      (sut/save-tokens! "/auth" oauth-provider {:access_token  "at-abc"
                                                 :id_token      "id-ghi"
                                                 :refresh_token "rt-def"
                                                 :expires_in    3600} @fs)
      (let [tokens (sut/load-tokens "/auth" oauth-provider @fs)]
        (should= "oauth" (:type tokens))
        (should= "at-abc" (:access tokens))
        (should= "id-ghi" (:id-token tokens))
        (should= "rt-def" (:refresh tokens)))))

  (describe "token-expired?"

    (it "returns true when expires is in the past"
      (should (sut/token-expired? {:expires (- (System/currentTimeMillis) 1000)})))

    (it "returns false when expires is in the future"
      (should-not (sut/token-expired? {:expires (+ (System/currentTimeMillis) 60000)})))

    (it "returns true when no expires field"
      (should (sut/token-expired? {}))))

  (describe "token-needs-refresh?"

    (it "returns true when expired"
      (should (sut/token-needs-refresh? {:expires (- (System/currentTimeMillis) 1000)})))

    (it "returns true within the proactive lead window"
      (should (sut/token-needs-refresh? {:expires (+ (System/currentTimeMillis) 60000)})))

    (it "returns false when expiry is comfortably in the future"
      (should-not (sut/token-needs-refresh? {:expires (+ (System/currentTimeMillis) (* 10 60 1000))}))))

  (describe "refresh-oauth-tokens!"
    (around [it] (log/capture-logs (it)))

    (it "refreshes expired tokens and persists a future expiry"
      (sut/save-tokens! "/auth" oauth-provider {:access_token  "at-old"
                                                 :refresh_token "rt-stored"
                                                 :expires_in    -3600} @fs)
      (with-redefs [device-code/refresh-tokens! (fn [descriptor rt]
                                                  (should= @oauth-descriptor descriptor)
                                                  (should= "rt-stored" rt)
                                                  {:access_token "at-new" :expires_in 3600})]
        (let [{:keys [tokens]} (sut/refresh-oauth-tokens! "/auth" oauth-provider @fs @oauth-descriptor)]
          (should= "at-new" (:access tokens))
          (should-not (sut/token-expired? tokens))
          (let [saved (json/parse-string (fs/slurp @fs "/auth/auth.json") true)
                entry (first (filter #(= :auth/refreshed (:event %)) @log/captured-logs))]
            (should= "at-new" (get-in saved [(keyword oauth-provider) :access]))
            (should= :info (:level entry))
            (should= oauth-provider (:provider entry))
            (should= (:expires tokens) (:expires entry))
            (should-not (re-find #"at-new|rt-stored" (pr-str entry)))))))

    (it "treats refresh failure without a 429 as unavailable using the default retry"
      (sut/save-tokens! "/auth" oauth-provider {:access_token  "at-old"
                                                 :refresh_token "rt-bad"
                                                 :expires_in    -60} @fs)
      (with-redefs [device-code/refresh-tokens! (fn [descriptor _]
                                                  (should= @oauth-descriptor descriptor)
                                                  {:error :api-error})]
        (let [result (sut/refresh-oauth-tokens! "/auth" oauth-provider @fs @oauth-descriptor)]
          (should (:unavailable? result))
          (should= 1800000 (:retry-after-ms result))))))

    (it "classifies a refresh provider wall as unavailable"
      (sut/save-tokens! "/auth" oauth-provider {:access_token  "at-old"
                                                 :refresh_token "rt-bad"
                                                 :expires_in    -60} @fs)
      (with-redefs [device-code/refresh-tokens! (fn [descriptor _]
                                                  (should= @oauth-descriptor descriptor)
                                                  {:error :api-error
                                                   :status 429
                                                   :retry-after 60
                                                   :message "usage_limit_reached: The usage limit has been reached"})]
        (let [result (sut/refresh-oauth-tokens! "/auth" oauth-provider @fs @oauth-descriptor)]
          (should (:unavailable? result))
          (should= 60000 (:retry-after-ms result))))

    (it "returns existing tokens when not yet due for refresh"
      (sut/save-tokens! "/auth" oauth-provider {:access_token  "at-fresh"
                                                 :refresh_token "rt-stored"
                                                 :expires_in    3600} @fs)
      (let [calls* (atom 0)]
        (with-redefs [device-code/refresh-tokens! (fn [_ _] (swap! calls* inc) {:access_token "x" :expires_in 1})]
          (let [{:keys [tokens]} (sut/refresh-oauth-tokens! "/auth" oauth-provider @fs @oauth-descriptor)]
            (should= "at-fresh" (:access tokens))
            (should= 0 @calls*)))))

    (it "exposes the refreshed token on both disk and the next read (no stale copy)"
      (sut/save-tokens! "/auth" oauth-provider {:access_token  "at-old"
                                                :refresh_token "rt-stored"
                                                :expires_in    -60} @fs)
      (with-redefs [device-code/refresh-tokens! (fn [descriptor _]
                                                  (should= @oauth-descriptor descriptor)
                                                  {:access_token "at-new" :expires_in 3600})]
        (sut/refresh-oauth-tokens! "/auth" oauth-provider @fs @oauth-descriptor)
        (should= "at-new"
                 (get-in (json/parse-string (fs/slurp @fs "/auth/auth.json") true)
                         [(keyword oauth-provider) :access]))
        (let [stored (sut/load-tokens "/auth" oauth-provider @fs)]
          (should= "at-new" (:access stored))
          (should= "rt-stored" (:refresh stored))
          (should= "at-new" (:access (get-in (json/parse-string (fs/slurp @fs "/auth/auth.json") true)
                                             [(keyword oauth-provider)])))))

    (it "persists a rotated refresh token before releasing the single-flight lock"
      (sut/save-tokens! "/auth" oauth-provider {:access_token  "at-old"
                                                :refresh_token "rt-stored"
                                                :expires_in    -60} @fs)
      (let [release   (promise)
            started   (promise)
            fs-val    @fs]
        (with-redefs [device-code/refresh-tokens! (fn [descriptor _]
                                                    (should= @oauth-descriptor descriptor)
                                                    (deliver started true)
                                                    @release
                                                    {:access_token "at-new"
                                                     :refresh_token "rt-rotated"
                                                     :expires_in 3600})]
          (let [refresh-f (future (sut/refresh-oauth-tokens! "/auth" oauth-provider fs-val @oauth-descriptor))]
            @started
            (deliver release true)
            @refresh-f
            (should= "rt-rotated" (:refresh (sut/load-tokens "/auth" oauth-provider fs-val)))))))

    (it "refreshes exactly once when two callers race (single-flight)"
      (sut/save-tokens! "/auth" oauth-provider {:access_token  "at-old"
                                                :refresh_token "rt-stored"
                                                :expires_in    -60} @fs)
      (let [calls*    (atom 0)
            in-flight (promise)
            release   (promise)
            fs-val    @fs]
        (with-redefs [device-code/refresh-tokens! (fn [descriptor _]
                                                    (should= @oauth-descriptor descriptor)
                                                    (swap! calls* inc)
                                                    (deliver in-flight true)
                                                    @release
                                                    {:access_token "at-new"
                                                     :refresh_token "rt-rotated"
                                                     :expires_in 3600})]
          (let [f1 (future (sut/refresh-oauth-tokens! "/auth" oauth-provider fs-val @oauth-descriptor))]
            @in-flight                                    ; f1 is inside the refresh, holding the lock
            (let [f2 (future (sut/refresh-oauth-tokens! "/auth" oauth-provider fs-val @oauth-descriptor))]
              ;; f2 must block on the single-flight lock — it cannot start a second POST
              (should= ::pending (deref f2 300 ::pending))
              (should= 1 @calls*)
              (deliver release true)                      ; let f1 finish and release the lock
              @f1
              (should= "at-new" (:access (:tokens @f2)))  ; f2 gets the token f1 fetched
              (should= "rt-rotated" (:refresh (:tokens @f2)))
              (should= 1 @calls*))))))))
  )

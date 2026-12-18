(ns isaac.agent.auth-steps
  (:require
    [babashka.http-client :as http]
    [cheshire.core :as json]
    [clojure.string :as str]
    [gherclj.core :as g :refer [defgiven defwhen defthen helper!]]
    [isaac.foundation.cli-steps :as fcli]
    [isaac.foundation.fs :as fs]
    [isaac.agent.llm.api.openai.shared :as openai-shared]
    [isaac.agent.llm.auth.device-code :as device-code]
    [isaac.agent.llm.http :as llm-http]
    [isaac.agent.llm.auth.store :as auth-store]
    [isaac.agent.drive.provider-wall :as provider-wall]
    [isaac.foundation.nexus :as nexus]))

(defn- stubbed-device-code-login? []
  (not= false (g/get :oauth-device-code-stub)))

(defn- stub-user-code-response [descriptor]
  (if (= :oidc-device-code (:flow descriptor))
    {:device_code "device-code-stub"
     :user_code   "TEST-CODE"
     :interval    0}
    {:device_auth_id "device-auth-stub"
     :user_code      "TEST-CODE"
     :interval       0}))

(defn- stub-auth-response [descriptor _device-id _user-code _interval-ms]
  (if (= :oidc-device-code (:flow descriptor))
    {:access_token  "at-stub"
     :refresh_token "rt-stub"
     :expires_in    3600}
    {:authorization_code "auth-code-stub"
     :code_verifier     "code-verifier-stub"}))

(defn- stub-token-response [_descriptor _authorization-code _code-verifier]
  {:access_token  "at-stub"
   :refresh_token "rt-stub"
   :id_token      "id-stub"
   :expires_in    3600})

(defn- form-fields [body]
  (into {} (map (fn [part]
                  (let [[key value] (str/split part #"=" 2)]
                    [(java.net.URLDecoder/decode key "UTF-8")
                     (java.net.URLDecoder/decode (or value "") "UTF-8")]))
                (str/split body #"&"))))

(defn- stub-device-code-post [url opts]
  (llm-http/record-outbound-request! url (:headers opts) (form-fields (:body opts)))
  {:status 200
   :body (json/generate-string {:device_code "device-code-stub"
                                :user_code "TEST-CODE"
                                :interval 0})})

(defn with-stubbed-device-code-login [thunk]
  (if (stubbed-device-code-login?)
    (let [request-user-code! device-code/request-user-code!]
      (with-redefs [device-code/request-user-code! (fn [descriptor]
                                                     (if (= :oidc-device-code (:flow descriptor))
                                                       (with-redefs [http/post stub-device-code-post]
                                                         (request-user-code! descriptor))
                                                       (stub-user-code-response descriptor)))
                   device-code/poll-for-auth!     stub-auth-response
                   device-code/exchange-tokens!  stub-token-response]
        (thunk)))
    (thunk)))

(fcli/register-isaac-run-wrapper! with-stubbed-device-code-login)

(helper! isaac.agent.auth-steps)

(defn authenticated-credentials [provider]
  (let [root      (or (g/get :root) "target/test-state")
        auth-file (str root "/auth.json")
        mem-fs    (g/get :mem-fs)
        write-fn  (fn [fs*]
                    (let [auth-data (if (fs/exists? fs* auth-file)
                                      (json/parse-string (fs/slurp fs* auth-file) true)
                                      {})]
                      (fs/mkdirs fs* (fs/parent auth-file))
                      (fs/spit fs* auth-file
                               (json/generate-string
                                 (assoc-in auth-data [:providers (keyword provider)]
                                           {:type "api-key" :apiKey "sk-test-key"})))))]
    (if mem-fs
      (nexus/-with-nested-nexus {:fs mem-fs}
        (write-fn mem-fs))
      (write-fn (or (nexus/get :fs) (fs/real-fs))))))

(defn output-prompts-for-key []
  (let [output (g/get :output)]
    (g/should (or (str/includes? output "API key")
                  (str/includes? output "Enter")))))

(defn- feature-root []
  (or (g/get :runtime-root-dir) (g/get :root) "target/test-state"))

(defn- feature-fs []
  (or (g/get :mem-fs) (nexus/get :fs) (fs/real-fs)))

(defn- oauth-entry [access refresh]
  {:type "oauth" :access access :refresh refresh :expires (+ (System/currentTimeMillis) 3600000)})

(defn- write-provider-tokens! [provider access refresh]
  (let [root     (feature-root)
        fs*      (feature-fs)
        path     (str root "/auth.json")
        existing (if (fs/exists? fs* path) (json/parse-string (fs/slurp fs* path) true) {})]
    (fs/mkdirs fs* (fs/parent path))
    (fs/spit fs* path (json/generate-string (assoc existing (keyword provider) (oauth-entry access refresh))))))

(defn provider-walled? [provider]
  (boolean (provider-wall/active-wall provider (java.time.Instant/now)
                                       {:root (feature-root) :fs (feature-fs)})))

(defn tokens-replaced-by-fresh-login [provider]
  (write-provider-tokens! provider (str "fresh-access-" provider) (str "fresh-refresh-" provider)))

(defn tokens-rewritten-unchanged [provider]
  (let [root (feature-root)
        fs*  (feature-fs)
        path (str root "/auth.json")]
    (when (fs/exists? fs* path)
      (fs/spit fs* path (fs/slurp fs* path)))))

(defn provider-is-walled [provider]
  (g/should (provider-walled? provider)))

(defn provider-is-not-walled [provider]
  (g/should-not (provider-walled? provider)))

(defn credentials-removed [_provider]
  (let [output (g/get :output)]
    (g/should (str/includes? output "Logged out"))))

(defn- with-mem-fs [f]
  (let [mem (or (g/get :mem-fs) (nexus/get :fs) (fs/real-fs))]
    (nexus/-with-nested-nexus {:fs mem}
      (f mem))))

(defn- auth-root []
  (or (g/get :root) "target/test-state"))

(defn- unquote-string [s]
  (if (and (string? s)
           (>= (count s) 2)
           (= \" (first s))
           (= \" (last s)))
    (subs s 1 (dec (count s)))
    s))

(defn chatgpt-oauth-token-expired-with-refresh [refresh-token]
  (with-mem-fs
    (fn [mem]
      (auth-store/save-tokens! (auth-root) "chatgpt"
                             {:access_token  "at-expired"
                              :refresh_token refresh-token
                              :expires_in    -3600}
                             mem))))

(defn provider-oauth-token-valid-for [provider seconds]
  (with-mem-fs
    (fn [mem]
      (auth-store/save-tokens! (auth-root) provider
                               {:access_token  "at-valid"
                                :refresh_token "rt-valid"
                                :expires_in    (parse-long seconds)}
                               mem))))

(defn oauth-token-refresh-returns [access-token expires-in]
  (g/assoc! :oauth-refresh-stub
            {:access_token access-token :expires_in (parse-long expires-in)}))

(defn oauth-token-refresh-rotates [access-token refresh-token expires-in]
  (g/assoc! :oauth-refresh-stub
            {:access_token access-token
             :refresh_token refresh-token
             :expires_in (parse-long expires-in)}))

(defn oauth-token-refresh-fails []
  (g/assoc! :oauth-refresh-stub {:error :api-error}))

(defn oauth-token-refresh-returns-provider-wall [retry-after-seconds]
  (g/assoc! :oauth-refresh-stub {:error :api-error
                                 :status 429
                                 :retry-after (parse-long retry-after-seconds)
                                 :message "usage_limit_reached: The usage limit has been reached"}))

(def ^:private chatgpt-oauth-descriptor
  {:issuer           "https://auth.openai.com"
   :client-id        "chatgpt-client"
   :token-path       "/oauth/token"
   :verification-url "https://auth.openai.com/codex/device"})

(defn chatgpt-oauth-access-resolved []
  (with-mem-fs
    (fn [_]
      (with-redefs [device-code/refresh-tokens!
                    (fn [_ _] (g/get :oauth-refresh-stub))]
        (let [tokens (openai-shared/resolve-oauth-tokens
                       "chatgpt" {:auth "oauth-device" :root (auth-root) :oauth chatgpt-oauth-descriptor})]
          (g/assoc! :oauth-resolve-result tokens))))))

(defn chatgpt-oauth-tokens-have-future-expiry []
  (with-mem-fs
    (fn [mem]
      (let [tokens (auth-store/load-tokens (auth-root) "chatgpt" mem)]
        (g/should (some? tokens))
        (g/should-not (auth-store/token-expired? tokens))))))

(defn persisted-chatgpt-oauth-access-is [access-token]
  (with-mem-fs
    (fn [mem]
      (let [tokens (auth-store/load-tokens (auth-root) "chatgpt" mem)]
        (g/should= access-token (:access tokens))))))

(defn persisted-chatgpt-oauth-refresh-is [refresh-token]
  (with-mem-fs
    (fn [mem]
      (let [tokens (auth-store/load-tokens (auth-root) "chatgpt" mem)]
        (g/should= refresh-token (:refresh tokens))))))

(defn chatgpt-oauth-access-unavailable []
  (g/should-be-nil (g/get :oauth-resolve-result)))

(defn oauth-access-error-mentions [message]
  (with-mem-fs
    (fn [_]
      (with-redefs [device-code/refresh-tokens!
                    (fn [_ _] (g/get :oauth-refresh-stub))]
        (let [err (openai-shared/missing-auth-error "chatgpt"
                                                    {:auth "oauth-device" :root (auth-root) :oauth chatgpt-oauth-descriptor})]
          (g/should (str/includes? (:message err) message)))))))

(defn chatgpt-oauth-refresh-defaults-to-provider-wall-delay []
  (with-mem-fs
    (fn [_]
      (with-redefs [device-code/refresh-tokens!
                    (fn [_ _] (g/get :oauth-refresh-stub))]
        (let [result (openai-shared/missing-auth-error "chatgpt"
                                                       {:auth "oauth-device" :root (auth-root) :oauth chatgpt-oauth-descriptor})]
          (g/should (:unavailable? result))
          (g/should= 1800000 (:retry-after-ms result)))))))

(defn chatgpt-oauth-access-is-provider-wall [retry-after-seconds]
  (with-mem-fs
    (fn [_]
      (with-redefs [device-code/refresh-tokens!
                    (fn [_ _] (g/get :oauth-refresh-stub))]
        (let [result (openai-shared/missing-auth-error "chatgpt"
                                                       {:auth "oauth-device" :root (auth-root) :oauth chatgpt-oauth-descriptor})]
          (g/should (:unavailable? result))
          (g/should= (* 1000 (parse-long retry-after-seconds)) (:retry-after-ms result)))))))

(defn two-concurrent-chatgpt-oauth-refreshers-resolve-access []
  (with-mem-fs
    (fn [mem]
      (let [started  (promise)
            release  (promise)
            calls*   (atom 0)
            fs-val   mem]
        (with-redefs [device-code/refresh-tokens!
                      (fn [descriptor _]
                        (g/should= chatgpt-oauth-descriptor descriptor)
                        (swap! calls* inc)
                        (deliver started true)
                        @release
                        {:access_token "at-new"
                         :refresh_token "rt-rotated"
                         :expires_in 3600})]
          (let [f1 (future (auth-store/refresh-oauth-tokens! (auth-root) "chatgpt" fs-val chatgpt-oauth-descriptor))]
            @started
            (let [f2 (future (auth-store/refresh-oauth-tokens! (auth-root) "chatgpt" fs-val chatgpt-oauth-descriptor))
                  pending? (= ::pending (deref f2 300 ::pending))]
              (deliver release true)
              (g/assoc! :oauth-concurrent-refresh
                        {:pending? pending?
                         :calls    @calls*
                         :first    @f1
                         :second   @f2
                         :stored   (auth-store/load-tokens (auth-root) "chatgpt" fs-val)}))))))))

(defn both-chatgpt-oauth-refreshers-observe [access-token refresh-token]
  (let [access-token  (unquote-string access-token)
        refresh-token (unquote-string refresh-token)
        {:keys [pending? calls first second stored]} (g/get :oauth-concurrent-refresh)]
    (g/should pending?)
    (g/should= 1 calls)
    (g/should= access-token (get-in first [:tokens :access]))
    (g/should= refresh-token (get-in first [:tokens :refresh]))
    (g/should= access-token (get-in second [:tokens :access]))
    (g/should= refresh-token (get-in second [:tokens :refresh]))
    (g/should= access-token (:access stored))
    (g/should= refresh-token (:refresh stored))))

(defgiven "authenticated credentials exist for provider {provider:string}" isaac.agent.auth-steps/authenticated-credentials
  "Writes a minimal api-key credential to <root>/auth.json for the provider.")

(defthen "the stdout prompts for an API key" isaac.agent.auth-steps/output-prompts-for-key)

(defthen "credentials for {provider:string} are removed" isaac.agent.auth-steps/credentials-removed
  "Asserts the logout message appeared in stdout.")

(defwhen "the stored oauth tokens for {provider:string} are replaced by a fresh login"
  isaac.agent.auth-steps/tokens-replaced-by-fresh-login
  "Rewrites the provider's auth.json entry with new tokens, the way a separate-process `isaac auth login` does. Does not touch the in-process wall atom.")

(defwhen "the stored oauth tokens for {provider:string} are rewritten unchanged"
  isaac.agent.auth-steps/tokens-rewritten-unchanged
  "Rewrites auth.json with the same tokens, so a rewrite that is not a new credential leaves the wall alone.")

(defthen "the provider {provider:string} is walled" isaac.agent.auth-steps/provider-is-walled
  "Asserts the provider still has an active wall.")

(defthen "the provider {provider:string} is not walled" isaac.agent.auth-steps/provider-is-not-walled
  "Asserts the provider has no active wall.")

(defgiven #"chatgpt oauth token is expired with refresh \"([^\"]+)\"" isaac.agent.auth-steps/chatgpt-oauth-token-expired-with-refresh)

(defgiven "{provider} oauth token is valid for {seconds} seconds" isaac.agent.auth-steps/provider-oauth-token-valid-for
  "Persists an unexpired oauth token for the provider; no refresh is due.")

(defgiven #"oauth token refresh returns access token \"([^\"]+)\" expires in (\d+)" isaac.agent.auth-steps/oauth-token-refresh-returns)

(defgiven #"oauth token refresh returns access token \"([^\"]+)\" and refresh token \"([^\"]+)\" expires in (\d+)" isaac.agent.auth-steps/oauth-token-refresh-rotates)

(defgiven "oauth token refresh fails" isaac.agent.auth-steps/oauth-token-refresh-fails)

(defgiven "oauth token refresh returns a provider wall after {int} seconds" isaac.agent.auth-steps/oauth-token-refresh-returns-provider-wall)

(defwhen "chatgpt oauth access is resolved" isaac.agent.auth-steps/chatgpt-oauth-access-resolved)

(defwhen "two concurrent chatgpt oauth refreshers resolve access" isaac.agent.auth-steps/two-concurrent-chatgpt-oauth-refreshers-resolve-access)

(defthen "chatgpt oauth tokens have a future expiry" isaac.agent.auth-steps/chatgpt-oauth-tokens-have-future-expiry)

(defthen #"persisted chatgpt oauth access is \"([^\"]+)\"" isaac.agent.auth-steps/persisted-chatgpt-oauth-access-is)

(defthen #"persisted chatgpt oauth refresh is \"([^\"]+)\"" isaac.agent.auth-steps/persisted-chatgpt-oauth-refresh-is)

(defthen "chatgpt oauth access is unavailable" isaac.agent.auth-steps/chatgpt-oauth-access-unavailable)

(defthen "chatgpt oauth access is deferred as a provider wall after {int} seconds" isaac.agent.auth-steps/chatgpt-oauth-access-is-provider-wall)

(defthen "chatgpt oauth access is deferred using the default provider-wall delay" isaac.agent.auth-steps/chatgpt-oauth-refresh-defaults-to-provider-wall-delay)

(defthen "both chatgpt oauth refreshers observe access {string} and refresh {string}" isaac.agent.auth-steps/both-chatgpt-oauth-refreshers-observe)

(defthen #"the oauth access error mentions \"(.+)\"" isaac.agent.auth-steps/oauth-access-error-mentions)

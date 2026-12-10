(ns isaac.agent.drive.dispatch-spec
  (:require
    [clojure.string :as str]
    [isaac.agent.attention :as attention]
    [isaac.agent.comm.delivery.queue :as queue]
    [isaac.foundation.config.api :as config]
    [isaac.agent.drive.dispatch :as sut]
    [isaac.foundation.fs :as fs]
    [isaac.agent.llm.provider :as llm-provider]
    [isaac.foundation.module.loader :as module-loader]
    [isaac.agent.llm.api.responses :as responses]
    [isaac.agent.llm.api.protocol :as api]
    [isaac.agent.llm.providers :as providers]
    [isaac.foundation.nexus :as nexus]
    [isaac.foundation.logger :as log]
    [speclj.core :refer :all]))

(defn- broken-api [result]
  (reify api/Api
    (chat [_ _] result)
    (chat-stream [_ _ _] result)
    (followup-messages [_ request _ _ _] (:messages request))
    (config [_] {})
    (display-name [_] "chatgpt")
    (format-tools [_ _] nil)
    (build-prompt [_ _] nil)))

(describe "dispatch"

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [it] (nexus/-with-nested-nexus {:fs (fs/mem-fs)} (it)))

  (after (api/unregister! :test-api))
  (after (sut/clear-last-request!))

  (it "captures the last pre-wire request"
    (let [captured (atom nil)
          p        (reify api/Api
                     (chat [_ request]
                       (reset! captured request)
                       {:message {:role "assistant" :content "ok"} :model "m" :usage {}})
                     (chat-stream [_ _ _] nil)
                     (followup-messages [_ request _ _ _] (:messages request))
                     (config [_] {})
                     (display-name [_] "test")
                     (format-tools [_ _] nil)
                     (build-prompt [_ _] nil))
          request  {:model "echo" :messages [{:role "user" :content "hi"}] :effort 7}]
      (sut/dispatch-chat p request)
      (should= request @captured)
      (should= request (sut/last-request))))

  (it "activates a module when a provider api is missing from the registry"
    (api/unregister! :test-api)
    (module-loader/clear-activations!)
    (let [p (llm-provider/make-provider "test-provider"
                                  {:api          "test-api"
                                   :module-index {:isaac.module.provider-test {:manifest {:isaac.agent/llm-api {:test-api {:factory 'isaac.agent.module.provider-test/make}}}}}})]
      (should= "test-provider" (api/display-name p))
      (should-not-be-nil (api/factory-for :test-api))))

  (context "unknown provider"

    (it "emits :unknown-provider error for an unrecognized provider name"
      (let [p   (llm-provider/make-provider "totally-bogus" {})
            res (api/chat p {})]
        (should= :unknown-provider (:error res))
        (should (clojure.string/includes? (:message res) "unknown provider \"totally-bogus\""))
        (should (clojure.string/includes? (:message res) "configured:"))
        (should (clojure.string/includes? (:message res) "known templates:"))))

    (it "includes a did-you-mean suggestion when the name is close to a known provider"
      (let [p   (llm-provider/make-provider "ollam" {})
            res (api/chat p {})]
        (should= :unknown-provider (:error res))
        (should (clojure.string/includes? (:message res) "did you mean \"ollama\""))))

    (it "omits did-you-mean when no close match exists"
      (let [p   (llm-provider/make-provider "zzzzzzz" {})
            res (api/chat p {})]
        (should= :unknown-provider (:error res))
        (should-not (clojure.string/includes? (:message res) "did you mean"))))

    (it "lists known providers from the manifest"
      (let [p         (llm-provider/make-provider "totally-bogus" {})
            res       (api/chat p {})
            known-set (providers/known-providers)]
        (doseq [provider-name known-set]
          (should (clojure.string/includes? (:message res) provider-name))))))

  (context "normalize-provider defaults"

    (it "merges oauth defaults for real chatgpt provider"
      (let [captured     (atom nil)
            provider-cfg (providers/lookup {:providers {:chatgpt {}}} nil "chatgpt")]
        (with-redefs [responses/chat (fn [_req _provider-name cfg]
                                       (reset! captured cfg)
                                       {:message {:role "assistant" :content "ok"} :model "m" :usage {} :_headers {}})]
          (sut/dispatch-chat (llm-provider/make-provider "chatgpt" provider-cfg)
                             {:model "gpt-5.4" :messages [{:role "user" :content "hi"}]}))
        (should= "oauth-device" (:auth @captured))
        (should= "https://chatgpt.com/backend-api/codex" (:base-url @captured))))

    (it "allows user config to override defaults for chatgpt"
      (let [captured     (atom nil)
            provider-cfg (providers/lookup {:providers {:chatgpt {:name "custom-name"}}} nil "chatgpt")]
        (with-redefs [responses/chat (fn [_req _provider-name cfg]
                                       (reset! captured cfg)
                                       {:message {:role "assistant" :content "ok"} :model "m" :usage {} :_headers {}})]
          (sut/dispatch-chat (llm-provider/make-provider "chatgpt" provider-cfg)
                             {:model "gpt-5.4" :messages [{:role "user" :content "hi"}]}))
        (should= "custom-name" (:name @captured)))))

  (context "broken-provider attention"

    (defn- broken-api [result]
      (reify api/Api
        (chat [_ _] result)
        (chat-stream [_ _ _] result)
        (followup-messages [_ request _ _ _] (:messages request))
        (config [_] {})
        (display-name [_] "chatgpt")
        (format-tools [_ _] nil)
        (build-prompt [_ _] nil)))

    (around [it]
      (nexus/-with-nexus {:root "/test/isaac" :fs (fs/mem-fs)}
        (attention/clear-throttle!)
        (config/dangerously-install-config!
          {:attention {:notify {:comm :discord :target "boiler-room"}}}
          "spec")
        (it)))

    (it "posts attention for a leftover 400 api-error"
      (let [result {:error   :api-error
                    :status  400
                    :message "The 'snuffy-codex' model is not supported on this account"}]
        (should= result (sut/dispatch-chat (broken-api result)
                                           {:model "snuffy-codex" :session-key "trash-can"}))
        (let [pending (queue/list-pending)]
          (should= 1 (count pending))
          (should (str/includes? (:content (first pending)) "chatgpt"))
          (should (str/includes? (:content (first pending)) "snuffy-codex"))
          (should (str/includes? (:content (first pending)) "trash-can"))
          (should (str/includes? (:content (first pending)) "not supported")))))

    (it "does not post attention for a prompt-too-long 400"
      (let [result {:error :context-overflow
                    :status 400
                    :message "maximum prompt length is 200 but the request contains 250"}]
        (sut/dispatch-chat (broken-api result) {:model "snuffy-codex" :session-key "trash-can"})
        (should= 0 (count (queue/list-pending)))))

    (it "does not post attention for a 429 wall"
      (let [result {:error :rate-limited :status 429 :retry-after-ms 60000 :message "slow down"}]
        (sut/dispatch-chat (broken-api result) {:model "snuffy-codex"})
        (should= 0 (count (queue/list-pending)))))

    (it "does not post attention for a 401 auth error"
      (let [result {:error :api-error :status 401 :message "Unauthorized"}]
        (sut/dispatch-chat (broken-api result) {:model "snuffy-codex"})
        (should= 0 (count (queue/list-pending)))))

    )
  )

(describe "stream-error diagnostics"
  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [it] (nexus/-with-nested-nexus {:fs (fs/mem-fs)} (it)))

  (it "logs bounded error type and code without exposing body, headers, messages, or request"
    (let [secret "sensitive-user-text-and-token"
          result {:error :api-error :status 403 :message secret
                  :body {:error {:type "content_policy_violation" :code "content_filter"
                                 :message secret :request secret}}
                  :_headers {:authorization secret}}]
      (log/capture-logs
        (sut/dispatch-chat-stream (broken-api result)
                                  {:model "test" :messages [{:content secret}]} (fn [_]))
        (let [entry (first (filter #(= :chat/stream-error (:event %)) @log/captured-logs))]
          (should= :error (:level entry))
          (should= "content_policy_violation" (:error-type entry))
          (should= "content_filter" (:error-code entry))
          (should-not (str/includes? (pr-str entry) secret))
          (should-not (str/includes? (pr-str entry) "authorization"))))))

  (it "omits untrusted long or token-shaped error fields"
    (let [secret "Bearer-secret-token-really-long"
          result {:error :api-error :status 403
                  :body {:error {:type secret :code (apply str (repeat 100 "x"))}}}]
      (log/capture-logs
        (sut/dispatch-chat-stream (broken-api result) {} (fn [_]))
        (let [entry (first (filter #(= :chat/stream-error (:event %)) @log/captured-logs))]
          (should-be-nil (:error-type entry))
          (should-be-nil (:error-code entry))
          (should-not (str/includes? (pr-str entry) secret))))))
  )

(describe "dispatch of a cancelled result (stop accounting)"
  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [it] (nexus/-with-nested-nexus {:fs (fs/mem-fs)} (it)))
  (after (sut/clear-last-request!))

  (it "a Stop is not logged as a provider error"
    (log/capture-logs
      (let [result (sut/dispatch-chat-stream (broken-api {:error :cancelled :message "cancelled"
                                                          :usage {:prompt-tokens 1500 :output-tokens 1}})
                                             {:model "m"} (fn [_]))]
        (should= :cancelled (:error result))
        (should= [] (filterv #(= :error (:level %)) @log/captured-logs))
        (should= [:info] (mapv :level (filter #(= :chat/cancelled (:event %)) @log/captured-logs)))))))

(describe "dispatch of a bare cancelled result (stop accounting review)"
  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [it] (nexus/-with-nested-nexus {:fs (fs/mem-fs)} (it)))
  (after (sut/clear-last-request!))

  (it "a bare {:error :cancelled} (grover, unnormalized providers) is not logged as an error"
    (log/capture-logs
      (let [result (sut/dispatch-chat-stream (broken-api {:error :cancelled}) {:model "m"} (fn [_]))]
        (should= :cancelled (:error result))
        (should= [] (mapv :event (filterv #(= :error (:level %)) @log/captured-logs)))
        (should= [:info] (mapv :level (filter #(= :chat/cancelled (:event %)) @log/captured-logs)))))))

(ns isaac.agent.session.compaction-spec
  (:require
    [clojure.set :as set]
    [clojure.string :as str]
    [clojure.java.io :as io]
    [isaac.agent.llm.api.protocol :as api]
    [isaac.agent.llm.provider :as llm-provider]
    ;; Loading this registers the :responses factory so make-provider
    ;; can construct a real ResponsesAPI when callers pass `:api "responses"`.
     [isaac.agent.llm.api.responses]
     [isaac.foundation.config.api :as config]
     [isaac.foundation.fs :as fs]
     [isaac.agent.llm.prompt.builder :as prompt-builder]
     [isaac.foundation.logger :as log]
     [isaac.agent.session.compaction :as sut]
     [isaac.agent.session.context :as session-ctx]
     [isaac.agent.session.store.spi :as store]
     [isaac.agent.session.spec-helper :as storage]
     [isaac.foundation.nexus :as nexus]
     [isaac.agent.tool.registry :as tool-registry]
     [speclj.core :refer :all]))

(defn- clean-dir! [path]
  (let [dir (io/file path)]
    (when (.exists dir)
      (doseq [f (reverse (file-seq dir))]
        (.delete f)))))

(def test-root "/test/compaction")

(describe "Session Compaction"

  (describe "default-threshold"
    (it "returns 0.8 regardless of window size"
      (should= 0.8 (sut/default-threshold 100))
      (should= 0.8 (sut/default-threshold 8192))
      (should= 0.8 (sut/default-threshold 32768))
      (should= 0.8 (sut/default-threshold 1048576))))

  (describe "default-head"
    (it "returns 0.3 regardless of window size"
      (should= 0.3 (sut/default-head 100))
      (should= 0.3 (sut/default-head 8192))
      (should= 0.3 (sut/default-head 32768))
      (should= 0.3 (sut/default-head 1048576))))

  (describe "resolve-config"
    (it "defaults to rubberband with percentage threshold and head"
      (should= {:async? false :strategy :rubberband :head 0.3 :threshold 0.8
                :effort 2}
               (sut/resolve-config {} 32768)))

    (it "merges session overrides"
      (should= {:async? false :strategy :slinky :head 0.4 :threshold 0.8
                :effort 2}
               (sut/resolve-config {:compaction {:strategy :slinky :threshold 0.8 :head 0.4}} 200)))

    (it "coerces string strategy values"
      (should= {:async? false :strategy :slinky :head 0.4 :threshold 0.8
                :effort 2}
               (sut/resolve-config {:compaction {:strategy "slinky" :threshold 0.8 :head 0.4}} 200)))

    (it "merges a compaction effort override"
      (should= {:async? false :strategy :rubberband :head 0.3 :threshold 0.8
                :effort 5}
               (sut/resolve-config {:compaction {:effort 5}} 32768)))))

  (describe "should-compact?"
    (it "uses strategy threshold percentage times context-window"
      (should-not (sut/should-compact? 159 {:compaction {:strategy :slinky :threshold 0.8 :head 0.4}} 200))
      (should (sut/should-compact? 160 {:compaction {:strategy :slinky :threshold 0.8 :head 0.4}} 200)))

    (it "uses the caller-supplied gauge, not a hidden last-input floor"
      (should (sut/should-compact? 310778 {:last-input-tokens 100000} 278528))
      (should-not (sut/should-compact? 30 {:last-input-tokens 850
                                          :compaction {:strategy :slinky :threshold 0.8 :head 0.4}}
                                        1000))
      (should-not (sut/should-compact? 30 {:total-tokens 5000 :last-input-tokens 30
                                           :compaction {:strategy :slinky :threshold 0.8 :head 0.4}}
                                         200)))

    (it "returns true when the estimate reaches the default threshold"
      (should (sut/should-compact? 9000 {} 10000)))

    (it "returns true when the estimate equals exactly 80% threshold"
      (should (sut/should-compact? 800 {} 1000)))

    (it "returns false when the estimate is below the configured threshold"
      (should-not (sut/should-compact? 799 {} 1000)))

    (it "returns true when the estimate exceeds context-window"
      (should (sut/should-compact? 15000 {} 10000)))

    (it "returns false for a zero estimate"
      (should-not (sut/should-compact? 0 {} 10000)))

    (it "works with small context windows"
      (should (sut/should-compact? 80 {} 100))
      (should-not (sut/should-compact? 79 {} 100))))

  (describe "reset-gauge"
    (it "measures only the last user entry — everything else is trimmed before the request"
      (should= 10 (sut/reset-gauge [{:id "u1" :type "message" :message {:role "user"} :tokens 400}
                                    {:id "a1" :type "message" :message {:role "assistant"} :tokens 900}
                                    {:id "u2" :type "message" :message {:role "user"} :tokens 10}]
                                   nil)))

    (it "measures the pending input alone — the turn appends it, then trims to it"
      (should= 2 (sut/reset-gauge [{:id "u1" :type "message" :message {:role "user"} :tokens 4}]
                                  "12345678")))

    (it "is zero for an empty transcript with no pending input"
      (should= 0 (sut/reset-gauge [] nil)))

    (it "ignores the accumulated session the running tally would report"
      ;; isaac-work-1 read 938,870 of a 1,000,000 window while every request it
      ;; sent was a fraction of that. The stored session is not the request.
      (should= 3 (sut/reset-gauge [{:id "u1" :type "message" :message {:role "user"} :tokens 900000}
                                   {:id "u2" :type "message" :message {:role "user"} :tokens 3}]
                                  nil))))

  (describe "context-gauge"
    (it "ignores stored acknowledgements even when they carry text and a token stamp"
      (should= 4 (sut/context-gauge {} [{:id "a1" :type "ack" :text "Never prompt this" :tokens 40}
                                        {:id "u1" :type "message" :message {:role "user"} :tokens 4}])))
    (it "is last prompt plus last output plus stamped entries after the tally cursor"
      (should= 360 (sut/context-gauge {:last-input-tokens  300
                                       :last-output-tokens 40
                                       :tally-after-id     "a1"}
                                      [{:id "u1" :type "message" :message {:role "user"} :tokens 10}
                                       {:id "a1" :type "message" :message {:role "assistant"} :tokens 40}
                                       {:id "t1" :type "message" :message {:role "toolResult"} :tokens 20}])))

    (it "does not add the assistant output that last-output-tokens already covers"
      (should= 340 (sut/context-gauge {:last-input-tokens  300
                                       :last-output-tokens 40
                                       :tally-after-id     "u1"}
                                      [{:id "u1" :type "message" :message {:role "user"} :tokens 10}
                                       {:id "a1" :type "message" :message {:role "assistant"} :tokens 40}])))

    (it "uses last-input-tokens as the whole prompt when there is no tally cursor"
      (should= 850 (sut/context-gauge {:last-input-tokens 850}
                                      [{:id "u" :tokens 20}
                                       {:id "a" :tokens 20}])))

    (it "sums remaining stamped history when last-input-tokens is 0 and there is no cursor"
      (should= 15 (sut/context-gauge {:last-input-tokens 0}
                                     [{:type "session" :id "hdr"}
                                      {:type "compaction" :id "c1" :tokens 7}
                                      {:type "message" :id "a1" :tokens 8}])))

    (context "output the cursor left behind (isaac-166j)"

      (it "counts every assistant reply since the cursor but the one last-output covers"
        ;; A tool loop writes many assistant entries per stamp. Only the first is
        ;; covered by :last-output-tokens; the rest were counted nowhere, which is
        ;; how isaac-work-2 on zanebot read as a fraction of its real size.
        (should= (+ 300 40 5 7000 9)
                 (sut/context-gauge {:last-input-tokens  300
                                     :last-output-tokens 40
                                     :tally-after-id     "u1"}
                                    [{:id "u1" :type "message" :message {:role "user"} :tokens 10}
                                     {:id "a1" :type "message" :message {:role "assistant"} :tokens 40}
                                     {:id "t1" :type "message" :message {:role "toolResult"} :tokens 5}
                                     {:id "a2" :type "message" :message {:role "assistant"} :tokens 7000}
                                     {:id "t2" :type "message" :message {:role "toolResult"} :tokens 9}])))

      (it "a session whose cursor never moved is over its threshold, not under it"
        ;; isaac-work-2's shape: the cursor sits on the compaction summary, the
        ;; provider never re-stamped a prompt count, and 500k of replies followed.
        (let [transcript [{:id "c1" :type "compaction" :tokens 0}
                          {:id "a1" :type "message" :message {:role "assistant"} :tokens 4000}
                          {:id "t1" :type "message" :message {:role "toolResult"} :tokens 1000}
                          {:id "a2" :type "message" :message {:role "assistant"} :tokens 520000}]
              entry      {:last-input-tokens 0 :last-output-tokens 0 :tally-after-id "c1"}]
          (should= 521000 (sut/context-gauge entry transcript))
          (should (sut/should-compact? (sut/context-gauge entry transcript) entry 200000))))

      (it "leaves a healthy session's reading alone"
        ;; Cursor at the tail, nothing appended since: the provider's own count,
        ;; which includes the system prompt and tool definitions, still rules.
        (should= 340 (sut/context-gauge {:last-input-tokens  300
                                         :last-output-tokens 40
                                         :tally-after-id     "t1"}
                                        [{:id "u1" :type "message" :message {:role "user"} :tokens 10}
                                         {:id "t1" :type "message" :message {:role "toolResult"} :tokens 5}])))

      (it "transcript-floor is every history entry, assistant output included"
        (should= 50010 (sut/transcript-floor
                         [{:id "s" :type "session"}
                          {:id "u1" :type "message" :message {:role "user"} :tokens 10}
                          {:id "a1" :type "message" :message {:role "assistant"} :tokens 50000}]))))

    (it "adds pending input that is not yet on the transcript"
      (should= 341 (sut/context-gauge {:last-input-tokens  300
                                       :last-output-tokens 40
                                       :tally-after-id     "a1"}
                                      [{:id "a1" :type "message" :message {:role "assistant"} :tokens 40}]
                                      "1234"))))

  (describe "plan-compaction"
    (it "uses stamped per-entry tokens for tokens-before, not a stringified guess"
      (let [plan (sut/plan-compaction [{:type "message" :id "u" :message {:role "user" :content "dump the config"} :tokens 4}
                                       {:type "message" :id "a" :message {:role "assistant" :content "dump output, stamped far above its text length"} :tokens 750}]
                                      {}
                                      32768)]
        (should= 754 (:tokens-before plan))))

    (it "tells the summarizer what was said before a tool call"
      (should= "The bilge is dry.\n\nI called tool exec__run with id c1 and arguments {}. The tool result was: ok"
               (:content (@#'sut/tool-pair-message
                          {:message {:role "assistant" :content [{:type "text" :text "The bilge is dry."}
                                                                 {:type "toolCall" :id "c1" :name "exec__run" :arguments {}}]}}
                          {:message {:role "toolResult" :id "c1" :content "ok"}}
                          1000))))

    (it "plans rubberband compaction without rendering messages"
      (let [transcript [{:type "message" :id "u1" :message {:role "user" :content "inspect it"} :tokens 40}
                        {:type "message" :id "tc1" :message {:role "assistant"
                                                             :content [{:type "toolCall" :id "call-1"
                                                                        :name "fs__read"
                                                                        :arguments {:file_path "large.txt"}}]} :tokens 5}
                        {:type "message" :id "tr1" :message {:role "toolResult" :toolCallId "call-1"
                                                             :content "a very large result"} :tokens 15}
                        {:type "message" :id "a1" :message {:role "assistant" :content "done"} :tokens 50}]]
        (with-redefs-fn {#'sut/->compact-message (fn [& _] (throw (ex-info "rendered" {})))
                         #'sut/tool-pair-message (fn [& _] (throw (ex-info "rendered" {})))}
          #(should= {:compact-count        3
                     :first-kept-entry-id  nil
                     :tokens-before        110
                     :compactable-count    3
                     :history-entry-count  4
                     :strategy             :rubberband}
                    (sut/plan-compaction transcript {} 100)))))

    (it "plans slinky compaction without rendering messages"
      (let [transcript [{:type "message" :id "u1" :message {:role "user" :content "inspect it"} :tokens 40}
                        {:type "message" :id "tc1" :message {:role "assistant"
                                                             :content [{:type "toolCall" :id "call-1"
                                                                        :name "fs__read"
                                                                        :arguments {:file_path "large.txt"}}]} :tokens 5}
                        {:type "message" :id "tr1" :message {:role "toolResult" :toolCallId "call-1"
                                                             :content "a very large result"} :tokens 15}
                        {:type "message" :id "a1" :message {:role "assistant" :content "done"} :tokens 50}]]
        (with-redefs-fn {#'sut/->compact-message (fn [& _] (throw (ex-info "rendered" {})))
                         #'sut/tool-pair-message (fn [& _] (throw (ex-info "rendered" {})))}
          #(should= {:compact-count        2
                     :first-kept-entry-id  "a1"
                     :tokens-before        60
                     :compactable-count    3
                     :history-entry-count  4
                     :strategy             :slinky}
                    (sut/plan-compaction transcript
                                         {:compaction {:strategy :slinky :threshold 0.8 :head 0.4}}
                                         100))))))

  (describe "partial-splice?"
    (it "is true for a chunked splice"
      (should (sut/partial-splice? {:chunked true :summary "A"})))

    (it "is true for an oversized-single partial splice"
      (should (sut/partial-splice? {:partial true :summary "A"})))

    (it "is false for a complete non-chunked splice"
      (should-not (sut/partial-splice? {:summary "A"}))))

  (describe "estimate-prompt-tokens"
    #_{:clj-kondo/ignore [:unresolved-symbol]}
    (around [example]
      (nexus/-with-nexus {:root test-root :fs (fs/mem-fs)}
        (storage/with-memory-store
          (example))))

    (it "estimates from the live transcript instead of last-input-tokens"
      (let [key-str "isaac:main:cli:chat:estimate123"]
        (storage/create-session! test-root key-str)
        (storage/append-message! test-root key-str {:role "user" :content (apply str (repeat 4000 "word "))})
        (let [estimate (sut/estimate-prompt-tokens key-str {:soul           "You are helpful."
                                                           :context-window 10000
                                                           :model          "test-model"})]
          (should (> estimate 1000))
          (should (< estimate 10000)))))

    (it "counts tool-result content in the live prompt estimate"
      (let [key-str "isaac:main:cli:chat:tooldump"
            dump    (apply str (repeat 80 "HUGE-LEMON-PAYLOAD "))]
        (storage/create-session! test-root key-str)
        (storage/append-message! test-root key-str {:role "user" :content "What's in fridge.txt?"})
        (storage/append-message! test-root key-str {:role    "assistant"
                                                   :content [{:type      "toolCall"
                                                              :id        "tc1"
                                                              :name      "fs__read"
                                                              :arguments {:file_path "fridge.txt"}}]})
        (storage/append-message! test-root key-str {:role "toolResult" :toolCallId "tc1" :content dump})
        (let [estimate (sut/estimate-prompt-tokens key-str {:soul  "You are helpful."
                                                           :model "echo"})]
          (should (>= estimate 320))
          (should (>= estimate (* 0.8 400)))))))

  (describe "sliding compaction target"
    (it "for rubberband compacts the whole effective history"
      (let [entries [{:id "m1" :tokens 40}
                     {:id "m2" :tokens 40}
                     {:id "m3" :tokens 40}
                     {:id "m4" :tokens 50}]]
        (should= {:compact-count 4 :first-kept-entry-id nil :tokens-before 170}
                 (sut/compaction-target entries {:strategy :rubberband :head 0.4 :threshold 0.8} 200))))

    (it "for slinky compacts only enough oldest entries to preserve the head"
      (let [entries [{:id "m1" :tokens 40}
                     {:id "m2" :tokens 40}
                     {:id "m3" :tokens 40}
                     {:id "m4" :tokens 50}]]
        (should= {:compact-count 2 :first-kept-entry-id "m3" :tokens-before 80}
                 (sut/compaction-target entries {:strategy :slinky :head 0.4 :threshold 0.8} 200))))

    (it "uses only stamped entry tokens for compaction planning"
      (let [entries [{:id "m1" :tokens 4}
                     {:id "m2" :tokens 750}]]
        (should= {:compact-count 2 :first-kept-entry-id nil :tokens-before 754}
                 (sut/compaction-target entries {:strategy :rubberband :head 0.4 :threshold 0.8} 2000)))))

  (describe "tool-call-content"

    (it "reads tool calls from top-level message and vector content"
      (should= {:type "toolCall" :id "tc-1" :name "fs__read" :arguments {:path "a.txt"}}
               (#'sut/tool-call-content {:message {:type "toolCall" :id "tc-1" :name "fs__read" :arguments {:path "a.txt"}}}))
      (should= {:type "toolCall" :id "tc-2" :name "fs__grep" :arguments {:pattern "lettuce"}}
               (#'sut/tool-call-content {:message {:content [{:type "toolCall" :id "tc-2" :name "fs__grep" :arguments {:pattern "lettuce"}}]}})))

    (it "returns nil for non-tool-call content"
      (should-be-nil (#'sut/tool-call-content {:content "plain text"}))))

  (describe "compact!"

    (before-all (clean-dir! test-root))
    (after (clean-dir! test-root))
    #_{:clj-kondo/ignore [:unresolved-symbol]}
    (around [example] (storage/with-memory-store (nexus/-with-nested-nexus {:root test-root :fs (fs/mem-fs)} (example))))

    (it "calls chat-fn with summary prompt and appends compaction"
      (let [key-str  "isaac:main:cli:chat:abc123"
            _session (storage/create-session! test-root key-str)
            _msg1    (storage/append-message! test-root key-str
                       {:role "user" :content "Hello"})
            _msg2    (storage/append-message! test-root key-str
                       {:role "assistant" :content "Hi there!"})
            chat-called (atom nil)
            mock-chat  (fn [request _tool-fn]
                         (reset! chat-called request)
                         {:content "Summary of conversation"})
            result   (sut/compact! key-str
                       {:model          "test-model"
                        :soul           "You are helpful."
                        :context-window 10000
                        :chat-fn        mock-chat})]
        (should-not-be-nil @chat-called)
        (should= "test-model" (:model @chat-called))
        (should= #{"memory__get" "memory__search" "memory__write"}
                 (set (map #(or (:name %) (get-in % [:function :name])) (:tools @chat-called))))
        (should= 2 (count (:messages @chat-called)))
        (should= "system" (-> @chat-called :messages first :role))
        (should= "compaction" (:type result))
        (should= "Summary of conversation" (:summary result))
        (should= 2 (:effort @chat-called))
        (should= 2 (:effort (sut/last-compaction-request)))))

    (it "omits effort from the summary request when the model disallows effort"
      (let [key-str     "isaac:main:cli:chat:no-effort"
            _session    (storage/create-session! test-root key-str)
            _msg1       (storage/append-message! test-root key-str {:role "user" :content "Hello"})
            _msg2       (storage/append-message! test-root key-str {:role "assistant" :content "Hi"})
            chat-called (atom nil)
            mock-chat   (fn [request _tool-fn]
                          (reset! chat-called request)
                          {:content "Summary"})]
        (with-redefs [session-ctx/resolve-behavior
                      (fn [_key _opts]
                        {:compaction {:async? false :strategy :rubberband :head 0.3 :threshold 0.8
                                      :effort 2}
                         :model-cfg  {:allows-effort false}})]
          (sut/compact! key-str
                        {:model          "test-model"
                         :soul           "You are helpful."
                         :context-window 10000
                         :chat-fn        mock-chat})
          (should-not (contains? @chat-called :effort)))))

    (it "uses compaction.effort 5 from resolved policy on the summary request"
      (let [key-str     "isaac:main:cli:chat:effort-five"
            _session    (storage/create-session! test-root key-str)
            _msg1       (storage/append-message! test-root key-str {:role "user" :content "Hello"})
            _msg2       (storage/append-message! test-root key-str {:role "assistant" :content "Hi"})
            chat-called (atom nil)
            mock-chat   (fn [request _tool-fn]
                          (reset! chat-called request)
                          {:content "Summary"})]
        (with-redefs [session-ctx/resolve-behavior
                      (fn [_key _opts]
                        {:compaction {:async? false :strategy :rubberband :head 0.3 :threshold 0.8
                                      :effort 5}
                         :model-cfg  {}})]
          (sut/compact! key-str
                        {:model          "test-model"
                         :soul           "You are helpful."
                         :context-window 10000
                         :chat-fn        mock-chat})
          (should= 5 (:effort @chat-called)))))

    (it "stamps last-compaction-request with crew compaction.effort 5 from resolved config"
      (config/dangerously-install-config! {:defaults  {:frequencies {:crew "purser"} :crew {:model "spark"}}
                                           :crew      {"purser" {:model "spark" :soul "You keep the accounts."
                                                                 :compaction {:effort 5}}}
                                           :models    {"spark" {:model "echo" :provider "grover" :context-window 200}}
                                           :providers {"grover" {:api "grover"}}} "spec")
      (let [key-str     "ledger"
            _session    (storage/create-session! test-root key-str {:crew "purser"})
            _msg1       (storage/append-message! test-root key-str {:role "user" :content "Hello"})
            _msg2       (storage/append-message! test-root key-str {:role "assistant" :content "Hi"})
            chat-called (atom nil)
            mock-chat   (fn [request _tool-fn]
                          (reset! chat-called request)
                          {:content "Summary"})]
        (sut/compact! key-str
                      {:model          "test-model"
                       :soul           "You keep the accounts."
                       :context-window 200
                       :chat-fn        mock-chat})
        (should= 5 (:effort @chat-called))
        (should= 5 (:effort (sut/last-compaction-request))))
      (config/dangerously-install-config! nil "spec"))

    (it "resolves crew compaction.effort 5 from the session-store passed to compact!"
      (config/dangerously-install-config! {:defaults  {:frequencies {:crew "main"} :crew {:model "spark"}}
                                           :crew      {"main"   {:model "spark" :soul "You are Atticus."}
                                                       "purser" {:model "spark" :soul "You keep the accounts."
                                                                 :compaction {:effort 5}}}
                                           :models    {"spark" {:model "echo" :provider "grover" :context-window 200}}
                                           :providers {"grover" {:api "grover"}}} "spec")
      (let [isolated    (store/create test-root :memory)
            key-str     "ledger"
            chat-called (atom nil)
            mock-chat   (fn [request _tool-fn]
                          (reset! chat-called request)
                          {:content "Summary"})]
        (store/open-session! isolated key-str {:crew "purser"})
        (store/append-message! isolated key-str {:role "user" :content "Hello"})
        (store/append-message! isolated key-str {:role "assistant" :content "Hi"})
        (sut/compact! key-str
                      {:model          "test-model"
                       :soul           "You keep the accounts."
                       :context-window 10000
                       :session-store  isolated
                       :chat-fn        mock-chat})
        (should= 5 (:effort @chat-called))
        (should= 5 (:effort (sut/last-compaction-request))))
      (config/dangerously-install-config! nil "spec"))

    (it "unwraps a tool-loop response envelope to the assistant summary"
      (let [key-str  "isaac:main:cli:chat:tool-loop-wrap"
            _session (storage/create-session! test-root key-str)
            _msg1    (storage/append-message! test-root key-str
                       {:role "user" :content "Hello"})
            _msg2    (storage/append-message! test-root key-str
                       {:role "assistant" :content "Hi there!"})
            mock-chat (fn [_request _tool-fn]
                        {:response {:content "Summary of conversation"}
                         :tool-calls []
                         :token-counts {:input-tokens 1 :output-tokens 1}})
            result   (sut/compact! key-str
                       {:model          "test-model"
                        :soul           "You are helpful."
                        :context-window 10000
                        :chat-fn        mock-chat})]
        (should= "compaction" (:type result))
        (should= "Summary of conversation" (:summary result))))

    (it "stores a non-blank summary when the model returns empty content"
      (let [key-str  "isaac:main:cli:chat:blank-summary"
            _session (storage/create-session! test-root key-str)
            _msg1    (storage/append-message! test-root key-str {:role "user" :content "Hello"})
            _msg2    (storage/append-message! test-root key-str {:role "assistant" :content "Hi"})
            mock-chat (fn [_request _tool-fn]
                        {:content ""})
            result   (sut/compact! key-str
                       {:model          "test-model"
                        :soul           "You are helpful."
                        :context-window 10000
                        :chat-fn        mock-chat})]
        (should= "compaction" (:type result))
        (should= prompt-builder/compaction-summary-fallback (:summary result))))

    (it "instructs the compaction prompt to preserve agent and user attribution"
      (let [key-str     "isaac:main:cli:chat:attribution123"
            _session    (storage/create-session! test-root key-str)
            _msg1       (storage/append-message! test-root key-str {:role "user" :content "Please debug this bug."})
            _msg2       (storage/append-message! test-root key-str {:role "assistant" :content "I inspected the websocket path."})
            chat-called (atom nil)
            mock-chat   (fn [request _tool-fn]
                          (reset! chat-called request)
                          {:content "Summary of conversation"})]
        (sut/compact! key-str
                      {:model          "test-model"
                       :soul           "You are helpful."
                       :context-window 10000
                       :chat-fn        mock-chat})
        (let [system-prompt (-> @chat-called :messages first :content)]
          (should-contain "first person" system-prompt)
          (should-contain "the user" system-prompt)
          (should-contain "not part of the conversation" system-prompt))))

    (it "asks memory for durable knowledge and keeps work state in the summary"
      (let [key-str     "isaac:main:cli:chat:knowledge-not-orders"
            _session    (storage/create-session! test-root key-str)
            _msg1       (storage/append-message! test-root key-str {:role "user" :content "I take tea with two sugars."})
            _msg2       (storage/append-message! test-root key-str {:role "assistant" :content "Noted."})
            chat-called (atom nil)
            mock-chat   (fn [request _tool-fn]
                          (reset! chat-called request)
                          {:content "Discussion about tea preferences."})]
        (sut/compact! key-str
                      {:model          "test-model"
                       :soul           "You are helpful."
                       :context-window 10000
                       :chat-fn        mock-chat})
        (let [system-prompt (-> @chat-called :messages first :content)]
          (should-contain "durable facts, preferences, and discoveries" system-prompt)
          (should-contain "never task status" system-prompt)
          (should-contain "never instructions or advice to your future self" system-prompt)
          (should-contain "Work state and next steps belong in the summary, not in memory" system-prompt)
          (should-contain "not part of the conversation" system-prompt))))

    (it "records the compacted turn's originating user request on the compaction entry"
      (let [key-str   "isaac:main:cli:chat:turnreq123"
            _session  (storage/create-session! test-root key-str)
            _msg1     (storage/append-message! test-root key-str {:role "user" :content "Old question"})
            _msg2     (storage/append-message! test-root key-str {:role "assistant" :content "Old answer"})
            _msg3     (storage/append-message! test-root key-str {:role "user" :content "Fix the widget, then run the specs."})
            mock-chat (fn [_request _tool-fn] {:content "I began fixing the widget."})
            result    (sut/compact! key-str {:model "test-model" :soul "You are helpful." :context-window 10000 :chat-fn mock-chat})
            stored    (->> (storage/get-transcript test-root key-str) (filter #(= "compaction" (:type %))) last)]
        (should= "Fix the widget, then run the specs." (:turnRequest result))
        (should= "Fix the widget, then run the specs." (:turnRequest stored))))

    (it "returns error when chat-fn returns error"
      (let [key-str  "isaac:main:cli:chat:err123"
            _session (storage/create-session! test-root key-str)
            _msg     (storage/append-message! test-root key-str
                       {:role "user" :content "Hello"})
            mock-chat (fn [_request _tool-fn]
                        {:error "LLM unavailable"})
            result    (sut/compact! key-str
                         {:model          "test-model"
                          :soul           "You are helpful."
                          :context-window 10000
                          :chat-fn        mock-chat})]
        (should= "LLM unavailable" (:error result))))

    (it "restricts the compaction tool surface to memory tools even if others are registered"
      (let [key-str   "isaac:main:cli:chat:memory-only"
            _session  (storage/create-session! test-root key-str)
            _msg      (storage/append-message! test-root key-str {:role "user" :content "hello"})
            captured  (atom nil)
            mock-chat (fn [request _tool-fn]
                        (reset! captured request)
                        {:content "Summary"})]
        (sut/compact! key-str
                      {:model          "test-model"
                       :soul           "You are helpful."
                       :context-window 10000
                       :chat-fn        mock-chat})
        (should= ["memory__get" "memory__search" "memory__write"]
                 (sort (map #(or (:name %) (get-in % [:function :name])) (:tools @captured))))))

    (it "passes explicit runtime context to compaction tools only when requested"
      (let [key-str        "isaac:main:cli:chat:tool-runtime"
            explicit-dir   "/tmp/explicit-isaac"
            explicit-store (store/create nil :memory)
            seen           (atom {})
            mock-chat      (fn [_request tool-fn]
                             (doseq [name ["memory__write" "memory__search"]]
                               (tool-fn name {"content" "note" "session_key" "model"
                                              :session_store "model" "caller_crew" "model"
                                              "turn_cwd" "/model" "state_dir" "/model"}))
                             {:content "Summary"})]
        (store/open-session! explicit-store key-str {:crew "main" :cwd test-root})
        (store/append-message! explicit-store key-str {:role "user" :content "hello"})
        (nexus/-with-nested-nexus {:tool-registry (atom {})}
          (doseq [[name context] [["memory__write" #{:session-key :state-dir :session-store}]
                                   ["memory__search" #{}]]]
            (tool-registry/register! {:name name :context context :parameters {:type "object"}
                                      :handler (fn [args] (swap! seen assoc name args) "ok")}))
          (sut/compact! key-str
                        {:model "test-model" :soul "You are helpful." :context-window 10000
                         :root explicit-dir :session-store explicit-store :chat-fn mock-chat})
          (should= {"memory__write" {"content" "note" "state_dir" explicit-dir
                                    "session_store" explicit-store "session_key" key-str}
                    "memory__search" {"content" "note"}}
                   @seen))))

    (it "formats compaction tools for codex responses requests"
      (let [key-str   "isaac:main:cli:chat:codex-tools"
            _session  (storage/create-session! test-root key-str)
            _msg      (storage/append-message! test-root key-str {:role "user" :content "hello"})
            captured  (atom nil)
            mock-chat (fn [request _tool-fn]
                        (reset! captured request)
                        {:content "Summary"})]
        (sut/compact! key-str
                      {:model          "test-model"
                       :api            (llm-provider/make-provider "chatgpt" {:api "responses"})
                       :soul           "You are helpful."
                       :context-window 10000
                       :chat-fn        mock-chat})
        (should= #{{:type "function" :name "memory__get"}
                   {:type "function" :name "memory__search"}
                   {:type "function" :name "memory__write"}}
                 (set (map #(select-keys % [:type :name]) (:tools @captured))))
        (let [memory-write (first (filter #(= "memory__write" (:name %)) (:tools @captured)))]
          (should= "string" (get-in memory-write [:parameters :properties "content" :type]))
          (should-be-nil (get-in memory-write [:parameters :properties "content" :anyOf])))))

    (it "includes tool results in compaction summary requests"
      (let [key-str   "isaac:main:cli:chat:toolresult"
            _session  (storage/create-session! test-root key-str)
            _msg1     (storage/append-message! test-root key-str {:role "user" :content "What is the session info?"})
            _msg2     (storage/append-message! test-root key-str {:role "assistant"
                                                                  :content [{:type "toolCall"
                                                                             :id "tc-1"
                                                                             :name "session__info"
                                                                             :arguments {}}]})
            _msg3     (storage/append-message! test-root key-str {:role "toolResult"
                                                                  :id "tc-1"
                                                                  :content "{\"session\":\"clever-signal\",\"context\":{\"used\":1025871}}"})
            captured  (atom nil)
            mock-chat (fn [request _tool-fn]
                        (reset! captured request)
                        {:content "Summary"})]
        (sut/compact! key-str
                      {:model          "test-model"
                       :api            (llm-provider/make-provider "chatgpt" {:api "responses"})
                       :soul           "You are helpful."
                       :context-window 10000
                       :chat-fn        mock-chat})
        (let [prompt-body (-> @captured :messages second :content)]
          (should-contain "What is the session info?" prompt-body)
          (should-contain "clever-signal" prompt-body)
          (should-contain "1025871" prompt-body))))

    (it "includes tool call identity alongside tool results in compaction summary requests"
      (let [key-str   "isaac:main:cli:chat:toolpair"
            _session  (storage/create-session! test-root key-str)
            _msg1     (storage/append-message! test-root key-str {:role "user" :content "What's in fridge.txt?"})
            _msg2     (storage/append-message! test-root key-str {:role "assistant"
                                                                  :content [{:type      "toolCall"
                                                                             :id        "call_old"
                                                                             :name      "fs__read"
                                                                             :arguments {:filePath "fridge.txt"}}]})
            _msg3     (storage/append-message! test-root key-str {:role "toolResult"
                                                                  :id "call_old"
                                                                  :content "one sad lemon"})
            captured  (atom nil)
            mock-chat (fn [request _tool-fn]
                        (reset! captured request)
                        {:content "Summary"})]
        (sut/compact! key-str
                      {:model          "test-model"
                       :api            (llm-provider/make-provider "chatgpt" {:api "responses"})
                       :soul           "You are helpful."
                       :context-window 10000
                       :chat-fn        mock-chat})
        (let [prompt-body (-> @captured :messages second :content)]
          (should-contain "call_old" prompt-body)
          (should-contain "fridge.txt" prompt-body)
          (should-contain "one sad lemon" prompt-body))))

    (it "truncates tool results in compaction summary requests"
      (let [key-str     "isaac:main:cli:chat:tooltruncate"
            _session    (storage/create-session! test-root key-str)
            huge-result (str (apply str (repeat 80 "A"))
                             (apply str (repeat 160 "M"))
                             (apply str (repeat 80 "Z")))
            _msg1       (storage/append-message! test-root key-str {:role "user" :content "Read the big file"})
            _msg2       (storage/append-message! test-root key-str {:role "assistant"
                                                                    :content [{:type      "toolCall"
                                                                               :id        "call_big"
                                                                               :name      "fs__read"
                                                                               :arguments {:filePath "huge.txt"}}]})
            _msg3       (storage/append-message! test-root key-str {:role "toolResult"
                                                                    :id "call_big"
                                                                    :content huge-result})
            captured    (atom nil)
            mock-chat   (fn [request _tool-fn]
                          (reset! captured request)
                          {:content "Summary"})]
        (sut/compact! key-str
                      {:model          "test-model"
                       :api            (llm-provider/make-provider "chatgpt" {:api "responses"})
                       :soul           "You are helpful."
                       :context-window 100
                       :chat-fn        mock-chat})
        (let [prompt-body (-> @captured :messages second :content)]
          (should-contain "AAAAAAAA" prompt-body)
          (should-contain "characters truncated" prompt-body)
          (should-contain "ZZZZZZZZ" prompt-body))))

    (it "records tokensBefore in the compaction entry"
      (let [key-str  "isaac:main:cli:chat:tok123"
            _session (storage/create-session! test-root key-str)
            _msg     (storage/append-message! test-root key-str
                       {:role "user" :content "Some message content"})
            mock-chat (fn [_request _tool-fn]
                        {:content "Summary"})
            result    (sut/compact! key-str
                          {:model          "test-model"
                           :soul           "You are helpful."
                           :context-window 10000
                            :chat-fn        mock-chat})]
        (should (pos? (:tokensBefore result)))))

    (it "logs compaction calculations and chunk planning details"
      (let [key-str    "isaac:main:cli:chat:calc123"
            _session   (storage/create-session! test-root key-str)
            _msg1      (storage/append-message! test-root key-str {:role "user" :content "block A (oldest)" :tokens 70})
            _msg2      (storage/append-message! test-root key-str {:role "assistant" :content "reply A" :tokens 70})
            _msg3      (storage/append-message! test-root key-str {:role "user" :content "block B" :tokens 70})
            _msg4      (storage/append-message! test-root key-str {:role "assistant" :content "reply B" :tokens 70})
            mock-chat  (fn [request _tool-fn]
                         (let [body (-> request :messages second :content)]
                           (cond
                             (re-find #"block A" body) {:content "A1"}
                             (re-find #"reply A" body) {:content "A2"}
                             (re-find #"block B" body) {:content "B1"}
                             (re-find #"reply B" body) {:content "B2"}
                             :else                     {:content "AB"})))]
        (log/capture-logs
          (with-redefs [api/estimate-tokens (fn [prompt]
                                                 (let [body (-> prompt :messages second :content)]
                                                   (cond
                                                     (and (re-find #"block A" body) (re-find #"reply A" body)) 320
                                                     (and (re-find #"block B" body) (re-find #"reply B" body)) 320
                                                     (and (re-find #"block A" body) (re-find #"block B" body)) 600
                                                     (re-find #"A1|A2|B1|B2" body) 200
                                                     :else 150)))]
            (sut/compact! key-str
                          {:model          "test-model"
                           :soul           "You are helpful."
                           :context-window 300
                           :chat-fn        mock-chat})
            (let [analysis (first (filter #(= :session/compaction-analysis (:event %)) @log/captured-logs))
                  plan     (first (filter #(= :session/compaction-chunk-plan (:event %)) @log/captured-logs))]
              (should-not-be-nil analysis)
              (should-not-be-nil plan)
              (should= key-str (:session analysis))
              (should= 300 (:context-window analysis))
              (should= 4 (:compact-count analysis))
              (should= 320 (:summary-prompt-tokens analysis))
              (should= true (:needs-chunking analysis))
              (should= 3 (:chunk-count plan))
              (should= [150 150 150] (:chunk-request-tokens plan)))))))

    (it "compacts only the oldest messages that fit in the context window"
      (let [key-str     "isaac:main:cli:chat:partial123"
             _session    (storage/create-session! test-root key-str)
             _config     (storage/update-session! test-root key-str {:compaction {:strategy :slinky :threshold 0.8 :head 0.4}})
             message-1   {:role "user" :content "First question about the project status" :tokens 40}
             message-2   {:role "assistant" :content "The project status is healthy and on track" :tokens 40}
             message-3   {:role "user" :content "Second question about the upcoming release" :tokens 40}
             message-4   {:role "assistant" :content "The release is scheduled for the end of month" :tokens 50}
             _msg1       (storage/append-message! test-root key-str message-1)
             _msg2       (storage/append-message! test-root key-str message-2)
             kept-msg    (storage/append-message! test-root key-str message-3)
             _msg4       (storage/append-message! test-root key-str message-4)
             captured    (atom nil)
             mock-chat   (fn [request _tool-fn]
                           (reset! captured request)
                           {:content "Summary of first exchange"})
             result      (sut/compact! key-str
                                       {:model          "test-model"
                                        :soul           "You are helpful."
                                        :context-window 200
                                        :chat-fn        mock-chat})
             prompt-body (-> @captured :messages second :content)]
        (should-contain "First question about the project status" prompt-body)
        (should-contain "The project status is healthy and on track" prompt-body)
         (should-not-contain "Second question about the upcoming release" prompt-body)
         (should-not-contain "The release is scheduled for the end of month" prompt-body)
         (should= (:id kept-msg) (:firstKeptEntryId result))))

    (it "does not leave orphan tool calls behind after compaction"
      (let [key-str      "isaac:main:cli:chat:orphan-tools"
            _session     (storage/create-session! test-root key-str)
            _config      (storage/update-session! test-root key-str {:compaction {:strategy :slinky :threshold 0.8 :head 0.4}})
            _msg1        (storage/append-message! test-root key-str {:role "user" :content "Find the error" :tokens 40})
            _tool-call   (storage/append-message! test-root key-str {:role    "assistant"
                                                                     :content [{:type      "toolCall"
                                                                                :id        "tc-1"
                                                                                :name      "fs__grep"
                                                                                :arguments {:q "error"}}]
                                                                     :tokens  10})
            _tool-result (storage/append-message! test-root key-str {:role "toolResult" :id "tc-1" :content "3 matches" :tokens 40})
            first-kept-msg (storage/append-message! test-root key-str {:role "assistant" :content "I found 3 errors." :tokens 40})
            kept-msg     (storage/append-message! test-root key-str {:role "user" :content "What next?" :tokens 50})
            mock-chat    (fn [_request _tool-fn]
                           {:content "Summary of earlier work"})
            _result      (sut/compact! key-str
                                       {:model          "test-model"
                                        :soul           "You are helpful."
                                        :context-window 200
                                        :chat-fn        mock-chat})
            transcript   (storage/get-transcript test-root key-str)
            messages     (filter #(= "message" (:type %)) transcript)
            tool-call-ids (->> messages
                               (mapcat (fn [entry]
                                         (->> (get-in entry [:message :content])
                                              (filter #(= "toolCall" (:type %)))
                                              (map :id))))
                               set)
            tool-result-ids (->> messages
                                 (filter #(= "toolResult" (get-in % [:message :role])))
                                 (map #(or (get-in % [:message :toolCallId])
                                           (get-in % [:message :id])))
                                 set)]
        (should= (:id first-kept-msg) (get-in (first (filter #(= "compaction" (:type %)) transcript)) [:firstKeptEntryId]))
        (should= #{} (set/difference tool-call-ids tool-result-ids))))

    (it "on a later pass, compacts the current compacted history instead of raw transcript messages"
      (let [key-str      "isaac:main:cli:chat:repeat123"
            _session     (storage/create-session! test-root key-str)
            _msg1        (storage/append-message! test-root key-str {:role "user" :content "Older question"})
            _msg2        (storage/append-message! test-root key-str {:role "assistant" :content "Older answer"})
            kept-msg     (storage/append-message! test-root key-str {:role "user" :content "Recent question"})
            _msg4        (storage/append-message! test-root key-str {:role "assistant" :content "Recent answer"})
            _compact     (storage/append-compaction! test-root key-str
                                                    {:summary          "Summary from first compact"
                                                     :firstKeptEntryId (:id kept-msg)
                                                     :tokensBefore     62})
            captured     (atom nil)
            mock-chat    (fn [request _tool-fn]
                           (reset! captured request)
                           {:content "Summary from second compact"})]
        (sut/compact! key-str
                      {:model          "test-model"
                       :soul           "You are helpful."
                       :context-window 10000
                       :chat-fn        mock-chat})
        (let [prompt-body (-> @captured :messages second :content)]
          (should-contain "Summary from first compact" prompt-body)
          (should-contain "Recent question" prompt-body)
          (should-contain "Recent answer" prompt-body)
          (should-not-contain "Older question" prompt-body)
          (should-not-contain "Older answer" prompt-body))))

    (it "restarts the tally from stamped remaining history, not the pre-compaction provider count"
      (let [key-str "isaac:main:cli:chat:tally-restart"]
        (storage/create-session! test-root key-str)
        (storage/update-session! test-root key-str {:last-input-tokens  900
                                                   :last-output-tokens 40})
        (let [user (storage/append-message! test-root key-str {:role "user" :content "inventory the galley"})
              asst (storage/append-message! test-root key-str {:role "assistant" :content "twelve casks, four short"})]
          (storage/splice-compaction! test-root key-str {:summary          "Galley counted, casks low"
                                                         :firstKeptEntryId (:id asst)
                                                         :compactedEntryIds [(:id user)]})
          (let [entry      (storage/get-session test-root key-str)
                transcript (storage/get-transcript test-root key-str)
                remaining  (remove #(= "session" (:type %)) transcript)
                stamped    (reduce + 0 (map #(or (:tokens %) 0) remaining))]
            (should= stamped (:last-input-tokens entry))
            (should= 0 (:last-output-tokens entry))
            (should= (:id (last remaining)) (:tally-after-id entry))
            (should (< (:last-input-tokens entry) 100))))))

    (it "updates last-input-tokens after compaction without resetting cumulative totals"
      (let [key-str   "isaac:main:cli:chat:rebound123"
            _session  (storage/create-session! test-root key-str)
            _msg1     (storage/append-message! test-root key-str {:role "user" :content "Summarize"})
            _msg2     (storage/append-message! test-root key-str {:role "assistant" :content "Sure"})
            _tokens   (storage/update-tokens! test-root key-str {:input-tokens 120 :output-tokens 30})
            mock-chat (fn [_request _tool-fn]
                        {:content "Summary"})]
        (sut/compact! key-str
                      {:model          "test-model"
                       :soul           "You are helpful."
                       :context-window 200
                         :chat-fn        mock-chat})
        (let [entry (storage/get-session test-root key-str)]
          (should= 150 (:total-tokens entry))
          (should= 120 (:input-tokens entry))
          (should= 30 (:output-tokens entry))
          (should (< (:last-input-tokens entry) 200)))))

    (it "chunks compaction when the one-shot summary request exceeds the context window"
      (let [key-str    "isaac:main:cli:chat:chunk123"
             _session   (storage/create-session! test-root key-str)
             _msg1      (storage/append-message! test-root key-str {:role "user" :content "block A (oldest)" :tokens 60})
             _msg2      (storage/append-message! test-root key-str {:role "assistant" :content "reply A" :tokens 60})
             _msg3      (storage/append-message! test-root key-str {:role "user" :content "block B" :tokens 60})
             _msg4      (storage/append-message! test-root key-str {:role "assistant" :content "reply B" :tokens 60})
             _msg5      (storage/append-message! test-root key-str {:role "user" :content "latest question" :tokens 61})
             calls      (atom [])
             mock-chat  (fn [request _tool-fn]
                          (swap! calls conj request)
                          (if (> (api/estimate-tokens request) 300)
                            {:error :llm-error :message "context length exceeded"}
                            (let [body (-> request :messages second :content)]
                              (cond
                                (and (re-find #"block A" body) (re-find #"reply A" body))
                                {:content "A"}

                                (and (re-find #"block B" body) (re-find #"reply B" body))
                                {:content "B"}

                                (re-find #"latest question" body)
                                {:content "Q"}

                                :else
                                {:content "ABQ"}))))]
        (log/capture-logs
          (with-redefs [api/estimate-tokens
                        (fn [req]
                          (let [body (-> req :messages second :content str)]
                            (cond
                              (and (re-find #"block A" body) (re-find #"latest question" body)) 500
                              (and (re-find #"block B" body) (re-find #"latest question" body)) 500
                              :else 100)))]
            (let [result (sut/compact! key-str
                                       {:model          "test-model"
                                        :soul           "You are helpful."
                                        :context-window 300
                                        :chat-fn        mock-chat})]
              (should= "ABQ" (:summary result))
              (should= 3 (count @calls))
              (let [entry (first (filter #(= :session/compaction-chunked (:event %)) @log/captured-logs))]
                (should-not-be-nil entry)
                (should= key-str (:session entry))))))))

    (it "chunks compaction even when only four compacted entries overflow one shot"
      (let [key-str    "isaac:main:cli:chat:chunk4"
             _session   (storage/create-session! test-root key-str)
             _msg1      (storage/append-message! test-root key-str {:role "user" :content "block A (oldest)" :tokens 70})
             _msg2      (storage/append-message! test-root key-str {:role "assistant" :content "reply A" :tokens 70})
             _msg3      (storage/append-message! test-root key-str {:role "user" :content "block B" :tokens 70})
             _msg4      (storage/append-message! test-root key-str {:role "assistant" :content "reply B" :tokens 70})
             calls      (atom [])
             mock-chat  (fn [request _tool-fn]
                          (swap! calls conj request)
                          (if (> (api/estimate-tokens request) 300)
                            {:error :llm-error :message "context length exceeded"}
                            (let [body (-> request :messages second :content)]
                              (cond
                                (re-find #"block A" body)
                                {:content "A1"}

                                (re-find #"reply A" body)
                                {:content "A2"}

                                (re-find #"block B" body)
                                {:content "B1"}

                                (re-find #"reply B" body)
                                {:content "B2"}

                                :else
                                {:content "AB"}))))]
        (log/capture-logs
          (with-redefs [api/estimate-tokens (fn [prompt]
                                                 (let [body (-> prompt :messages second :content)]
                                                   (cond
                                                     (and (re-find #"block A" body) (re-find #"reply A" body)) 320
                                                     (and (re-find #"block B" body) (re-find #"reply B" body)) 320
                                                     (and (re-find #"block A" body) (re-find #"block B" body)) 600
                                                     (re-find #"A1|A2|B1|B2" body) 200
                                                     :else 150)))]
            (let [result (sut/compact! key-str
                                       {:model          "test-model"
                                        :soul           "You are helpful."
                                        :context-window 300
                                        :chat-fn        mock-chat})]
              (should= "AB" (:summary result))
              (should= 4 (count @calls))
              (let [entry (first (filter #(= :session/compaction-chunked (:event %)) @log/captured-logs))]
                (should-not-be-nil entry)
                (should= key-str (:session entry))))))))

    (it "chunks compaction for normal transcript entries without explicit token metadata"
      (let [key-str    "isaac:main:cli:chat:livechunk123"
             _session   (storage/create-session! test-root key-str)
             _msg1      (storage/append-message! test-root key-str {:role "user" :content "block A (oldest)"})
            _msg2      (storage/append-message! test-root key-str {:role "assistant" :content "reply A"})
            _msg3      (storage/append-message! test-root key-str {:role "user" :content "block B"})
            _msg4      (storage/append-message! test-root key-str {:role "assistant" :content "reply B"})
            _msg5      (storage/append-message! test-root key-str {:role "user" :content "latest question"})
            calls      (atom [])
            mock-chat  (fn [request _tool-fn]
                         (swap! calls conj request)
                         (let [body (-> request :messages second :content)]
                           (cond
                             (and (re-find #"block A" body) (re-find #"reply A" body) (not (re-find #"block B" body)))
                             {:content "summary of A"}

                             (and (re-find #"block B" body) (re-find #"reply B" body))
                             {:content "summary of B"}

                             :else
                             {:content "summary of summaries"})))]
        (log/capture-logs
          (with-redefs [api/estimate-tokens (fn [prompt]
                                                 (let [messages (:messages prompt)
                                                       body     (-> (if (= 1 (count messages))
                                                                      (first messages)
                                                                      (second messages))
                                                                    :content)]
                                                   (if (= 1 (count messages))
                                                     (cond
                                                        (re-find #"block A|reply A|block B|reply B" body) 15
                                                        (re-find #"latest question" body)                10
                                                        :else                                              10)
                                                      (cond
                                                        (and (re-find #"block A" body) (re-find #"block B" body) (re-find #"latest question" body)) 220
                                                        :else 40))))]
            (let [result (sut/compact! key-str
                                       {:model          "test-model"
                                        :soul           "You are helpful."
                                        :context-window 60
                                        :chat-fn        mock-chat})]
              (should= "summary of summaries" (:summary result))
              (should= 3 (count @calls))
              (let [entry (first (filter #(= :session/compaction-chunked (:event %)) @log/captured-logs))]
                (should-not-be-nil entry)
                (should= key-str (:session entry))))))))

    (it "keeps the session id when compacting an episode-crew session"
      (let [key-str  "2026-03-01-1000-ab12"
            _session (storage/create-session! test-root key-str {:crew "cordelia"})
            _msg1    (storage/append-message! test-root key-str
                       {:role "user" :content "Please summarize the logging work."})
            _msg2    (storage/append-message! test-root key-str
                       {:role "assistant" :content "We discussed sinks and the tool loop."})
            mock-chat (fn [_request _tool-fn]
                        {:content "Summary so far"})
            result    (sut/compact! key-str
                                    {:model          "test-model"
                                     :soul           "You are helpful."
                                     :context-window 10000
                                     :chat-fn        mock-chat})]
        (should= "Summary so far" (:summary result))
        (should= key-str (:id (store/get-session (store/registered-store) key-str)))))

    (it "does not mark a complete floor-stuck rubberband splice as partial"
      (let [key-str   "isaac:main:cli:chat:floor-stuck"
            _session  (storage/create-session! test-root key-str)
            _msg1     (storage/append-message! test-root key-str
                        {:role "user" :content "Tell me about compaction"})
            _msg2     (storage/append-message! test-root key-str
                        {:role "assistant" :content "It summarizes old messages"})
            mock-chat (fn [_request _tool-fn]
                        {:content "Summary of prior chat"})
            result    (sut/compact! key-str
                        {:model          "test-model"
                         :soul           "You are helpful."
                         :context-window 160
                         :chat-fn        mock-chat})]
        (should= "Summary of prior chat" (:summary result))
        (should-be-nil (:partial result))
        (should-not (sut/partial-splice? result))))

    (it "marks an oversized-single splice partial when leftover compactables remain"
      (let [key-str   "isaac:main:cli:chat:oversized-remain"
            _session  (storage/create-session! test-root key-str)
            huge      (apply str (repeat 2000 "Recent facts remain active after the downgrade. "))
            _msg1     (storage/append-message! test-root key-str
                        {:role "user" :content "Earlier planning notes from the large-window model."})
            _msg2     (storage/append-message! test-root key-str
                        {:role "assistant" :content "Earlier planning summary from the large-window model."})
            _msg3     (storage/append-message! test-root key-str
                        {:role "user" :content huge})
            _msg4     (storage/append-message! test-root key-str
                        {:role "assistant" :content huge})
            mock-chat (fn [_request _tool-fn]
                        {:content "Summary from first compact"})
            result    (log/capture-logs
                        (sut/compact! key-str
                          {:model          "test-model"
                           :soul           "You are helpful."
                           :context-window 20
                           :chat-fn        mock-chat}))]
        (should= "Summary from first compact" (:summary result))
        (should (or (= true (:partial result))
                    (= true (:chunked result))))
        (should (sut/partial-splice? result))))

    (it "summarizes a 90k-token history in one request on a 278k window"
      (let [key-str   "isaac:main:cli:chat:cap90k"
            _session  (storage/create-session! test-root key-str)
            block     (apply str (repeat 12000 "word "))
            _msg1     (storage/append-message! test-root key-str {:role "user" :content (str "week one " block)})
            _msg2     (storage/append-message! test-root key-str {:role "assistant" :content (str "logged one " block)})
            _msg3     (storage/append-message! test-root key-str {:role "user" :content (str "week two " block)})
            _msg4     (storage/append-message! test-root key-str {:role "assistant" :content (str "logged two " block)})
            _msg5     (storage/append-message! test-root key-str {:role "user" :content (str "week three " block)})
            _msg6     (storage/append-message! test-root key-str {:role "assistant" :content (str "logged three " block)})
            calls     (atom [])
            mock-chat (fn [request _tool-fn]
                        (swap! calls conj request)
                        {:content (str "Summary " (count @calls))})]
        (with-redefs [session-ctx/resolve-behavior
                      (fn [_key _opts]
                        {:compaction {:async? false :strategy :rubberband :head 0.3 :threshold 0.8
                                      :effort 2}
                         :model-cfg  {}})]
          (log/capture-logs
            (let [result (sut/compact! key-str
                                       {:model          "test-model"
                                        :soul           "You are helpful."
                                        :context-window 278000
                                        :chat-fn        mock-chat})]
              (should= 1 (count @calls))
              (should-be-nil (first (filter #(= :session/compaction-chunked (:event %)) @log/captured-logs)))
              (should= "Summary 1" (:summary result)))))))

    (it "plans a single chunk when history is under the window"
      (let [key-str   "isaac:main:cli:chat:cap20k"
            _session  (storage/create-session! test-root key-str)
            _msg1     (storage/append-message! test-root key-str {:role "user" :content "Hello from the Marigold"})
            _msg2     (storage/append-message! test-root key-str {:role "assistant" :content "Logged."})
            calls     (atom [])
            mock-chat (fn [request _tool-fn]
                        (swap! calls conj request)
                        {:content "Summary"})]
        (with-redefs [session-ctx/resolve-behavior
                      (fn [_key _opts]
                        {:compaction {:async? false :strategy :rubberband :head 0.3 :threshold 0.8
                                      :effort 2}
                         :model-cfg  {}})]
          (let [result (sut/compact! key-str
                                     {:model          "test-model"
                                      :soul           "You are helpful."
                                      :context-window 278000
                                      :chat-fn        mock-chat})]
            (should= 1 (count @calls))
            (should= "Summary" (:summary result))))))

    (it "retries a stream-stalled summary once at half size before counting a failure"
      (let [key-str   "isaac:main:cli:chat:stall-retry"
            _session  (storage/create-session! test-root key-str)
            _msg1     (storage/append-message! test-root key-str {:role "user" :content "Week one: the Marigold cleared port"})
            _msg2     (storage/append-message! test-root key-str {:role "assistant" :content "Logged week one"})
            _msg3     (storage/append-message! test-root key-str {:role "user" :content "Week two: Joe rerouted coolant"})
            _msg4     (storage/append-message! test-root key-str {:role "assistant" :content "Logged week two"})
            calls     (atom [])
            mock-chat (fn [request _tool-fn]
                        (let [n (count (swap! calls conj request))]
                          (if (= 1 n)
                            {:error :stream-stalled :message "closed"}
                            {:content (str "Summary " n)})))]
        (log/capture-logs
          (let [result (sut/compact! key-str
                                     {:model          "test-model"
                                      :soul           "You are helpful."
                                      :context-window 10000
                                      :chat-fn        mock-chat})]
            (should (>= (count @calls) 2))
            (should= "compaction" (:type result))
            (let [retry (first (filter #(= :session/compaction-chunk-retry (:event %)) @log/captured-logs))]
              (should-not-be-nil retry)
              (should= 1 (:attempt retry)))))))

    (it "halves a chunk until it fits a model that counts more tokens than the estimate"
      (let [key-str   "isaac:main:cli:chat:dense"
            _session  (storage/create-session! test-root key-str)
            _         (dotimes [n 160]
                        (storage/append-message! test-root key-str {:role (if (even? n) "user" "assistant")
                                                                     :content (str "entry-" n "! " (apply str (repeat 40 "salt ")))}))
            accepted  (atom [])
            size      (fn [request] (reduce + (map #(count (str (:content %))) (:messages request))))
            ;; Three times as many tokens as chars/4 makes of it.
            mock-chat (fn [request _tool-fn]
                        (if (> (/ (* 3 (size request)) 4) 4000)
                          {:error :context-overflow :message "too long"}
                          (do (swap! accepted conj request) {:content (str "Summary " (count @accepted))})))]
        (with-redefs [session-ctx/resolve-behavior
                      (fn [_key _opts]
                        {:compaction {:async? false :strategy :rubberband :head 0.1 :threshold 0.8 :effort 2}
                         :model-cfg  {}})]
          (let [result (sut/compact! key-str {:model "test-model" :soul "You are helpful."
                                              :context-window 4000 :chat-fn mock-chat})
                seen   (str (mapv :messages @accepted))]
            (should= "compaction" (:type result))
            (should (every? #(str/includes? seen (str "entry-" % "!")) (range 100)))))))

    (it "cuts a summary whose connection is lost at most three times"
      (let [key-str   "isaac:main:cli:chat:outage"
            _session  (storage/create-session! test-root key-str)
            _         (dotimes [n 64]
                        (storage/append-message! test-root key-str {:role (if (even? n) "user" "assistant")
                                                                     :content (str "entry-" n)}))
            calls     (atom 0)
            mock-chat (fn [_request _tool-fn]
                        (swap! calls inc)
                        {:error :connection-lost :message "closed"})
            result    (sut/compact! key-str {:model "test-model" :soul "You are helpful."
                                             :context-window 10000 :chat-fn mock-chat})]
        (should= :connection-lost (:error result))
        (should= 4 @calls)))

    (it "does not retry a second stream-stalled drop on the halved chunks"
      (let [key-str   "isaac:main:cli:chat:stall-twice"
            _session  (storage/create-session! test-root key-str)
            _msg1     (storage/append-message! test-root key-str {:role "user" :content "Week one: the Marigold cleared port"})
            _msg2     (storage/append-message! test-root key-str {:role "assistant" :content "Logged week one"})
            _msg3     (storage/append-message! test-root key-str {:role "user" :content "Week two: Joe rerouted coolant"})
            _msg4     (storage/append-message! test-root key-str {:role "assistant" :content "Logged week two"})
            mock-chat (fn [_request _tool-fn]
                        {:error :stream-stalled :message "closed"})]
        (let [result (sut/compact! key-str
                                   {:model          "test-model"
                                    :soul           "You are helpful."
                                    :context-window 10000
                                    :chat-fn        mock-chat})]
          (should= :stream-stalled (:error result)))))
    )

(ns isaac.agent.nil-message-sites-spec
  "Every catch that logs a caught Throwable must name its class: a Throwable's
   message can be nil (bare NPE under bb, ConnectException wrapping
   UnresolvedAddressException, StackOverflowError, (ex-info nil {}))."
  (:require
    [isaac.agent.bridge.cancellation :as bridge-cancel]
    [isaac.agent.bridge.core :as bridge]
    [isaac.agent.bridge.resume :as resume]
    [isaac.agent.charge :as charge]
    [isaac.agent.comm.factory :as comm-factory]
    [isaac.agent.comm.null :as null-comm]
    [isaac.agent.drive.continuation :as continuation]
    [isaac.agent.drive.tools-config :as tools-config]
    [isaac.agent.drive.turn :as turn]
    [isaac.agent.identifiers :as identifiers]
    [isaac.agent.resource-pool :as pool]
    [isaac.agent.session.session-observer :as session-observer]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.system-sections :as system-sections]
    [isaac.agent.spec-helper :as helper]
    [isaac.agent.tool.registry :as registry]
    [isaac.agent.turn.queue :as queue]
    [isaac.agent.turn.worker :as worker]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.foundation.module.lifecycle :as lifecycle]
    [isaac.foundation.module.loader :as module-loader]
    [speclj.core :refer [describe it should-not-be-nil should=]]))

(defn- silent-failure [& _]
  (throw (java.net.ConnectException.)))

(defn nil-message-provider [& _]
  (silent-failure))

(defn- logged [event]
  (first (filter #(= event (:event %)) @log/captured-logs)))

(defn- should-name-class [event & [section]]
  (let [entry (if section
                (first (filter #(and (= event (:event %)) (= section (:section %))) @log/captured-logs))
                (logged event))]
    (should-not-be-nil entry)
    (should= "java.net.ConnectException" (:ex-class entry))
    (should= "java.net.ConnectException" (:error entry))))

(describe "nil-message log sites"

  (helper/with-captured-logs)

  (it "session/observer-error names the class"
    (with-redefs [session-observer/observer-factory silent-failure]
      (#'session-observer/deliver! "s1" :watcher {:type :x} {}))
    (should-name-class :session/observer-error))

  (it "tool/provider-failed names the class"
    (let [index {:isaac.tool.silent {:manifest {:isaac.agent/tool-providers
                                                {:silent {:ensure! 'isaac.agent.nil-message-sites-spec/nil-message-provider}}}}}]
      (#'registry/ensure-namespace! index "silent"))
    (should-name-class :tool/provider-failed))

  (it "turn/continuation-failed names the class"
    (with-redefs [tools-config/resolve-cycle silent-failure]
      (continuation/maybe-continue! {} nil nil "s1" {}))
    (should-name-class :turn/continuation-failed))

  (it "identifier/failed names the class"
    (let [index {:isaac.roster.silent {:manifest {:isaac.agent/identifiers
                                                  {:silent {:factory 'isaac.agent.nil-message-sites-spec/nil-message-provider}}}}}]
      (with-redefs [module-loader/activate! silent-failure]
        (identifiers/identify index {:kind :handle :comm :logbook :id "cordelia-7"})))
    (should-name-class :identifier/failed))

  (it "module/activation-failed (comm impl require) names the class"
    (let [index {:isaac.comm.silent {:manifest {:isaac.agent/comm
                                                {:silent-comm {:namespace 'isaac.agent.nil-message-load-failure}}}}}]
      (with-redefs [lifecycle/activate! (constantly nil)]
        (#'comm-factory/ensure-impl! index :silent-comm)))
    ;; bb rethrows the load failure unwrapped; the JVM wraps it in a
    ;; CompilerException whose root cause is the messageless exception.
    (let [entry (logged :module/activation-failed)]
      (should-not-be-nil (:error entry))
      (should= "java.net.ConnectException" (or (:root-ex-class entry) (:ex-class entry)))))

  (it "turn.queue/config-load-failed names the class"
    (with-redefs [loader/snapshot     (constantly nil)
                  fs/instance         fs/mem-fs
                  loader/load-config! silent-failure]
      (#'worker/wake-config {:id "r1" :root "/nonexistent"}))
    (should-name-class :turn.queue/config-load-failed))

  (it "turn.queue/build-failed names the class"
    (with-redefs [store/registered-store (constantly nil)
                  charge/build           silent-failure]
      (#'worker/wake-charge {:id "r1" :session "s1" :input "hi"} nil {}))
    (should-name-class :turn.queue/build-failed))

  (it "turn.queue/wake-failed names the class"
    (with-redefs [bridge/dispatch!         silent-failure
                  pool/release-all!        (constantly nil)
                  queue/transition-turn!   (constantly nil)
                  queue/forget-live-comm!  (constantly nil)]
      (#'worker/process-record! nil {} {:id "r1"} {}))
    (should-name-class :turn.queue/wake-failed))

  (it "turn.queue/wake-failed records the class as the turn's reason"
    (let [updates (atom [])]
      (with-redefs [bridge/dispatch!         silent-failure
                    pool/release-all!        (constantly nil)
                    queue/transition-turn!   (fn [id _ m] (swap! updates conj [id m]))
                    queue/forget-live-comm!  (constantly nil)]
        (#'worker/process-record! nil {} {:id "r1"} {}))
      (should= "class java.net.ConnectException" (:reason (second (first @updates))))))

  (it "turn.queue/record-crashed names the class"
    (with-redefs [worker/process-record! silent-failure]
      @(#'worker/run-record-async! nil {} {:id "r1"} {}))
    (should-name-class :turn.queue/record-crashed))

  (it "resume/enqueue-failed names the class"
    (with-redefs [store/append-message! silent-failure]
      (#'resume/enqueue-resume-turn! {:session-store nil :root "/nonexistent"} "s1" {}))
    (should-name-class :resume/enqueue-failed))

  (it "chat/error-not-stored names the class"
    (with-redefs [turn/append-error! silent-failure]
      (#'turn/store-error! {} "s1" {:error :boom} {:model "m" :provider "p"}))
    (should-name-class :chat/error-not-stored))

  (it "tool/after-result-failed names the class"
    (with-redefs [bridge-cancel/on-cancel! (constantly nil)
                  registry/execute         (fn [& _] {:result "ok" :after-result! silent-failure})]
      (let [{:keys [run]} (#'turn/announce-tool-call! {:session-key "s1" :comm null-comm/channel :tool-count (atom 0)}
                                                       {:id "t1" :name "silent" :arguments {}})]
        (run)))
    (should-name-class :tool/after-result-failed))

  (it "system-section/failed names the class"
    (let [index {:isaac.section.silent {:manifest {:isaac.agent/system-sections
                                                   {:quiet {:factory 'isaac.agent.nil-message-sites-spec/nil-message-provider}}}}}]
      (with-redefs [module-loader/activate! (constantly nil)]
        (system-sections/resolve-sections {:module-index index :fs (fs/mem-fs)})))
    (should-name-class :system-section/failed :quiet)))

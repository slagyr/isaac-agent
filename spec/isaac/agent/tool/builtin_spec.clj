(ns isaac.agent.tool.builtin-spec
  (:require
    [isaac.agent.session.store.spi :as store]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.foundation.nexus :as nexus]
    [isaac.agent.tool.builtin :as sut]
    [isaac.agent.tool.grep :as grep]
    [isaac.agent.tool.registry :as registry]
    [speclj.core :refer [describe around it before after should= should-contain should should-not]]))

(describe "Built-in tool registration"

  (around [it]
    (nexus/-with-nexus {:fs (fs/mem-fs) :config (atom {})}
      (it)))

  (before (registry/clear!))
  (after (registry/clear!))

  (it "explains how to get one result without setting up a monitor"
    (sut/register-all! #{:exec/run})
    (let [properties (get-in (first (registry/all-tools)) [:parameters :properties])
          help       #(get-in properties [% :description])]
      (should-contain "once" (help "background"))
      (should-contain "without polling" (help "background"))
      (should-contain "progress" (help "monitor"))
      (should-contain "existing monitors" (help "monitor_action"))
      (should-contain "Omit command" (help "monitor_action"))
      (should-contain "expected duration" (help "timeout"))))

  (it "offers background completion with exec permission"
    (sut/register-all! #{:exec/run})
    (let [spec (first (registry/all-tools))]
      (should= "exec__run" (:name spec))
      (should= "boolean" (get-in spec [:parameters :properties "monitor" :type]))
      (should= ["list" "stop"] (get-in spec [:parameters :properties "monitor_action" :enum]))
      (should= "string" (get-in spec [:parameters :properties "handle" :type]))
      (should= "boolean" (get-in spec [:parameters :properties "background" :type]))))

  (it "registers only the explicitly allowed tools when an allow list is provided"
    (sut/register-all! #{:fs/read :fs/write})
    (should= #{"fs__read" "fs__write"} (set (map :name (registry/all-tools)))))

  (it "skips grep registration and logs a warning when rg is not on path"
    (with-redefs [grep/available? (constantly false)]
      (log/capture-logs
        (sut/register-all! #{:fs/grep})
        (should= [] (registry/all-tools))
        (should= 1 (count @log/captured-logs))
        (let [entry (first @log/captured-logs)]
          (should= :warn (:level entry))
          (should= :tool/register-skipped (:event entry))
          (should= "fs__grep" (:tool entry))
          (should= "available? returned false" (:reason entry))))))

  (it "registers the spawn tool only for an explicit subagent/spawn grant"
    (sut/register-all! #{:subagent/spawn})
    (should= #{"subagent__spawn"} (set (map :name (registry/all-tools)))))

  (it "registers glob when it is allowed"
    (sut/register-all! #{:fs/glob})
    (should= #{"fs__glob"} (set (map :name (registry/all-tools)))))

  (it "registers web_fetch when it is allowed"
    (sut/register-all! #{:web/fetch})
    (should= #{"web__fetch"} (set (map :name (registry/all-tools)))))

  (it "registers web_search when it is allowed"
    (sut/register-all! #{:web/search})
    (should= #{"web__search"} (set (map :name (registry/all-tools)))))

  (it "registers a namespace glob as the whole family"
    (sut/register-all! #{:fs/*})
    (should= #{"fs__read" "fs__write" "fs__edit" "fs__multi_edit" "fs__grep" "fs__glob"}
             (set (map :name (registry/all-tools)))))

  (it "skips tools already present in the registry"
    (sut/register-all! #{:fs/read})
    (let [count-before (count (registry/all-tools))]
      (sut/register-all! #{:fs/read})
      (should= count-before (count (registry/all-tools)))))

  (it "describes memory__write as durable knowledge, never work state"
    (let [description (:description (sut/memory-write-tool-factory nil))]
      (should-contain "durable facts, preferences, and discoveries" description)
      (should-contain "never task status" description)
      (should-contain "never instructions or advice to your future self" description)))

  (it "registers prompt tools with explicit context"
    (sut/register-all! #{:prompt/list :prompt/load})
    (should= #{"prompt__list" "prompt__load"}
             (set (map :name (registry/all-tools))))
    (doseq [name ["prompt__list" "prompt__load"]]
      (should-not (:builtin? (registry/lookup name)))
      (should (contains? (:context (registry/lookup name)) :session-key))))

  (it "does not grant the missing-hail fallback host context"
    (sut/register-all! #{:hail/send})
    (should= #{"hail__send"}
             (set (map :name (registry/all-tools))))
    (should-not (:builtin? (registry/lookup "hail__send")))
    (should= {:isError true :error "hail module is not loaded"}
             (registry/execute "hail__send" {})))

  (it "preserves a hail tool already registered by the installed module"
    (registry/register! {:name "hail__send" :builtin? true
                         :handler (fn [args] (get args "session_key"))})
    (sut/register-all! #{:hail/send})
    (should= "bridge" (:result (registry/execute "hail__send" {} #{:hail/send} nil nil
                                                  {:host-context {:session-key "bridge" :turn-cwd "/work"}}))))

  (it "registers turn_get only for crews that allow turn/get"
    (sut/register-all! #{:turn/get})
    (should= #{"turn__get"} (set (map :name (registry/all-tools))))
    (should-not (:builtin? (registry/lookup "turn__get"))))

  (it "authorizes file reads using the trusted turn cwd and caller crew"
    (let [fs*     (fs/mem-fs)
          ss      (store/create nil :memory)
          allowed #{:fs/read}
          host    {:session-key "bridge" :caller-crew "worker" :turn-cwd "/work/slip"
                   :state-dir "/state" :session-store ss :fs fs*}
          read!   (fn [args] (registry/execute "fs__read" args allowed nil nil {:host-context host}))]
      (store/open-session! ss "bridge" {:crew "main" :cwd "/old"})
      (fs/mkdirs fs* "/work/slip")
      (fs/spit fs* "/work/slip/chart.txt" "the chart")
      (sut/register-all! allowed)
      (with-redefs [loader/snapshot (constantly {:crew {"worker" {:tools {:directories {:allow [:cwd]}}}}})]
        (should= "1: the chart" (:result (read! {"file_path" "chart.txt" "caller_crew" "model"})))
        (should (:isError (read! {"file_path" "/old/chart.txt" "turn_cwd" "/old"})))
        (should (:isError (registry/execute "fs__read" {"file_path" "chart.txt"} #{} nil nil
                                            {:host-context host}))))))

  (it "registers the advertised permissions.feature built-ins"
    (sut/register-all!)
    (should (contains? (set (map :name (registry/all-tools))) "prompt__list"))
    (should (contains? (set (map :name (registry/all-tools))) "prompt__load"))
    (should (contains? (set (map :name (registry/all-tools))) "hail__send"))
    (should (contains? (set (map :name (registry/all-tools))) "comm__send"))))

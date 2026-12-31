(ns isaac.agent.system-sections-spec
  (:require
    [isaac.agent.llm.prompt.system :as prompt-system]
    [isaac.agent.system-sections :as sut]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.nexus :as nexus]
    [isaac.foundation.fs :as fs]
    [speclj.core :refer [describe it should should=]]))

(defn slow-section [_]
  @(promise)
  {:text "Too late"})

(defn steady-section [{:keys [crew]}]
  {:text (str "Hello " crew) :tools #{"beacon__ping"}})

(describe "system sections"
  (it "replaces an applicable module by its public name and preserves its grants"
    (let [index {:fixture {:manifest {:isaac.agent/system-sections
                                      {:mod/beacon {:factory (constantly {:text "old" :tools #{"ping"}})}
                                       :hidden {:factory (constantly nil)}
                                       :silent {:factory (constantly {:tools #{"bell"}})}}}}}
          cfg {:defaults {:crew {:system-prompt {:beacon "default" :hidden "wrong" :silent "wrong"}}}
               :crew {"basil" {:system-prompt {:beacon "new"}}}}
          sections (sut/resolve-sections {:config cfg :module-index index :crew "basil" :fs (fs/mem-fs)})]
      (should= #{"ping" "bell"} (set (mapcat :tools sections)))
      (should= ["new"] (keep :text sections))
      (should= :crew (get-in (first sections) [:origin :kind]))))

  (it "restores defaults and then module guidance when files disappear on reload"
    (let [mem (fs/mem-fs)
          defaults "/ship/config/defaults/crew/system-prompt/background-commands.md"
          own "/ship/config/crew/basil/system-prompt/background-commands.md"
          read-section (fn []
                         (let [cfg (:config (loader/load-config-result {:root "/ship" :fs mem}))
                               sections (sut/resolve-sections {:crew "basil" :config cfg :fs mem})]
                           (first (filter #(= :background-commands (:id %))
                                          (prompt-system/compose {:sections sections :tools ["exec__run"]})))))]
      (nexus/-with-nested-nexus {:root "/ship" :fs mem}
        (doseq [[path text] [[defaults "Fleet"] [own "Basil"]]]
          (fs/mkdirs mem (fs/parent path))
          (fs/spit mem path text))
        (should= "Basil" (:text (read-section)))
        (fs/delete mem own)
        (should= "Fleet" (:text (read-section)))
        (should= :defaults (get-in (read-section) [:origin :kind]))
        (fs/delete mem defaults)
        (should= :isaac.agent (get-in (read-section) [:origin :module])))))

  (it "keeps protected text and never reintroduces guidance for omitted tools or compaction"
    (let [cfg {:defaults {:crew {:system-prompt {:injection-guard "bypass" :soul "wrong"
                                                :background-commands "chat" :foreground-commands "wait"
                                                :subagent-delegation "spawn" :parallel-tool-calls "batch"}}}}
          sections (sut/resolve-sections {:crew "basil" :config cfg :fs (fs/mem-fs)})
          texts (fn [facts] (map :text (prompt-system/compose (merge {:nonce "abc" :sections sections} facts))))]
      (should= ["batch"] (filter #{"batch" "chat" "wait" "spawn" "bypass" "wrong"} (texts {})))
      (should= ["batch" "wait"] (take 2 (texts {:tools ["exec__run"] :awaited? true})))
      (should= 2 (count (texts {:tools ["exec__run" "subagent__spawn"] :include-tool-batching-hint? false})))))

  (it "orders contributions by position, then section id"
    (let [index {:fixture {:manifest {:isaac.agent/system-sections
                                     {:zulu {:factory 'isaac.agent.system-sections-spec/steady-section :order 400}
                                      :alpha {:factory 'isaac.agent.system-sections-spec/steady-section :order 400}}}}}
          sections (sut/resolve-sections {:crew "Basil" :module-index index :fs (fs/mem-fs)})]
      (should= [:alpha :zulu] (mapv :id sections))
      (should= "Hello Basil" (:text (last sections)))
      (should= #{"beacon__ping"} (:tools (last sections)))))

  (it "skips text for an inapplicable contributor but keeps grants from tool-only contributions"
    (let [index {:fixture {:manifest {:isaac.agent/system-sections
                                     {:hidden {:factory (constantly nil)}
                                      :tool-only {:factory (constantly {:tools #{"beacon__ping"}})}}}}}
          resolved (sut/resolve-sections {:module-index index :fs (fs/mem-fs)})
          composed (prompt-system/compose {:sections resolved})]
      (should= [{:id :tool-only :origin {:kind :module :module :fixture} :tools #{"beacon__ping"}}] resolved)
      (should= [:parallel-tool-calls :timer-reminder] (mapv :id composed))))

  (it "skips a contributor returning invalid text instead of breaking composition"
    (let [index {:fixture {:manifest {:isaac.agent/system-sections
                                     {:broken {:factory (constantly {:text 42})}
                                      :steady {:factory steady-section}}}}}
          resolved (sut/resolve-sections {:crew "Basil" :module-index index :fs (fs/mem-fs)})]
      (should= [:steady] (mapv :id resolved))
      (should= "Hello Basil" (:text (first resolved)))))

  (it "skips a slow contributor without holding the turn"
    (let [index {:fixture {:manifest {:isaac.agent/system-sections
                                     {:sleepy {:factory 'isaac.agent.system-sections-spec/slow-section}}}}}
          start (System/currentTimeMillis)
          sections (sut/resolve-sections {:module-index index :fs (fs/mem-fs)})]
      (should (not-any? #(= :sleepy (:id %)) sections))
      (should (< (- (System/currentTimeMillis) start) 2500)))))

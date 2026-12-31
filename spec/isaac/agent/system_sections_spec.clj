(ns isaac.agent.system-sections-spec
  (:require
    [isaac.agent.llm.prompt.system :as prompt-system]
    [isaac.agent.system-sections :as sut]
    [isaac.foundation.fs :as fs]
    [speclj.core :refer [describe it should should=]]))

(defn slow-section [_]
  @(promise)
  {:text "Too late"})

(defn steady-section [{:keys [crew]}]
  {:text (str "Hello " crew) :tools #{"beacon__ping"}})

(describe "system sections"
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

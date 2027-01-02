(ns isaac.agent.config.checks-spec
  (:require
    [isaac.agent.comm.registry :as comm-registry]
    [isaac.agent.config.checks :as sut]
    [isaac.agent.spelling :as spelling]
    [isaac.agent.spec-helper :as helper]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.config.root :as root]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.marigold :as marigold]
    [isaac.agent.marigold.agent :as marigold.agent]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer [describe context it should should= should-throw]]))

(describe "config checks"
  (helper/with-captured-logs)
  (it "suggests module and inherited names, excludes peers and stays quiet on exact names"
    (let [config {:module-index {:lamp {:manifest {:isaac.agent/system-sections {:lamp/beacon {}}}}}
                  :defaults {:crew {:system-prompt {:becon "x" :briefing "x"}}}
                  :crew {"pilot" {:system-prompt {:briefng "x" :beacon "x" :watcher "x"}}
                         "engineer" {:system-prompt {:watches "x"}}}}
          warnings (sut/prompt-suggestions {:config config})]
      (should= ["defaults.crew.system-prompt.becon" "crew.pilot.system-prompt.briefng"]
               (mapv :key warnings))
      (should= ["beacon" "briefing"] (mapv :suggestion warnings))
      (should= [] (:warnings (sut/check-system-sections {:config config})))))

  (it "clears suggestions on correction or removal, leaving ordinary reads comparison-free"
    (let [mem (fs/mem-fs)
          path "/ship/config/defaults/crew/system-prompt/background-comands.md"
          load! #(loader/load-config-result {:root "/ship" :fs mem})]
      (fs/mkdirs mem (fs/parent path))
      (fs/spit mem "/ship/config/isaac.edn" "{}")
      (fs/spit mem path "Test")
      (with-redefs [spelling/levenshtein (fn [& _] (throw (Exception. "unexpected spelling check")))]
        (should (empty? (filter :suggestion (:warnings (load!))))))
      (should= ["background-commands"] (mapv :suggestion (sut/prompt-suggestions (load!))))
      (fs/move mem path "/ship/config/defaults/crew/system-prompt/background-commands.md")
      (should= [] (sut/prompt-suggestions (load!)))
      (fs/spit mem path "Other")
      (should= 1 (count (sut/prompt-suggestions (load!))))
      (fs/delete mem path)
      (should= [] (sut/prompt-suggestions (load!)))))
  (it "checks section text and protects runtime framing at both configuration levels"
    (let [cfg {:defaults {:crew {:system-prompt {:tips 42 :briefing "OK"}}}
               :crew {"pilot" {:system-prompt {:injection-guard "replace" :notes "OK"}}}}
          errors (:errors (sut/check-system-sections {:config cfg}))]
      (should= #{"defaults.crew.system-prompt.tips" "crew.pilot.system-prompt.injection-guard"}
               (set (map :key errors)))))


  (it "rejects reach in default frequencies"
    (should= [{:key "defaults.frequencies.reach" :value "unknown frequency :reach"}]
             (:errors (sut/check-default-frequencies
                        {:config {:defaults {:frequencies {:crew "main" :reach :one}}}}))))

  (it "requires an actual comm slot for approval notifications without pruning its send fields"
    (let [mem   (fs/mem-fs)
          opts  {:root "/ship" :fs mem}
          path  "/ship/config/isaac.edn"
          notify {:comm :courier :gmail/to "ada@example.test" :custom/options {:mode :plain}}
          cfg    {:crew {:main {}} :defaults {:frequencies {:crew :main}} :approvals {:notify notify}}]
      (fs/mkdirs mem (fs/parent path))
      (fs/spit mem path (pr-str cfg))
      (should= ["approvals.notify.comm"] (mapv :key (:errors (loader/load-config-result opts))))
      (fs/spit mem path (pr-str (assoc cfg :comms {:courier {}})))
      (let [{:keys [config errors warnings]} (loader/load-config-result opts)]
        (should= [] errors)
        (should= [] warnings)
        (should= (dissoc notify :comm) (dissoc (get-in config [:approvals :notify]) :comm)))
      (fs/spit mem path (pr-str (assoc-in cfg [:approvals :notify] {})))
      (should= [] (:errors (loader/load-config-result opts)))))

  (it "preserves member paths when loading a worksite resource pool"
    (let [mem (fs/mem-fs)]
      (nexus/-with-nested-nexus {:fs mem :root "/tmp/npmp"}
        (fs/mkdirs mem "/tmp/npmp/config")
        (fs/spit mem "/tmp/npmp/config/isaac.edn"
                 "{:resource-pools {\"decks\" {:type :worksite :members [\"/decks/galley\"]}}}")
        (should= ["/decks/galley"]
                 (get-in (:config (loader/load-config-result {:root "/tmp/npmp" :fs mem}))
                         [:resource-pools "decks" :members])))))

  (it "rejects one public section name shared by two modules, even with qualified IDs"
    (let [index {:fixture.alpha {:manifest {:isaac.agent/system-sections {:alpha/beacon {}}}}
                 :fixture.beta  {:manifest {:isaac.agent/system-sections {:beacon {}}}}}
          error (first (:errors (sut/check-system-sections {:module-index index})))]
      (should= "system-sections.beacon" (:key error))
      (should (re-find #"fixture.alpha.*fixture.beta" (:value error)))))

  (it "rejects a contributed section that uses a reserved runtime name"
    (let [index {:fixture {:manifest {:isaac.agent/system-sections {:injection-guard {}}}}}
          error (first (:errors (sut/check-system-sections {:module-index index})))]
      (should= "system-sections.injection-guard" (:key error))
      (should (re-find #"fixture" (:value error)))))

  (context "resource pool instances"
    (it "rejects an unknown type and a tide instance without its window"
      (let [{:keys [errors]} (sut/check-resource-pools
                              {:config {:resource-pools {"drydock" {:type :drydock}
                                                        "dogwatch" {:type :tide}}}})]
        (should= 2 (count errors))
        (should (some #(and (re-find #"drydock" (:key %))
                           (re-find #"unknown resource pool type" (:value %))) errors))
        (should (some #(and (re-find #"dogwatch" (:key %))
                           (re-find #"window" (:value %))) errors))))
    )


  (context "check-comm-types"

    (it "rejects a comm type that no module contributes"
      (let [{:keys [errors]} (sut/check-comm-types
                               {:config {:comms {:bigbird {:type :unknown-type}}}
                                :module-index {}})]
        (should= [{:key   "comms.bigbird"
                   :path  "comms.bigbird"
                   :value "unknown :type \"unknown-type\""}]
                 errors)))

    (it "accepts a comm type contributed by a module"
      (let [{:keys [errors]} (sut/check-comm-types
                               {:config {:comms {:bert {:type :telly}}}
                                :module-index
                                {:isaac.comm.telly
                                 {:manifest {:isaac.agent/comm {:telly {}}}}}})]
        (should= [] errors)))

    (it "accepts a comm type registered programmatically"
      (binding [comm-registry/*registry* (atom (comm-registry/fresh-registry))]
        (comm-registry/register-factory! :embedded (constantly ::comm))
        (let [{:keys [errors]} (sut/check-comm-types
                                 {:config {:comms {:bert {:type :embedded}}}
                                  :module-index {}})]
          (should= [] errors))))

    (it "does not accept a comm type contributed under a retired berth key"
      (let [{:keys [errors]} (sut/check-comm-types
                               {:config {:comms {:bert {:type :telly}}}
                                :module-index
                                {:isaac.comm.telly
                                 {:manifest {:isaac.http/comm {:telly {}}}}}})]
        (should= [{:key   "comms.bert"
                   :path  "comms.bert"
                   :value "unknown :type \"telly\""}]
                 errors)))
    )

  (it "rejects an unknown dispatcher and an unknown candidate"
    (let [cfg {:crew {"cordelia" {:dispatch {:dispatcher "ghost"
                                              :candidates ["sprint" "missing"]}}}
               :models {"sprint" {:model "sprint-wire" :provider "grover"}}}
          {:keys [errors]} (sut/check-crew-model-aliases {:config cfg})]
      (should= #{"crew.cordelia.dispatch.dispatcher" "crew.cordelia.dispatch.candidates[1]"}
               (set (map :key errors)))))

  (context "check-crew-model-aliases"

    (it "accepts a crew model that matches an existing model's provider string"
      (let [{:keys [errors]} (sut/check-crew-model-aliases
                               {:config {:crew   {"cordelia" {:model "echo"}}
                                         :models {"grover" {:model "echo" :provider "grover"}}}})]
        (should= [] errors)))

    (it "rejects a crew model that is neither a model id nor a provider model string"
      (let [{:keys [errors]} (sut/check-crew-model-aliases
                               {:config {:crew   {"cordelia" {:model "ghost"}}
                                         :models {"grover" {:model "echo" :provider "grover"}}}})]
        (should= [{:key       "crew.cordelia.model"
                   :value     "references undefined model"
                   :bad-value "ghost"}]
                 (mapv #(select-keys % [:key :value :bad-value]) errors))))

    (it "load-config accepts a crew model that matches an existing model's provider string"
      (let [fs* (fs/mem-fs)]
        (nexus/-with-nested-nexus {:fs fs*}
          (marigold.agent/with-real-manifest
            (marigold/write-config! {:defaults {:frequencies {:crew "main"} :crew {:model "grover"}}})
            (marigold/write-model! "grover" {:model "echo" :provider "grover" :context-window 32768})
            (marigold/write-crew! "main" {:model "grover" :soul "You are Atticus."})
            (marigold/write-crew! "cordelia" {:model "echo" :soul "You are Cordelia."})
            (marigold/write-provider! "grover" {})
            (let [result (loader/load-config-result {:root marigold/root :fs fs*})
                  model-errors (filter #(= "crew.cordelia.model" (:key %)) (:errors result))]
              (should= [] (mapv #(select-keys % [:key :value :bad-value]) model-errors))
              (should= "echo" (get-in result [:config :crew "cordelia" :model])))))))

    (it "load-config still rejects a crew model that matches no registered model"
      (let [fs* (fs/mem-fs)]
        (nexus/-with-nested-nexus {:fs fs*}
          (marigold.agent/with-real-manifest
            (marigold/write-config! {:defaults {:frequencies {:crew "main"} :crew {:model "grover"}}})
            (marigold/write-model! "grover" {:model "echo" :provider "grover" :context-window 32768})
            (marigold/write-crew! "main" {:model "grover" :soul "You are Atticus."})
            (marigold/write-crew! "cordelia" {:model "ghost" :soul "You are Cordelia."})
            (marigold/write-provider! "grover" {})
            (let [result (loader/load-config-result {:root marigold/root :fs fs*})
                  model-errors (filter #(= "crew.cordelia.model" (:key %)) (:errors result))]
              (should= {:key       "crew.cordelia.model"
                        :value     "references undefined model"
                        :bad-value "ghost"}
                       (select-keys (first model-errors) [:key :value :bad-value]))
              (should (seq model-errors))))))))

  (describe "check-crew-broad-directories"

    (it "warns when a crew directory equals the user home"
      (binding [root/*user-home* "/tmp/isaac-home"]
        (let [{:keys [warnings]} (sut/check-crew-broad-directories
                                   {:config {:root "/tmp/isaac-home"
                                             :crew {:scrapper {:tools {:directories {:allow ["/tmp/isaac-home"]}}}}}
                                    :root   "/tmp/isaac-home/.isaac/config"})]
          (should= 1 (count warnings))
          (should (re-find #"user home" (:value (first warnings)))))))

    (it "does not warn for a crew directory inside the user home"
      (binding [root/*user-home* "/tmp/user"]
        (let [{:keys [warnings]} (sut/check-crew-broad-directories
                                   {:config {:root "/isaac-state" :crew {:scrapper {:tools {:directories {:allow ["/tmp/user/agents/work"]}}}}}
                                    :root   "/isaac-state"})]
          (should= [] warnings))))

    (it "warns when a crew directory is a parent of the user home"
      (binding [root/*user-home* "/tmp/user"]
        (let [{:keys [warnings]} (sut/check-crew-broad-directories
                                   {:config {:root "/isaac-state" :crew {:scrapper {:tools {:directories {:allow ["/tmp"]}}}}}
                                    :root   "/isaac-state"})]
          (should= 1 (count warnings))
          (should (re-find #"parent of the user home" (:value (first warnings)))))))

    (it "skips every broad-directory warning for an acknowledged crew"
      (binding [root/*user-home* "/tmp/isaac-home"]
        (let [{:keys [warnings]} (sut/check-crew-broad-directories
                                   {:config {:root "/tmp/isaac-home"
                                             :crew {:scrapper {:tools {:directories {:allow ["/tmp/isaac-home"]
                                                                                     :acknowledge-broad? true}}}}}
                                    :root   "/tmp/isaac-home/.isaac/config"})]
          (should= [] warnings))))

    (it "warns when a crew directory includes the Isaac state root"
      (let [{:keys [warnings]} (sut/check-crew-broad-directories
                                 {:config {:root "/srv/isaac-state"
                                           :crew {:scrapper {:tools {:directories {:allow ["/srv/isaac-state"]}}}}}
                                  :root   "/srv/isaac-state/config"})]
        (should= 1 (count warnings))
        (should (re-find #"Isaac state directory" (:value (first warnings))))
        (should (re-find #":cwd" (:value (first warnings)))))))

  (context "check-tool-allow-tokens"

    (it "rejects an unqualified allow token"
      (let [{:keys [errors]} (sut/check-tool-allow-tokens
                               {:config {:crew {"main" {:tools {:allow [:read]}}}}})]
        (should= 1 (count errors))
        (should= "crew.main.tools.allow[0]" (:key (first errors)))
        (should (re-find #"namespace" (:value (first errors))))))

    (it "accepts namespaced allow tokens and a namespace glob"
      (let [{:keys [errors]} (sut/check-tool-allow-tokens
                               {:config {:crew {"main" {:tools {:allow [:fs/read :fs/*]}}}}})]
        (should= [] errors)))

    (it "accepts :all as the exempt policy token (the list, not a list item)"
      (let [{:keys [errors]} (sut/check-tool-allow-tokens
                               {:config {:crew {"main" {:tools {:allow :all}}}}})]
        (should= [] errors)))

    (it "rejects multiple unqualified tokens that are not :all"
      (let [{:keys [errors]} (sut/check-tool-allow-tokens
                               {:config {:crew {"main" {:tools {:allow [:nope :linear]}}}}})]
        (should= ["crew.main.tools.allow[0]" "crew.main.tools.allow[1]"]
                 (mapv :key errors))
        (should (every? #(re-find #"namespace" (:value %)) errors))))

    (it "load-config rejects an unqualified allow token with a path-anchored namespace error"
      (let [fs*  (fs/mem-fs)
            root "/tmp/isaac-allow-ns-load"]
        (nexus/-with-nested-nexus {:fs fs*}
          (marigold.agent/with-real-manifest
            (fs/mkdirs fs* (str root "/config"))
            (fs/spit fs* (str root "/config/isaac.edn")
                     (pr-str {:crew {:main {:tools {:allow [:read]}}}}))
            (let [result (loader/load-config-result {:root root :fs fs*})
                  hits   (filter #(= "crew.main.tools.allow[0]" (:key %)) (:errors result))]
              (should (seq hits))
              (should (re-find #"namespace" (:value (first hits)))))))))

    (it "load-config accepts namespaced allow tokens and a namespace glob"
      (let [fs*  (fs/mem-fs)
            root "/tmp/isaac-allow-ok-load"]
        (nexus/-with-nested-nexus {:fs fs*}
          (marigold.agent/with-real-manifest
            (fs/mkdirs fs* (str root "/config"))
            (fs/spit fs* (str root "/config/isaac.edn")
                     (pr-str {:crew {:main {:tools {:allow [:fs/read :fs/*]}}}}))
            (let [result (loader/load-config-result {:root root :fs fs*})
                  allow  (get-in result [:config :crew "main" :tools :allow])]
              (should= [] (filter #(re-find #"allow" (str (:key %))) (:errors result)))
              (should= [:fs/read :fs/*] allow)))))))

    (it "rejects [:all] as a list item — :all is the list"
      (let [{:keys [errors]} (sut/check-tool-allow-tokens
                               {:config {:crew {"main" {:tools {:allow [:all]}}}}})]
        (should= 1 (count errors))
        (should= "crew.main.tools.allow" (:key (first errors)))
        (should (re-find #":all" (:value (first errors))))))

    (it "rejects [:all] on the crew tool defaults"
      (let [{:keys [errors]} (sut/check-tool-allow-tokens
                               {:config {:defaults {:crew {:tools {:allow [:all]}}}}})]
        (should= 1 (count errors))
        (should= "defaults.crew.tools.allow" (:key (first errors)))
        (should (re-find #":all" (:value (first errors))))))

    (it "accepts :allow :all as the policy keyword in the crew tool defaults"
      (let [{:keys [errors]} (sut/check-tool-allow-tokens
                               {:config {:defaults {:crew {:tools {:allow :all :deny [:exec/run]}}}}})]
        (should= [] errors)))

    (it "rejects an unqualified deny token"
      (let [{:keys [errors]} (sut/check-tool-allow-tokens
                               {:config {:crew {"main" {:tools {:deny [:read]}}}}})]
        (should= 1 (count errors))
        (should= "crew.main.tools.deny[0]" (:key (first errors)))
        (should (re-find #"namespace" (:value (first errors))))))

    (it "accepts crew :deny :all then :allow of a namespaced family"
      (let [{:keys [errors]} (sut/check-tool-allow-tokens
                               {:config {:crew {"main" {:tools {:deny :all :allow [:memory/*]}}}}})]
        (should= [] errors)))

    (it "load-config rejects [:all] on tools.allow with a path-anchored :all error"
      (let [fs*  (fs/mem-fs)
            root "/tmp/isaac-allow-all-vec"]
        (nexus/-with-nested-nexus {:fs fs*}
          (marigold.agent/with-real-manifest
            (fs/mkdirs fs* (str root "/config"))
            (fs/spit fs* (str root "/config/isaac.edn")
                     (pr-str {:tools {:allow [:all]}}))
            (let [result (loader/load-config-result {:root root :fs fs*})
                  hits   (filter #(= "tools.allow" (:key %)) (:errors result))]
              (should (seq hits))
              (should (re-find #":all" (:value (first hits)))))))))

  (context "session berths"
    (it "names the unknown observer and known logbook"
      (let [index {:lantern {:manifest {:isaac.agent/session-observer {:logbook {}}}}}
            errors (:errors (sut/check-session-berths
                              {:config {:crew {"cordelia" {:observers [:ledger]}}}
                               :module-index index}))]
        (should= "crew.cordelia.observers" (:key (first errors)))
        (should (re-find #"known: logbook" (:value (first errors))))))

    (it "refuses a context mode without its required observer"
      (let [index {:lantern {:manifest {:isaac.agent/context-mode
                                       {:porthole {:requires {:observers #{:logbook}}}}}}}
            errors (:errors (sut/check-session-berths
                              {:config {:crew {"cordelia" {:context-mode :porthole}}}
                               :module-index index}))]
        (should= "crew.cordelia.context-mode" (:key (first errors)))
        (should= "context mode :porthole requires observer :logbook; crew has none"
                 (:value (first errors)))))
    )

  (context "check-retired-cycle-limit"

    (it "rejects a crew :cycle-limit and names :cycle {:limit}"
      (let [{:keys [errors]} (sut/check-retired-cycle-limit
                               {:config {:crew {"main" {:cycle-limit 120}}}})]
        (should= 1 (count errors))
        (should= "crew.main.cycle-limit" (:key (first errors)))
        (should (re-find #":cycle \{:limit" (:value (first errors))))))

    (it "load-config rejects a crew :cycle-limit inlined in isaac.edn"
      (let [fs*  (fs/mem-fs)
            root "/tmp/isaac-retired-cycle-limit"]
        (nexus/-with-nested-nexus {:fs fs*}
          (marigold.agent/with-real-manifest
            (fs/mkdirs fs* (str root "/config"))
            (fs/spit fs* (str root "/config/isaac.edn")
                     (pr-str {:defaults  {:frequencies {:crew :main} :crew {:model :local}}
                              :crew      {:main {:cycle-limit 120}}
                              :models    {:local {:model "llama3.3:1b" :provider :anthropic}}
                              :providers {:anthropic {}}}))
            (let [result (loader/load-config-result {:root root :fs fs*})
                  hits   (filter #(= "crew.main.cycle-limit" (:key %)) (:errors result))]
              (should (seq hits))
              (should (re-find #":cycle \{:limit" (:value (first hits)))))))))))

(describe "router config reload"
  (it "keeps the previous snapshot when a retag creates a router loop"
    (let [filesystem (fs/mem-fs)
          root-path "/tmp/router-reload"]
      (nexus/-with-nested-nexus {:fs filesystem :root root-path}
        (marigold.agent/with-real-manifest
          (marigold/write-config! {:defaults {:frequencies {:crew "main"} :crew {:model "quick"}}})
          (marigold/write-provider! "grover" {})
          (marigold/write-crew! "main" {:model "quick" :soul "You are Cordelia."})
          (marigold/write-model! "quick" {:model "quick-wire" :provider "grover"})
          (marigold/write-model! "personal" {:tags #{:quick}
                                             :dispatch {:dispatcher "quick" :candidates {:tags [:personal]}}})
          (let [original (loader/load-config! marigold/root filesystem "router reload spec")]
            (marigold/write-model! "personal" {:tags #{:personal}
                                               :dispatch {:dispatcher "quick" :candidates {:tags [:personal]}}})
            (let [errors (:errors (loader/load-config-result {:root marigold/root :fs filesystem}))]
              (should (some #(re-find #"router loop" (:value %)) errors)))
            (should-throw clojure.lang.ExceptionInfo
                          (loader/load-config! marigold/root filesystem "router reload spec"))
            (should= original (loader/snapshot "router reload spec"))))))))

(describe "dispatch candidate forms"
  (it "accepts all models"
    (let [{:keys [errors warnings]} (sut/check-crew-model-aliases
                                    {:config {:crew {"cordelia" {:dispatch {:candidates :all}}}}})]
      (should= [] errors)
      (should= "crew :dispatch is deprecated; migrate to :model :<router>"
               (:value (first warnings)))))
  (it "warns when no configured model carries a requested tag"
    (let [{:keys [errors warnings]} (sut/check-crew-model-aliases
                                      {:config {:crew {"cordelia" {:dispatch {:candidates {:tags [:deep]}}}}
                                                :models {"quick" {:tags #{:quick}}}}})]
      (should= [] errors)
      (should= "crew.cordelia.dispatch.candidates" (:key (first warnings)))))
  (it "rejects non-keyword tags"
    (let [{:keys [errors]} (sut/check-crew-model-aliases
                             {:config {:crew {"cordelia" {:dispatch {:candidates {:tags ["deep"]}}}}}})]
      (should= "crew.cordelia.dispatch.candidates" (:key (first errors)))))
  (it "rejects an unknown form with the three accepted forms in the message"
    (let [{:keys [errors]} (sut/check-crew-model-aliases
                             {:config {:crew {"cordelia" {:dispatch {:candidates :unknown}}}}})]
      (should= "crew.cordelia.dispatch.candidates" (:key (first errors)))
      (should (re-find #"vector.*\{:tags.*:all" (:value (first errors)))))))

(describe "router validation completeness"
  (it "warns when dispatcher and candidates use different provider accounts"
    (let [cfg {:models {"quick" {:model "haiku" :provider "personal"}
                        "scholar" {:model "opus" :provider "work"}
                        "auto" {:dispatch {:dispatcher "quick" :candidates ["scholar"]}}}}
          warnings (:warnings (sut/check-crew-model-aliases {:config cfg}))]
      (should (some #(and (= "models.auto.dispatch" (:key %))
                         (re-find #"different provider accounts" (:value %))) warnings))))
  (it "rejects a router with no path to a concrete model"
    (let [cfg {:models {"auto" {:dispatch {:dispatcher "empty" :candidates ["empty"]}}
                        "empty" {:dispatch {:dispatcher "ghost" :candidates []}}}}
          errors (:errors (sut/check-crew-model-aliases {:config cfg}))]
      (should (some #(and (= "models.auto.dispatch" (:key %))
                         (= "router chain has no concrete model" (:value %))) errors))))
  )

(describe "System One model role"
  (it "rejects a decision-only model as a crew model or routing candidate"
    (let [config {:models {"augur" {:model "augur-1" :provider "grover" :api :system-one}
                           "sprint" {:model "sprint-wire" :provider "grover"}}
                  :crew {"cordelia" {:model "augur" :dispatch {:dispatcher "sprint" :candidates ["augur"]}}}}
          errors (:errors (sut/check-crew-model-aliases {:config config}))]
      (should (some #(= "crew.cordelia.model" (:key %)) errors))
      (should (some #(= "crew.cordelia.dispatch.candidates[0]" (:key %)) errors)))))

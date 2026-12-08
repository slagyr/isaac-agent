(ns isaac.agent.config.schema-spec
  (:require
    [c3kit.apron.schema :as schema]
    [isaac.agent.config.schema.root :as sut]
    [isaac.foundation.config.validation-lexicon :as validation-lexicon]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.marigold :as marigold]
    [isaac.agent.marigold.agent :as marigold-agent]
    [isaac.foundation.module.loader :as module-loader]
    [isaac.foundation.nexus :as nexus]
    [isaac.foundation.schema.lexicon :as lexicon]
    [isaac.foundation.schema.registered-in :as registered-in]
    [speclj.core :refer :all]))

(def ^:private test-model-id marigold/helm-mark-iii)
(def ^:private test-provider-id marigold/helm-systems)

(defn- runtime-spec [spec]
  (sut/strip-validation-annotations spec))

(defn- with-config-schema-bindings [f]
  (binding [registered-in/*module-index*      (module-loader/builtin-index)
            validation-lexicon/*config* {:crew      {"main" {}}
                                         :models    {test-model-id {}}
                                         :providers {test-provider-id {}}}]
    (f)))

(describe "config schema"

  (marigold-agent/with-manifest)

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (nexus/-with-nested-nexus {:fs (fs/mem-fs)}
      (with-config-schema-bindings example)))

  (describe "entity conformance"

    (it "defaults conforms keyword ids to strings"
      (should= {:frequencies {:crew "main"} :crew {:model test-model-id}}
               (lexicon/conform (runtime-spec sut/defaults)
                                {:frequencies {:crew :main} :crew {:model (keyword test-model-id)}})))

    (it "requires a default crew without supplying an implicit identity"
      (let [crew-spec (get-in sut/defaults [:schema :frequencies :schema :crew])]
        (should (:required crew-spec))
        (should-not (contains? crew-spec :default))))

    (it "each :defaults section is its entity's schema, never a required one"
      (should= :int (get-in sut/defaults [:schema :provider :schema :effort :type]))
      (should= :keyword (get-in sut/defaults [:schema :crew :schema :context-mode :type]))
      (should-be-nil (get-in sut/defaults [:schema :model :schema :provider :required])))

    (it "the flat :defaults keys are retired, each naming its new path"
      (should= [[:retired? "use :defaults :provider :effort"]]
               (get-in sut/defaults [:schema :effort :validations]))
      (should= [[:retired? "use :defaults :provider :retry-after-ms"]]
               (get-in sut/defaults [:schema :provider-retry-after-ms :validations])))

    (it "defaults conforms provider stream-idle-timeout-ms"
      ;; apron 3.2.1's :default now fills the provider entity's other two
      ;; retry-ms fields alongside the explicit override (isaac-dnib).
      (should= {:provider {:stream-idle-timeout-ms 100 :retry-after-ms 1800000 :auth-retry-ms 300000}}
               (lexicon/conform (runtime-spec sut/defaults)
                                {:provider {:stream-idle-timeout-ms 100}})))

    (it "crew conforms with tools nested"
      (should= {:id    marigold/first-mate
                :model test-model-id
                :soul  "You are Cordelia."
                :tools {:allow       [:fs/read :fs/write]
                        :directories {:allow [:cwd "/tmp/playground"]}}}
               (lexicon/conform (runtime-spec sut/crew)
                                {:id    (keyword marigold/first-mate)
                                 :model (keyword test-model-id)
                                 :soul  "You are Cordelia."
                                 :tools {:allow       [:fs/read :fs/write]
                                         :directories {:allow [:cwd "/tmp/playground"]}}})))

    (it "crew and router accept dispatch guidance"
      (should= "Send lighthouse work to scholar"
               (get-in (lexicon/conform (runtime-spec sut/crew)
                                       {:dispatch {:dispatcher (keyword test-model-id)
                                                   :guidance "Send lighthouse work to scholar"}})
                       [:dispatch :guidance]))
      (should= "Prefer sprint for questions"
               (get-in (lexicon/conform (runtime-spec sut/model)
                                       {:dispatch {:dispatcher (keyword test-model-id)
                                                   :guidance "Prefer sprint for questions"}})
                       [:dispatch :guidance])))

    (it "crew conforms with context-mode"
      (should= {:context-mode :reset
                :model        test-model-id}
               (lexicon/conform (runtime-spec sut/crew)
                                {:context-mode :reset
                                 :model        (keyword test-model-id)})))

    (it "crew rejects retired max-in-flight with the bean in the validation message"
      (let [result (lexicon/conform sut/crew {:max-in-flight 3})]
        (should (schema/error? result))
        (should= "retired; the crew-wide in-flight cap is gone (isaac-ximd); turns serialize per session only"
                 (get-in (schema/message-map result) [:max-in-flight]))))

    (it "crew conforms with tags"
      (should= {:tags #{:project/chess :role/worker}}
               (lexicon/conform (runtime-spec sut/crew)
                                {:tags #{:role/worker :project/chess}})))

    (it "crew conforms with session observers"
      (should= {:observers [:logbook]}
               (lexicon/conform (runtime-spec sut/crew) {:observers [:logbook]})))

    (it "crew conforms an ordered model-fallback of known model ids"
      (binding [validation-lexicon/*config* {:models {test-model-id {}
                                                      "relay" {}}}]
        (let [result (lexicon/conform sut/crew {:model test-model-id
                                                :model-fallback [:relay]})]
          (should-not (schema/error? result))
          (should= ["relay"] (:model-fallback result)))))

    (it "crew rejects a model-fallback id that does not exist"
      (let [result (lexicon/conform sut/crew {:model-fallback ["ghost"]})]
        (should (schema/error? result))))

    (it "defaults.tools conforms max-lines and max-bytes"
      (should= {:tools {:max-lines 500 :max-bytes 131072}}
               (lexicon/conform (runtime-spec sut/defaults)
                                {:tools {:max-lines 500 :max-bytes 131072}})))

    (it "root tools keys that became crew defaults are retired"
      (should= [[:retired? "use :defaults :crew :tools :max-parallel"]]
               (get-in sut/field-tools [:schema :max-parallel :validations]))
      (should= [[:retired? "use :defaults :tools"]]
               (get-in sut/field-tools [:schema :defaults :validations]))
      (should= [[:retired? "use :defaults :crew :tools :allow"]]
               (get-in sut/field-tools [:schema :allow :validations])))

    (it "conforms named exec environment keys"
      (should= {:exec {:forward-env ["HARBOR_TOKEN"]}}
               (lexicon/conform (runtime-spec sut/field-tools)
                                {:exec {:forward-env ["HARBOR_TOKEN"]}})))

    (it "rejects non-string exec environment keys"
      (should (schema/error? (schema/validate (:schema (runtime-spec sut/field-tools))
                                              {:exec {:forward-env [42]}}))))

    (it "defaults.crew.tools conforms max-parallel"
      (should= {:crew {:tools {:max-parallel 2}}}
               (lexicon/conform (runtime-spec sut/defaults)
                                {:crew {:tools {:max-parallel 2}}})))

    (it "defaults.crew.tools.allow :all conforms as the policy keyword, not a seq"
      (should= {:crew {:tools {:allow :all}}}
               (lexicon/conform (runtime-spec sut/defaults)
                                {:crew {:tools {:allow :all}}})))

    (it "defaults.crew.tools.deny of a namespaced token vector conforms"
      (should= {:crew {:tools {:deny [:exec/run]}}}
               (lexicon/conform (runtime-spec sut/defaults)
                                {:crew {:tools {:deny [:exec/run]}}})))

    (it "crew tools.allow :all conforms as the policy keyword"
      (let [result (lexicon/conform (runtime-spec sut/crew)
                                    {:tools {:allow :all}})]
        (should-not (schema/error? result))
        (should= :all (get-in result [:tools :allow]))))

    (it "crew tools.deny :all then allow memory/* conforms"
      (let [result (lexicon/conform (runtime-spec sut/crew)
                                    {:tools {:deny :all :allow [:memory/*]}})]
        (should-not (schema/error? result))
        (should= :all (get-in result [:tools :deny]))
        (should= [:memory/*] (get-in result [:tools :allow]))))

    (it "model conforms with all required + optional fields"
      (should= {:id test-model-id :model marigold/helm-mark-iii :provider test-provider-id :context-window 128000}
               (lexicon/conform (runtime-spec sut/model)
                                {:id             (keyword test-model-id)
                                 :model          marigold/helm-mark-iii
                                 :provider       (keyword test-provider-id)
                                 :context-window 128000})))

    (it "provider conforms including string-to-string headers"
      ;; apron 3.2.1's :default fills the three retry-ms fields (isaac-dnib).
      (should= {:base-url "https://api" :api marigold/helm-api :auth "oauth-device" :headers {"X-Foo" "bar"}
                :stream-idle-timeout-ms 90000 :retry-after-ms 1800000 :auth-retry-ms 300000}
               (lexicon/conform (runtime-spec sut/provider)
                                {:base-url "https://api"
                                 :api      marigold/helm-api
                                 :auth     "oauth-device"
                                 :headers  {"X-Foo" "bar"}})))

    (it "provider conforms stream-idle-timeout-ms override"
      (should= {:stream-idle-timeout-ms 45000 :retry-after-ms 1800000 :auth-retry-ms 300000}
               (lexicon/conform (runtime-spec sut/provider)
                                {:stream-idle-timeout-ms 45000})))

    (it "provider conforms including oauth descriptor metadata"
      (should= {:base-url "https://api.x.ai/v1"
                :api marigold/helm-api
                :auth "oauth-device"
                :stream-idle-timeout-ms 90000
                :retry-after-ms 1800000
                :auth-retry-ms 300000
                :oauth {:issuer "https://auth.x.ai"
                        :client-id "grok-client"
                        :device-path "/oauth2/device/code"
                        :token-path "/oauth2/token"
                        :verification-url "https://accounts.x.ai/oauth2/device"
                        :flow :oidc-device-code
                        :scope "api:access offline_access"}}
               (lexicon/conform (runtime-spec sut/provider)
                                {:base-url "https://api.x.ai/v1"
                                 :api marigold/helm-api
                                 :auth "oauth-device"
                                 :oauth {:issuer "https://auth.x.ai"
                                         :client-id "grok-client"
                                         :device-path "/oauth2/device/code"
                                         :token-path "/oauth2/token"
                                         :verification-url "https://accounts.x.ai/oauth2/device"
                                         :flow :oidc-device-code
                                         :scope "api:access offline_access"}}))))

  (describe "custom validation"

    (it "tools directories rejects a keyword other than :cwd or :quarters"
      (let [result (lexicon/conform sut/tools {:directories {:allow [:not-cwd]}})]
        (should (schema/error? result))))

    (it "tools directories rejects the retired :role token"
      (let [result (lexicon/conform sut/tools {:directories {:allow [:role]}})]
        (should (schema/error? result))))

    (it "tools directories accepts acknowledgement beside allow"
      (let [result (lexicon/conform (runtime-spec sut/tools)
                                    {:directories {:allow [:cwd]
                                                   :acknowledge-broad? true}})]
        (should-not (schema/error? result))
        (should= true (get-in result [:directories :acknowledge-broad?]))))

    (it "tools directories accepts :cwd and :quarters"
      (let [result (lexicon/conform (runtime-spec sut/tools) {:directories {:allow [:cwd :quarters]}})]
        (should-not (schema/error? result))))

    (it "tools directories rejects non-keyword non-string entries"
      (let [result (lexicon/conform sut/tools {:directories {:allow [42]}})]
        (should (schema/error? result))))

    (it "crew accepts an absolute cwd path"
      (let [result (lexicon/conform (runtime-spec sut/crew) {:cwd "/lab/world-domination"})]
        (should-not (schema/error? result))
        (should= "/lab/world-domination" (:cwd result))))

    (it "crew rejects a relative cwd path"
      (let [result (lexicon/conform sut/crew {:cwd "cheese-helmets"})]
        (should (schema/error? result))
        (should= "must be an absolute path"
                 (get-in (schema/message-map result) [:cwd]))))

    (it "crew allows nil cwd"
      (let [result (lexicon/conform (runtime-spec sut/crew) {})]
        (should-not (schema/error? result))
        (should-be-nil (:cwd result))))

    (it "crew rejects non-keyword tags"
      (let [result (lexicon/conform sut/crew {:tags #{"worker"}})]
        (should (schema/error? result))
        (should= "must be a set of keywords"
                 (get-in (schema/message-map result) [:tags]))))))

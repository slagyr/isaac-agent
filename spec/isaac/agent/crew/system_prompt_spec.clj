(ns isaac.agent.crew.system-prompt-spec
  (:require
    [isaac.agent.crew.system-prompt :as sut]
    [isaac.agent.drive.request :as request]
    [isaac.agent.drive.tools-config :as tools]
    [isaac.agent.llm.prompt.system :as system]
    [isaac.agent.session.store.spi :as store]
    [isaac.foundation.config.env :as env]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer [around describe it should= should-contain should-not-contain]]))

(def config {:crew {"engineer" {:soul "You are the engineer."}}})
(def session {:id "bridge" :crew "engineer" :cwd "/deck" :nonce "private-nonce"})

(describe "crew system prompt preview"
  (around [it] (nexus/-with-nested-nexus {:fs (fs/mem-fs)} (it)))

  (it "renders the same prefix as an ordinary turn with a placeholder nonce"
    (let [calls (atom [])
          factory (fn [facts]
                    (swap! calls conj (select-keys facts [:session-key :cwd]))
                    {:text "Lights on."})
          index {:fixture {:manifest {:isaac.agent/system-sections {:light {:factory factory}}}}}
          cfg (assoc config :module-index index)
          charge {:config cfg :crew "engineer" :crew-members (:crew cfg)
                  :module-index index :session-key "bridge" :cwd "/deck"}
          turn (request/build-turn charge)
          live (system/compose {:crew "engineer" :session-name "bridge" :nonce "<redacted>"
                                :soul "You are the engineer." :sections (:sections turn)
                                :tools (tools/active-tools nil (:allowed-tools turn) index)})]
      (reset! calls [])
      (let [preview (sut/preview cfg "/ship" "engineer" session)]
        (should= [{:session-key "bridge" :cwd "/deck"}] @calls)
        (should= (system/render live) (system/render preview))
        (should= [:soul :light :parallel-tool-calls :session-identity :injection-guard :timer-reminder]
                 (mapv :id preview))
        (should-not-contain "private-nonce" (system/render preview)))))

  (it "applies the live child session restriction before selecting tool guidance"
    (with-redefs [tools/allowed-tool-names (constantly #{"subagent__spawn"})
                  tools/active-tools (fn [_ allowed _] (vec allowed))]
      (let [ids #(mapv :id (sut/preview config "/ship" "engineer" %))]
        (should-contain :subagent-delegation (ids session))
        (should-not-contain :subagent-delegation (ids (assoc session :parent "watch"))))))

  (it "includes permitted built-in guidance in a fresh standalone CLI"
    (let [cfg (assoc-in config [:crew "engineer" :tools :allow] [:exec/run])
          out (with-out-str (should= 0 (sut/run {:config cfg :root "/ship"}
                                                 ["engineer" "--sections"])))]
      (should-contain "background-commands" out)
      (should-not-contain "subagent-delegation" out)))

  (it "masks environment values and session nonces even when repeated in section text"
    (fs/spit (fs/instance) "/ship/isaac.edn" "${SHIP_KEY}")
    (let [cfg (assoc-in config [:crew "engineer" :soul] "Hello sensitive-key and private-nonce.")
          opts {:root "/ship" :config cfg :load-result {:config cfg :sources ["isaac.edn"]}}]
      (with-redefs [env/env (fn [token] (when (= token "SHIP_KEY") "sensitive-key"))
                    store/registered-store (constantly :test)
                    store/get-session (fn [_ _] session)]
        (let [out (with-out-str (should= 0 (sut/run opts ["engineer" "--session" "bridge"])))]
          (should-contain "Hello" out)
          (should-not-contain "sensitive-key" out)
          (should-not-contain "private-nonce" out)))))

  (it "reads a legacy session without initializing its nonce or loading transcript entries"
    (with-redefs [store/registered-store (constantly :test)
                  store/get-session (fn [_ _] (dissoc session :nonce))]
      (let [out (with-out-str (should= 0 (sut/run {:config config :root "/ship"}
                                                   ["engineer" "--session" "bridge"])))]
        (should-contain "Session: bridge" out)
        (should-contain "nonce: <redacted>" out)))))

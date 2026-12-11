(ns isaac.agent.api-spec
  (:require
    [isaac.agent.api :as sut]
    [isaac.agent.identifiers-spec :as fixture]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.module.loader :as module-loader]
    [isaac.agent.bridge.core]
    [isaac.agent.comm.protocol :as comm-impl]
    [isaac.agent.comm.registry :as registry]
    [isaac.foundation.reconfigurable :as reconfigurable]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.naming :as naming]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.session.store.sidecar :as sidecar-store]
    [isaac.agent.session.store.memory :as memory]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer [around describe it should should-not should=]]))

(describe "isaac.agent.api"

  (describe "Comm"

    (it "re-exports the same named protocol"
      (should= (:name comm-impl/Comm) (:name sut/Comm))
      (should= (set (keys (:sigs comm-impl/Comm))) (set (keys (:sigs sut/Comm)))))

    (it "a type implementing api/Comm satisfies api/Comm"
      (let [r (reify sut/Comm
                (on-turn-start [_ _ _] nil)
                (on-turn-end [_ _ _] nil)
                (on-cycle-start [_ _ _] nil)
                (on-cycle-end [_ _ _ _] nil)
                (on-chatter [_ _ _ _] nil)
                (on-reckoning [_ _ _ _] nil)
                (on-aside [_ _ _ _] nil)
                (on-reply [_ _ _] nil)
                (on-tool-call [_ _ _] nil)
                (on-tool-cancel [_ _ _] nil)
                (on-tool-result [_ _ _ _] nil)
                (on-tool-progress [_ _ _ _] nil)
                (on-bulletin [_ _ _] nil)
                (on-exhausted [_ _ _] :stop)
                (send! [_ _] {:ok false}))]
        (should (satisfies? sut/Comm r)))))

  (describe "Reconfigurable"

    (it "re-exports the public protocol"
      (should= (:name reconfigurable/Reconfigurable) (:name sut/Reconfigurable))
      (should= (set (keys (:sigs reconfigurable/Reconfigurable)))
               (set (keys (:sigs sut/Reconfigurable)))))

    (it "a type implementing api/Reconfigurable satisfies api/Reconfigurable"
      (let [r (reify sut/Reconfigurable
                (on-load [_ _] :loaded)
                (on-config-change! [_ _ _] :changed)
                (on-unload [_ _] :unloaded))]
        (should (satisfies? sut/Reconfigurable r)))))

  (describe "comm registry delegates"

    #_{:clj-kondo/ignore [:unresolved-symbol]}
    (around [example]
      (binding [registry/*registry* (atom (registry/fresh-registry))]
        (example)))

    (it "register-comm! delegates to comm.registry"
      (sut/register-comm! "parrot" identity)
      (should (registry/registered? "parrot")))

    (it "comm-registered? delegates to comm.registry"
      (registry/register-factory! "parrot" identity)
      (should (sut/comm-registered? "parrot"))
      (should-not (sut/comm-registered? "ghost"))))

  (describe "session delegates"

    (it "create-session! delegates to session store"
      (let [called (atom nil)]
        (with-redefs [sidecar-store/create-store (fn [root] [:store root])
                      store/open-session!      (fn [& args] (reset! called (vec args)) {:id "s1"})]
          (sut/create-session! "/sdir" "my-session" {:crew "main"}))
        (should= [[:store "/sdir"] "my-session" {:crew "main"}] @called)))

    (it "create-session! passes a title to the store"
      (let [called (atom nil)]
        (with-redefs [store/create (fn [_] :store)
                      store/open-session! (fn [& args] (reset! called (vec args)) {:id "s1"})]
          (sut/create-session! "/sdir" "s1" {:title "Beacon maintenance"}))
        (should= [:store "s1" {:title "Beacon maintenance"}] @called)))

    (it "get-session delegates to session store"
      (let [called (atom nil)]
        (with-redefs [sidecar-store/create-store (fn [root] [:store root])
                      store/get-session       (fn [session-store id] (reset! called [session-store id]) {:id "s1"})]
          (sut/get-session "/sdir" "my-session"))
        (should= [[:store "/sdir"] "my-session"] @called))))

  (it "create-session! uses the installed runtime session store"
    (let [session-store (memory/create-store "/tmp/api-spec")]
      (nexus/-with-nexus {:root "/tmp/api-spec" :sessions {:store session-store} :fs (fs/mem-fs)}
        (sut/create-session! "api-session" {:crew "main"})
        (should= "main" (:crew (store/get-session session-store "api-session"))))))

  (it "create-session! names an unnamed session from the naming strategy before the policy sees it"
    (let [session-store (memory/create-store "/tmp/api-spec")
          strategy      (reify naming/NameStrategy (generate [_] "quiet-otter"))]
      (nexus/-with-nexus {:root "/tmp/api-spec"
                          :sessions {:store session-store :naming-strategy strategy}
                          :fs (fs/mem-fs)}
        (let [entry (sut/create-session! nil {:crew "main"})]
          (should= "quiet-otter" (:id entry))
          (should= "main" (:crew (store/get-session session-store "quiet-otter")))))))

  (it "create-session! hands the policy the name the caller supplied"
    (let [session-store (memory/create-store "/tmp/api-spec")
          strategy      (reify naming/NameStrategy (generate [_] "quiet-otter"))]
      (nexus/-with-nexus {:root "/tmp/api-spec"
                          :sessions {:store session-store :naming-strategy strategy}
                          :fs (fs/mem-fs)}
        (let [entry (sut/create-session! "friday-debug" {:crew "main"})]
          (should= "friday-debug" (:id entry))
          (should-not (store/get-session session-store "quiet-otter"))))))

  (it "dispatch! forwards the installed runtime to bridge dispatch"
    (let [captured (atom nil)]
      (nexus/-with-nexus {:root "/tmp/api-spec" :sessions {:store :runtime-store} :fs (fs/mem-fs)}
        (with-redefs [isaac.agent.bridge.core/dispatch! (fn [request]
                                                    (reset! captured request)
                                                    {:ok true})]
          (sut/dispatch! {:session-key "s" :input "hi"})
          (should= "/tmp/api-spec" (:root @captured))
          (should= :runtime-store (get-in @captured [:sessions :store])))))))

(describe "comm identity lookup"
  (it "names Cordelia using the installed almanac and leaves unknown handles unchanged"
    (with-redefs [loader/snapshot (fn [& _] {:module-index fixture/index})
                  module-loader/activate! (fn [& _] nil)]
      (should= {:kind :contact :id "cordelia" :authenticated false}
               (sut/identify {:kind :handle :comm :logbook :id "cordelia-7" :authenticated false}))
      (let [unknown {:kind :handle :comm :logbook :id "stranger-1"}]
        (should= unknown (sut/identify unknown)))))
  (it "returns the handle when the fog identifier throws"
    (let [handle {:kind :handle :comm :logbook :id "stranger-1"}
          index {:isaac.roster.fog {:manifest {:isaac.agent/identifiers
                                               {:fog {:factory 'isaac.agent.identifiers-spec/fail}}}}}]
      (with-redefs [loader/snapshot (fn [& _] {:module-index index})
                    module-loader/activate! (fn [& _] nil)]
        (should= handle (sut/identify handle))))))

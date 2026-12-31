(ns isaac.agent.features.helpers.system-prompt
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [gherclj.core :as g]
    [isaac.agent.llm.api.grover :as grover]
    [isaac.agent.llm.prompt.system :as system]
    [isaac.agent.session.session-steps :as session-steps]
    [isaac.foundation.config.config-steps :as config-steps]))

(defn- count-calls [calls module factory-symbol]
  (let [v (requiring-resolve factory-symbol)
        factory @v]
    [v (fn [facts]
         (swap! calls update module (fnil inc 0))
         (factory facts))]))

(defn- counted-factories [calls]
  (into {} [(count-calls calls :isaac.section.beacon 'isaac.section.beacon/section)
            (count-calls calls :isaac.section.lantern 'isaac.section.lantern/section)]))

(defn observe-next-composition! []
  (let [compositions (atom [])
        calls        (atom {})]
    (g/assoc! :system-prompt-observation {:compositions compositions :calls calls})
    (g/assoc! :around-next-send
              (fn [send!]
                (let [compose system/compose
                      observe (fn [facts]
                                (let [sections (compose facts)]
                                  (swap! compositions conj {:crew (:crew facts) :session-name (:session-name facts)
                                                            :nonce (:nonce facts) :sections sections})
                                  sections))]
                  (with-redefs-fn (assoc (counted-factories calls) #'system/compose observe) send!))))))

(defn- observation []
  (session-steps/await-turn!)
  (g/get :system-prompt-observation))

(defn composed-matches-wire []
  (let [{:keys [compositions calls]} (observation)
        [{:keys [sections nonce session-name crew]} :as live] (filterv :session-name @compositions)
        wire     (get-in (grover/last-provider-request) [:body :system 0])
        guard    (some #(when (= :injection-guard (:id %)) (:text %)) sections)
        rendered (with-redefs-fn (counted-factories calls) #(system/render sections))]
    (g/should= 1 (count live))
    (g/should= "greenhouse" session-name)
    (g/should= "hieronymus" crew)
    (g/should= "ephemeral" (get-in wire [:cache_control :type]))
    (g/should (and (seq nonce) (str/includes? (or guard "") nonce)))
    (g/should (= rendered (:text wire)))))

(defn composed-sections-in-order [table]
  (let [{:keys [sections crew]} (some #(when (:session-name %) %) @(:compositions (observation)))
        ids (set (map (comp keyword first) (:rows table)))
        relevant (filter #(ids (:id %)) sections)]
    (g/should= (mapv (comp keyword first) (:rows table)) (mapv :id relevant))
    (doseq [[[id fragment] section] (map vector (:rows table) relevant)]
      (g/should (str/includes? (:text section) fragment))
      (case id
        "soul" (g/should= {:kind :crew :crew crew} (:origin section))
        "rules" (g/should= :workspace (get-in section [:origin :kind]))
        nil))))

(defn composed-agent-markdown [table]
  (let [live (filter :session-name @(:compositions (observation)))
        sections (filter #(= :isaac.agent (get-in % [:origin :module])) (:sections (first live)))]
    (g/should= 1 (count live))
    (g/should= (mapv (comp keyword first) (:rows table)) (mapv :id sections))
    (doseq [[[_ file] section] (map vector (:rows table) sections)]
      (let [path (str "isaac/agent/system-prompt/" file)]
        (g/should= {:kind :module :module :isaac.agent :resource path} (:origin section))
        (g/should= (str/trim-newline (slurp (io/resource path) :encoding "UTF-8")) (:text section))))))

(defn composed-module-contributions [table]
  (let [{:keys [compositions calls]} (observation)
        origins (into {} (map (juxt :id :origin)) (:sections (some #(when (:session-name %) %) @compositions)))]
    (doseq [[id module expected-calls] (:rows table)]
      (g/should= {:kind :module :module (keyword module)} (get origins (keyword id)))
      (g/should= (parse-long expected-calls) (get @calls (keyword module))))))

(defn duplicate-section-reported [section module-a module-b]
  (let [errors (:errors (config-steps/load-result))]
    (g/should (some (fn [{:keys [key value]}]
                      (and (= (str "system-sections." section) key)
                           (string? value)
                           (str/includes? value module-a)
                           (str/includes? value module-b)))
                    errors))))

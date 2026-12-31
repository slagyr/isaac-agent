(ns isaac.agent.llm.turn-instructions
  "Packaged Agent guidance. Read once when the namespace loads."
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]))

(defn resource-path [id]
  (str "isaac/agent/system-prompt/" (name id) ".md"))

(defn- read-guidance [id]
  (let [path (resource-path id)
        url  (or (io/resource path)
                 (throw (ex-info "Missing Agent system prompt resource" {:resource path})))]
    (str/trim-newline (slurp url :encoding "UTF-8"))))

(def parallel-tool-calls-hint (read-guidance :parallel-tool-calls))
(def background-command-hint (read-guidance :background-commands))
(def foreground-command-hint (read-guidance :foreground-commands))
(def subagent-delegation-hint (read-guidance :subagent-delegation))

(defn has-tool? [tools tool-name]
  (boolean (some #(= tool-name (if (map? %) (:name %) (str %))) tools)))

(defn spawn-tool?
  "True when the tool list (definitions or names) includes subagent__spawn."
  [tools]
  (has-tool? tools "subagent__spawn"))

(ns isaac.agent.tool.comm-say
  "Speaking to the person in the turn's own conversation before the turn ends.
   Models may return the text they write between tool calls only as a summary;
   a tool argument arrives word for word (isaac-nczk)."
  (:require
    [clojure.string :as str]))

(def tool-name "comm__say")

(def ^:private description
  (str "Say something to the person in this conversation now, before your turn ends. "
       "They read exactly these words, as a message from you. "
       "Text you write between tool calls may reach them only as a summary, or not at all, "
       "so use this for what they should read before you finish: a finding, a question, "
       "or a part they asked to see along the way. "
       "Don't use it to narrate routine steps, to repeat yourself, or for your final answer: "
       "end the turn with that as ordinary text."))

(defn comm-say-tool [{say! :say! :as args}]
  (let [text (get args "text" (:text args))]
    (cond
      (or (not (string? text)) (str/blank? text))
      {:isError true :error "text is required"}

      (nil? say!)
      {:isError true :error "nobody is listening to this turn; put it in your final answer"}

      :else
      (do (say! text)
          {:result "Said."}))))

(defn comm-say-tool-factory [_]
  {:context     #{:say!}
   :description description
   :parameters  {:type       "object"
                 :properties {"text" {:type "string" :description "What to say, word for word"}}
                 :required   ["text"]}
   :handler     #'comm-say-tool})

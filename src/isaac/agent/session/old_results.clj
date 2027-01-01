(ns isaac.agent.session.old-results
  "A tool result rides in every later request of its session, long after the reply that needed it.
   Once a whole turn has passed, a long one is sent as its start and its end. Only what is sent
   changes: the stored transcript keeps the whole result."
  (:require
    [clojure.string :as str]
    [isaac.agent.session.transcript :as transcript]))

(def default-max-chars 2000)

(defn- user-entry? [entry]
  (= "user" (get-in entry [:message :role])))

(defn- old-count
  "How many entries come before the turn that came before this one. Cutting there, and never nearer,
   leaves everything before it as it was last sent, so a provider's cache of it still holds."
  [entries]
  (or (->> (range (dec (count entries)) -1 -1)
           (filter #(user-entry? (nth entries %)))
           second)
      0))

(defn- guidance-calls
  "Ids of the calls that loaded a skill. What a skill says holds for the rest of the session."
  [entries]
  (into #{} (comp (mapcat (comp transcript/tool-calls :message))
                  (filter #(= "prompt__load" (:name %)))
                  (map :id))
        entries))

(defn- shorten-text [text max-chars]
  (let [half (quot max-chars 2)
        cut  (- (count text) (* 2 half))]
    (str (subs text 0 half)
         "\n... [ " cut " characters of this old result left out; run the tool again if you need them ] ...\n"
         (subs text (- (count text) half)))))

(defn- shorten [max-chars whole? {:keys [message] :as entry}]
  (let [text (:content message)]
    (if (and (= "toolResult" (:role message))
             (string? text)
             (> (count text) max-chars)
             (not (whole? (or (:toolCallId message) (:id message)))))
      (assoc-in entry [:message :content] (shorten-text text max-chars))
      entry)))

(defn shorten-old
  "The transcript as it should be sent."
  [transcript max-chars]
  (let [entries   (vec transcript)
        max-chars (or max-chars default-max-chars)
        whole?    (guidance-calls entries)]
    (into (mapv #(shorten max-chars whole? %) (subvec entries 0 (old-count entries)))
          (subvec entries (old-count entries)))))

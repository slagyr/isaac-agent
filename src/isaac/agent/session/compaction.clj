(ns isaac.agent.session.compaction
  (:require
    [clojure.string :as str]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.fs :as fs]
    [isaac.agent.llm.api.protocol :as llm]
    [isaac.agent.llm.prompt.builder :as prompt-builder]
    [isaac.foundation.logger :as log]
    [isaac.agent.session.context :as session-ctx]
    [isaac.agent.session.compaction-schema :as compaction-schema]
    [isaac.foundation.nexus :as nexus]

    [isaac.agent.session.context-mode :as context-mode]
    [isaac.agent.session.size-ratio :as size-ratio]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.session.transcript :as transcript]
    [isaac.agent.tool.builtin :as builtin]
    [isaac.agent.tool.registry :as tool-registry]))

;; region ----- Policy / Schema -----

(def config-schema compaction-schema/config-schema)

(defn default-threshold [window]
  (session-ctx/default-threshold window))

(defn default-head [window]
  (session-ctx/default-head window))

(defn resolve-config [session-entry context-window]
  (session-ctx/resolve-compaction-config {} session-entry {:crew-cfg {} :model-cfg {} :provider-cfg {}} context-window))

(defn- tally-history-entries [transcript]
  (remove #(contains? #{"session" "ack"} (:type %)) (or transcript [])))

(defn- assistant-output? [entry]
  (= "assistant" (get-in entry [:message :role])))

(defn- entries-after [transcript after-id]
  (if after-id
    (->> (tally-history-entries transcript)
         (drop-while #(not= after-id (:id %)))
         rest)
    []))

(defn- countable-after
  "Entries since the tally cursor whose tokens are not already counted
   elsewhere. :last-output-tokens holds the output of the response that moved
   the cursor — that is the FIRST assistant entry after it, and only that one.
   Every later assistant entry is history the next request carries and nothing
   else counts, so dropping them all is how a session's own replies stop being
   counted the moment the cursor goes stale (isaac-166j)."
  [entries]
  (let [[before from-first] (split-with (complement assistant-output?) entries)]
    (concat before (rest from-first))))

(defn- stamped-sum [entries]
  (reduce + 0 (map #(or (:tokens %) 0) entries)))

(defn- pending-input-tokens [input]
  (let [s (str input)]
    (if (str/blank? s)
      0
      (llm/chars->tokens (count s)))))

(defn transcript-floor
  "What the active transcript demonstrably holds: every history entry's stamped
   :tokens, assistant output included, because all of it rides in the next
   request. The running tally can drift below this — a splice re-baselines to
   the kept tail, a provider that reports no prompt tokens never re-stamps, a
   refused request reports zeros — and when it does, this is the honest number.
   The CLI listing uses it so a full session is never shown as empty
   (isaac-166j)."
  [transcript]
  (stamped-sum (tally-history-entries transcript)))

(defn context-gauge
  "Running tally: last prompt tokens + last output tokens + stamped :tokens of
   entries appended since that response (not the assistant output itself), plus
   pending user input that is not yet on the transcript.

   Assistant output since the cursor counts: only the reply that moved the
   cursor is already covered by :last-output-tokens. A session that cannot be
   answered must never read as empty, because this gauge is what decides
   whether it is compacted at all.

   The stamps and the pending input are guesses, so `ratio` corrects them. What
   the provider counted is used as it is."
  ([session-entry]
   (context-gauge session-entry nil nil))
  ([session-entry transcript]
   (context-gauge session-entry transcript nil))
  ([session-entry transcript pending-input]
   (context-gauge session-entry transcript pending-input 1.0))
  ([session-entry transcript pending-input ratio]
   (let [last-in  (or (:last-input-tokens session-entry) 0)
         last-out (or (:last-output-tokens session-entry) 0)
         after-id (:tally-after-id session-entry)
         delta    (if after-id
                    (stamped-sum (countable-after (entries-after transcript after-id)))
                    (if (pos? last-in)
                      0
                      (stamped-sum (tally-history-entries transcript))))]
     (+ last-in last-out (size-ratio/scale ratio (+ delta (pending-input-tokens pending-input)))))))

(defn reset-gauge
  "What a :reset request will carry, in transcript tokens: the last user entry
   and nothing before it, because that is exactly what both build paths send
   (turn.clj `execute-llm-turn!` and `rebuild-chat-request`).

   The running tally `context-gauge` reports is the wrong number for a :reset
   session — it measures what is *stored*, which reset discards. Read as a
   context gauge it says a session is nearly full while every request it sends
   is small, and on a session that never compacts it climbs toward the window
   forever (isaac-5nx5)."
  [transcript pending-input]
  (if (str/blank? (str pending-input))
    (stamped-sum (if-let [current (last (or transcript []))] [current] []))
    ;; The turn appends the pending input before it trims, so the one entry the
    ;; request keeps is that input — not the entry the transcript ends on now.
    (pending-input-tokens pending-input)))

(defn should-compact? [gauge session-entry context-window]
  (let [{:keys [threshold]} (resolve-config session-entry context-window)]
    (>= (or gauge 0) (* threshold context-window))))

(defn partial-splice?
  "True when compactable material remains after this splice.
   Chunked splices leave later chunks; :partial marks an oversized-single
   splice whose compactable body itself exceeds the window (not merely
   the summary-prompt floor)."
  [result]
  (boolean (or (:chunked result) (:partial result))))

(defn- transcript-for-estimate [transcript context-mode input]
  (let [transcript (or transcript [])
        transcript (context-mode/select-transcript context-mode transcript)]
    (if (seq input)
      (conj transcript {:type "message" :message {:role "user" :content input}})
      transcript)))

(defn estimate-prompt-tokens
  "Estimate tokens for the outbound prompt from the live transcript (and
   optional pending user input), not lagging session counters."
  [session-key {:keys [session-store charge soul boot-files rules-text skill-menu-text sections
                       context-window model tools nonce guidance origin input
                       transcript context-mode caller provider]
                :or   {soul ""}}]
  (let [start-ns      (System/nanoTime)
        session-store (or session-store (nexus/get-in [:sessions :store]))
        sess          (or session-store
                          (when charge (or (:session-store charge) (store/registered-store)))
                          (when session-store session-store))
        load-ns       (System/nanoTime)
        transcript    (or transcript
                          (when sess (store/get-transcript sess session-key)))
        load-ms       (/ (- (System/nanoTime) load-ns) 1000000.0)
        _             (log/debug :session/transcript-read
                                 :path session-key
                                 :entries (count (or transcript []))
                                 :bytes 0
                                 :elapsed-ms load-ms)
        transcript    (transcript-for-estimate transcript context-mode input)
        build-ns      (System/nanoTime)
        prompt        (prompt-builder/build {:soul              soul
                                             :boot-files        boot-files
                                             :rules-text        rules-text
                                             :skill-menu-text   skill-menu-text
                                             :sections          sections
                                             :nonce             nonce
                                             :guidance          guidance
                                             :origin            origin
                                             :transcript        transcript
                                             :model             model
                                             :tools                        tools
                                              :include-tool-batching-hint? false})
        build-ms      (/ (- (System/nanoTime) build-ns) 1000000.0)
        entry         (when sess (store/get-session sess session-key))
        ratio         (size-ratio/ratio entry (some-> provider llm/display-name) model)
        estimate      (size-ratio/scale ratio (prompt-builder/estimate-tokens prompt))
        elapsed-ms    (/ (- (System/nanoTime) start-ns) 1000000.0)]
    (log/debug :session/token-estimate
               :caller caller
               :elapsed-ms elapsed-ms
               :load-ms load-ms
               :build-ms build-ms)
    estimate))

(defn compaction-target [entries {:keys [strategy head]} context-window]
  (let [tokens*     (mapv :tokens entries)
        head-tokens (* head context-window)]
    (case strategy
      :rubberband
      {:compact-count        (count entries)
       :first-kept-entry-id  nil
       :tokens-before        (reduce + 0 tokens*)}

      :slinky
      (loop [idx        (dec (count entries))
             head-size  0]
        (if (or (neg? idx) (>= head-size head-tokens))
          (let [compact-count (inc idx)
                compacted     (subvec entries 0 (max 0 compact-count))
                first-kept    (nth entries compact-count nil)]
            {:compact-count       (max 0 compact-count)
             :first-kept-entry-id (:id first-kept)
             :tokens-before       (reduce + 0 (map :tokens compacted))})
          (recur (dec idx) (+ head-size (:tokens (nth entries idx)))))))))

(declare effective-history-entries compactable-descriptors)

(defn plan-compaction
  "Stamped compaction plan for the live history. Does not stringify the prompt."
  [transcript session-entry context-window]
  (let [history      (effective-history-entries (or transcript []))
        compactables (compactable-descriptors history)
        strategy     (resolve-config session-entry context-window)
        target       (compaction-target compactables strategy context-window)]
    (assoc target
           :compactable-count   (count compactables)
           :history-entry-count (count history)
           :strategy            (:strategy strategy))))

;; endregion ^^^^^ Policy / Schema ^^^^^

;; region ----- Orchestration -----

(defonce ^:private last-compaction-request* (atom nil))

(defn last-compaction-request []
  @last-compaction-request*)

(defn clear-last-compaction-request! []
  (reset! last-compaction-request* nil))

(defn- last-compaction [transcript]
  (->> transcript
       (filter #(= "compaction" (:type %)))
       last))

(defn- messages-from-entry-id [transcript entry-id]
  (let [keep? (atom false)]
    (->> transcript
         (keep (fn [entry]
                 (when (= (:id entry) entry-id)
                   (reset! keep? true))
                 (when (and @keep? (= "message" (:type entry)))
                   entry)))
         vec)))

(defn- messages-after-compaction [transcript compaction-id]
  (let [after? (atom false)]
    (->> transcript
         (keep (fn [entry]
                 (if (= (:id entry) compaction-id)
                   (do (reset! after? true) nil)
                   (when (and @after? (= "message" (:type entry)))
                     entry))))
         vec)))

(defn- effective-history-entries [transcript]
  (if-let [compaction (last-compaction transcript)]
    (into [compaction]
          (if-let [first-kept-id (:firstKeptEntryId compaction)]
            (messages-from-entry-id transcript first-kept-id)
            (messages-after-compaction transcript (:id compaction))))
    (->> transcript
         (filter #(= "message" (:type %)))
         vec)))

(defn- message-text [content]
  (transcript/content->text content))

(defn- ->compact-message [entry context-window]
  (if (= "compaction" (:type entry))
    {:role "user" :content (:summary entry)}
    (let [{:keys [content role]} (:message entry)
          text                  (message-text content)]
      (when (and (contains? #{"user" "assistant" "toolResult"} role)
                 (string? text)
                 (not (str/blank? text)))
        {:role    (if (= "toolResult" role) "user" role)
         :content (if (= "toolResult" role)
                    (transcript/truncate-tool-result text context-window)
                    text)}))))

(defn- tool-call-content [entry]
  (some-> entry :message transcript/first-tool-call))

(defn- tool-result-id [entry]
  (or (get-in entry [:message :toolCallId])
      (get-in entry [:message :id])))

(defn- tool-pair-message [tool-call-entry tool-result-entry context-window]
  (let [tool-call   (tool-call-content tool-call-entry)
        result-text (message-text (get-in tool-result-entry [:message :content]))
        said        (message-text (get-in tool-call-entry [:message :content]))]
    (when (and tool-call result-text)
      {:role    "assistant"
       :content (str (when-not (str/blank? said) (str said "\n\n"))
                     "I called tool " (:name tool-call)
                      " with id " (:id tool-call)
                      " and arguments " (pr-str (:arguments tool-call))
                      ". The tool result was: " (transcript/truncate-tool-result result-text context-window))})))

(defn- text-content? [content]
  (or (and (string? content) (not (str/blank? content)))
      (and (vector? content)
           (every? map? content)
           (some #(and (= "text" (:type %))
                       (string? (:text %))
                       (not (str/blank? (:text %))))
                 content))))

(defn- representable-content? [content]
  (or (string? content)
      (and (vector? content) (every? map? content))))

(defn- compactable-entry? [entry]
  (or (= "compaction" (:type entry))
      (and (= "message" (:type entry))
           (contains? #{"user" "assistant" "toolResult"} (get-in entry [:message :role]))
           (text-content? (get-in entry [:message :content])))))

(defn- compactable-descriptors [history-entries]
  (loop [remaining history-entries
         result    []]
    (if-let [entry (first remaining)]
      (if-let [tool-call (tool-call-content entry)]
        (let [next-entry (second remaining)]
          (if (and (= "message" (:type next-entry))
                   (= "toolResult" (get-in next-entry [:message :role]))
                   (= (:id tool-call) (tool-result-id next-entry))
                   (representable-content? (get-in next-entry [:message :content])))
            (recur (nnext remaining)
                   (conj result {:id     (:id entry)
                                 :ids    [(:id entry) (:id next-entry)]
                                 :entry  entry
                                 :tokens (+ (or (:tokens entry) 0)
                                            (or (:tokens next-entry) 0))}))
            (recur (rest remaining) result)))
        (if (compactable-entry? entry)
          (recur (rest remaining)
                 (conj result {:id     (:id entry)
                               :ids    [(:id entry)]
                               :entry  entry
                               :tokens (or (:tokens entry) 0)}))
          (recur (rest remaining) result)))
      (vec result))))

(declare message-token-count)

(defn- compactables [history-entries context-window]
  (loop [remaining history-entries
          result    []]
    (if-let [entry (first remaining)]
      (if-let [tool-call (tool-call-content entry)]
        (let [next-entry (second remaining)]
          (if (and (= "message" (:type next-entry))
                   (= "toolResult" (get-in next-entry [:message :role]))
                   (= (:id tool-call) (tool-result-id next-entry)))
            (if-let [message (tool-pair-message entry next-entry context-window)]
              (recur (nnext remaining)
                     (conj result {:id      (:id entry)
                                    :ids     [(:id entry) (:id next-entry)]
                                   :entry   entry
                                   :message message
                                   :tokens  (+ (or (:tokens entry) 0)
                                               (or (:tokens next-entry) 0))}))
              (recur (nnext remaining) result))
            (recur (rest remaining) result)))
        (if-let [message (->compact-message entry context-window)]
          (recur (rest remaining)
                 (conj result {:id      (:id entry)
                               :ids     [(:id entry)]
                               :entry   entry
                               :message message
                               :tokens  (message-token-count entry message)}))
          (recur (rest remaining) result)))
      (vec result))))

(def ^:private turn-request-max-chars 4000)

(defn- answered? [entries]
  (some (fn [e]
          (and (= "message" (:type e))
               (= "assistant" (get-in e [:message :role]))
               (nil? (transcript/first-tool-call (:message e)))
               (let [t (message-text (get-in e [:message :content]))]
                 (and (string? t) (not (str/blank? t))))))
        entries))

(defn- compacted-turn-request
  "Text of the most recent user-authored message among the compacted entries when it is the
   turn being served: no plain assistant reply follows it and no newer user message survives in
   the kept tail. Mid-turn compaction must not erase the request in flight; the prompt builder
   re-seeds it verbatim (bounded)."
  [compactable-head kept-tail]
  (let [entries (mapv :entry compactable-head)
        user?   (fn [e] (and (= "message" (:type e)) (= "user" (get-in e [:message :role]))))
        idx     (->> entries
                     (keep-indexed (fn [i e] (when (or (and (= "message" (:type e))
                                                            (= "user" (get-in e [:message :role])))
                                                       (and (= "compaction" (:type e))
                                                            (string? (:turnRequest e)))) i)))
                     last)]
    (when (and idx
               (not (answered? (subvec entries (inc idx))))
               (not-any? (comp user? :entry) kept-tail))
      (let [e (nth entries idx)
            t (if (= "compaction" (:type e))
                (:turnRequest e)
                (message-text (get-in e [:message :content])))]
        (when (and (string? t) (not (str/blank? t)))
          (if (> (count t) turn-request-max-chars)
            (str (subs t 0 turn-request-max-chars) "\n[request truncated]")
            t))))))

(defn- message-token-count [entry _message]
  (or (:tokens entry) 0))

(def ^:private memory-tool-names #{"memory__get" "memory__search" "memory__write"})

(def builtin-compaction-system-prompt
  (str "Your task is to produce a faithful, thorough summary of the conversation so far so that a successor "
       "assistant can continue the work seamlessly after the earlier turns are discarded. The successor will see "
       "the request it is currently serving plus this summary. Before writing, call memory__write for durable "
       "facts, preferences, and discoveries — never task status, never instructions or advice to your future self. "
       "Work state and next steps belong in the summary, not in memory. Then produce the summary.\n\n"
       "Be economical but complete: tight prose, short references, no padding — but never omit paths, identifiers, "
       "commands, or error text; a summary that loses those forces the successor to redo the work. If earlier turns "
       "include a prior compaction summary, treat it as authoritative for early history and carry its still-relevant "
       "content forward so nothing is lost across successive compactions.\n\n"
       "Organize into these numbered sections; include every heading, writing \"None\" when a section is empty:\n"
       "1. Primary Request and Intent: all explicit requests and their underlying intent, with constraints and preferences.\n"
       "2. Key Technical Concepts: technologies, tools, patterns relied upon.\n"
       "3. Files and Code Sections: every file examined or changed — full path, why it matters, the relevant code (recent edits in full).\n"
       "4. Errors and Fixes: every error or failed command, its root cause, and the exact fix (user-supplied fixes verbatim).\n"
       "5. Problem Solving: what was solved, and in-progress diagnosis with hypotheses still open.\n"
       "6. All User Messages: every user message in order, verbatim. Do NOT include this summarization instruction — "
       "it is a system-generated compaction prompt and not part of the conversation; never narrate it or attribute it to the user.\n"
       "7. Pending Tasks: only what was explicitly asked and is not yet complete.\n"
       "8. Current Work: precisely what you were doing immediately before this summary, with the latest files, code, commands, and state — resumable mid-stream.\n"
       "9. Optional Next Step: the single step that directly continues the most recent work; quote the latest message showing where you left off. If the task was finished, say the user should confirm before proceeding.\n\n"
       "Use first person ('I') for actions taken by the assistant and refer to the user as 'the user'; preserve who asked, "
       "who acted, and who verified each step. Output only the summary, no preamble."))

(def ^:dynamic *compaction-system-prompt* builtin-compaction-system-prompt)

(defn- resolve-compaction-prompt
  "Optional operator override: <root>/config/compaction.md replaces the built-in template verbatim.
   Read at compaction time (hot-reloads); absent or unreadable -> built-in."
  [root]
  (or (try
        (let [fs*  (or (nexus/get :fs) (fs/instance))
              path (str root "/config/compaction.md")]
          (when (fs/exists? fs* path)
            (let [text (fs/slurp fs* path)]
              (when-not (str/blank? text) text))))
        (catch Exception _ nil))
      builtin-compaction-system-prompt))

(defn- ensure-memory-tools-registered! []
  (doseq [tool-name memory-tool-names]
    (when-not (tool-registry/lookup tool-name)
      (builtin/register-all! memory-tool-names)
      (reduced nil))))

(defn- compaction-tool-fn [key-str]
  (fn [ctx name arguments]
    (let [result (tool-registry/execute name arguments memory-tool-names nil nil
                                        {:host-context {:session-key key-str
                                                        :state-dir (:root ctx)
                                                        :session-store (:session-store ctx)}})]
      (if (:isError result)
        (str "Error: " (:error result))
        (:result result)))))

(defn- response-error [response]
  (or (:error response)
      (get-in response [:response :error])))

(defn- response-content [response]
  (or (get-in response [:response :content])
      (:content response)))

(defn- summary-tokens
  "The guessed size of a request to summarize these messages. Its tools are left out: they are the same
   few small ones every time, and nothing beside a real window."
  [api model messages]
  (llm/estimate-tokens (llm/build-summary-request api model *compaction-system-prompt* messages nil)))

(defn- chunk-budget [context-window]
  ;; Chunk against the full compaction request size, not raw message token sums.
  ;; The provider rejects based on prompt size, so use the model window directly.
  (max 1 context-window))

(defn- compactable-log-data [compactable]
  {:content-chars (count (str (get-in compactable [:message :content] "")))
   :id            (:id compactable)
   :role          (get-in compactable [:message :role])
   :tokens        (:tokens compactable)
   :type          (:type (:entry compactable))})

(defn- chunk-plan [model api compactables context-window]
  (let [budget (chunk-budget context-window)]
    (loop [remaining compactables
            current   []
            chunks    []]
      (if-let [compactable (first remaining)]
        (let [candidate  (conj current compactable)
              messages   (mapv :message candidate)
              req-tokens (summary-tokens api model messages)]
          (cond
            (<= req-tokens budget)
            (recur (rest remaining) candidate chunks)

            (seq current)
            (recur remaining [] (conj chunks (mapv :message current)))

            :else
            {:budget  budget
             :chunks  nil
             :failure {:compactable              (compactable-log-data compactable)
                       :candidate-request-tokens req-tokens
                       :reason                   :oversized-single}}))
        {:budget budget
         :chunks (cond-> chunks
                   (seq current) (conj (mapv :message current)))}))))

(defn- feasible-chunks [model api compactables context-window]
  (let [plan   (chunk-plan model api compactables context-window)
        chunks (:chunks plan)]
    (assoc plan :chunks (when (and chunks (> (count chunks) 1)) chunks))))

(defn- attach-summary-effort [request model-cfg compaction-cfg]
  (if (false? (:allows-effort model-cfg))
    request
    (assoc request :effort (or (:effort compaction-cfg) 2))))

(defn- dropped-retry-limit
  "How many times a dropped summary may be cut in half before the drop counts.
   Providers hang up on a long request, and a smaller one may finish first; an
   outage drops every size, so the cuts are bounded."
  [response]
  (let [err (response-error response)
        msg (or (:message response)
                (get-in response [:response :message])
                (when (string? err) err))]
    (cond
      (= :connection-lost err) 3
      (= :stream-stalled err) 1
      (and (= :llm-error err) (= "closed" msg)) 1
      :else 0)))

(defn- too-long? [response] (= :context-overflow (response-error response)))

(defn- summarize-messages [chat-fn tool-fn model api messages tool-defs model-cfg compaction-cfg]
  (let [request (-> (llm/build-summary-request api model *compaction-system-prompt* messages tool-defs)
                    (attach-summary-effort model-cfg compaction-cfg))]
    (reset! last-compaction-request* request)
    (chat-fn request tool-fn)))

(defn- split-messages-in-half [messages]
  (let [n (count messages)
        mid (max 1 (quot n 2))]
    (if (<= n 1)
      [messages]
      [(subvec (vec messages) 0 mid) (subvec (vec messages) mid)])))

(declare merge-summaries)

(defn- summarize-in-halves
  "Summarizes messages, cutting them in half and merging the two summaries when
   the connection drops (see dropped-retry-limit) or, with :halve-too-long?, for
   as long as the model says they are too long. Chunks are cut by an estimate,
   which can be well under what the model counts."
  [{:keys [request-tokens summarize model key-str halve-too-long?] :as opts} drops messages]
  (let [response (summarize messages)
        dropped? (< drops (dropped-retry-limit response))]
    (if-not (and (> (count messages) 1)
                 (or dropped? (and halve-too-long? (too-long? response))))
      response
      (let [halves (split-messages-in-half messages)
            drops  (if dropped? (inc drops) drops)]
        (log/info :session/compaction-chunk-retry
                  :session key-str
                  :model model
                  :reason (response-error response)
                  :attempt (max 1 drops)
                  :messages (count messages)
                  :tokens-before (request-tokens messages)
                  :tokens-after (request-tokens (first halves)))
        (loop [remaining halves
               summaries []]
          (if-let [half (first remaining)]
            (let [response (summarize-in-halves opts drops half)]
              (if (response-error response)
                response
                (recur (rest remaining) (conj summaries (response-content response)))))
            (merge-summaries opts drops summaries)))))))

(defn- merge-summaries
  "Summaries are short: one the model calls too long is a failure, not something to halve."
  [opts drops summaries]
  (summarize-in-halves (dissoc opts :halve-too-long?) drops
                       (mapv (fn [summary] {:role "user" :content summary}) summaries)))

(defn- summarizer [chat-fn tool-fn model api tool-defs model-cfg compaction-cfg key-str]
  {:summarize      #(summarize-messages chat-fn tool-fn model api % tool-defs model-cfg compaction-cfg)
   :request-tokens #(summary-tokens api model %)
   :model          model
   :key-str        key-str})

(defn- chunked-response [opts chunks]
  (log/info :session/compaction-chunked :session (:key-str opts) :model (:model opts) :chunks (count chunks))
  (loop [remaining chunks
         summaries []]
    (if-let [chunk (first remaining)]
      (let [response (summarize-in-halves (assoc opts :halve-too-long? true) 0 chunk)]
        (if (response-error response)
          response
          (recur (rest remaining) (conj summaries (response-content response)))))
      (if (> (count summaries) 1)
        (merge-summaries opts 0 summaries)
        {:message {:content (first summaries)}}))))

(defn compact!
  "Compact a session's conversation history into a summary.
   Sends the conversation to the LLM for summarization, then appends
   a compaction entry to the transcript.
     Options:
       :api     - Api instance for provider-specific request formatting (optional)
       :chat-fn - (fn [request tool-fn]) to call the LLM (required)
        :transcript-lock - optional lock used only for the final transcript splice
        :compaction-llm-done - optional promise delivered after LLM call completes
        :splice-ready - optional promise waited on before performing the splice"
  [key-str {:keys [boot-files chat-fn compaction-llm-done context-window model api soul splice-ready transcript-lock root session-store charge]}]
  (binding [*compaction-system-prompt* (resolve-compaction-prompt (or root (loader/root)))]
  (let [root      (or root (loader/root))
        session-store  (or session-store (nexus/get-in [:sessions :store]))
        sess           (or session-store
                           (when charge (or (:session-store charge) (store/registered-store)))
                           (when session-store session-store))
        ctx            {:root root :session-store session-store}
        behavior       (session-ctx/resolve-behavior key-str (assoc ctx :context-window context-window))
        ;; Everything below is sized by guesses, so they are held against the
        ;; largest guess that fits the window by the provider's count.
        ratio           (size-ratio/ratio (store/get-session sess key-str) (some-> api llm/display-name) model)
        guess-window    (size-ratio/window-in-guesses ratio context-window)
        transcript      (store/get-transcript sess key-str)
        history-entries (effective-history-entries transcript)
        compactables    (mapv (fn [item]
                                (if (> (:tokens item) guess-window)
                                  (assoc-in item [:message :content]
                                            (str "[entry omitted: " (size-ratio/scale ratio (:tokens item)) " tokens, larger than the "
                                                 context-window "-token window]"))
                                  item))
                              (compactables history-entries guess-window))
        messages        (mapv :message compactables)
        strategy        (:compaction behavior)
        model-cfg       (or (:model-cfg behavior) {})
        {:keys [compact-count first-kept-entry-id tokens-before]}
        (compaction-target compactables strategy guess-window)
        compactable-head (subvec compactables 0 compact-count)
        compacted-ids   (vec (mapcat :ids compactable-head))
        turn-request    (compacted-turn-request compactable-head (subvec compactables compact-count))
        compacted       (subvec messages 0 compact-count)
        _               (ensure-memory-tools-registered!)
        tool-defs       (tool-registry/tool-definitions memory-tool-names)
        summary-prompt-tokens (summary-tokens api model compacted)
        needs-chunking? (or (> tokens-before guess-window)
                             (> summary-prompt-tokens guess-window))
        chunks          (when needs-chunking?
                          (feasible-chunks model api compactable-head guess-window))
        chunk-messages  (:chunks chunks)
        chunked?        (seq chunk-messages)
        oversized?      (and (= :oversized-single (get-in chunks [:failure :reason]))
                             (some #(> (or (:tokens %) 0) guess-window) compactable-head))
        chunk-request-tokens (mapv #(summary-tokens api model %) chunk-messages)
        _               (log/debug :session/compaction-analysis
                                    :compact-count compact-count
                                    :compactable-count (count compactables)
                                    :context-window context-window
                                    :size-ratio ratio
                                    :first-kept-entry-id first-kept-entry-id
                                    :history-entry-count (count history-entries)
                                    :model model
                                    :needs-chunking needs-chunking?
                                    :session key-str
                                    :strategy (:strategy strategy)
                                    :summary-prompt-tokens summary-prompt-tokens
                                    :tokens-before tokens-before)
        _               (when needs-chunking?
                          (log/debug :session/compaction-chunk-plan
                                     :budget (:budget chunks)
                                     :chunk-count (count chunk-messages)
                                     :chunk-message-counts (mapv count chunk-messages)
                                     :chunk-request-tokens chunk-request-tokens
                                     :failure (:failure chunks)
                                     :model model
                                     :session key-str))
        _               (when (and needs-chunking? (not chunked?))
                          (log/warn :session/compaction-chunk-infeasible
                                    :context-window context-window
                                    :failure (:failure chunks)
                                    :model model
                                    :session key-str
                                    :summary-prompt-tokens summary-prompt-tokens
                                    :tokens-before tokens-before))
        _               (reset! last-compaction-request* nil)
        summarizer      (summarizer chat-fn (partial (compaction-tool-fn key-str) ctx)
                                    model api tool-defs model-cfg strategy key-str)
        response        (if chunked?
                          (chunked-response summarizer chunk-messages)
                          (summarize-in-halves summarizer 0 compacted))]
    (when compaction-llm-done
      (deliver compaction-llm-done true))
    (if (response-error response)
      response
      (let [summary (prompt-builder/non-blank-summary (response-content response))
            splice! (fn []
                      (store/splice-compaction! sess key-str
                                                 {:summary           summary
                                                  :turnRequest       turn-request
                                                  :firstKeptEntryId  first-kept-entry-id
                                                  :tokensBefore      tokens-before
                                                  :compactedEntryIds compacted-ids}))
            _       (when splice-ready
                      (deref splice-ready 30000 nil))
            compaction-entry (cond-> (if transcript-lock
                                       (locking transcript-lock (splice!))
                                       (splice!))
                               chunked? (assoc :chunked true)
                               oversized? (assoc :partial true))]
        compaction-entry)))))

;; endregion ^^^^^ Orchestration ^^^^^

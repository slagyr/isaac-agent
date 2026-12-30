(ns isaac.agent.tool.command-limit
  "A turn-local restriction on exec/run. Never grants tool access."
  (:require [clojure.string :as str]
            [isaac.agent.tool.fs-bounds :as bounds]))

(defn- combine [current additional]
  (cond
    (= :spent current) :spent
    (= :spent additional) :spent
    (nil? additional) current
    (or (nil? current) (= current additional)) additional
    :else :conflict))

;; Recognize a standalone instruction, not command-looking text anywhere in
;; the transcript. Backticks delimit commands containing sentence punctuation.
(def ^:private directive
  #"(?im)(?:^[ \t]{0,3}|(?<=[.!?])[ \t]+)the only command permitted is[ \t]+(?:`([^`\r\n]+)`|([^`\r\n]+?))(?:\.(?=\s|$)|$)")

(defn- from-input [input]
  (when (string? input)
    (let [prose (-> input
                    (str/replace #"(?ms)^ *(```|~~~).*?(?:^ *\1[^\n]*|\z)" "")
                    (str/replace #"(?m)^[ \t]*(?:>|#|\x22|“|').*$" ""))]
      (reduce (fn [limit [_ literal plain]]
                (combine limit (or literal (str/trim plain))))
              nil (re-seq directive prose)))))

(defn- restriction [{:keys [origin from input]}]
  (cond
    (:exec-spent? origin) :spent
    (or (#{:exec :timer :subagent :resume :cron} (:kind origin))
        (#{:crew :exec :timer :subagent} (:kind from))) (:only-command origin)
    :else (combine (:only-command origin) (from-input input))))

(defn include! [limit record]
  ;; A receipt can wake its own restricted turn. When it joins a different
  ;; request already in progress it only contributes data.
  (when-not (= :exec (get-in record [:origin :kind]))
    (when-let [additional (restriction record)]
      (swap! limit combine additional))))

(defn for-request [request]
  (atom (restriction request)))

(defn carry [origin limit]
  (let [state (when limit @limit)]
    (case state
      nil origin
      :spent (assoc (dissoc origin :only-command) :exec-spent? true)
      (assoc origin :only-command state))))

(defn- same-directory? [args]
  (let [dir (or (get args "workdir") ".")
        cwd (or (bounds/session-workdir args true) ".")]
    (= (bounds/canonical-path cwd) (bounds/canonical-path dir))))

(defn claim!
  "Return a tool error on refusal. Only the winning caller may spawn."
  [args]
  (when-let [limit (get args "exec_limit")]
    (when-let [allowed @limit]
      (cond
        (= :spent allowed)
        {:isError true :error "The exact command was already attempted. Check the outcome or ask before retrying."}

        (or (not= allowed (get args "command")) (not (same-directory? args)))
        {:isError true :error "Only the user's exact command in the original working directory is permitted. Do not add probes or shell syntax."}

        (not (compare-and-set! limit allowed :spent))
        (recur args)))))

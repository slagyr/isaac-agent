(ns isaac.agent.session.size-ratio
  "How far a session's size guesses fall short of what its provider counts.

   Before a request is sent its size can only be guessed from its characters. Each reply reports the
   real count, and the next guess for the same provider and model misses by almost exactly as much, so
   the last miss is the correction.")

(defn learned
  "What a reply teaches about guesses, or nil when it teaches nothing. Never below 1: a guess that is
   too large costs an early compaction, one that is too small overflows the window."
  [{:keys [provider model]} {:keys [estimated-tokens reported-prompt-tokens]}]
  (when (and (pos? (or estimated-tokens 0)) (pos? (or reported-prompt-tokens 0)))
    {:provider provider
     :model    model
     :ratio    (max 1.0 (/ (double reported-prompt-tokens) estimated-tokens))}))

(defn ratio
  "What to multiply a guess by, for a request to this provider and model. Another model's counts say
   nothing about this one's."
  [session-entry provider model]
  (let [known (:size-ratio session-entry)]
    (if (and known (= [provider model] [(:provider known) (:model known)]))
      (double (:ratio known))
      1.0)))

(defn scale
  "A guess, corrected."
  [ratio tokens]
  (long (Math/ceil (* (double (or ratio 1.0)) (or tokens 0)))))

(defn window-in-guesses
  "The largest guess that still fits the window."
  [ratio window]
  (when window
    (max 1 (long (Math/floor (/ window (double (or ratio 1.0))))))))

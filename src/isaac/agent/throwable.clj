(ns isaac.agent.throwable
  "Safe log fields for caught Throwables; raw messages belong only in user-facing results.")

(defn root-cause
  "The last Throwable in t's cause chain. Stops at a repeat, so a cyclic
   chain (a.initCause(b), b.initCause(a)) terminates."
  [^Throwable t]
  (loop [t t seen #{}]
    (let [cause (.getCause t)]
      (if (or (nil? cause) (contains? seen cause))
        t
        (recur cause (conj seen t))))))

(defn error-text
  "t's message, or \"class <name>\" when the message is nil."
  [^Throwable t]
  (or (.getMessage t) (str (class t))))

(defn log-fields
  "Class-only fields, with the root class when t wraps a cause. Never log messages."
  [^Throwable t]
  (let [root (root-cause t)]
    (cond-> {:error    (.getName (class t))
             :ex-class (.getName (class t))}
      (not (identical? root t)) (assoc :root-ex-class (.getName (class root))))))

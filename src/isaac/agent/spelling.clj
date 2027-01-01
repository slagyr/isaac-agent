(ns isaac.agent.spelling)

(defn levenshtein [^String s ^String t]
  (let [m (.length s) n (.length t)]
    (if (zero? m)
      n
      (loop [prev (vec (range (inc n))) i 0]
        (if (= i m)
          (peek prev)
          (recur (reduce (fn [row j]
                           (conj row (min (inc (peek row))
                                          (inc (nth prev (inc j)))
                                          (+ (nth prev j)
                                             (if (= (.charAt s i) (.charAt t j)) 0 1)))))
                         [(inc i)]
                         (range n))
                 (inc i)))))))

(defn suggest [s known]
  (when (and (<= 5 (count s)) (not (contains? known s)))
    (let [limit (if (< (count s) 12) 1 2)
          matches (for [candidate known
                        :when (<= (abs (- (count s) (count candidate))) limit)
                        :let [distance (levenshtein s candidate)]
                        :when (<= distance limit)]
                    [distance candidate])
          [[best candidate] [next-best]] (sort-by first matches)]
      (when (and best (not= best next-best)) candidate))))

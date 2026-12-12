(ns isaac.agent.drive.weather-spec
  (:require
    [isaac.agent.drive.weather :as sut]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.foundation.nexus :as nexus]
    [isaac.agent.session.store.memory :as mem-store]
    [isaac.agent.session.store.running :as running]
    [isaac.agent.session.store.sidecar :as sc]
    [isaac.agent.session.store.spi :as store]
    [speclj.core :refer :all])
  (:import
    (java.time Instant)))

(describe "weather backoff"

  (it "uses the provider retry-after when it is longer than exponential backoff"
    (should= 60000 (sut/backoff-ms {:retry-after-ms 60000} 1)))

  (it "grows past a short provider retry-after on later suspends"
    (should= 60000 (sut/backoff-ms {:retry-after-ms 1000} 2)))

  (it "caps backoff at 30 minutes"
    (should= 1800000 (sut/backoff-ms {:retry-after-ms 3600000} 1)))

  (it "grows from 30 seconds when the provider omits retry-after"
    (should= 30000 (sut/backoff-ms {} 1))
    (should= 60000 (sut/backoff-ms {} 2)))

  (it "caps exponential backoff at 30 minutes"
    (should= 1800000 (sut/backoff-ms {} 12)))
  )

(describe "weather reason"

  (it "treats walls, auth, and stalls as weather"
    (should= :wall (sut/weather-reason {:unavailable? true :reason :wall}))
    (should= :auth (sut/weather-reason {:unavailable? true :reason :auth}))
    (should= :stall (sut/weather-reason {:unavailable? true :reason :stream-stalled}))
    (should= :mcp-unavailable (sut/weather-reason {:unavailable? true :reason :mcp-unavailable}))
    (should= :launch-failed (sut/weather-reason {:unavailable? true :reason :launch-failed}))
    (should= :overloaded (sut/weather-reason {:unavailable? true :reason :overloaded}))
    (should= :connection-lost (sut/weather-reason {:unavailable? true :reason :connection-lost})))

  (it "does not treat blocked or exhausted conversations as weather"
    (should-be-nil (sut/weather-reason {:unavailable? true :reason :blocked}))
    (should-be-nil (sut/weather-reason {:unavailable? true :reason :context-exhausted}))
    (should-be-nil (sut/weather-reason {:error :llm-error})))
  )

(describe "stamping a weather marker"

  (around [example]
    (nexus/-with-nexus {:root "/test/isaac" :fs (fs/mem-fs)}
      (isaac.agent.attention/clear-throttle!)
      (example)))

  (it "suspends a walled turn with retry-at and does not fabricate transcript content"
    (let [store  (mem-store/create-store)
          now    (Instant/parse "2026-04-21T10:00:00Z")
          result (sut/stamp-weather! store "trash-can"
                                     {:unavailable? true :reason :wall :retry-after-ms 60000}
                                     {:provider "chatgpt" :model "snuffy-codex" :now now})
          marker (isaac.agent.session.store.spi/get-turn-marker store "trash-can")]
      (should= "suspended" (:stopReason result))
      (should= true (:unavailable? result))
      (should= 60000 (:retry-after-ms result))
      (should= true (:suspended marker))
      (should= :wall (:reason marker))
      (should= "chatgpt" (get-in marker [:suspended-on :provider]))
      (should= "snuffy-codex" (get-in marker [:suspended-on :model]))
      (should= "2026-04-21T10:00:00Z" (:suspended-at marker))
      (should= "2026-04-21T10:01:00Z" (:retry-at marker))
      (should= 1 (:suspend-count marker))))

  (it "keeps the child's observer and original request id across weather parks"
    (let [ss (mem-store/create-store)
          now (Instant/parse "2026-04-21T10:00:00Z")
          opts {:now now :observers [[:subagent "bridge" "child" "scout" "parrot"]]
                :turn-id "child-turn"}]
      (sut/stamp-weather! ss "child" {:unavailable? true :reason :wall} opts)
      (sut/stamp-weather! ss "child" {:unavailable? true :reason :wall}
                          {:now (.plusSeconds now 60)})
      (let [marker (isaac.agent.session.store.spi/get-turn-marker ss "child")]
        (should= (:observers opts) (:observers marker))
        (should= "child-turn" (:turn-id marker)))))

  (it "posts attention after a second MCP suspension when the attention window has elapsed"
    (let [store (mem-store/create-store)
          now (Instant/parse "2026-04-21T10:00:00Z")
          cfg {:turn {:suspended-attention-ms 0}}]
      (sut/stamp-weather! store "trash-can" {:unavailable? true :reason :mcp-unavailable}
                          {:cfg cfg :provider "claude-code" :model "sonnet" :now now})
      (should-not (:attention-posted (isaac.agent.session.store.spi/get-turn-marker store "trash-can")))
      (sut/stamp-weather! store "trash-can" {:unavailable? true :reason :mcp-unavailable}
                          {:cfg cfg :provider "claude-code" :model "sonnet" :now (.plusSeconds now 60)})
      (should= true (:attention-posted (isaac.agent.session.store.spi/get-turn-marker store "trash-can")))))

  (it "keeps the launch cause on the marker and alerts after a second park"
    (let [store (mem-store/create-store)
          now (Instant/parse "2026-04-21T10:00:00Z")
          cfg {:turn {:suspended-attention-ms 0}}
          failure {:unavailable? true :reason :launch-failed :message "Cannot run program claude"}]
      (sut/stamp-weather! store "trash-can" failure
                          {:cfg cfg :provider "claude-code" :model "sonnet" :now now})
      (should= "Cannot run program claude" (:message (isaac.agent.session.store.spi/get-turn-marker store "trash-can")))
      (sut/stamp-weather! store "trash-can" failure
                          {:cfg cfg :provider "claude-code" :model "sonnet" :now (.plusSeconds now 60)})
      (should= true (:attention-posted (isaac.agent.session.store.spi/get-turn-marker store "trash-can")))))

  (it "keeps the provider message so prompt stderr still surfaces auth rejection"
    (let [store  (mem-store/create-store)
          now    (Instant/parse "2026-04-21T10:00:00Z")
          result (sut/stamp-weather! store "trash-can"
                                     {:unavailable? true
                                      :reason       :auth
                                      :message      "OAuth2 token missing required scope: api:access"
                                      :retry-after-ms 300000}
                                     {:provider "chatgpt" :model "snuffy-codex" :now now})]
      (should= "suspended" (:stopReason result))
      (should= true (:unavailable? result))
      (should= :auth (:reason result))
      (should= "OAuth2 token missing required scope: api:access" (:message result))))
  )

(describe "sweep isolation"

  ;; The writer is pr-str. A resolved turn observer is a reify, which pr-str
  ;; prints as #object[some.class ...], the tag the reader has no function for.
  ;; One such record must not stop the sweep reaching the readable one after it.

  (it "resumes the readable parked turn when an earlier marker is unreadable"
    (log/capture-logs
      (let [store (mem-store/create-store)
            now   (Instant/parse "2026-04-21T10:00:00Z")
            seen  (atom [])
            roundtrip (fn [st session-id]
                        (let [marker (get-in @(.-state st) [:turn-markers session-id])
                              text   (pr-str marker)]
                          (binding [*read-eval* false]
                            (clojure.edn/read-string text))))]
        (store/record-turn-marker! store "bad"
                                   {:suspended true
                                    :retry-at "2026-04-21T09:00:00Z"
                                    :observers [(reify Object (toString [_] "not-edn"))]
                                    :session-id "bad"})
        (store/record-turn-marker! store "good"
                                   {:suspended true :retry-at "2026-04-21T09:00:00Z"
                                    :session-id "good"})
        (with-redefs [store/get-turn-marker
                      (fn [st session-id] (roundtrip st session-id))
                      sut/resume-suspended!
                      (fn [_store session-id _marker _now _trigger]
                        (swap! seen conj session-id)
                        {:stopReason "end-turn"})]
          (sut/sweep-weather! {:session-store store :now now}))
        (should= ["good"] @seen)
        (let [logged (filter #(= :turn/sweep-record-failed (:event %)) @log/captured-logs)]
          (should= ["bad"] (mapv :session-id logged))
          (should= 1 (count logged))
          (should (every? :ex-class logged))))))

  (it "quarantines a poisoned marker once and still resumes the readable one"
    (log/capture-logs
      (nexus/-with-nexus {:fs (fs/real-fs)}
      (let [root  (str (System/getProperty "java.io.tmpdir")
                       "/sweep-weather-v2-" (System/currentTimeMillis))
            f     (fs/real-fs)
            store (sc/create-store root f)
            now   (Instant/parse "2026-04-21T10:00:00Z")
            seen  (atom [])
            path  (str root "/sessions/cordelia/bad/turn.edn")
            poison (str (pr-str {:suspended true
                                 :retry-at "2026-04-21T09:00:00Z"
                                 :session-id "bad"
                                 :observers [(reify Object (toString [_] "not-edn"))]})
                        "\n")]
        (sc/create-session! root "good" {:crew "cordelia"} f)
        (sc/create-session! root "bad" {:crew "cordelia"} f)
        (store/record-turn-marker! store "good"
                                   {:suspended true :retry-at "2026-04-21T09:00:00Z"})
        (spit path poison)
        (with-redefs [sut/resume-suspended!
                      (fn [_store session-id _marker _now _trigger]
                        (swap! seen conj session-id)
                        {:stopReason "end-turn"})]
          (sut/sweep-weather! {:session-store store :now now})
          (sut/sweep-weather! {:session-store store :now now}))
        (let [asides (->> (or (.listFiles (.getParentFile (java.io.File. path))) [])
                          (filter #(re-matches #"turn\.edn\.unreadable-\d+" (.getName %)))
                          vec)]
          (should= ["good" "good"] @seen)
          (should-not (.exists (java.io.File. path)))
          (should= 1 (count asides))
          (should= poison (slurp (first asides))))
        (should= 1 (count (filter #(= :session/turn-marker-unreadable (:event %))
                                  @log/captured-logs)))))))

  (it "releases the running-turn claim when it quarantines the marker"
    (nexus/-with-nexus {:fs (fs/real-fs)}
      (let [root  (str (System/getProperty "java.io.tmpdir")
                       "/sweep-weather-v3-claim-" (System/currentTimeMillis))
            f     (fs/real-fs)
            store (sc/create-store root f)
            path  (str root "/sessions/cordelia/bad/turn.edn")]
        (sc/create-session! root "bad" {:crew "cordelia"} f)
        (spit path "{:suspended true :observers [#object[some.class 0x1 \"poison\"]]}\n")
        (running/claim! root "bad" "cordelia" "turn-1" f)
        (sut/sweep-weather! {:session-store store
                             :now (Instant/parse "2026-04-21T10:00:00Z")})
        (should-be-nil (running/entry root "bad" f))
        (should-not (store/running-turn? store "bad")))))
  )

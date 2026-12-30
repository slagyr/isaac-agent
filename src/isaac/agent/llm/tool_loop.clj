(ns isaac.agent.llm.tool-loop
  "Provider-agnostic tool-call loop. Drives the LLM-call → execute-tools →
   followup-LLM-call cycle once for all providers. Template Method shape:
   `run` is the algorithm; `chat-fn` and `followup-fn` are the hooks."
  (:require
    [clojure.string :as str]
    [isaac.agent.llm.api.protocol :as api]
    [isaac.agent.llm.usage :as usage]
    [isaac.foundation.logger :as log])
  (:import (clojure.lang ExceptionInfo)))

(def default-max-loops 100)
(def default-max-parallel-tools 4)

(defn- response-tool-calls [response]
  (:tool-calls response))

(defn- previous-response-not-found? [response]
  (and (:error response)
       (let [msg (str (or (:message response) ""))]
         (or (str/includes? msg "previous_response_id")
             (re-find #"(?i)response with id .* not found" msg)
             (and (= 404 (:status response))
                  (str/includes? (str/lower-case msg) "not found"))))))

(defn- with-chain [req previous-id]
  (if previous-id
    (assoc req :previous-response-id previous-id)
    (dissoc req :previous-response-id)))

(defn- prepare-tool-execution [tc tool-fn prepare-tool-call]
  (let [prepared (if prepare-tool-call
                   (prepare-tool-call tc)
                   {:run #(tool-fn (:name tc) (:arguments tc))})]
    (cond
      (fn? prepared) {:run prepared :cancel-queued (fn [] nil)}
      (map? prepared) (merge {:cancel-queued (fn [] nil)} prepared)
      :else (throw (ex-info "invalid prepared tool call" {:tool-call tc :prepared prepared})))))

(defn- cancel-pending! [executions]
  (run! (fn [{:keys [cancel-queued]}]
          (when cancel-queued
            (cancel-queued)))
        executions))

(defn- execute-tool-batch [tool-calls tool-fn {:keys [cancelled? max-parallel-tools prepare-tool-call
                                                       on-tool-batch on-tool-batch-results]}]
  (when on-tool-batch
    (on-tool-batch tool-calls))
  (let [parallelism (max 1 (long (or max-parallel-tools default-max-parallel-tools)))
        executions  (mapv #(prepare-tool-execution % tool-fn prepare-tool-call) tool-calls)
        next-index   (atom -1)
        results      (atom (vec (repeat (count executions) nil)))
        cancelled*   (atom false)
        cancel-all!  #(when (compare-and-set! cancelled* false true)
                        (cancel-pending! executions))
        worker       (bound-fn []
                       (loop []
                         (when (or @cancelled* (cancelled?))
                           (cancel-all!))
                         (when-not @cancelled*
                           (let [idx (swap! next-index inc)]
                             (when (< idx (count executions))
                               (let [{:keys [run]} (nth executions idx)]
                                 (try
                                   (swap! results assoc idx (run))
                                   (catch ExceptionInfo e
                                     (if (= :cancelled (:type (ex-data e)))
                                       (cancel-all!)
                                       (throw e))))
                                 (recur)))))))
        workers      (mapv (fn [_] (future (worker)))
                           (range (min parallelism (count executions))))]
    (run! deref workers)
    (when on-tool-batch-results
      (on-tool-batch-results tool-calls @results))
    {:results    (->> @results (remove nil?) vec)
     :cancelled? @cancelled*}))

(defn- with-turn-usage
  "A loop that stops early still paid for every request it made. Fold the
   earlier cycles, and this response's own partial usage, into what it
   returns. A first-cycle response that measured nothing passes as it came."
  [response turn-usage]
  (if (and (zero? (:requests turn-usage)) (nil? (:usage response)))
    response
    (assoc response :usage (usage/add turn-usage (:usage response)))))

(defonce ^:private provider-driver* (atom nil))

(defn install-provider-driver!
  "Install a provider-driven loop implementation. Test support (and later
   claude-cli) registers a driver that receives the same hooks as `run`."
  [driver]
  (reset! provider-driver* driver))

(defn clear-provider-driver! []
  (reset! provider-driver* nil))

(defn- drives-tool-loop? [api-impl]
  (boolean (and api-impl (:drives-tool-loop? (api/config api-impl)))))

(defn -run-default
  "Isaac's built-in tool-call loop. Byte-for-byte the historical `run` body."
  [chat-fn followup-fn request tool-fn {:keys [max-loops cancelled? after-tools after-response max-parallel-tools on-cycle prepare-tool-call
                                               on-tool-batch on-tool-batch-results]
                                        :or   {max-loops          default-max-loops
                                               cancelled?         (constantly false)
                                               after-tools        identity
                                               max-parallel-tools default-max-parallel-tools
                                               on-cycle           nil
                                               prepare-tool-call  nil}}]
  (loop [req          (dissoc request :previous-response-id)
         all-tools    []
         turn-usage   usage/empty-turn
         loops        0
         chain-id     nil
         full-context request]
    (if (cancelled?)
      {:response     nil
       :tool-calls   all-tools
       :usage        turn-usage
       :cancelled?   true}
      (let [cycle-n  (inc loops)
            call-req (with-chain req chain-id)
            _        (when on-cycle (on-cycle :start cycle-n call-req))
            response (chat-fn call-req)]
        (if (previous-response-not-found? response)
          (do
            (log/info :chat/state-reset
                      :provider (or (:provider response)
                                    (:provider call-req)
                                    (get-in call-req [:provider])
                                    "chatgpt")
                      :previous-response-id chain-id
                      :status (:status response))
            (recur (dissoc full-context :previous-response-id)
                   all-tools
                   turn-usage
                   loops
                   nil
                   full-context))
          (if (or (:error response) (:unavailable? response))
            (with-turn-usage response turn-usage)
            (let [tool-calls   (response-tool-calls response)
                  new-usage    (usage/add turn-usage (:usage response))
                  budget-left? (< loops max-loops)
                  next-chain   (or (:response-id response) chain-id)]
              (if (and (seq tool-calls) budget-left?)
                (do
                  (when on-cycle (on-cycle :end cycle-n response))
                  (let [{:keys [results cancelled?]}
                        (execute-tool-batch tool-calls tool-fn {:cancelled?            cancelled?
                                                                :max-parallel-tools    max-parallel-tools
                                                                :prepare-tool-call     prepare-tool-call
                                                                :on-tool-batch         on-tool-batch
                                                                :on-tool-batch-results on-tool-batch-results})]
                    (if cancelled?
                      {:response     nil
                       :tool-calls   (into all-tools tool-calls)
                       :usage        new-usage
                       :cancelled?   true}
                      (let [new-messages (followup-fn req response tool-calls results)
                            next-req     (after-tools (assoc req :messages new-messages))]
                        (if (or (:error next-req) (:unavailable? next-req))
                          (assoc next-req :usage new-usage)
                          (recur next-req
                                 (into all-tools tool-calls)
                                 new-usage
                                 (inc loops)
                                 next-chain
                                 (assoc full-context :messages (:messages next-req))))))))
                (do
                  (when on-cycle (on-cycle :end cycle-n response))
                  (if-let [next-req (when (and after-response (not (cancelled?)) budget-left?)
                                      (after-response req response))]
                    (recur next-req all-tools new-usage (inc loops) nil
                           (assoc full-context :messages (:messages next-req)))
                    {:response      response
                     :tool-calls    all-tools
                     :usage         new-usage
                     :loop-request? (boolean (and (seq tool-calls) (not budget-left?)))}))))))))))

(defn run
  "Drive one tool-call loop using the supplied hooks.

    chat-fn          (fn [request] -> response) — one LLM call per cycle.
                     Caller chooses streaming vs non-streaming when wiring this.
    followup-fn      (fn [request response tool-calls tool-results] -> messages)
                     — provider-specific format for the next cycle's :messages.
    request          initial chat request (with :messages, :tools, etc.)
    tool-fn          (fn [tool-name arguments] -> result-string) — runs one tool.

    Options:
      :max-loops          budget for tool cycles (default 100)
      :max-parallel-tools max concurrent tool calls within one response batch (default 4)
      :after-tools        optional (fn [request] -> request-or-unavailable)
                          after tools + followup, before the next chat-fn.
                          A returned :unavailable? / :error map stops the loop.
      :before-tool-call   for a provider driver only: called just before
                          tool-fn with {:text :reasoning}, what the model wrote
                          and thought since its last call. The drive stores it;
                          the driver leaves that reasoning out of :on-cycle.
      :mid-turn           for a provider driver only: hands it input that arrives
                          while its model works. :waiting (fn [] -> [{:id :content}])
                          lists it, :on-waiting (fn [f] -> stop-fn) announces it, and
                          :absorb! (fn [item answer-or-nil]) records that the model
                          read it, after storing the answer it had already given.
      :api                optional Api instance; when its config has
                          :drives-tool-loop? true, `run` dispatches to the
                          installed provider driver instead of the default loop.

    Returns on success:
      {:response       last LLM response
       :tool-calls     [executed-tool-call-maps]
       :usage          accumulated usage
       :loop-request?  true when the budget was exhausted with tools still pending}

    Returns on error: the error response from chat-fn (or after-tools), its
    :usage the turn's total so far, this request included."
  [chat-fn followup-fn request tool-fn & [opts]]
  (let [opts      (or opts {})
        api-impl  (:api opts)
        driven?   (drives-tool-loop? api-impl)
        driver-kw (if driven? :provider :default)]
    (log/info :turn/loop-driver
              :provider (if api-impl (api/display-name api-impl) (:provider request))
              :driver driver-kw)
    (if (and driven? @provider-driver*)
      (@provider-driver* chat-fn followup-fn request tool-fn opts)
      (-run-default chat-fn followup-fn request tool-fn opts))))

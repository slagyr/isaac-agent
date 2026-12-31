(ns isaac.agent.llm.turn-instructions
  "Standing per-turn instructions appended to the system prompt for all crews.")

(def parallel-tool-calls-hint
  ;; Wording follows the public coding-agent prompts that get batching
  ;; (Cursor, Cline, Codex CLI, OpenCode, Claude Code 2.0): a capability
  ;; statement, default-to-parallel with the one named exception, the cost in
  ;; round-trips, plan-the-batch, and a batch bound. (isaac-pn98)
  (str "Tool discipline:\n"
       "- You can call several tools in one response. Each response that carries a "
       "single call costs a full round-trip over the whole context, so before you call "
       "tools, identify every independent read, search, command, or edit the next step "
       "needs and emit all of them together now.\n"
       "- Default to parallel. Independent reads, greps, globs, and inspection commands "
       "go in one message, never one per turn. Speculatively batch files that are likely "
       "useful.\n"
       "- Run calls sequentially only when you need the output or side effect of one to "
       "decide the arguments of the next. Then wait, and batch the next round.\n"
       "- Keep a batch to about 3 to 5 calls. Do not split independent work across "
       "separate turns.\n"
       "- Locate first with grep or glob, then read only the region you need. Read a "
       "file once, in a window large enough to cover what you need; do not page through "
       "it in small slices. Avoid repeat reads unless verification is requested.\n"
       "- Load a skill once per turn; the copy in your context stays valid until the turn ends."))


(def subagent-delegation-hint
  ;; Included only when subagent__spawn is in the turn's effective tool list, so
  ;; subagent children (which lose the spawn tools) never get it. (isaac-fnyp)
  (str "Delegating to subagents:\n"
       "- subagent__spawn runs a task in a separate context and sends you its conclusion "
       "when it finishes. Use it for work that would flood your context: sweeps across "
       "many files, broad searches, research that reads a lot to answer a little.\n"
       "- Don't spawn for what a few tool calls would answer; do that yourself.\n"
       "- The child sees only your prompt. Brief it fully: the goal, what you already "
       "know or ruled out, where to look, and what to report back.\n"
       "- Fit the model to the work: a cheaper model for simple, mechanical tasks, a "
       "stronger one for hard reasoning.\n"
       "- Spawning doesn't block. Keep working, or end your turn and stay available to "
       "the person; the result arrives as its own message. Never sleep or poll for children. "
       "Use timer__set to check back if a child seems stuck. Don't redo delegated work."))

(def background-command-hint
  (str "When using exec__run, an explicit request to wait takes priority. Use background=false "
       "for that request and for quick work. Otherwise keep chat available during slow checks. "
       "For a noninteractive command expected to take tens of seconds or longer, use background=true "
       "even if the next step needs the result. In either mode set timeout in ms above the expected duration. "
       "After a background launch, acknowledge it and end the turn without polling. "
       "The result wakes you automatically. Wait for that result and apply corrections before writing. "
       "If asked to check a saved file, read it back before reporting once."))

(def foreground-command-hint
  ;; For a turn submitted with observers: Foreman takes a worker's verdict from
  ;; the message that ends its turn, and a parent takes a sub-agent's. (isaac-497i)
  (str "Someone is waiting for how this turn ends. Your last message is taken as your final answer, "
       "and the result of a background command would arrive too late to be part of it. "
       "Run slow commands in the foreground, however long they take, with timeout in ms set above "
       "the expected duration. This takes precedence over what exec__run says about background and "
       "monitor. Use those only for something you need running while you work, such as a server, and "
       "never end the turn to wait for a command. End it when the work is done or you are blocked."))

(defn has-tool? [tools tool-name]
  (boolean (some #(= tool-name (if (map? %) (:name %) (str %))) tools)))

(defn spawn-tool?
  "True when the tool list (definitions or names) includes subagent__spawn."
  [tools]
  (has-tool? tools "subagent__spawn"))

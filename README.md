# 🍏 Isaac Agent 🧠

<img align="left" width="200" src="https://raw.githubusercontent.com/slagyr/isaac-agent/main/isaac-agent.png" alt="isaac-agent" style="margin-right: 20px; margin-bottom: 10px;">

The runtime for Isaac agents and crews. Supplies LLM API adapters, tool execution, session management with transcripts, and bridges for communication surfaces.

<br>

[![Agent](https://github.com/slagyr/isaac-agent/actions/workflows/ci-tests.yml/badge.svg)](https://github.com/slagyr/isaac-agent/actions/workflows/ci-tests.yml) 
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)
[![Clojure](https://img.shields.io/badge/Clojure-1.11%2B-blue?logo=clojure)](https://clojure.org)
[![Babashka](https://img.shields.io/badge/Babashka-1.3%2B-red?logo=clojure)](https://babashka.org)
[![Java](https://img.shields.io/badge/Java-21%2B-orange?logo=openjdk)](https://openjdk.org/)

<br clear="left">

## What's here

- `isaac.agent` core — module factory, berths for tools, llm-api, slash-commands, providers.
- LLM API adapters: messages, chat-completions, ollama, claude-cli, responses, grover.
- Tool registry: builtin tools (web_fetch, read, write, exec, grep, edit, memory, search, glob, prompts) and registration.
- Crew & sessions: persistent transcripts, compaction, state.
- Bridge: prompt execution, tool loop, comm dispatch.
- CLI: auth, crew, prompt, sessions.

Depends on [isaac-foundation](https://github.com/slagyr/isaac-foundation) for core machinery.

## Module authors: tool context

A factory in the `:isaac.agent/tools` berth returns a tool spec. Put
model-supplied inputs in `:parameters`, and list any Isaac host values the
tool needs in a separate `:context` set:

```clojure
(defn lookup-tool-factory [_config]
  {:description "Look up a record for the calling session."
   :parameters  {:type "object" :properties {"query" {:type "string"}}
                 :required ["query"]}
   :context     #{:session-key :request-id}
   :handler     (fn [args]
                  (lookup-record (get args "query")
                                 (get args "session_key")
                                 (get args "request_id")))})
```

Omit `:context` if the handler needs only model arguments. Context is not
part of the model-facing schema, and model arguments cannot supply these
reserved names (keyword or string, including dashed and underscored forms).
The handler receives only context it requested and that the caller supplied.
For example, compaction supplies the session key, state directory, and session
store, but not a progress callback.

| `:context` entry | Handler key | Value |
| --- | --- | --- |
| `:session-key` | `"session_key"` | Calling session identifier |
| `:caller-crew` | `"caller_crew"` | Crew running the turn |
| `:turn-cwd` | `"turn_cwd"` | Turn's working directory |
| `:request-id` | `"request_id"` | Turn identifier |
| `:progress!` | `:progress!` | Callback for publishing a progress chunk |
| `:say!` | `:say!` | Speaks its string argument to the person in the turn's conversation; absent when nobody is listening |
| `:state-dir` | `"state_dir"` | Isaac state directory override |
| `:session-store` | `"session_store"` | Session store override |
| `:fs` | `"fs"` | Filesystem override supplied by a trusted caller |

For trusted code calling `isaac.agent.tool.registry/execute` directly, pass
host values in the separate options map:

```clojure
(registry/execute "catalog__lookup" {"query" "chart"}
                  #{:catalog/lookup} nil nil
                  {:host-context {:session-key "bridge"}})
```

Legacy module specs with `:builtin? true` still receive all supplied host
context. Isaac warns once per tool name per process. To migrate, replace
`:builtin? true` with the minimum `:context` set the handler uses. Do not add
context keys to `:parameters`.

## Development

Sibling checkouts for dev:

```
plan/
  isaac-foundation/
  isaac-agent/  # this
```

Babashka-first:

```sh
bb spec
bb features
bb ci
```

See AGENTS.md and toolbox for full setup.

## Consumer coordinate

```clojure
io.github.slagyr/isaac-agent {:local/root "../isaac-agent"}
;; or
{:git/url "https://github.com/slagyr/isaac-agent.git" :git/sha "..."}
```

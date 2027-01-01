Feature: Size estimates learn from the provider's own counts
  Before a request is sent Isaac can only guess its size, from its characters.
  Providers count the same text differently: one counts close to the guess,
  another two thirds more. Each reply reports the real count, so a session
  remembers how far the guess fell short and sizes the next one by it.

  Background:
    Given default Grover setup
    Given config:
      | key        | value  |
      | log.output | memory |
    And the isaac EDN file "config/crew/main.edn" exists with:
      | path  | value            |
      | model | local            |
      | soul  | You are Atticus. |

  @wip
  Scenario: a summary is cut to fit by the provider's count, not by the first guess
    Given the isaac EDN file "config/models/local.edn" exists with:
      | path           | value      |
      | model          | test-model |
      | provider       | grover     |
      | context-window | 1150       |
    And the following sessions exist:
      | name       | compaction.threshold | compaction.head |
      | log-keeper | 0.7                  | 0.01            |
    And session "log-keeper" has transcript:
      | type    | message.role | message.content                                                                  |
      | message | user         | Week one: the Marigold cleared port under Cordelia with stores for ninety days   |
      | message | assistant    | Logged week one with the manifest, the watch bill, and the starcore trim figures |
      | message | user         | Week two: Joe rerouted the quantum-anvil coolant after the aft junction fouled   |
      | message | assistant    | Logged week two with the coolant reroute, the junction inspection, and the fix   |
    And the following model responses are queued:
      | type | content                   | model      | usage.input_tokens |
      | text | Ready for week three.     | test-model | 900                |
      | text | Summary of week one       | test-model |                    |
      | text | Summary of week two       | test-model |                    |
      | text | Summary of what is next   | test-model |                    |
      | text | Merged log of two weeks   | test-model |                    |
      | text | Logged.                   | test-model |                    |
    When the user sends "ready?" on session "log-keeper"
    And the user sends "and week three?" on session "log-keeper"
    Then the log has entries matching:
      | level | event                       | chunks |
      | :info | :session/compaction-chunked | 3      |
    And session "log-keeper" has chronicle matching:
      | type       | summary                 |
      | compaction | Merged log of two weeks |

  @wip
  Scenario: what was added since the last reply is sized by the provider's count
    Given the isaac EDN file "config/models/local.edn" exists with:
      | path           | value      |
      | model          | test-model |
      | provider       | grover     |
      | context-window | 1000       |
    And the built-in tools are registered
    And the crew "main" allows tools: "fs/read"
    And the isaac file "crew/main/manifest.txt" exists with:
      """
      Cordelia's manifest: flour, salt, coffee, water casks, starcore spares, skybeam lenses, and longwave tubes.
      Cordelia's manifest: flour, salt, coffee, water casks, starcore spares, skybeam lenses, and longwave tubes.
      Cordelia's manifest: flour, salt, coffee, water casks, starcore spares, skybeam lenses, and longwave tubes.
      Cordelia's manifest: flour, salt, coffee, water casks, starcore spares, skybeam lenses, and longwave tubes.
      """
    And the following sessions exist:
      | name   |
      | purser |
    And the following model responses are queued:
      | type      | tool_call | arguments                                                 | content | model      | usage.input_tokens | usage.output_tokens |
      | tool_call | fs__read  | {"file_path":"/target/test-state/crew/main/manifest.txt"} |         | test-model | 650                | 20                  |
      | text      |           |                                                           | folded  | test-model |                    |                     |
      | text      |           |                                                           | done    | test-model | 150                |                     |
    When the user sends "check the manifest" on session "purser"
    Then the following sessions match:
      | name   | compaction-count |
      | purser | 1                |
    And session "purser" has transcript matching:
      | type       | summary |
      | compaction | folded  |

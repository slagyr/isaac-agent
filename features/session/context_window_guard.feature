Feature: Context-window guard when compaction cannot save the turn

  Background:
    Given an Isaac root at "target/test-state"
    Given default Grover setup
    Given config:
      | key        | value  |
      | log.output | memory |
    And the isaac EDN file "config/models/local.edn" exists with:
      | path           | value      |
      | model          | test-model |
      | provider       | grover     |
      | context-window | 100        |
    And the isaac EDN file "config/crew/main.edn" exists with:
      | path  | value            |
      | model | local            |
      | soul  | You are Atticus. |

  Scenario: a blocked conversation over the guard line refuses the turn without an LLM request
    Given the following sessions exist:
      | name   | last-input-tokens | block.reason        | compaction.consecutive-failures |
      | wedged | 99                | :compaction-failed  | 3                               |
    And session "wedged" has transcript:
      | type    | message.role | message.content |
      | message | user         | earlier prompt  |
      | message | assistant    | earlier reply   |
    And the following model responses are queued:
      | type | content           | model      |
      | text | should not be hit | test-model |
    When the user sends "one more" on session "wedged"
    Then the turn result is unavailable with retry-after-ms 300000 and reason blocked
    And grover records zero provider requests

  Scenario: compaction enabled over the guard line compacts then the turn proceeds
    Given the isaac EDN file "config/models/local.edn" exists with:
      | path           | value      |
      | context-window | 200        |
    And the following sessions exist:
      | name      | last-input-tokens | compaction.head |
      | huge-head | 620               | 0.1             |
    And session "huge-head" has transcript:
      | type    | message.role | message.content                                                              | tokens |
      | message | user         | block A oldest: planning notes about logging, tools, and the dispatch loop    | 60     |
      | message | assistant    | reply A: we agreed on output sinks, the compaction trigger, and tool dispatch | 60     |
      | message | user         | block B: more notes on retry behavior and the backoff between dispatch tries  | 60     |
      | message | assistant    | reply B: dispatcher retry is now idempotent with backoff between attempts     | 60     |
      | message | user         | latest question about what was finally decided across all of the above        | 61     |
    And the following model responses are queued:
      | type | content           | model      |
      | text | summary of A      | test-model |
      | text | here is my answer | test-model |
    When the user sends "go" on session "huge-head"
    Then session "huge-head" has transcript matching:
      | type       | message.role | message.content   | summary      |
      | compaction |              |                   | summary of A |
      | message    | assistant    | here is my answer |              |

  Scenario: compaction failure cap posts attention to the comm outbox
    Given the isaac EDN file "config/isaac.edn" exists with:
      | path                    | value       |
      | attention.notify.comm   | discord     |
      | attention.notify.target | boiler-room |
    And the following sessions exist:
      | name      | last-input-tokens | compaction.consecutive-failures |
      | giving-up | 85                | 2                               |
    And session "giving-up" has transcript:
      | type    | message.role | message.content |
      | message | user         | earlier prompt  |
      | message | assistant    | earlier reply   |
    And the following model responses are queued:
      | type  | content                 | model      |
      | error | context length exceeded | test-model |
      | text  | here is my answer       | test-model |
    When the user sends "next thing" on session "giving-up"
    Then the turn result is unavailable with retry-after-ms 300000 and reason blocked
    And the memory comm has events matching:
      | event    | kind               | error      | consecutive-failures |
      | bulletin | compaction/start   |            |                      |
      | bulletin | compaction/failure | :context-overflow | 3                    |
    And session "giving-up" matches:
      | key                             | value              |
      | compaction.consecutive-failures | 3                  |
      | block.reason                    | :compaction-failed |
    And session "giving-up" has 3 transcript entries
    And the directory "comm/delivery/pending" has exactly 1 file
    And the only file in "comm/delivery/pending" EDN contains:
      | path    | value                                            |
      | comm    | :discord                                         |
      | target  | boiler-room                                      |
      | content | contains "Conversation blocked" and "giving-up" |

  Scenario: First required compact failure refuses the user turn
    Given the following sessions exist:
      | name         | last-input-tokens | #comment                  |
      | logbook      | 85                | exceeds 80% of 100 window |
    And session "logbook" has transcript:
      | type    | message.role | message.content                |
      | message | user         | Please summarize our work      |
      | message | assistant    | We discussed logging and tools |
    And the following model responses are queued:
      | type  | content                 | model      |
      | error | context length exceeded | test-model |
      | text  | Here is my answer       | test-model |
    When the user sends "What was decided?" on session "logbook"
    Then the turn result is unavailable with retry-after-ms 300000 and reason context-exhausted
    And the memory comm has events matching:
      | event    | kind               | error      | consecutive-failures |
      | bulletin | compaction/start   |            |                      |
      | bulletin | compaction/failure | :context-overflow | 1                    |
    And session "logbook" matches:
      | key                             | value |
      | compaction.consecutive-failures | 1     |
      | block.reason                    |       |
    And session "logbook" has 3 transcript entries

  Scenario: Third consecutive compact failure sets block and posts attention once
    Given the isaac EDN file "config/isaac.edn" exists with:
      | path                    | value       |
      | attention.notify.comm   | discord     |
      | attention.notify.target | boiler-room |
    And the following sessions exist:
      | name     | last-input-tokens | compaction.consecutive-failures |
      | longwave | 85                | 2                               |
    And session "longwave" has transcript:
      | type    | message.role | message.content |
      | message | user         | earlier prompt  |
      | message | assistant    | earlier reply   |
    And the following model responses are queued:
      | type  | content                 | model      |
      | error | context length exceeded | test-model |
      | text  | here is my answer       | test-model |
    When the user sends "next thing" on session "longwave"
    Then the turn result is unavailable with retry-after-ms 300000 and reason blocked
    And the memory comm has events matching:
      | event    | kind               | error      | consecutive-failures |
      | bulletin | compaction/start   |            |                      |
      | bulletin | compaction/failure | :context-overflow | 3                    |
    And session "longwave" matches:
      | key                             | value               |
      | compaction.consecutive-failures | 3                   |
      | block.reason                    | :compaction-failed  |
    And session "longwave" has 3 transcript entries
    And the directory "comm/delivery/pending" has exactly 1 file
    And the only file in "comm/delivery/pending" EDN contains:
      | path    | value                                          |
      | comm    | :discord                                       |
      | target  | boiler-room                                    |
      | content | contains "Conversation blocked" and "longwave" |

  Scenario: A blocked conversation refuses the next turn
    Given the following sessions exist:
      | name    | last-input-tokens | block.reason         |
      | skybeam | 85                | :compaction-failed   |
    And session "skybeam" has transcript:
      | type    | message.role | message.content |
      | message | user         | earlier prompt  |
      | message | assistant    | earlier reply   |
    And the following model responses are queued:
      | type | content           | model      |
      | text | should not be hit | test-model |
    When the user sends "one more" on session "skybeam"
    Then the turn result is unavailable with retry-after-ms 300000 and reason blocked
    And grover records zero provider requests
    And session "skybeam" has 3 transcript entries
    And session "skybeam" matches:
      | key          | value              |
      | block.reason | :compaction-failed |

  @wip
  Scenario: a blocked session tries again with a later message, and recovers
    Given the isaac EDN file "config/models/local.edn" exists with:
      | path           | value      |
      | context-window | 200        |
    And the following sessions exist:
      | name | last-input-tokens | block.reason       | block.at             | compaction.consecutive-failures | compaction.head |
      | keel | 165               | :compaction-failed | 2026-01-01T00:00:00Z | 3                               | 0.1             |
    And session "keel" has transcript:
      | type    | message.role | message.content                                                              |
      | message | user         | Please summarize the work we did on the logging subsystem and the tool loop   |
      | message | assistant    | We discussed logging output sinks, the compaction trigger, and tool dispatch  |
    And the following model responses are queued:
      | type | content               | model      |
      | text | Summary of prior chat | test-model |
      | text | here is my answer     | test-model |
    When the user sends "go" on session "keel"
    Then session "keel" has transcript matching:
      | type       | message.role | message.content   | summary               |
      | compaction |              |                   | Summary of prior chat |
      | message    | assistant    | here is my answer |                       |
    And session "keel" matches:
      | key                             | value |
      | block.reason                    |       |
      | compaction.consecutive-failures | 0     |

  @wip
  Scenario: a blocked session whose retry fails stays blocked
    Given the following sessions exist:
      | name | last-input-tokens | block.reason       | block.at             | compaction.consecutive-failures |
      | keel | 85                | :compaction-failed | 2026-01-01T00:00:00Z | 3                               |
    And session "keel" has transcript:
      | type    | message.role | message.content |
      | message | user         | earlier prompt  |
      | message | assistant    | earlier reply   |
    And the following model responses are queued:
      | type  | content                 | model      |
      | error | context length exceeded | test-model |
      | text  | should not be hit       | test-model |
    When the user sends "go" on session "keel"
    Then the turn result is unavailable with retry-after-ms 300000 and reason blocked
    And session "keel" matches:
      | key                             | value              |
      | block.reason                    | :compaction-failed |
      | compaction.consecutive-failures | 4                  |

  @wip
  Scenario: a blocked session that now fits its model just answers
    Given the isaac EDN file "config/models/local.edn" exists with:
      | path           | value      |
      | context-window | 100000     |
    And the following sessions exist:
      | name | last-input-tokens | block.reason       | block.at             | compaction.consecutive-failures |
      | keel | 85                | :compaction-failed | 2026-01-01T00:00:00Z | 3                               |
    And session "keel" has transcript:
      | type    | message.role | message.content |
      | message | user         | earlier prompt  |
      | message | assistant    | earlier reply   |
    And the following model responses are queued:
      | type | content           | model      |
      | text | here is my answer | test-model |
    When the user sends "go" on session "keel"
    Then session "keel" has transcript matching:
      | type    | message.role | message.content   |
      | message | assistant    | here is my answer |
    And session "keel" matches:
      | key                             | value |
      | block.reason                    |       |
      | compaction.consecutive-failures | 0     |

  Scenario: Unset block accepts the next needing turn
    Given the isaac EDN file "config/models/local.edn" exists with:
      | path           | value      |
      | context-window | 200        |
    And the following sessions exist:
      | name | last-input-tokens | block.reason         | compaction.consecutive-failures | compaction.head |
      | keel | 165               | :compaction-failed   | 3                               | 0.1             |
    And session "keel" has transcript:
      | type    | message.role | message.content                                                              |
      | message | user         | Please summarize the work we did on the logging subsystem and the tool loop   |
      | message | assistant    | We discussed logging output sinks, the compaction trigger, and tool dispatch  |
    And the following model responses are queued:
      | type | content               | model      |
      | text | Summary of prior chat | test-model |
      | text | here is my answer     | test-model |
    When isaac is run with "sessions unset keel.block"
    And the user sends "go" on session "keel"
    Then session "keel" has transcript matching:
      | type       | message.role | message.content   | summary               |
      | compaction |              |                   | Summary of prior chat |
      | message    | assistant    | here is my answer |                       |
    And session "keel" matches:
      | key                             | value |
      | block.reason                    |       |
      | compaction.consecutive-failures | 0     |

  Scenario: sessions unblock clears the block and the failures behind it
    Given the following sessions exist:
      | name | last-input-tokens | block.reason       | compaction.consecutive-failures |
      | keel | 85                | :compaction-failed | 3                               |
    When isaac is run with "sessions unblock keel"
    Then the stdout contains "unblocked keel"
    And the exit code is 0
    And session "keel" matches:
      | key                             | value |
      | block.reason                    |       |
      | compaction.consecutive-failures | 0     |

  Scenario: one more failure after sessions unblock does not block the session again
    Given the following sessions exist:
      | name | last-input-tokens | block.reason       | compaction.consecutive-failures |
      | keel | 85                | :compaction-failed | 3                               |
    And session "keel" has transcript:
      | type    | message.role | message.content |
      | message | user         | earlier prompt  |
      | message | assistant    | earlier reply   |
    And the following model responses are queued:
      | type  | content                 | model      |
      | error | context length exceeded | test-model |
      | text  | here is my answer       | test-model |
    When isaac is run with "sessions unblock keel"
    And the user sends "go" on session "keel"
    Then the turn result is unavailable with retry-after-ms 300000 and reason context-exhausted
    And session "keel" matches:
      | key                             | value |
      | block.reason                    |       |
      | compaction.consecutive-failures | 1     |

  Scenario: sessions unblock leaves a session that is not blocked alone
    Given the following sessions exist:
      | name | compaction.consecutive-failures |
      | keel | 2                               |
    When isaac is run with "sessions unblock keel"
    Then the stdout contains "not blocked: keel"
    And the exit code is 0
    And session "keel" matches:
      | key                             | value |
      | compaction.consecutive-failures | 2     |

  Scenario: sessions unblock refuses a missing or unknown session
    When isaac is run with "sessions unblock"
    Then the stdout contains "Usage: isaac sessions unblock <id>"
    And the exit code is 1
    When isaac is run with "sessions unblock ghost-ship"
    Then the stdout contains "session not found: ghost-ship"
    And the exit code is 1

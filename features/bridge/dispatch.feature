Feature: A dispatcher picks the model for each turn
  A crew opts in with :dispatch. Before every turn a fast dispatcher model
  reads the prompt and the candidate models' descriptions and answers with
  a target. The turn runs on that model. An answer that can't be read, or
  that names a model outside the candidates, falls back to the crew's own
  model with a warning, and so does a dispatcher that doesn't answer within
  :timeout-ms (3000 by default). An explicit choice (a session /model) skips
  dispatch. Routing is logged as :dispatch/routed.

  Background:
    Given default Grover setup
    And the isaac EDN file "config/models/quick.edn" exists with:
      | path           | value      |
      | model          | quick-wire |
      | provider       | grover     |
      | context-window | 16384      |
    And the isaac EDN file "config/models/sprint.edn" exists with:
      | path           | value                     |
      | model          | sprint-wire               |
      | provider       | grover                    |
      | context-window | 16384                     |
      | description    | Fast, for short questions |
      | tags           | [:quick]                  |
    And the isaac EDN file "config/models/scholar.edn" exists with:
      | path           | value                                  |
      | model          | scholar-wire                           |
      | provider       | grover                                 |
      | context-window | 128000                                 |
      | description    | Slow and careful, for deep coding work |
      | tags           | [:coding :deep]                        |
    And the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path                | value              |
      | model               | sprint             |
      | soul                | You are Cordelia   |
      | dispatch.dispatcher | quick              |
      | dispatch.candidates | [:sprint :scholar] |
      | dispatch.timeout-ms | 5000               |
    And the following sessions exist:
      | name   | crew     |
      | harbor | cordelia |

  Scenario: the dispatcher routes a turn to the candidate it picks
    Given the following model responses are queued:
      | type | content                                                        | model        |
      | text | {"target": {"model": "scholar"}, "reason": "deep coding work"} | quick-wire   |
      | text | Refactored the scheduler.                                      | scholar-wire |
    When the user sends "Refactor the beacon scheduler" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key                  | value                                                      |
      | model                | quick-wire                                                 |
      | messages[-1].content | #"(?s).*Refactor the beacon scheduler.*"                   |
      | messages[-1].content | #"(?s).*scholar.*Slow and careful, for deep coding work.*" |
    And LLM request 2 matches:
      | key   | value        |
      | model | scholar-wire |
    And session "harbor" has transcript matching:
      | type    | message.role | message.content               | message.model |
      | message | user         | Refactor the beacon scheduler |               |
      | message | assistant    | Refactored the scheduler.     | scholar-wire  |
    And the log has entries matching:
      | level | event            | session | model   | reason           |
      | :info | :dispatch/routed | harbor  | scholar | deep coding work |

  Scenario: an answer the dispatcher can't read falls back to the crew's model
    Given the following model responses are queued:
      | type | content              | model       |
      | text | the scholar, I think | quick-wire  |
      | text | Steady.              | sprint-wire |
    When the user sends "Is the beacon lit?" on session "harbor" via memory comm
    Then LLM request 2 matches:
      | key   | value       |
      | model | sprint-wire |
    And the memory comm has events matching:
      | event | text    |
      | reply | Steady. |
    And the log has entries matching:
      | level | event              | session | reason      |
      | :warn | :dispatch/fallback | harbor  | :unreadable |

  Scenario: a model outside the candidates falls back to the crew's model
    Given the following model responses are queued:
      | type | content                        | model       |
      | text | {"target": {"model": "grand"}} | quick-wire  |
      | text | Steady.                        | sprint-wire |
    When the user sends "Is the beacon lit?" on session "harbor" via memory comm
    Then LLM request 2 matches:
      | key   | value       |
      | model | sprint-wire |
    And the log has entries matching:
      | level | event              | session | model | reason      |
      | :warn | :dispatch/fallback | harbor  | grand | :ineligible |

  Scenario: a model chosen with /model skips the dispatcher
    Given the following model responses are queued:
      | type | content | model        |
      | text | Aye.    | scholar-wire |
    When the user sends "/model scholar" on session "harbor"
    Then the reply contains "switched model to scholar"
    When the user sends "Status?" on session "harbor"
    Then LLM request 1 matches:
      | key   | value        |
      | model | scholar-wire |
    And the log has entries matching:
      | level | event             | session | reason         |
      | :info | :dispatch/skipped | harbor  | :session-model |

  Scenario: a dispatcher that takes too long falls back to the crew's model
    Given the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path                | value              |
      | model               | sprint             |
      | soul                | You are Cordelia   |
      | dispatch.dispatcher | quick              |
      | dispatch.candidates | [:sprint :scholar] |
      | dispatch.timeout-ms | 200                |
    And the following model responses are queued:
      | type | content                          | model       |
      | text | {"target": {"model": "scholar"}} | quick-wire  |
      | text | Steady.                          | sprint-wire |
    And grover holds its next reply for 1000 ms
    When the user sends "Is the beacon lit?" on session "harbor" via memory comm
    Then LLM request 2 matches:
      | key   | value       |
      | model | sprint-wire |
    And the log has entries matching:
      | level | event              | session | reason   |
      | :warn | :dispatch/fallback | harbor  | :timeout |

  Scenario: the turn's result names the model that handled it and why
    Given the following model responses are queued:
      | type | content                                                        | model        |
      | text | {"target": {"model": "scholar"}, "reason": "deep coding work"} | quick-wire   |
      | text | Refactored the scheduler.                                      | scholar-wire |
    When the user sends "Refactor the beacon scheduler" on session "harbor" via memory comm
    Then the memory comm has events matching:
      | event    | result.model | result.dispatch.model | result.dispatch.reason |
      | turn-end | scholar      | scholar               | deep coding work       |

  Scenario: a turn the dispatcher didn't route still names its model
    Given the following model responses are queued:
      | type | content              | model       |
      | text | the scholar, I think | quick-wire  |
      | text | Steady.              | sprint-wire |
    When the user sends "Is the beacon lit?" on session "harbor" via memory comm
    Then the memory comm has events matching:
      | event    | result.model | result.dispatch.fallback |
      | turn-end | sprint       | :unreadable              |

  Scenario: a slash command skips the dispatcher
    When the user sends "/status" on session "harbor" via memory comm
    Then the log has entries matching:
      | level | event             | session | reason |
      | :info | :dispatch/skipped | harbor  | :slash |

  Scenario: the dispatcher is told the previous turn's model is only a hint
    Given the following model responses are queued:
      | type | content                                                     | model       |
      | text | {"target": {"model": "sprint"}, "reason": "short question"} | quick-wire  |
      | text | Lit.                                                        | sprint-wire |
    When the user sends "Is the beacon lit?" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key                  | value                                                     |
      | messages[-1].content | #"(?s).*Previous turn model \(a hint, not a reason\): .*" |

  Scenario: the dispatcher is told that model names in a prompt are subject matter
    Given the following model responses are queued:
      | type | content                                                 | model       |
      | text | {"target": {"model": "sprint"}, "reason": "an opinion"} | quick-wire  |
      | text | Keep it.                                                | sprint-wire |
    When the user sends "Is scholar worth keeping?" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key                 | value                                                   |
      | messages[0].content | #"(?s).*Model names in the prompt are subject matter.*" |
    And LLM request 2 matches:
      | key   | value       |
      | model | sprint-wire |

  Scenario: the dispatcher is told that short prompts needing tools are real work
    Given the following model responses are queued:
      | type | content                                                    | model        |
      | text | {"target": {"model": "scholar"}, "reason": "edits a file"} | quick-wire   |
      | text | Removed.                                                   | scholar-wire |
    When the user sends "Drop the old beacon from the config" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key                 | value                                                           |
      | messages[0].content | #"(?s).*needs files, commands, or a look at a running system.*" |
    And LLM request 2 matches:
      | key   | value        |
      | model | scholar-wire |

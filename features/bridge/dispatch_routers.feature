@wip
Feature: A router is a model alias
  A model alias with :dispatch and no :provider is a router. Wherever a
  model is named (a crew's :model, a session's /model, a --with-model
  override) a router means "let the dispatcher pick". A concrete model
  means "use this one", with no dispatcher call. A router may pick
  another router; dispatch repeats until a concrete model comes out.
  Only the first router in the chain acknowledges, and :dispatch/routed
  logs the whole path.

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
    And the isaac EDN file "config/models/scholar.edn" exists with:
      | path           | value                                  |
      | model          | scholar-wire                           |
      | provider       | grover                                 |
      | context-window | 128000                                 |
      | description    | Slow and careful, for deep coding work |
    And the isaac EDN file "config/models/auto.edn" exists with:
      | path                | value                             |
      | description         | Routes between sprint and scholar |
      | dispatch.dispatcher | quick                             |
      | dispatch.candidates | [:sprint :scholar]                |
      | dispatch.timeout-ms | 200                               |
    And the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path  | value            |
      | model | sprint           |
      | soul  | You are Cordelia |
    And the following sessions exist:
      | name   | crew     |
      | harbor | cordelia |

  Scenario: a crew whose model is a router dispatches its turns
    Given the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path  | value |
      | model | auto  |
    And the following model responses are queued:
      | type | content                                                        | model        |
      | text | {"target": {"model": "scholar"}, "reason": "deep coding work"} | quick-wire   |
      | text | Refactored the scheduler.                                      | scholar-wire |
    When the user sends "Refactor the beacon scheduler" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key   | value      |
      | model | quick-wire |
    And LLM request 2 matches:
      | key   | value        |
      | model | scholar-wire |
    And the log has entries matching:
      | level | event            | session | model   | path             |
      | :info | :dispatch/routed | harbor  | scholar | #"auto.*scholar" |

  Scenario: a session switched to a router with /model is dispatched
    Given the following model responses are queued:
      | type | content                                                        | model        |
      | text | {"target": {"model": "scholar"}, "reason": "deep coding work"} | quick-wire   |
      | text | Refactored the scheduler.                                      | scholar-wire |
    When the user sends "/model auto" on session "harbor"
    Then the reply contains "switched model to auto"
    When the user sends "Refactor the beacon scheduler" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key   | value      |
      | model | quick-wire |
    And LLM request 2 matches:
      | key   | value        |
      | model | scholar-wire |

  Scenario: a session switched to a concrete model skips the crew's router
    Given the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path  | value |
      | model | auto  |
    And the following model responses are queued:
      | type | content | model        |
      | text | Aye.    | scholar-wire |
    When the user sends "/model scholar" on session "harbor"
    Then the reply contains "switched model to scholar"
    When the user sends "Status?" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key   | value        |
      | model | scholar-wire |

  Scenario: --with-model naming a router dispatches the turn
    Given the following model responses are queued:
      | type | content                                                        | model        |
      | text | {"target": {"model": "scholar"}, "reason": "deep coding work"} | quick-wire   |
      | text | Refactored the scheduler.                                      | scholar-wire |
    When isaac is run with "prompt --crew cordelia --with-model auto -m 'Refactor the beacon scheduler'"
    Then the exit code is 0
    And LLM request 1 matches:
      | key   | value      |
      | model | quick-wire |
    And LLM request 2 matches:
      | key   | value        |
      | model | scholar-wire |

  Scenario: a router that picks another router dispatches again
    Given the isaac EDN file "config/models/desk.edn" exists with:
      | path                | value           |
      | description         | Front desk      |
      | dispatch.dispatcher | quick           |
      | dispatch.candidates | [:auto :sprint] |
      | dispatch.timeout-ms | 400             |
    And the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path  | value |
      | model | desk  |
    And the following model responses are queued:
      | type | content                                                        | model        |
      | text | {"target": {"model": "auto"}, "reason": "needs a specialist"}  | quick-wire   |
      | text | {"target": {"model": "scholar"}, "reason": "deep coding work"} | quick-wire   |
      | text | Refactored the scheduler.                                      | scholar-wire |
    When the user sends "Refactor the beacon scheduler" on session "harbor" via memory comm
    Then LLM request 3 matches:
      | key   | value        |
      | model | scholar-wire |
    And the log has entries matching:
      | level | event            | session | model   | path                   |
      | :info | :dispatch/routed | harbor  | scholar | #"desk.*auto.*scholar" |

  Scenario: only the first router in a chain acknowledges
    Given the isaac EDN file "config/models/desk.edn" exists with:
      | path                  | value           |
      | description           | Front desk      |
      | dispatch.dispatcher   | quick           |
      | dispatch.candidates   | [:auto :sprint] |
      | dispatch.timeout-ms   | 400             |
      | dispatch.ack          | true            |
      | dispatch.ack-delay-ms | 0               |
    And the isaac EDN file "config/models/auto.edn" exists with:
      | path         | value |
      | dispatch.ack | true  |
    And the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path  | value |
      | model | desk  |
    And the following model responses are queued:
      | type | content                                            | model        |
      | text | {"target": {"model": "auto"}, "ack": "On it."}     | quick-wire   |
      | text | {"target": {"model": "scholar"}, "ack": "Me too."} | quick-wire   |
      | text | Refactored the scheduler.                          | scholar-wire |
    When the user sends "Refactor the beacon scheduler" on session "harbor" via memory comm
    Then the memory comm has events matching:
      | event      | kind         | text                      |
      | turn-start |              |                           |
      | bulletin   | dispatch/ack | On it.                    |
      | reply      |              | Refactored the scheduler. |
      | turn-end   |              |                           |
    And the log has 1 entries matching ":dispatch/ack"

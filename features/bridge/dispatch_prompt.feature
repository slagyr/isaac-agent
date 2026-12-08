Feature: Every dispatcher answers with a model and an optional ack
  Whatever model does the dispatching, its answer is a model choice and,
  optionally, a one-line ack. Isaac's built-in prompt asks for exactly
  that. It hands the dispatcher the recent conversation as data, and tells
  it to route the latest request, not answer it. A router can add a line
  of its own guidance to the built-in rules without writing a prompt. With
  :ack true and no ack from the dispatcher, the ack names the chosen model.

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
    And the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path                | value              |
      | model               | sprint             |
      | soul                | You are Cordelia   |
      | dispatch.dispatcher | quick              |
      | dispatch.candidates | [:sprint :scholar] |
    And the following sessions exist:
      | name   | crew     |
      | harbor | cordelia |

  @wip
  Scenario: the dispatcher answers with just a model
    Given the following model responses are queued:
      | type | content                   | model        |
      | text | {"model": "scholar"}      | quick-wire   |
      | text | Refactored the scheduler. | scholar-wire |
    When the user sends "Refactor the beacon scheduler" on session "harbor" via memory comm
    Then LLM request 2 matches:
      | key   | value        |
      | model | scholar-wire |
    And the log has entries matching:
      | level | event            | session | model   |
      | :info | :dispatch/routed | harbor  | scholar |

  @wip
  Scenario: the dispatcher is handed the recent conversation and told not to answer it
    Given session "harbor" has transcript:
      | type    | message.role | message.content                                      |
      | message | user         | The harbor is dark.                                  |
      | message | assistant    | I can relight the beacon and both lamps. Shall I?    |
    And the following model responses are queued:
      | type | content              | model        |
      | text | {"model": "scholar"} | quick-wire   |
      | text | Lit.                 | scholar-wire |
    When the user sends "Yes, go ahead" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key                  | value                                                                                                                                      |
      | messages[-1].content | #"(?s).*<conversation>.*The harbor is dark\..*relight the beacon and both lamps.*</conversation>.*<latest_request>.*Yes, go ahead.*Do not answer it.*" |

  @wip
  Scenario: a router's guidance is added to the built-in rules
    Given the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path                | value                                    |
      | model               | sprint                                   |
      | soul                | You are Cordelia                         |
      | dispatch.dispatcher | quick                                    |
      | dispatch.candidates | [:sprint :scholar]                       |
      | dispatch.guidance   | Anything about the lighthouse is scholar work |
    And the following model responses are queued:
      | type | content              | model        |
      | text | {"model": "scholar"} | quick-wire   |
      | text | Trimmed.             | scholar-wire |
    When the user sends "Trim the lighthouse wick" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key                 | value                                                                                                      |
      | messages[0].content | #"(?s).*Model names in the prompt are subject matter.*Anything about the lighthouse is scholar work.*"    |

  @wip
  Scenario: with ack on and no ack from the dispatcher, the ack names the chosen model
    Given the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path                  | value              |
      | model                 | sprint             |
      | soul                  | You are Cordelia   |
      | dispatch.dispatcher   | quick              |
      | dispatch.candidates   | [:sprint :scholar] |
      | dispatch.ack          | true               |
      | dispatch.ack-delay-ms | 0                  |
    And the following model responses are queued:
      | type | content                   | model        |
      | text | {"model": "scholar"}      | quick-wire   |
      | text | Refactored the scheduler. | scholar-wire |
    When the user sends "Refactor the beacon scheduler" on session "harbor" via memory comm
    Then the memory comm has events matching:
      | event      | kind         | text                      |
      | turn-start |              |                           |
      | bulletin   | dispatch/ack | Handing this to scholar.  |
      | reply      |              | Refactored the scheduler. |
      | turn-end   |              |                           |

  @wip
  Scenario: the dispatcher's own ack is used when it gives one
    Given the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path                  | value              |
      | model                 | sprint             |
      | soul                  | You are Cordelia   |
      | dispatch.dispatcher   | quick              |
      | dispatch.candidates   | [:sprint :scholar] |
      | dispatch.ack          | true               |
      | dispatch.ack-delay-ms | 0                  |
    And the following model responses are queued:
      | type | content                                             | model        |
      | text | {"model": "scholar", "ack": "On it, opening the scheduler."} | quick-wire   |
      | text | Refactored the scheduler.                           | scholar-wire |
    When the user sends "Refactor the beacon scheduler" on session "harbor" via memory comm
    Then the memory comm has events matching:
      | event      | kind         | text                          |
      | turn-start |              |                               |
      | bulletin   | dispatch/ack | On it, opening the scheduler. |
      | reply      |              | Refactored the scheduler.     |
      | turn-end   |              |                               |
    And LLM request 2 matches:
      | key   | value        |
      | model | scholar-wire |

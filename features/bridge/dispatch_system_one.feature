Feature: A System One model can be the dispatcher
  A System One model writes no text. It takes a state and typed questions
  and answers each with a choice and a probability. A model config marks
  itself with :api :system-one; the provider stays whatever serves it. As
  a dispatcher it is asked which candidate should handle the request, and
  whether the user asked for a model by name. A request by name wins. An
  unsure answer falls back to the crew's model. Nothing about a dispatch
  is saved with the session; the answer goes to the log.

  Background:
    Given default Grover setup
    And the isaac EDN file "config/models/augur.edn" exists with:
      | path     | value       |
      | model    | augur-1     |
      | provider | grover      |
      | api      | :system-one |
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
      | dispatch.dispatcher | augur              |
      | dispatch.candidates | [:sprint :scholar] |
    And the following sessions exist:
      | name   | crew     |
      | harbor | cordelia |

  @wip
  Scenario: a System One dispatcher picks the model from typed questions
    Given the following System One answers are queued:
      | question  | choice  | probability |
      | route     | scholar | 0.91        |
      | requested | none    | 0.99        |
    And the following model responses are queued:
      | type | content                   | model        |
      | text | Refactored the scheduler. | scholar-wire |
    When the user sends "Refactor the beacon scheduler" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key   | value        |
      | model | scholar-wire |
    And the System One request matches:
      | key                              | value                                  |
      | model                            | augur-1                                |
      | state.latest_request             | Refactor the beacon scheduler          |
      | questions.route.type             | choice                                 |
      | questions.route.criteria.scholar | Slow and careful, for deep coding work |
      | questions.route.criteria.sprint  | Fast, for short questions              |
      | questions.requested.type         | choice                                 |
    And the log has entries matching:
      | level | event            | session | model   | probability |
      | :info | :dispatch/routed | harbor  | scholar | 0.91        |
    And session "harbor" has transcript matching:
      | type    | message.role | message.content               |
      | message | user         | Refactor the beacon scheduler |
      | message | assistant    | Refactored the scheduler.     |

  @wip
  Scenario: a model the user asks for by name wins over the route
    Given the following System One answers are queued:
      | question  | choice  | probability |
      | route     | scholar | 0.80        |
      | requested | sprint  | 0.95        |
    And the following model responses are queued:
      | type | content | model       |
      | text | Aye.    | sprint-wire |
    When the user sends "Use sprint for this: refactor the beacon scheduler" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key   | value       |
      | model | sprint-wire |
    And the log has entries matching:
      | level | event            | session | model  |
      | :info | :dispatch/routed | harbor  | sprint |

  @wip
  Scenario: an unsure System One dispatcher falls back to the crew's model
    Given the following System One answers are queued:
      | question  | choice  | probability |
      | route     | scholar | 0.30        |
      | requested | none    | 0.99        |
    And the following model responses are queued:
      | type | content | model       |
      | text | Steady. | sprint-wire |
    When the user sends "Hmm" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key   | value       |
      | model | sprint-wire |
    And the log has entries matching:
      | level | event              | session | reason          |
      | :warn | :dispatch/fallback | harbor  | :low-confidence |

  @wip
  Scenario: with ack on, a System One dispatcher's ack names the chosen model
    Given the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path                  | value              |
      | model                 | sprint             |
      | soul                  | You are Cordelia   |
      | dispatch.dispatcher   | augur              |
      | dispatch.candidates   | [:sprint :scholar] |
      | dispatch.ack          | true               |
      | dispatch.ack-delay-ms | 0                  |
    And the following System One answers are queued:
      | question  | choice  | probability |
      | route     | scholar | 0.91        |
      | requested | none    | 0.99        |
    And the following model responses are queued:
      | type | content                   | model        |
      | text | Refactored the scheduler. | scholar-wire |
    When the user sends "Refactor the beacon scheduler" on session "harbor" via memory comm
    Then the memory comm has events matching:
      | event      | kind         | text                      |
      | turn-start |              |                           |
      | bulletin   | dispatch/ack | Handing this to scholar.  |
      | reply      |              | Refactored the scheduler. |
      | turn-end   |              |                           |

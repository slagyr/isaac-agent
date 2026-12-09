Feature: A System One model can be the dispatcher
  A System One model writes no text. It takes a state and typed questions
  and answers each with a choice and a probability. A model config marks
  itself with :api :system-one; the provider stays whatever serves it. As
  a dispatcher it is asked which candidate should handle the request, and
  whether the user asked for a model by name. A request by name wins. An
  unsure answer falls back to the crew's model. Nothing about a dispatch
  is saved with the session; the answer goes to the log.

  The wire format is the real one. A question's type is choice, noul or
  score. A choice answer carries a probability for every option; the
  chosen option's probability is the one that counts. A noul question is
  a yes or no, and its answer is the probability of yes. In the tables
  below, a choice row gives the option chosen and its probability (the
  stub shares the rest among the other options in the request), and a
  noul row gives the probability of yes. A noul question with no row
  answers 0. A dispatcher that is fairly sure the request needs tools
  does not hand it to a model tagged :no-tools.

  The stub's answer travels as JSON and is read back the way a real
  endpoint's is, so option names arrive as the HTTP client delivers
  them, not as the stub built them.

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
      | question    | choice  | probability | noul |
      | route       | scholar | 0.91        |      |
      | requested   | none    | 0.99        |      |
      | needs-tools |         |             | 0.93 |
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
      | questions.needs-tools.type       | noul                                   |
      | questions.go-ahead.type          | noul                                   |
    And the log has entries matching:
      | level | event            | session | model   | probability |
      | :info | :dispatch/routed | harbor  | scholar | 0.91        |
    And session "harbor" has transcript matching:
      | type    | message.role | message.content               |
      | message | user         | Refactor the beacon scheduler |
      | message | assistant    | Refactored the scheduler.     |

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

  Scenario: a request that needs tools is not handed to a model tagged no-tools
    Given the isaac EDN file "config/models/sprint.edn" exists with:
      | path           | value                     |
      | model          | sprint-wire               |
      | provider       | grover                    |
      | context-window | 16384                     |
      | description    | Fast, for short questions |
      | tags           | #{:no-tools}              |
    And the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path                | value              |
      | model               | scholar            |
      | soul                | You are Cordelia   |
      | dispatch.dispatcher | augur              |
      | dispatch.candidates | [:sprint :scholar] |
    And the following System One answers are queued:
      | question    | choice | probability | noul |
      | route       | sprint | 0.90        |      |
      | requested   | none   | 0.99        |      |
      | needs-tools |        |             | 0.93 |
    And the following model responses are queued:
      | type | content            | model        |
      | text | The beacon is lit. | scholar-wire |
    When the user sends "Is the beacon lit?" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key   | value        |
      | model | scholar-wire |
    And the log has entries matching:
      | level | event              | session |
      | :warn | :dispatch/fallback | harbor  |

  Scenario: the same request with no need for tools goes to the no-tools model
    Given the isaac EDN file "config/models/sprint.edn" exists with:
      | path           | value                     |
      | model          | sprint-wire               |
      | provider       | grover                    |
      | context-window | 16384                     |
      | description    | Fast, for short questions |
      | tags           | #{:no-tools}              |
    And the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path                | value              |
      | model               | scholar            |
      | soul                | You are Cordelia   |
      | dispatch.dispatcher | augur              |
      | dispatch.candidates | [:sprint :scholar] |
    And the following System One answers are queued:
      | question    | choice | probability | noul |
      | route       | sprint | 0.90        |      |
      | requested   | none   | 0.99        |      |
      | needs-tools |        |             | 0.04 |
    And the following model responses are queued:
      | type | content       | model       |
      | text | Good morning. | sprint-wire |
    When the user sends "Good morning" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key   | value       |
      | model | sprint-wire |
    And the log has entries matching:
      | level | event            | session | model  | probability |
      | :info | :dispatch/routed | harbor  | sprint | 0.9         |

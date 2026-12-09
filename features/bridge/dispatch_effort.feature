Feature: The dispatcher asks for effort only from models that accept it
  The dispatcher wants a fast answer, so it asks its model for the lowest
  effort. A model configured with allows-effort false takes no effort
  setting at all, and some providers reject a request that carries one.
  When the dispatcher's provider does reject a request, the fallback line
  in the log carries the provider's message, so the cause can be read
  there.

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

  Scenario: a dispatcher model that accepts effort is asked for the lowest
    Given the following model responses are queued:
      | type | content                   | model        |
      | text | {"model": "scholar"}      | quick-wire   |
      | text | Refactored the scheduler. | scholar-wire |
    When the user sends "Refactor the beacon scheduler" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key    | value      |
      | model  | quick-wire |
      | effort | 1          |

  @wip
  Scenario: a dispatcher model with allows-effort false is sent no effort
    Given the isaac EDN file "config/models/quick.edn" exists with:
      | path           | value      |
      | model          | quick-wire |
      | provider       | grover     |
      | context-window | 16384      |
      | allows-effort  | false      |
    And the following model responses are queued:
      | type | content                   | model        |
      | text | {"model": "scholar"}      | quick-wire   |
      | text | Refactored the scheduler. | scholar-wire |
    When the user sends "Refactor the beacon scheduler" on session "harbor" via memory comm
    Then LLM request 1 has no effort
    And LLM request 2 matches:
      | key   | value        |
      | model | scholar-wire |
    And the log has entries matching:
      | level | event            | session | model   |
      | :info | :dispatch/routed | harbor  | scholar |

  @wip
  Scenario: the fallback line carries the provider's message
    Given the following model responses are queued:
      | type  | content                           | model       |
      | error | reasoning is not supported here   | quick-wire  |
      | text  | Steady.                           | sprint-wire |
    When the user sends "Is the beacon lit?" on session "harbor" via memory comm
    Then LLM request 2 matches:
      | key   | value       |
      | model | sprint-wire |
    And the log has entries matching:
      | level | event              | session | reason | message                         |
      | :warn | :dispatch/fallback | harbor  | :error | reasoning is not supported here |

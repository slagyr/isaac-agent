Feature: A crew chooses its dispatch candidates by tag, or offers every model
  :dispatch :candidates names the models the dispatcher may pick. Besides a
  list of model ids it takes {:tags [...]}, every model carrying any of those
  tags, or :all, every configured model. The dispatcher sees the selected
  models with their descriptions and tags. A model outside the selection is
  ineligible and falls back to the crew's own model.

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
    And the isaac EDN file "config/models/lantern.edn" exists with:
      | path           | value                        |
      | model          | lantern-wire                 |
      | provider       | grover                       |
      | context-window | 16384                        |
      | description    | Local and private, for notes |
    And the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path                | value            |
      | model               | sprint           |
      | soul                | You are Cordelia |
      | dispatch.dispatcher | quick            |
      | dispatch.timeout-ms | 200              |
    And the following sessions exist:
      | name   | crew     |
      | harbor | cordelia |

  @wip
  Scenario: candidates chosen by tag route to a tagged model
    Given the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path                | value           |
      | dispatch.candidates | {:tags [:deep]} |
    And the following model responses are queued:
      | type | content                                                        | model        |
      | text | {"target": {"model": "scholar"}, "reason": "deep coding work"} | quick-wire   |
      | text | Refactored the scheduler.                                      | scholar-wire |
    When the user sends "Refactor the beacon scheduler" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key                  | value                                                      |
      | model                | quick-wire                                                 |
      | messages[-1].content | #"(?s).*scholar.*Slow and careful, for deep coding work.*" |
    And LLM request 2 matches:
      | key   | value        |
      | model | scholar-wire |
    And the log has entries matching:
      | level | event            | session | model   | reason           |
      | :info | :dispatch/routed | harbor  | scholar | deep coding work |

  @wip
  Scenario: a model without the tag is ineligible
    Given the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path                | value           |
      | dispatch.candidates | {:tags [:deep]} |
    And the following model responses are queued:
      | type | content                          | model       |
      | text | {"target": {"model": "lantern"}} | quick-wire  |
      | text | Steady.                          | sprint-wire |
    When the user sends "Is the beacon lit?" on session "harbor" via memory comm
    Then LLM request 2 matches:
      | key   | value       |
      | model | sprint-wire |
    And the log has entries matching:
      | level | event              | session | model   | reason      |
      | :warn | :dispatch/fallback | harbor  | lantern | :ineligible |

  @wip
  Scenario: :all offers every configured model
    Given the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path                | value |
      | dispatch.candidates | :all  |
    And the following model responses are queued:
      | type | content                                                     | model        |
      | text | {"target": {"model": "lantern"}, "reason": "private notes"} | quick-wire   |
      | text | Noted.                                                      | lantern-wire |
    When the user sends "Jot this down privately" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key                  | value                                            |
      | messages[-1].content | #"(?s).*lantern.*Local and private, for notes.*" |
    And LLM request 2 matches:
      | key   | value        |
      | model | lantern-wire |
    And the log has entries matching:
      | level | event            | session | model   | reason        |
      | :info | :dispatch/routed | harbor  | lantern | private notes |

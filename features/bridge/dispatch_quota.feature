Feature: Dispatch skips candidate models whose provider is out of quota
  The dispatcher chooses among candidate models by description alone, so it
  keeps offering a model whose provider has no quota left and the turn then
  fails. Before offering candidates, dispatch reads the last quota report
  held for each candidate's provider and drops the model when any window of
  that report is limited or at 95 percent used or more. A window whose reset
  time has passed no longer counts.

  Dispatch only reads the held report: it never calls a provider's meter, so
  a turn is not delayed. A provider with no held report, or an unknown one,
  keeps its models. When every candidate drops, the turn runs on the crew's
  own model.

  Background:
    Given default Grover setup
    And the isaac EDN file "config/providers/rook.edn" exists with:
      | path | value   |
      | type | :grover |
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
    And the isaac EDN file "config/models/lantern.edn" exists with:
      | path           | value                      |
      | model          | lantern-wire               |
      | provider       | rook                       |
      | context-window | 16384                      |
      | description    | Careful, for deep coding   |
    And the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path                | value            |
      | model               | sprint           |
      | soul                | You are Cordelia |
      | dispatch.dispatcher | quick            |
      | dispatch.candidates | :all             |
      | dispatch.timeout-ms | 200              |
    And the following sessions exist:
      | name   | crew     |
      | harbor | cordelia |

  @wip
  Scenario: a model whose provider has a limited window is not offered
    Given the quota report held for provider "rook" is:
      | id     | used-percent | limited? | resets-at            |
      | weekly | 100          | true     | 2026-12-15T09:00:00Z |
    And the following model responses are queued:
      | type | content                                                  | model        |
      | text | {"target": {"model": "sprint"}, "reason": "short"}       | quick-wire   |
      | text | Lit.                                                     | sprint-wire  |
    When the user sends "Is the beacon lit?" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key                  | value                         |
      | model                | quick-wire                    |
      | messages[-1].content | #"(?s)^(?!.*lantern).*sprint.*" |
    And the log has entries matching:
      | level | event                      | session | model   | provider | window |
      | :info | :dispatch/candidate-dropped | harbor  | lantern | rook     | weekly |

  @wip
  Scenario: a window at 95 percent used counts as out of quota
    Given the quota report held for provider "rook" is:
      | id     | used-percent | limited? | resets-at            |
      | weekly | 95           | false    | 2026-12-15T09:00:00Z |
    And the following model responses are queued:
      | type | content                                            | model       |
      | text | {"target": {"model": "sprint"}, "reason": "short"} | quick-wire  |
      | text | Lit.                                               | sprint-wire |
    When the user sends "Is the beacon lit?" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key                  | value                           |
      | messages[-1].content | #"(?s)^(?!.*lantern).*sprint.*" |
    And the log has entries matching:
      | level | event                       | session | model   |
      | :info | :dispatch/candidate-dropped | harbor  | lantern |

  @wip
  Scenario: a window under 95 percent used keeps the model
    Given the quota report held for provider "rook" is:
      | id     | used-percent | limited? | resets-at            |
      | weekly | 94           | false    | 2026-12-15T09:00:00Z |
    And the following model responses are queued:
      | type | content                                               | model        |
      | text | {"target": {"model": "lantern"}, "reason": "careful"} | quick-wire   |
      | text | Lit.                                                  | lantern-wire |
    When the user sends "Refactor the beacon scheduler" on session "harbor" via memory comm
    Then LLM request 2 matches:
      | key   | value        |
      | model | lantern-wire |
    And the log has no entries matching:
      | event                       |
      | :dispatch/candidate-dropped |

  @wip
  Scenario: a window that has already reset no longer counts
    Given the quota report held for provider "rook" is:
      | id     | used-percent | limited? | resets-at            |
      | weekly | 100          | true     | 2026-12-13T11:00:00Z |
    And the following model responses are queued:
      | type | content                                               | model        |
      | text | {"target": {"model": "lantern"}, "reason": "careful"} | quick-wire   |
      | text | Lit.                                                  | lantern-wire |
    When the user sends "Refactor the beacon scheduler" on session "harbor" via memory comm
    Then LLM request 2 matches:
      | key   | value        |
      | model | lantern-wire |

  @wip
  Scenario: a provider with no held report, or an unknown one, keeps its models
    Given the quota report held for provider "rook" is unknown
    And the following model responses are queued:
      | type | content                                               | model        |
      | text | {"target": {"model": "lantern"}, "reason": "careful"} | quick-wire   |
      | text | Lit.                                                  | lantern-wire |
    When the user sends "Refactor the beacon scheduler" on session "harbor" via memory comm
    Then LLM request 2 matches:
      | key   | value        |
      | model | lantern-wire |

  @wip
  Scenario: when every candidate drops the turn runs on the crew's own model
    Given the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path                | value        |
      | dispatch.candidates | [:lantern]   |
    And the quota report held for provider "rook" is:
      | id     | used-percent | limited? | resets-at            |
      | weekly | 100          | true     | 2026-12-15T09:00:00Z |
    And the following model responses are queued:
      | type | content | model       |
      | text | Lit.    | sprint-wire |
    When the user sends "Is the beacon lit?" on session "harbor" via memory comm
    Then LLM request 1 matches:
      | key   | value       |
      | model | sprint-wire |
    And the log has entries matching:
      | level | event               | session | reason         |
      | :warn | :dispatch/skipped   | harbor  | :no-candidates |

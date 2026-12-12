Feature: A held request does not depend on another turn to wake its idle session
  The turn queue's scheduled sweep rechecks idle sessions. If a request has
  waited over thirty seconds despite an available session and resources, it
  starts it and warns with the request and session identifiers (isaac-asa1).

  Background:
    Given default Grover setup
    And the following sessions exist:
      | name   |
      | harbor |

  Scenario: an old held request on an idle session is recovered and reported
    Given the current time is "2026-03-01T18:00:00"
    And the isaac EDN file "turns/orphan.edn" exists with:
      | path       | value                |
      | id         | orphan               |
      | session    | harbor               |
      | input      | Answer the lookout   |
      | state      | :held                |
      | created-at | 2026-03-01T17:59:00Z |
    And the following model responses are queued:
      | type | content  | model |
      | text | All clear | echo |
    When the turn queue ticks at "2026-03-01T18:00:00"
    Then session "harbor" has transcript matching:
      | type    | message.role | message.content |
      | message | assistant    | All clear       |
    And the log has entries matching:
      | level | event                 | session | id     |
      | :warn | :turn.queue/idle-held | harbor  | orphan |

  Scenario: a held turn displays its waiting age before it starts
    Given the current time is "2026-03-01T18:00:00"
    And the isaac EDN file "turns/orphan.edn" exists with:
      | path       | value                |
      | id         | orphan               |
      | session    | harbor               |
      | input      | Answer the lookout   |
      | state      | :held                |
      | created-at | 2026-03-01T17:58:00Z |
    When isaac is run with "turns list"
    Then the stdout matches:
      | session | state | held for |
      | harbor  | held  | 2m 0s    |

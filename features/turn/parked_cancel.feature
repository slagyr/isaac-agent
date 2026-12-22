Feature: Cancelling a parked turn ends it for good (isaac-27hr)
  Cancel used to clear a parked turn's marker and leave its record :suspended
  until the next boot, so `isaac turns` still listed it and a cron job holding
  it skipped every tick. Now the record closes as cancelled with the marker,
  and nothing wakes the turn again: not its retry time, a login or a boot.

  Background:
    Given default Grover setup
    And the following sessions exist:
      | name   |
      | harbor |
    And the isaac EDN file "turns/dawn-1.edn" exists with:
      | path       | value                          |
      | id         | dawn-1                         |
      | session    | harbor                         |
      | input      | Report the dawn                |
      | origin     | {:kind :cron :name "daybreak"} |
      | state      | :queued                        |
      | created-at | 2026-04-21T09:59:00Z           |
    And the following model responses are queued:
      | type       | status | retry-after | content        | model |
      | http-error | 429    | 60          |                | echo  |
      | text       |        |             | Aye, Cordelia. | echo  |

  @wip
  Scenario: cancelling a parked turn closes its record as cancelled
    When the turn queue ticks at "2026-04-21T10:00:00Z"
    And the turn is cancelled on session "harbor"
    Then the isaac file "turns/dawn-1.edn" EDN contains:
      | path        | value      |
      | state       | :finished  |
      | outcome     | :cancelled |
      | finished-at | #*         |
    And the isaac file "turns/dawn-1.edn" does not contain ":reply"
    And no turn marker exists for session "harbor"

  @wip
  Scenario: sessions cancel closes a parked turn's record too
    When the turn queue ticks at "2026-04-21T10:00:00Z"
    And isaac is run with "sessions cancel harbor"
    Then the isaac file "turns/dawn-1.edn" EDN contains:
      | path    | value      |
      | state   | :finished  |
      | outcome | :cancelled |
    When the resume sweep runs at "2026-04-21T10:02:00Z"
    Then no turn marker exists for session "harbor"
    And the log has no entries matching:
      | event         |
      | :turn/resumed |

  @wip
  Scenario: a cancelled parked turn is not woken by a login, its retry time or a boot
    When the turn queue ticks at "2026-04-21T10:00:00Z"
    And the turn is cancelled on session "harbor"
    And the stored oauth tokens for "grover" are replaced by a fresh login
    And the resume sweep runs at "2026-04-21T10:00:30Z"
    And the resume sweep runs at "2026-04-21T10:02:00Z"
    And interrupted turns are resumed at "2026-04-21T10:03:00Z"
    And the turn queue ticks at "2026-04-21T10:03:10Z"
    Then the latest turn on session "harbor" matches:
      | key     | value     | #comment           |
      | id      | dawn-1    | no resume followed |
      | outcome | cancelled |                    |
    And session "harbor" has transcript matching:
      | #index | type    | message.role | message.content |
      | -1     | message | user         | Report the dawn |
    And the log has no entries matching:
      | event         |
      | :turn/resumed |

  @wip
  Scenario: input waiting behind a cancelled parked turn runs next
    When the turn queue ticks at "2026-04-21T10:00:00Z"
    And the user sends "Status report?" on session "harbor" at "2026-04-21T10:00:10Z"
    And the turn is cancelled on session "harbor"
    And the turn queue ticks at "2026-04-21T10:00:20Z"
    Then session "harbor" has transcript matching:
      | #index | type    | message.role | message.content |
      | -3     | message | user         | Report the dawn |
      | -2     | message | user         | Status report?  |
      | -1     | message | assistant    | Aye, Cordelia.  |

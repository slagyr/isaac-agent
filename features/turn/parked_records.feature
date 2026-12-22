Feature: A queued turn parked on provider weather is closed by whatever ends it (isaac-27hr)
  When a queued turn walls, two things remember it: the session's turn marker,
  which the weather sweep resumes from, and the turn record, left :suspended.
  The marker was cleared when the turn finally ended but the record was not,
  so `isaac turns` showed a suspended turn for ever and its reply was lost.

  Now the record follows the turn. The sweep finishes it with the outcome and
  the reply; a boot resume closes it and names the turn that carries on. A
  suspended record older than thirty minutes that no live weather marker owns
  is closed at boot as interrupted, with no invented reply. A marker owns its
  session's newest suspended record, however old that is.

  While a session is parked, new input waits behind the parked turn: it can't
  overwrite the marker, and a boot resume doesn't absorb it.

  Background:
    Given default Grover setup
    And the following sessions exist:
      | name   |
      | harbor |

  @wip
  Scenario: the weather sweep finishes the parked record with the reply
    Given the following model responses are queued:
      | type       | status | retry-after | content           | model |
      | http-error | 429    | 60          |                   | echo  |
      | text       |        |             | Dawn watch clear. | echo  |
    When a turn is submitted with:
      | key         | value           |
      | id          | dawn-1          |
      | input       | Report the dawn |
      | session     | harbor          |
      | origin.kind | cron            |
    And the turn queue ticks at "2026-04-21T10:00:00Z"
    Then the isaac file "turns/dawn-1.edn" EDN contains:
      | path  | value      |
      | state | :suspended |
    When the resume sweep runs at "2026-04-21T10:02:00Z"
    Then the isaac file "turns/dawn-1.edn" EDN contains:
      | path        | value             |
      | state       | :finished         |
      | outcome     | :ok               |
      | finished-at | #*                |
      | reply       | Dawn watch clear. |
    And no turn marker exists for session "harbor"

  @wip
  Scenario: a resumed turn that fails closes the parked record with its reason
    Given the following model responses are queued:
      | type       | status | retry-after | message          | model |
      | http-error | 429    | 60          |                  | echo  |
      | http-error | 400    |             | lamp oil spilled | echo  |
    When a turn is submitted with:
      | key         | value           |
      | id          | dawn-1          |
      | input       | Report the dawn |
      | session     | harbor          |
      | origin.kind | cron            |
    And the turn queue ticks at "2026-04-21T10:00:00Z"
    And the resume sweep runs at "2026-04-21T10:02:00Z"
    Then the isaac file "turns/dawn-1.edn" EDN contains:
      | path    | value                   |
      | state   | :finished               |
      | outcome | :error                  |
      | reason  | #".*lamp oil spilled.*" |

  @wip
  Scenario: a resumed turn that walls again leaves the record parked
    Given the following model responses are queued:
      | type       | status | retry-after | model |
      | http-error | 429    | 60          | echo  |
      | http-error | 429    | 60          | echo  |
    When a turn is submitted with:
      | key         | value           |
      | id          | dawn-1          |
      | input       | Report the dawn |
      | session     | harbor          |
      | origin.kind | cron            |
    And the turn queue ticks at "2026-04-21T10:00:00Z"
    And the resume sweep runs at "2026-04-21T10:02:00Z"
    Then the isaac file "turns/dawn-1.edn" EDN contains:
      | path  | value      |
      | state | :suspended |
    And a turn marker exists for session "harbor" with:
      | key           | value |
      | suspended     | true  |
      | suspend-count | 2     |

  @wip
  Scenario: a boot resume closes the parked record and names the turn that carries on
    Given the isaac EDN file "turns/dawn-1.edn" exists with:
      | path       | value                          |
      | id         | dawn-1                         |
      | session    | harbor                         |
      | input      | Report the dawn                |
      | origin     | {:kind :cron :name "daybreak"} |
      | state      | :suspended                     |
      | outcome    | :ok                            |
      | created-at | 2026-04-21T09:50:00Z           |
    And the isaac EDN file "sessions/turns/harbor.edn" exists with:
      | path         | value                |
      | source       | :cron                |
      | suspended    | true                 |
      | reason       | :wall                |
      | suspended-at | 2026-04-21T09:50:00Z |
      | retry-at     | 2026-04-21T09:59:00Z |
    When interrupted turns are resumed at "2026-04-21T10:00:00Z"
    Then the isaac file "turns/dawn-1.edn" EDN contains:
      | path       | value        |
      | state      | :finished    |
      | outcome    | :interrupted |
      | resumed-by | #*           |
    And the latest turn on session "harbor" matches:
      | key         | value  |
      | origin.kind | resume |
      | resumes     | dawn-1 |

  @wip
  Scenario: boot closes a suspended record that no weather marker owns
    Given the isaac EDN file "turns/dawn-1.edn" exists with:
      | path       | value                | #comment                    |
      | id         | dawn-1               |                             |
      | session    | harbor               |                             |
      | input      | Report the dawn      |                             |
      | state      | :suspended           |                             |
      | created-at | 2026-04-21T09:29:59Z | thirty minutes and a second |
    When interrupted turns are resumed at "2026-04-21T10:00:00Z"
    Then the isaac file "turns/dawn-1.edn" EDN contains:
      | path        | value               |
      | state       | :finished           |
      | outcome     | :interrupted        |
      | reason      | :orphaned-suspended |
      | finished-at | #*                  |
    And the isaac file "turns/dawn-1.edn" does not contain ":reply"

  @wip
  Scenario: boot leaves an unowned suspended record alone until it is older than thirty minutes
    Given the isaac EDN file "turns/dawn-1.edn" exists with:
      | path       | value                | #comment               |
      | id         | dawn-1               |                        |
      | session    | harbor               |                        |
      | input      | Report the dawn      |                        |
      | state      | :suspended           |                        |
      | created-at | 2026-04-21T09:30:00Z | thirty minutes exactly |
    When interrupted turns are resumed at "2026-04-21T10:00:00Z"
    Then the isaac file "turns/dawn-1.edn" EDN contains:
      | path  | value      |
      | state | :suspended |

  @wip
  Scenario: a live weather marker keeps its session's newest suspended record, however old
    Given the isaac EDN file "turns/dawn-1.edn" exists with:
      | path       | value                | #comment             |
      | id         | dawn-1               | an older stray       |
      | session    | harbor               |                      |
      | input      | Report the dawn      |                      |
      | state      | :suspended           |                      |
      | created-at | 2026-04-19T06:00:00Z |                      |
    And the isaac EDN file "turns/dawn-2.edn" exists with:
      | path       | value                | #comment             |
      | id         | dawn-2               | parked for a day     |
      | session    | harbor               |                      |
      | input      | Report the dawn      |                      |
      | state      | :suspended           |                      |
      | created-at | 2026-04-20T06:00:00Z |                      |
    And the isaac EDN file "sessions/turns/harbor.edn" exists with:
      | path         | value                |
      | source       | :cron                |
      | suspended    | true                 |
      | reason       | :wall                |
      | suspended-at | 2026-04-20T06:00:00Z |
      | retry-at     | 2026-04-21T11:00:00Z |
    When interrupted turns are resumed at "2026-04-21T10:00:00Z"
    Then the isaac file "turns/dawn-1.edn" EDN contains:
      | path   | value               |
      | state  | :finished           |
      | reason | :orphaned-suspended |
    And the isaac file "turns/dawn-2.edn" EDN contains:
      | path  | value      |
      | state | :suspended |
    And a turn marker exists for session "harbor" with:
      | key       | value                |
      | suspended | true                 |
      | retry-at  | 2026-04-21T11:00:00Z |

  @wip
  Scenario: a message sent to a parked session waits and leaves the marker alone
    Given the following model responses are queued:
      | type       | status | retry-after | content        | model |
      | http-error | 429    | 60          |                | echo  |
      | text       |        |             | Aye, Cordelia. | echo  |
    And the isaac EDN file "turns/dawn-1.edn" exists with:
      | path       | value                          |
      | id         | dawn-1                         |
      | session    | harbor                         |
      | input      | Report the dawn                |
      | origin     | {:kind :cron :name "daybreak"} |
      | state      | :queued                        |
      | created-at | 2026-04-21T09:59:00Z           |
    When the turn queue ticks at "2026-04-21T10:00:00Z"
    And the user sends "Status report?" on session "harbor" at "2026-04-21T10:00:10Z"
    And the turn queue ticks at "2026-04-21T10:00:20Z"
    Then the latest turn on session "harbor" matches:
      | key     | value          | #comment    |
      | input   | Status report? |             |
      | outcome |                | has not run |
    And a turn marker exists for session "harbor" with:
      | key       | value                |
      | suspended | true                 |
      | retry-at  | 2026-04-21T10:01:00Z |
      | turn-id   | dawn-1               |

  @wip
  Scenario: a message that waited behind a parked turn runs after it, and each keeps its own reply
    Given the following model responses are queued:
      | type       | status | retry-after | content           | model |
      | http-error | 429    | 60          |                   | echo  |
      | text       |        |             | Dawn watch clear. | echo  |
      | text       |        |             | Aye, Cordelia.    | echo  |
    And the isaac EDN file "turns/dawn-1.edn" exists with:
      | path       | value                          |
      | id         | dawn-1                         |
      | session    | harbor                         |
      | input      | Report the dawn                |
      | origin     | {:kind :cron :name "daybreak"} |
      | state      | :queued                        |
      | created-at | 2026-04-21T09:59:00Z           |
    When the turn queue ticks at "2026-04-21T10:00:00Z"
    And the user sends "Status report?" on session "harbor" at "2026-04-21T10:00:10Z"
    And the resume sweep runs at "2026-04-21T10:02:00Z"
    And the turn queue ticks at "2026-04-21T10:02:10Z"
    Then session "harbor" has transcript matching:
      | #index | type    | message.role | message.content   |
      | -3     | message | assistant    | Dawn watch clear. |
      | -2     | message | user         | Status report?    |
      | -1     | message | assistant    | Aye, Cordelia.    |
    And the isaac file "turns/dawn-1.edn" EDN contains:
      | path  | value             |
      | reply | Dawn watch clear. |
    And the log has no entries matching:
      | event          |
      | :turn/absorbed |

  @wip
  Scenario: a boot resume runs ahead of the waiting message and does not absorb it
    Given the following model responses are queued:
      | type       | status | retry-after | content           | model |
      | http-error | 429    | 60          |                   | echo  |
      | text       |        |             | Dawn watch clear. | echo  |
      | text       |        |             | Aye, Cordelia.    | echo  |
    And the isaac EDN file "turns/dawn-1.edn" exists with:
      | path       | value                          |
      | id         | dawn-1                         |
      | session    | harbor                         |
      | input      | Report the dawn                |
      | origin     | {:kind :cron :name "daybreak"} |
      | state      | :queued                        |
      | created-at | 2026-04-21T09:59:00Z           |
    When the turn queue ticks at "2026-04-21T10:00:00Z"
    And the user sends "Status report?" on session "harbor" at "2026-04-21T10:00:10Z"
    And interrupted turns are resumed at "2026-04-21T10:02:00Z"
    And the turn queue ticks at "2026-04-21T10:02:10Z"
    Then session "harbor" has transcript matching:
      | #index | type    | message.role | message.content    |
      | -4     | message | user         | #".*interrupted.*" |
      | -3     | message | assistant    | Dawn watch clear.  |
      | -2     | message | user         | Status report?     |
      | -1     | message | assistant    | Aye, Cordelia.     |
    And the log has no entries matching:
      | event          |
      | :turn/absorbed |

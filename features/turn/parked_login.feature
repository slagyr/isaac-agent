Feature: A fresh login wakes the turn it unblocks (isaac-27hr)
  A turn parked on a provider's wall waits for its retry time. A login changes
  the provider's stored tokens, so the wall it parked on is gone (isaac-p6j0)
  and there is nothing left to wait for: the parked turn resumes at once, and
  the messages waiting behind it follow in order.

  Two limits. A turn that has since moved to another provider gains nothing
  from the old provider's login, so it keeps its retry time. And a parked turn
  runs once, however many things find it due: the login, the weather sweep, a
  boot resume and the queue tick all need the session's one in-flight
  reservation to touch it.

  Background:
    Given default Grover setup
    And the isaac EDN file "config/models/primary.edn" exists with:
      | path           | value          |
      | model          | primary-wire   |
      | provider       | grover:chatgpt |
      | context-window | 128000         |
    And the isaac EDN file "config/models/relay.edn" exists with:
      | path           | value            |
      | model          | relay-wire       |
      | provider       | grover:anthropic |
      | context-window | 128000           |
    And the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path  | value   |
      | model | primary |
    And the following sessions exist:
      | name   | crew     |
      | harbor | cordelia |
    And the isaac EDN file "turns/dawn-1.edn" exists with:
      | path       | value                          |
      | id         | dawn-1                         |
      | session    | harbor                         |
      | input      | Report the dawn                |
      | origin     | {:kind :cron :name "daybreak"} |
      | state      | :queued                        |
      | created-at | 2026-04-21T09:59:00Z           |

  @wip
  Scenario: a login wakes the parked turn before its retry time, and waiting input runs after it
    Given the following model responses are queued:
      | type       | status | retry-after | content           | model        |
      | http-error | 429    | 3600        |                   | primary-wire |
      | text       |        |             | Dawn watch clear. | primary-wire |
      | text       |        |             | Aye, Cordelia.    | primary-wire |
    When the turn queue ticks at "2026-04-21T10:00:00Z"
    And the user sends "Status report?" on session "harbor" at "2026-04-21T10:00:10Z"
    And the stored oauth tokens for "chatgpt" are replaced by a fresh login
    And the resume sweep runs at "2026-04-21T10:01:00Z"
    And the turn queue ticks at "2026-04-21T10:01:10Z"
    Then session "harbor" has transcript matching:
      | #index | type    | message.role | message.content   |
      | -3     | message | assistant    | Dawn watch clear. |
      | -2     | message | user         | Status report?    |
      | -1     | message | assistant    | Aye, Cordelia.    |
    And the isaac file "turns/dawn-1.edn" EDN contains:
      | path    | value             |
      | state   | :finished         |
      | outcome | :ok               |
      | reply   | Dawn watch clear. |
    And the log has entries matching:
      | level | event         | session | trigger |
      | :info | :turn/resumed | harbor  | :login  |

  @wip
  Scenario: a message sent after the login does not wait for the sweep
    Given the following model responses are queued:
      | type       | status | retry-after | content           | model        |
      | http-error | 429    | 3600        |                   | primary-wire |
      | text       |        |             | Dawn watch clear. | primary-wire |
      | text       |        |             | Aye, Cordelia.    | primary-wire |
    When the turn queue ticks at "2026-04-21T10:00:00Z"
    And the stored oauth tokens for "chatgpt" are replaced by a fresh login
    And the user sends "Status report?" on session "harbor" at "2026-04-21T10:01:00Z"
    Then the turn result is "reply"
    And session "harbor" has transcript matching:
      | #index | type    | message.role | message.content   |
      | -3     | message | assistant    | Dawn watch clear. |
      | -2     | message | user         | Status report?    |
      | -1     | message | assistant    | Aye, Cordelia.    |

  @wip
  Scenario: a message sent after the login does not overtake one already waiting
    Given the following model responses are queued:
      | type       | status | retry-after | content           | model        |
      | http-error | 429    | 3600        |                   | primary-wire |
      | text       |        |             | Dawn watch clear. | primary-wire |
      | text       |        |             | Aye, Cordelia.    | primary-wire |
      | text       |        |             | High at noon.     | primary-wire |
    When the turn queue ticks at "2026-04-21T10:00:00Z"
    And the user sends "Status report?" on session "harbor" at "2026-04-21T10:00:10Z"
    And the stored oauth tokens for "chatgpt" are replaced by a fresh login
    And the user sends "And the tide?" on session "harbor" at "2026-04-21T10:01:00Z"
    And the turn queue ticks at "2026-04-21T10:01:10Z"
    Then session "harbor" has transcript matching:
      | #index | type    | message.role | message.content   |
      | -5     | message | assistant    | Dawn watch clear. |
      | -4     | message | user         | Status report?    |
      | -3     | message | assistant    | Aye, Cordelia.    |
      | -2     | message | user         | And the tide?     |
      | -1     | message | assistant    | High at noon.     |

  @wip
  Scenario: tokens rewritten unchanged leave the turn parked
    Given the stored oauth tokens for "chatgpt" are replaced by a fresh login
    And the following model responses are queued:
      | type       | status | retry-after | model        |
      | http-error | 429    | 3600        | primary-wire |
    When the turn queue ticks at "2026-04-21T10:00:00Z"
    And the stored oauth tokens for "chatgpt" are rewritten unchanged
    And the resume sweep runs at "2026-04-21T10:01:00Z"
    Then the isaac file "turns/dawn-1.edn" EDN contains:
      | path  | value      |
      | state | :suspended |
    And the log has no entries matching:
      | event         |
      | :turn/resumed |

  @wip
  Scenario: a login on the old provider does not wake a turn moved to another one
    Given the following model responses are queued:
      | type       | status | retry-after | content           | model        |
      | http-error | 429    | 3600        |                   | primary-wire |
      | text       |        |             | Dawn watch clear. | relay-wire   |
    When the turn queue ticks at "2026-04-21T10:00:00Z"
    And the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path  | value |
      | model | relay |
    And the stored oauth tokens for "chatgpt" are replaced by a fresh login
    And the resume sweep runs at "2026-04-21T10:01:00Z"
    Then the isaac file "turns/dawn-1.edn" EDN contains:
      | path  | value      |
      | state | :suspended |
    And the log has no entries matching:
      | event         |
      | :turn/resumed |
    When the resume sweep runs at "2026-04-21T11:00:01Z"
    Then the isaac file "turns/dawn-1.edn" EDN contains:
      | path  | value             | #comment                          |
      | state | :finished         | its own retry time still wakes it |
      | reply | Dawn watch clear. |                                   |

  @wip
  Scenario: a turn woken by a login is not driven again by the sweep, a boot resume or the queue
    Given the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path  | value  | #comment                              |
      | model | grover | its scripted replies can hold (:wait) |
    And the following model responses are queued:
      | type       | status | retry-after | content           | model | wait |
      | http-error | 429    | 3600        |                   | echo  |      |
      | text       |        |             | Dawn watch clear. | echo  | true |
      | text       |        |             | Aye, Cordelia.    | echo  |      |
    When the turn queue ticks at "2026-04-21T10:00:00Z"
    And the user sends "Status report?" on session "harbor" at "2026-04-21T10:00:10Z"
    And the stored oauth tokens for "grover" are replaced by a fresh login
    And the resume sweep starts at "2026-04-21T10:01:00Z"
    Then within 5 seconds session "harbor" is waiting on the model
    When the resume sweep runs at "2026-04-21T11:30:00Z"
    And interrupted turns are resumed at "2026-04-21T11:30:00Z"
    And the turn queue ticks at "2026-04-21T11:30:00Z"
    And the model releases session "harbor"
    And the turn ends on session "harbor"
    And the turn queue ticks at "2026-04-21T11:30:10Z"
    Then session "harbor" has transcript matching:
      | #index | type    | message.role | message.content                       |
      | -5     | message | user         | Report the dawn                       |
      | -4     | message | user         | #"interrupted by provider weather.*"  |
      | -3     | message | assistant    | Dawn watch clear.                     |
      | -2     | message | user         | Status report?                        |
      | -1     | message | assistant    | Aye, Cordelia.                        |
    And the log has 1 entries matching ":turn/resumed"

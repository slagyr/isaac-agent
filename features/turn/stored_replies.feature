Feature: A queued turn's final reply waits on its record until someone reads it (isaac-27hr)
  A queued turn answers on a live comm, and a live comm lives in one process.
  After a restart the turn still runs, but nobody hears it. So when a queued
  turn ends well and no comm was there to take its reply, the reply is kept on
  the turn record as :reply, for a later reader such as a cron tick.

  That is a second copy of transcript text, so it is not kept for long. It is
  dropped when a reader has delivered it, when its session is deleted, and
  eight days after the turn finished: one weekly interval plus a day, so a
  weekly job's next tick still finds it. The record then says why and when
  (:reply-cleared, :reply-cleared-at) and how long the text was
  (:reply-chars), never the text.

  Background:
    Given default Grover setup
    And the following sessions exist:
      | name    |
      | harbor  |
      | logbook |

  @wip
  Scenario: a queued turn with no comm keeps its final reply on its record
    Given the following model responses are queued:
      | type | content           | model |
      | text | Dawn watch clear. | echo  |
    When a turn is submitted with:
      | key         | value           |
      | id          | dawn-1          |
      | input       | Report the dawn |
      | session     | harbor          |
      | origin.kind | cron            |
    And the turn queue ticks at "2026-03-01T06:00:00"
    Then the isaac file "turns/dawn-1.edn" EDN contains:
      | path    | value             |
      | state   | :finished         |
      | outcome | :ok               |
      | reply   | Dawn watch clear. |

  @wip
  Scenario: a reply its comm already received is not copied to the record
    Given config:
      | key                          | value  |
      | defaults.crew.mid-turn-input | :queue |
    And the LLM response is delayed by 2 seconds
    And the following model responses are queued:
      | type | content           | model |
      | text | Setting sail.     | echo  |
      | text | Dawn watch clear. | echo  |
    When the user sends "Leave harbor" on session "harbor" without waiting via memory comm
    And the delayed response starts on session "harbor"
    And the user sends "Report the dawn" on session "harbor" without waiting via memory comm
    And the turns on session "harbor" finish
    Then the latest turn on session "harbor" matches:
      | key     | value           | #comment                    |
      | input   | Report the dawn |                             |
      | state   | finished        |                             |
      | outcome | ok              |                             |
      | reply   |                 | the memory comm received it |

  @wip
  Scenario: requests that ran as one turn keep one copy, on the record that ran
    Given the isaac EDN file "turns/dawn-1.edn" exists with:
      | path         | value                |
      | id           | dawn-1               |
      | session      | harbor               |
      | input        | Report the dawn      |
      | state        | :waiting-session     |
      | coalesce-key | watch                |
      | created-at   | 2026-03-01T05:59:01Z |
    And the isaac EDN file "turns/dawn-2.edn" exists with:
      | path         | value                |
      | id           | dawn-2               |
      | session      | harbor               |
      | input        | And the tide         |
      | state        | :waiting-session     |
      | coalesce-key | watch                |
      | created-at   | 2026-03-01T05:59:02Z |
    And the following model responses are queued:
      | type | content                 | model |
      | text | Watch clear, tide high. | echo  |
    When the turn queue ticks at "2026-03-01T06:00:00"
    Then the isaac file "turns/dawn-1.edn" EDN contains:
      | path  | value                   |
      | reply | Watch clear, tide high. |
    And the isaac file "turns/dawn-2.edn" EDN contains:
      | path        | value     |
      | state       | :finished |
      | merged-into | dawn-1    |
    And the isaac file "turns/dawn-2.edn" does not contain "tide high"

  @wip
  Scenario: deleting a session drops its turns' stored replies and no others
    Given the isaac EDN file "turns/dawn-1.edn" exists with:
      | path        | value                |
      | id          | dawn-1               |
      | session     | harbor               |
      | input       | Report the dawn      |
      | state       | :finished            |
      | outcome     | :ok                  |
      | finished-at | 2026-03-01T06:00:00Z |
      | reply       | Dawn watch clear.    |
    And the isaac EDN file "turns/entry-1.edn" exists with:
      | path        | value                |
      | id          | entry-1              |
      | session     | logbook              |
      | input       | Begin the entry      |
      | state       | :finished            |
      | outcome     | :ok                  |
      | finished-at | 2026-03-01T06:00:00Z |
      | reply       | Entry begun.         |
    When isaac is run with "sessions delete harbor"
    Then the exit code is 0
    And the isaac file "turns/dawn-1.edn" does not contain "Dawn watch clear."
    And the isaac file "turns/dawn-1.edn" EDN contains:
      | path             | value            |
      | reply-cleared    | :session-deleted |
      | reply-cleared-at | #*               |
      | reply-chars      | 17               |
    And the isaac file "turns/entry-1.edn" EDN contains:
      | path  | value        |
      | reply | Entry begun. |

  @wip
  Scenario: a stored reply is dropped once its turn finished more than eight days ago
    Given the isaac EDN file "turns/dawn-1.edn" exists with:
      | path        | value                | #comment                      |
      | id          | dawn-1               |                               |
      | session     | harbor               |                               |
      | input       | Report the dawn      |                               |
      | state       | :finished            |                               |
      | outcome     | :ok                  |                               |
      | finished-at | 2026-03-01T05:59:59Z | eight days and a second before |
      | reply       | Dawn watch clear.    |                               |
    And the isaac EDN file "turns/entry-1.edn" exists with:
      | path        | value                | #comment           |
      | id          | entry-1              |                    |
      | session     | logbook              |                    |
      | input       | Begin the entry      |                    |
      | state       | :finished            |                    |
      | outcome     | :ok                  |                    |
      | finished-at | 2026-03-01T06:00:00Z | eight days exactly |
      | reply       | Entry begun.         |                    |
    When stored replies are expired at "2026-03-09T06:00:00Z"
    Then the isaac file "turns/dawn-1.edn" does not contain "Dawn watch clear."
    And the isaac file "turns/dawn-1.edn" EDN contains:
      | path          | value    |
      | reply-cleared | :expired |
      | reply-chars   | 17       |
    And the isaac file "turns/entry-1.edn" EDN contains:
      | path  | value        |
      | reply | Entry begun. |
    And the log has entries matching:
      | level | event                       | reason   | count |
      | :info | :turn.queue/replies-cleared | :expired | 1     |

  @wip
  Scenario: the stored-reply expiry is registered with the shared scheduler
    When the weather sweep is started
    Then the scheduled tasks include:
      | id                  | trigger.kind | trigger.ms |
      | turn/expire-replies | interval     | 3600000    |

Feature: A recovered turn reports one final outcome under the original request id
  The queue may assign a new id each time it resumes a turn. Observers
  still know the work by the request they originally accepted.

  Background:
    Given default Grover setup
    And a recording turn observer "logbook"
    And a recording turn observer "watch"
    And the following sessions exist:
      | name   |
      | harbor |
    And session "harbor" has transcript:
      | type    | message.role | message.content |
      | message | user         | Light the lamp  |
    And the isaac EDN file "turns/t-original.edn" exists with:
      | path       | value                 |
      | id         | t-original            |
      | session    | harbor                |
      | input      | Light the lamp        |
      | origin     | {:kind :hail}         |
      | observers  | [:logbook :watch]     |
      | state      | :suspended            |
      | created-at | 2026-12-29T17:59:00Z  |
    And the isaac EDN file "sessions/turns/harbor.edn" exists with:
      | path           | value                |
      | source         | :hail                |
      | queue-turn-id  | t-original           |
      | suspended      | true                 |
      | boundary       | :clean               |
      | started-at     | 2026-12-29T17:59:01Z |
      | interrupted-at | 2026-12-29T17:59:30Z |

  @wip
  Scenario: both original observers receive one success after the worker resumes
    Given the following model responses are queued:
      | type | content     | model |
      | text | Lamp is lit | echo  |
    When interrupted turns are resumed at "2026-12-29T18:00:00Z"
    And the turn queue ticks at "2026-12-29T18:00:01Z"
    And interrupted turns are resumed at "2026-12-29T18:01:00Z"
    And the turn queue ticks at "2026-12-29T18:01:01Z"
    Then turn observer "logbook" received these endings:
      | turn-id    | outcome |
      | t-original | ok      |
    And turn observer "watch" received these endings:
      | turn-id    | outcome |
      | t-original | ok      |

  @wip
  Scenario: a resumed worker that fails reports its error to the original observers
    Given the following model responses are queued:
      | type       | status | message       | model |
      | http-error | 400    | Wick is damp  | echo  |
    When interrupted turns are resumed at "2026-12-29T18:00:00Z"
    And the turn queue ticks at "2026-12-29T18:00:01Z"
    And interrupted turns are resumed at "2026-12-29T18:01:00Z"
    And the turn queue ticks at "2026-12-29T18:01:01Z"
    Then turn observer "logbook" received these endings:
      | turn-id    | outcome | reason       |
      | t-original | error   | Wick is damp |
    And turn observer "watch" received these endings:
      | turn-id    | outcome | reason       |
      | t-original | error   | Wick is damp |

  @wip
  Scenario: dropping a queued recovery reports the original request once
    When interrupted turns are resumed at "2026-12-29T18:00:00Z"
    And isaac is run with "turns show t-original"
    And isaac is run with "turns drop #held-id"
    Then the stdout contains "dropped"
    When isaac is run with "turns drop #held-id"
    Then the exit code is 1
    When interrupted turns are resumed at "2026-12-29T18:01:00Z"
    And the turn queue ticks at "2026-12-29T18:01:01Z"
    Then turn observer "logbook" received these endings:
      | turn-id    | outcome | reason  |
      | t-original | died    | dropped |
    And turn observer "watch" received these endings:
      | turn-id    | outcome | reason  |
      | t-original | died    | dropped |

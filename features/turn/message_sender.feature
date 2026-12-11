Feature: Who said what — a message keeps its sender, and the crew is told
  A turn record says who started it (:from). The user message that turn
  writes to the transcript carries the same reference, as stored: the
  contact or the handle for an outside party, or the crew member, schedule
  or CLI that started it. When the sender is an outside party, the crew
  reads the message as "<name>: <text>", in the turn that brings it and in
  every later turn that replays it, so a session with several speakers
  stays readable. The stored message text is exactly what was sent. A
  message from the host itself (the CLI, a schedule) is shown unlabelled.

  Tracked by isaac-k841.

  Background:
    Given default Grover setup
    And the following sessions exist:
      | name   |
      | harbor |

  @wip
  Scenario: a message from an outside sender is stored with who sent it, text untouched
    Given the following model responses are queued:
      | type | content      | model |
      | text | Setting sail | echo  |
    When a turn is submitted with:
      | key       | value        |
      | id        | tide-9       |
      | input     | Leave harbor |
      | session   | harbor       |
      | from.kind | handle       |
      | from.comm | logbook      |
      | from.id   | cordelia-7   |
      | from.name | Cordelia     |
    And the turn queue ticks at "2026-03-01T18:00:00"
    Then session "harbor" has transcript matching:
      | type    | message.role | message.content | message.from.kind | message.from.comm | message.from.id | message.from.name |
      | message | user         | Leave harbor    | handle            | logbook           | cordelia-7      | Cordelia          |
      | message | assistant    | Setting sail    |                   |                   |                 |                   |

  @wip
  Scenario: the crew reads an outside sender's message under their name
    Given the following model responses are queued:
      | type | content      | model |
      | text | Setting sail | echo  |
    When a turn is submitted with:
      | key       | value        |
      | id        | tide-9       |
      | input     | Leave harbor |
      | session   | harbor       |
      | from.kind | handle       |
      | from.comm | logbook      |
      | from.id   | cordelia-7   |
      | from.name | Cordelia     |
    And the turn queue ticks at "2026-03-01T18:00:00"
    Then the last LLM request matches:
      | key                  | value                  |
      | messages[-1].role    | user                   |
      | messages[-1].content | Cordelia: Leave harbor |

  @wip
  Scenario: two speakers in one session stay told apart on a later turn
    Given the following model responses are queued:
      | type | content      | model |
      | text | Setting sail | echo  |
      | text | Holding      | echo  |
    When a turn is submitted with:
      | key       | value        |
      | id        | tide-9       |
      | input     | Leave harbor |
      | session   | harbor       |
      | from.kind | handle       |
      | from.comm | logbook      |
      | from.id   | cordelia-7   |
      | from.name | Cordelia     |
    And the turn queue ticks at "2026-03-01T18:00:00"
    And a turn is submitted with:
      | key       | value         |
      | id        | tide-10       |
      | input     | Hold fast     |
      | session   | harbor        |
      | from.kind | handle        |
      | from.comm | logbook       |
      | from.id   | bartholomew-2 |
      | from.name | Bartholomew   |
    And the turn queue ticks at "2026-03-01T18:05:00"
    Then the last LLM request matches:
      | key                  | value                  |
      | messages[-3].content | Cordelia: Leave harbor |
      | messages[-2].content | Setting sail           |
      | messages[-1].content | Bartholomew: Hold fast |

  @wip
  Scenario: an outside sender with no name is shown by their id
    Given the following model responses are queued:
      | type | content      | model |
      | text | Setting sail | echo  |
    When a turn is submitted with:
      | key       | value        |
      | id        | tide-9       |
      | input     | Leave harbor |
      | session   | harbor       |
      | from.kind | handle       |
      | from.comm | logbook      |
      | from.id   | cordelia-7   |
    And the turn queue ticks at "2026-03-01T18:00:00"
    Then the last LLM request matches:
      | key                  | value                    |
      | messages[-1].content | cordelia-7: Leave harbor |

  @wip
  Scenario: a message from the CLI is stored as from the CLI and shown unlabelled
    Given the following model responses are queued:
      | type | content      | model |
      | text | Setting sail | echo  |
    When isaac is run with "prompt --queue --session harbor -m 'Leave harbor'"
    And the turn queue ticks at "2026-03-01T18:00:00"
    Then session "harbor" has transcript matching:
      | type    | message.role | message.content | message.from.kind |
      | message | user         | Leave harbor    | cli               |
    And the last LLM request matches:
      | key                  | value        |
      | messages[-1].content | Leave harbor |

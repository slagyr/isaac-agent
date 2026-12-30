Feature: Subagent control
  A parent sees and controls the children it spawned with subagent__spawn
  (features/tool/subagents.feature). subagent__list reports each child's
  handle, crew, model, state (queued, running, done, cancelled, failed) and
  cycles. subagent__cancel stops a child; the parent still gets a result turn,
  marked cancelled. A crew's :max-subagents (default 4) caps how many
  children a parent has unfinished at once. Each child logs
  :subagent/started and :subagent/ended.

  Background:
    Given default Grover setup
    And the isaac EDN file "config/models/parrot.edn" exists with:
      | path           | value   |
      | model          | squawk  |
      | provider       | :grover |
      | context-window | 16384   |
    And the following sessions exist:
      | name   | crew |
      | bridge | main |
    And the current session is "bridge"

  Scenario: subagent__list shows the parent's children and their state (isaac-urog)
    Given the following model responses are queued:
      | type | content         | model |
      | text | Three moorings. | echo  |
      | text | Noted.          | echo  |
    When the tool "subagent__spawn" is called with:
      | prompt | Count the moorings. |
    And the tool "subagent__list" is called
    Then the tool result JSON has:
      | path               | value  |
      | children[0].handle | #*     |
      | children[0].crew   | main   |
      | children[0].model  | grover |
      | children[0].state  | queued |
    When the turn queue ticks at "2026-03-01T18:00:00"
    And the tool "subagent__list" is called
    Then the tool result JSON has:
      | path               | value |
      | children[0].state  | done  |
      | children[0].cycles | 1     |

  Scenario: subagent__cancel stops a child and the parent hears it was cancelled (isaac-urog)
    Given the following model responses are queued:
      | type | content                | model |
      | text | Noted, scout recalled. | echo  |
    When the tool "subagent__spawn" is called with:
      | prompt | Count the moorings. |
    Then the tool result JSON has:
      | path   | value        |
      | handle | #"\S+":scout |
    When the tool "subagent__cancel" is called with:
      | handle | #scout |
    Then the tool result is not an error
    When the turn queue ticks at "2026-03-01T18:00:00"
    Then session "bridge" has transcript matching:
      | #index | type    | message.role | message.content        |
      | -2     | message | user         | #"(?s).*cancelled.*"   |
      | -1     | message | assistant    | Noted, scout recalled. |
    When the tool "subagent__list" is called
    Then the tool result JSON has:
      | path              | value     |
      | children[0].state | cancelled |

  Scenario: spawning past the per-parent limit fails until a child finishes (isaac-urog)
    Given config:
      | key                         | value |
      | defaults.crew.max-subagents | 2     |
    And the following model responses are queued:
      | type | content | model |
      | text | Done.   | echo  |
      | text | Done.   | echo  |
      | text | Noted.  | echo  |
      | text | Noted.  | echo  |
    When the tool "subagent__spawn" is called with:
      | prompt | Count the moorings. |
    And the tool "subagent__spawn" is called with:
      | prompt | Count the buoys. |
    And the tool "subagent__spawn" is called with:
      | prompt | Count the gulls. |
    Then the tool result is an error
    And the tool result contains "subagent limit reached (2 running)"
    And the session count is 3
    When the turn queue ticks at "2026-03-01T18:00:00"
    And the tool "subagent__spawn" is called with:
      | prompt | Count the gulls. |
    Then the tool result is not an error

  Scenario: a child's start and end are logged with its parent, crew, model and outcome (isaac-urog)
    Given the following model responses are queued:
      | type | content         | model  |
      | text | Three moorings. | squawk |
      | text | Noted.          | echo   |
    When the tool "subagent__spawn" is called with:
      | prompt | Count the moorings. |
      | model  | parrot              |
    And the turn queue ticks at "2026-03-01T18:00:00"
    Then the log has entries matching:
      | level | event             | parent | session | crew | model  | cycles | tokens | outcome |
      | :info | :subagent/started | bridge | #*      | main | parrot |        |        |         |
      | :info | :subagent/ended   | bridge | #*      | main | parrot | 1      | #*     | ok      |

  Scenario: a child that goes through a tool cycle reports its real cycle count (isaac-1ja8)
    Given the crew "main" allows tools: "fs/read"
    And the following model responses are queued:
      | model | tool_call | arguments                                     |
      | echo  | fs__read  | {"file_path": "target/test-state/harbor.edn"} |
      | model | type      | content                                       |
      | echo  | text      | Three moorings.                               |
      | echo  | text      | Noted.                                        |
    When the tool "subagent__spawn" is called with:
      | prompt | Count the moorings. |
    And the turn queue ticks at "2026-03-01T18:00:00"
    And the tool "subagent__list" is called
    Then the tool result JSON has:
      | path               | value |
      | children[0].state  | done  |
      | children[0].cycles | 2     |
    And the log has entries matching:
      | level | event           | parent | cycles | outcome |
      | :info | :subagent/ended | bridge | 2      | ok      |
    When the turn queue ticks at "2026-03-01T18:00:10"
    Then session "bridge" has transcript matching:
      | #index | type    | message.role | message.content                        |
      | -2     | message | user         | #"(?s).*Three moorings\..*cycles: 2 .*" |
      | -1     | message | assistant    | Noted.                                 |

  Scenario: a child suspended by provider weather is waiting, not finished, and reports once when it completes (isaac-cpiz)
    Given the following model responses are queued:
      | model  | type       | status | retry-after |
      | squawk | http-error | 429    | 60          |
    When the tool "subagent__spawn" is called with:
      | prompt | Count the moorings. |
      | model  | parrot              |
    And the turn queue ticks at "2026-03-01T18:00:00"
    Then the log has entries matching:
      | level | event           | reason |
      | :warn | :turn/suspended | :wall  |
    When the tool "subagent__list" is called
    Then the tool result JSON has:
      | path              | value     |
      | children[0].state | suspended |
    Given the following model responses are queued:
      | type | content         | model  |
      | text | Three moorings. | squawk |
      | text | Noted.          | echo   |
    When the resume sweep runs at "2026-03-01T18:02:00"
    And the turn queue ticks at "2026-03-01T18:02:10"
    And the tool "subagent__list" is called
    Then the tool result JSON has:
      | path              | value |
      | children[0].state | done  |
    And the log has exactly 1 entries matching:
      | event           | parent |
      | :subagent/ended | bridge |
    And the log has entries matching:
      | level | event           | parent | outcome |
      | :info | :subagent/ended | bridge | ok      |
    And session "bridge" has transcript matching:
      | #index | type    | message.role | message.content             |
      | -2     | message | user         | #"(?s).*Three moorings\..*" |
      | -1     | message | assistant    | Noted.                      |

  Scenario: cancelling a suspended child finishes it and frees its slot (isaac-hkfw)
    Given config:
      | key                         | value |
      | defaults.crew.max-subagents | 1     |
    And the following model responses are queued:
      | type | content | model |
      | text | Noted.  | echo  |
    When the tool "subagent__spawn" is called with:
      | prompt | Count the moorings. |
    Then the tool result JSON has:
      | path   | value        |
      | handle | #"\S+":scout |
    Given the child turn is left suspended by a shutdown
    When the tool "subagent__cancel" is called with:
      | handle | #scout |
    Then the tool result is not an error
    When the turn queue ticks at "2026-03-01T18:00:00"
    Then session "bridge" has transcript matching:
      | #index | type    | message.role | message.content      |
      | -2     | message | user         | #"(?s).*cancelled.*" |
      | -1     | message | assistant    | Noted.               |
    When the tool "subagent__list" is called
    Then the tool result JSON has:
      | path              | value     |
      | children[0].state | cancelled |
    When the tool "subagent__spawn" is called with:
      | prompt | Count the buoys. |
    Then the tool result is not an error

  Scenario: a child left suspended with nothing to resume is failed at boot and frees its slot (isaac-hkfw)
    Given config:
      | key                         | value |
      | defaults.crew.max-subagents | 1     |
    And the following model responses are queued:
      | type | content | model |
      | text | Noted.  | echo  |
    When the tool "subagent__spawn" is called with:
      | prompt | Count the moorings. |
    Given the child turn is left suspended by a shutdown
    When interrupted turns are resumed at "2026-03-01T18:00:00Z"
    Then the log has entries matching:
      | level | event              | parent |
      | :warn | :subagent/orphaned | bridge |
    When the turn queue ticks at "2026-03-01T18:00:00"
    Then session "bridge" has transcript matching:
      | #index | type    | message.role | message.content                                      |
      | -2     | message | user         | #"(?s).*Child failed: interrupted by a restart.*"    |
      | -1     | message | assistant    | Noted.                                               |
    When the tool "subagent__list" is called
    Then the tool result JSON has:
      | path              | value  |
      | children[0].state | failed |
    When the tool "subagent__spawn" is called with:
      | prompt | Count the buoys. |
    Then the tool result is not an error

  Scenario: a child suspended by shutdown resumes and reports once to its parent (isaac-o1yh)
    Given the following model responses are queued:
      | type | content         | model  | wait |
      | text | Still counting. | squawk | true |
      | text | Three moorings. | squawk |      |
      | text | Noted.          | echo   |      |
    When the tool "subagent__spawn" is called with:
      | prompt | Count the moorings. |
      | model  | parrot              |
    And the running child's turn queue starts at "2026-03-01T18:00:00"
    Then within 5 seconds the running child waits in cycle 1
    When in-flight turns are suspended with timeout 5000ms
    And the tool "subagent__list" is called
    Then the tool result JSON has:
      | path              | value     |
      | children[0].state | suspended |
    When interrupted turns are resumed at "2026-03-01T18:01:00Z"
    And the turn queue ticks at "2026-03-01T18:01:01Z"
    And interrupted turns are resumed at "2026-03-01T18:02:00Z"
    And the turn queue ticks at "2026-03-01T18:02:01Z"
    And the tool "subagent__list" is called
    Then the tool result JSON has:
      | path              | value  |
      | children[0].state | done   |
    And the log has exactly 1 entries matching:
      | event           | parent |
      | :subagent/ended | bridge |
    And session "bridge" has 3 transcript entries
    And session "bridge" has transcript matching:
      | #index | type    | message.role | message.content             |
      | -2     | message | user         | #"(?s).*Three moorings\..*" |
      | -1     | message | assistant    | Noted.                      |

  @wip
  Scenario: a child interrupted after a tool call counts its cycles across shutdown
    Given the crew "main" allows tools: "fs/read"
    And the following model responses are queued:
      | model | tool_call | arguments                                     |
      | echo  | fs__read  | {"file_path": "target/test-state/harbor.edn"} |
      | model | type      | content                                | wait |
      | echo  | text      | Still counting.                        | true |
      | echo  | text      | Three moorings.                        |      |
      | echo  | text      | Noted.                                 |      |
    When the tool "subagent__spawn" is called with:
      | prompt | Count the moorings. |
    And the running child's turn queue starts at "2026-03-01T18:00:00"
    Then within 5 seconds the running child waits in cycle 2
    When in-flight turns are suspended with timeout 5000ms
    And interrupted turns are resumed at "2026-03-01T18:01:00Z"
    And the turn queue ticks at "2026-03-01T18:01:01Z"
    And the tool "subagent__list" is called
    Then the tool result JSON has:
      | path               | value |
      | children[0].state  | done  |
      | children[0].cycles | 3     |
    And the log has entries matching:
      | level | event           | parent | cycles | outcome |
      | :info | :subagent/ended | bridge | 3      | ok      |
    And session "bridge" has transcript matching:
      | #index | type    | message.role | message.content                        |
      | -2     | message | user         | #"(?s).*Three moorings\..*cycles: 3 .*" |
      | -1     | message | assistant    | Noted.                                 |

Feature: A turn someone is waiting on keeps slow commands in the foreground
  Foreman reads a worker's verdict from the message that ends its turn, and
  a sub-agent's last message is its answer to its parent. Either would be
  taken too early if the crew started a slow check in the background and
  ended the turn. A turn submitted with observers is told to wait for its
  commands instead. An ordinary chat stays free during a slow check.

  Background:
    Given default Grover setup
    And the built-in tools are registered
    And the crew "main" allows tools: "exec/run,subagent/spawn"
    And the following sessions exist:
      | name   | crew |
      | bridge | main |

  @wip
  Scenario: a turn with an observer is told to wait for its slow commands
    Given the following model responses are queued:
      | type | content       | model |
      | text | Stock checked | echo  |
    When isaac is run with "prompt -m 'Check stock' --session bridge --observer lookout"
    Then the system prompt contains "Someone is waiting for how this turn ends."
    And the system prompt contains "Run slow commands in the foreground"

  @wip
  Scenario: a sub-agent is told to wait, because its last message is its answer
    Given the current session is "bridge"
    And the following model responses are queued:
      | type | content       | model |
      | text | Stock checked | echo  |
    When the tool "subagent__spawn" is called with:
      | prompt | Check stock |
    And the turn queue ticks at "2026-03-01T18:00:00"
    Then the system prompt contains "Someone is waiting for how this turn ends."
    And the system prompt contains "Run slow commands in the foreground"

  @wip
  Scenario: an ordinary chat is still told to keep the conversation available
    Given the following model responses are queued:
      | type | content       | model |
      | text | Stock checked | echo  |
    When the user sends "Check stock" on session "bridge"
    Then the system prompt contains "Otherwise keep chat available during slow checks."

  @wip
  Scenario: a turn resumed after a restart is still told to wait
    Given the isaac EDN file "turns/t-orig.edn" exists with:
      | path       | value                |
      | id         | t-orig               |
      | session    | bridge               |
      | input      | Check stock          |
      | origin     | {:kind :hail}        |
      | observers  | [:lookout]           |
      | state      | :running             |
      | created-at | 2026-04-21T09:59:00Z |
    And the isaac EDN file "sessions/turns/bridge.edn" exists with:
      | path           | value                |
      | source         | :hail                |
      | started-at     | 2026-04-21T09:59:30Z |
      | suspended      | true                 |
      | interrupted-at | 2026-04-21T09:59:50Z |
    And the following model responses are queued:
      | type | content       | model |
      | text | Stock checked | echo  |
    When interrupted turns are resumed at "2026-04-21T10:00:00Z"
    And the turn queue ticks at "2026-04-21T10:00:05Z"
    Then the system prompt contains "Run slow commands in the foreground"

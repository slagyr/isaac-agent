Feature: Honor an exact shell command in the current request
  Background:
    Given default Grover setup
    And the following sessions exist:
      | name   | crew |
      | bridge | main |
    And the built-in tools are registered
    And the crew "main" allows tools: "exec/run"

  @wip
  Scenario: reject a help probe and an unrelated background launch
    Given the following model responses are queued:
      | type      | content | model | tool_call | arguments                                    |
      | tool_call |         |       | exec__run | {"command":"./inventory --help"}             |
      | tool_call |         |       | exec__run | {"command":"printf extra","background":true} |
      | text      | Stopped | echo  |           |                                              |
    When the user sends "Check stock. The only command permitted is ./inventory. Do not contact anyone." on session "bridge" via memory comm
    Then session "bridge" has transcript matching:
      | #index | type    | message.role | message.isError | message.content       |
      | -4     | message | toolResult   | true            | #".*exact command.*"  |
      | -2     | message | toolResult   | true            | #".*exact command.*"  |
      | -1     | message | assistant    |                 | Stopped               |

  @wip
  Scenario: a command with arguments can run once and the next user request is independent
    Given the following model responses are queued:
      | type      | content | model | tool_call | arguments                          |
      | tool_call |         |       | exec__run | {"command":"printf ferry --help"}  |
      | tool_call |         |       | exec__run | {"command":"printf ferry"}         |
      | tool_call |         |       | exec__run | {"command":"printf ferry"}         |
      | text      | Ready   | echo  |           |                                    |
    When the user sends "The only command permitted is `printf ferry`." on session "bridge" via memory comm
    Then session "bridge" has transcript matching:
      | #index | type    | message.role | message.isError | message.content       |
      | -6     | message | toolResult   | true            | #".*exact command.*"  |
      | -4     | message | toolResult   | false           | ferry                 |
      | -2     | message | toolResult   | true            | #".*already.*"        |
      | -1     | message | assistant    |                 | Ready                 |
    Given the following model responses are queued:
      | type      | content | model | tool_call | arguments                |
      | tool_call |         |       | exec__run | {"command":"printf new"} |
      | text      | Done    | echo  |           |                          |
    When the user sends "Check again with the new command" on session "bridge" via memory comm
    Then session "bridge" has transcript matching:
      | type    | message.role | message.content |
      | message | toolResult   | new             |
      | message | assistant    | Done            |

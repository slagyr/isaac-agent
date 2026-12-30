Feature: A background command reports back to its own session
  A crew can finish its turn while a command is running. The command's
  result wakes the session without another message from the person.

  Scenario: completion after the conversation goes idle
    Given default Grover setup
    And the following sessions exist:
      | name   | crew |
      | bridge | main |
    And the built-in tools are registered
    And the crew "main" allows tools: "exec/run"
    And the following model responses are queued:
      | type      | content          | model | tool_call | arguments                                                    |
      | tool_call |                  |       | exec__run | {"command":"sleep 0.4; printf dock-open","background":true} |
      | text      | Checking.        | echo  |           |                                                              |
      | text      | The dock opened. | echo  |           |                                                              |
    When the user sends "Check the dock" on session "bridge" via memory comm
    Then within 5 seconds session "bridge" has transcript matching:
      | #index | type    | message.role | message.content               |
      | -3     | message | assistant    | Checking.                     |
      | -2     | message | user         | #"(?s).*exit 0.*dock-open.*" |
      | -1     | message | assistant    | The dock opened.              |

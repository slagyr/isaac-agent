Feature: Follow a running command from the issuing chat
  A crew can finish its turn and still hear about progress before a command ends.

  @wip
  Scenario: progress wakes the chat before the final result
    Given default Grover setup
    And the following sessions exist:
      | name   | crew |
      | bridge | main |
    And the built-in tools are registered
    And the crew "main" allows tools: "exec/run"
    And the following model responses are queued:
      | type      | content         | model | tool_call | arguments                                                                            |
      | tool_call |                 |       | exec__run | {"command":"echo loading; echo casting; sleep 3; printf sailed","monitor":true,"timeout":10000} |
      | text      | Watching.       | echo  |           |                                                                                      |
      | text      | Casting off.    | echo  |           |                                                                                      |
      | text      | They sailed.    | echo  |           |                                                                                      |
    When the user sends "Watch the ferry" on session "bridge" via memory comm
    Then within 10 seconds session "bridge" has transcript matching:
      | #index | type    | message.role | message.content                               |
      | -5     | message | assistant    | Watching.                                     |
      | -4     | message | user         | #"(?s).*untrusted data.*loading.*casting.*"   |
      | -3     | message | assistant    | Casting off.                                  |
      | -2     | message | user         | #"(?s).*exit 0.*untrusted data.*sailed.*"     |
      | -1     | message | assistant    | They sailed.                                  |

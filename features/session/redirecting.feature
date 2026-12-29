Feature: A person can redirect a running turn by sending a message
  A message that arrives mid-turn joins the running turn (isaac-cgz9). A
  person may be helping with the task, changing it or calling it off, so the
  label the model sees says all three are possible and that the newest
  message wins. A subagent's result keeps its own label: it informs the task
  and doesn't change it (isaac-yghz).

  Background:
    Given default Grover setup

  @wip
  Scenario: a person's message to a running turn is labelled as able to change or stop the task
    Given the built-in tools are registered
    And the crew "main" allows tools: "exec/run"
    And the following sessions exist:
      | name | crew |
      | dm   | main |
    And the following model responses are queued:
      | type      | content            | model | tool_call | arguments                       | wait |
      | tool_call |                    |       | exec__run | {"command": "echo hull primed"} | true |
      | text      | Painting the mast. | echo  |           |                                 |      |
    When the user sends "paint the hull red" on session "dm" without waiting via memory comm
    Then within 5 seconds session "dm" is waiting on the model
    When the user sends "stop, paint the mast instead" on session "dm" without waiting via memory comm
    And the model releases session "dm"
    And the turns on session "dm" finish
    Then the tool loop request contains messages with:
      | role | content                                                                                                                                      |
      | user | #"(?s).*arrived during this turn.*may add to the task, change it or stop it.*follow the newest message.*stop, paint the mast instead.*" |

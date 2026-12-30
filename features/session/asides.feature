Feature: What the crew says between steps is kept
  A crew often writes something and then uses a tool: a remark, a finding, or
  the answer to a message that joined the turn. That text is stored once, in
  the same entry as the tool call it came with, so the session still reads in
  full later and the crew can see what it already said (isaac-ihh2).

  Background:
    Given default Grover setup
    And config:
      | key                       | value  |
      | defaults.crew.tools.allow | [:all] |
    And the built-in tools are registered
    And the following sessions exist:
      | name    |
      | logbook |
    And the following model responses are queued:
      | type | content                 | tool_call | arguments              | model |
      | text | The bilge is dry.       | exec__run | {"command": "echo hi"} | echo  |
      | text | All hatches are closed. |           |                        | echo  |
    When the user sends "Check the ship" on session "logbook"

  @wip
  Scenario: text written before a tool call is stored with that call
    Then session "logbook" has 5 transcript entries
    And session "logbook" has transcript matching:
      | type    | message.role | message.content         | message.content[0].text | message.content[1].name |
      | message | user         | Check the ship          |                         |                         |
      | message | assistant    |                         | The bilge is dry.       | exec__run               |
      | message | toolResult   | #"(?s).*hi.*"           |                         |                         |
      | message | assistant    | All hatches are closed. |                         |                         |

  @wip
  Scenario: an OpenAI-style model is shown what it said before a tool call
    When the prompt for session "logbook" is built for provider "openai"
    Then the prompt messages contain a tool call with:
      | key                         | value             |
      | role                        | assistant         |
      | content                     | The bilge is dry. |
      | tool_calls[0].function.name | exec__run         |

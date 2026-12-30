Feature: A crew can say something to the person before its turn ends
  Some models return what they write between tool calls only as a summary.
  What a crew puts inside a tool call arrives word for word, so comm__say is
  how it tells the person something they should read now: a finding, a
  question, or a part they asked to see. It speaks in the conversation the
  turn belongs to; comm__send is for writing to somewhere else (isaac-nczk).

  Background:
    Given default Grover setup
    And config:
      | key                       | value                  |
      | defaults.crew.tools.allow | [:comm/say :exec/run] |
    And the built-in tools are registered
    And the following sessions exist:
      | name    | crew |
      | logbook | main |

  @wip
  Scenario: what the crew says goes out word for word, as it happens
    Given the following model responses are queued:
      | type     | tool_call | arguments                      | content     | model |
      | toolCall | comm__say | {"text": "The bilge is dry."}  |             | echo  |
      | toolCall | exec__run | {"command": "echo hi"}         |             | echo  |
      | text     |           |                                | All secure. | echo  |
    When the user sends "Check the ship" on session "logbook" via memory comm
    Then the memory comm has events matching:
      | event     | text              | tool-name |
      | chatter   | The bilge is dry. |           |
      | aside     | The bilge is dry. |           |
      | tool-call |                   | exec__run |
      | reply     | All secure.       |           |

  @wip
  Scenario: what the crew said stays in the session, so it knows it said it
    Given the following model responses are queued:
      | type     | tool_call | arguments                     | content     | model |
      | toolCall | comm__say | {"text": "The bilge is dry."} |             | echo  |
      | text     |           |                               | All secure. | echo  |
    When the user sends "Check the ship" on session "logbook"
    Then session "logbook" has transcript matching:
      | type    | message.role | message.content[0].name | message.content[0].arguments.text | message.content | message.isError |
      | message | assistant    | comm__say               | The bilge is dry.                 |                 |                 |
      | message | toolResult   |                         |                                   |                 | false           |
      | message | assistant    |                         |                                   | All secure.     |                 |

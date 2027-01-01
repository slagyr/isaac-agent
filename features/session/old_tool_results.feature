Feature: Old tool results are sent shortened
  A tool result rides in every later request of its session, long after the
  reply that needed it. In a big conversation they are most of what is sent.
  Once a whole turn has passed, a long result is sent as its start and end
  with a note of what was left out. The stored transcript keeps all of it.

  Background:
    Given default Grover setup
    And the isaac EDN file "config/crew/main.edn" exists with:
      | path  | value            |
      | model | grover           |
      | soul  | You are Atticus. |
    And config:
      | key                                 | value |
      | defaults.tools.old-result-max-chars | 40    |
    And the following sessions exist:
      | name   |
      | purser |

  @wip
  Scenario: a long result is shortened after a whole turn; a loaded skill and the last turn's results stay whole
    Given session "purser" has transcript:
      | type       | message.role | message.content                                                                    | id     | name         | arguments                |
      | message    | user         | What is in the hold? Keep the books the ship's way.                                |        |              |                          |
      | toolCall   |              |                                                                                    | call_1 | prompt__load | {"name":"ledger"}        |
      | toolResult |              | Enter stores in the morning, spares at noon, and never strike out a line in ink    | call_1 |              |                          |
      | toolCall   |              |                                                                                    | call_2 | exec__run    | {"command":"cat hold"}   |
      | toolResult |              | Flour, salt, coffee and water casks forward; skybeam lenses and longwave tubes aft | call_2 |              |                          |
      | message    | assistant    | Stores forward, spares aft.                                                        |        |              |                          |
      | message    | user         | And the galley?                                                                    |        |              |                          |
      | toolCall   |              |                                                                                    | call_3 | exec__run    | {"command":"cat galley"} |
      | toolResult |              | Twelve casks, four of them short; two kettles, one cracked; no biscuit at all      | call_3 |              |                          |
      | message    | assistant    | Short on casks, out of biscuit.                                                    |        |              |                          |
    And the following model responses are queued:
      | type | content | model |
      | text | Aye.    | echo  |
    When the user sends "order biscuit" on session "purser"
    Then the last LLM request matches:
      | key                 | value                                                                                                  |
      | messages[3].content | #"(?s).*Enter stores in the morning, spares at noon, and never strike out a line in ink"               |
      | messages[5].content | #"(?s).*Flour, salt, coffee \n.*42 characters of this old result left out.*\nd longwave tubes aft"     |
      | messages[9].content | #"(?s).*Twelve casks, four of them short; two kettles, one cracked; no biscuit at all"                 |
    And session "purser" has transcript matching:
      | type    | message.role | message.content                                                                    |
      | message | toolResult   | Flour, salt, coffee and water casks forward; skybeam lenses and longwave tubes aft |

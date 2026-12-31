Feature: A transcript line that cannot be read costs only that line
  A stored transcript can hold a line that is not valid EDN: an old writer's
  bad quoting, or damage on disk. Reading steps over that line, logs where it
  is, and carries on, so one bad line never hides the rest of the session or
  breaks a listing of every session. The line itself is never thrown away
  (isaac-lru8).

  Background:
    Given default Grover setup
    And the session store uses the file implementation
    And the following sessions exist:
      | name    | crew |
      | logbook | main |

  @wip
  Scenario: the history around an unreadable line can still be read
    Given the isaac file "sessions/main/logbook/0.ednl" exists with:
      """
      {:type "message" :id "a1" :message {:role "user" :content "Check the bilge"}}
      {:type "message" :id "a2" :message {:role "assistant" :content "see scenarios " 1-2. ""}}
      {:type "message" :id "a3" :message {:role "assistant" :content "The bilge is dry"}}
      """
    Then session "logbook" has chronicle matching:
      | type    | message.content  |
      | message | Check the bilge  |
      | message | The bilge is dry |
    And the log has entries matching:
      | level | event                       | session | transcript | line |
      | :warn | :transcript/line-unreadable | logbook | 0.ednl     | 2    |

  @wip
  Scenario: an unreadable line does not break the list of sessions
    Given the isaac file "sessions/main/logbook/0.ednl" exists with:
      """
      {:type "message" :id "a1" :message {:role "assistant" :content "see scenarios " 1-2. ""}}
      {:type "message" :id "a2" :message {:role "user" :content "Check the bilge"}}
      """
    And the isaac file "sessions/index.edn" exists with:
      """
      {"logbook" {:crew "main" :id "logbook"}}
      """
    When isaac is run with "sessions list"
    Then the stdout contains "logbook"
    And the exit code is 0

  @wip
  Scenario: a session with an unreadable line can still take a turn
    Given the isaac file "sessions/main/logbook/current.ednl" exists with:
      """
      {:type "message" :id "a1" :message {:role "user" :content "Check the bilge"}}
      {:type "message" :id "a2" :message {:role "assistant" :content "never closed
      {:type "message" :id "a3" :message {:role "assistant" :content "The bilge is dry"}}

      """
    And the following model responses are queued:
      | type | content        | model |
      | text | Hatches closed | echo  |
    When the user sends "Close the hatches" on session "logbook"
    Then session "logbook" has transcript matching:
      | type    | message.content   |
      | message | Check the bilge   |
      | message | The bilge is dry  |
      | message | Close the hatches |
      | message | Hatches closed    |

  @wip
  Scenario: resuming after a crash drops the torn last line and nothing before it
    Given the isaac file "sessions/main/logbook/current.ednl" exists with:
      """
      {:type "message" :id "a1" :message {:role "user" :content "Check the bilge"}}
      {:type "message" :id "a2" :message {:role "assistant" :content "never closed
      {:type "message" :id "a3" :message {:role "assistant" :content "The bilge is dry"}}
      {:type "mess
      """
    And the isaac EDN file "sessions/turns/logbook.edn" exists with:
      | path       | value                |
      | source     | :comm                |
      | started-at | 2026-04-21T09:59:30Z |
    And the following model responses are queued:
      | type | content    | model |
      | text | Continuing | echo  |
    When interrupted turns are resumed at "2026-04-21T10:00:00Z"
    And the turn queue ticks at "2026-04-21T10:00:05Z"
    Then session "logbook" has transcript matching:
      | type    | message.content  |
      | message | Check the bilge  |
      | message | The bilge is dry |
      | message | Continuing       |
    And the file "sessions/main/logbook/current.ednl" contains "never closed"

  @wip
  Scenario: compaction keeps an unreadable line with the history it sets aside
    Given the isaac file "sessions/main/logbook/current.ednl" exists with:
      """
      {:type "message" :id "a1" :message {:role "user" :content "Check the bilge"}}
      {:type "message" :id "a2" :message {:role "assistant" :content "never closed
      {:type "message" :id "a3" :message {:role "assistant" :content "The bilge is dry"}}
      {:type "message" :id "a4" :message {:role "user" :content "Close the hatches"}}
      """
    When compaction is spliced into session "logbook" with:
      | key              | value            |
      | summary          | Bilge is checked |
      | firstKeptIndex   | 2                |
      | compactedIndexes | [0, 1]           |
      | tokensBefore     | 20               |
    Then session "logbook" has active transcript matching:
      | type       | summary          | message.content   |
      | compaction | Bilge is checked |                   |
      | message    |                  | Close the hatches |
    And the file "sessions/main/logbook/0.ednl" contains "never closed"

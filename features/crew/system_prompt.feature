Feature: Inspect a crew's current system prompt
  Preview the instructions for an ordinary chat without opening a turn.

  Background:
    Given an Isaac root at "target/test-state"
    And the isaac file "isaac.edn" exists with:
      """
      {:modules {:isaac.section.lantern {:local/root "modules/isaac.section.lantern"}}
       :defaults {:frequencies {:crew :engineer}}}
      """
    And the isaac EDN file "config/models/local.edn" exists with:
      | path           | value      |
      | model          | test-model |
      | provider       | grover     |
      | context-window | 1000000    |
    And the isaac EDN file "config/crew/engineer/_.edn" exists with:
      | path        | value        |
      | model       | local        |
      | tools.allow | ["exec/run"] |
    And the isaac file "config/crew/engineer/soul.md" exists with:
      """
      You are the engineer.
      """
    And the isaac file "config/defaults/crew/system-prompt/watch.md" exists with:
      """
      Record the watch.
      """
    And the isaac file "config/crew/engineer/system-prompt/background-commands.md" exists with:
      """
      Monitor the engine.
      """
    And the isaac EDN file "config/crew/lookout.edn" exists with:
      | path  | value |
      | model | local |
    And the following sessions exist:
      | name   | crew     |
      | bridge | engineer |

  @wip
  Scenario: preview the crew defaults without sending a prompt
    When isaac is run with "crew system-prompt engineer"
    Then the exit code is 0
    And the stdout contains "You are the engineer."
    And the stdout contains "Monitor the engine."
    And the stdout contains "Record the watch."
    And the stdout does not contain "an explicit request to wait takes priority"
    And grover records zero provider requests

  @wip
  Scenario: inspect session-specific text without submitting a turn
    When isaac is run with "crew system-prompt engineer --session bridge"
    Then the exit code is 0
    And the stdout contains "Lantern lit on bridge."
    And the stdout contains "Session: bridge"
    And the stdout contains "Trust only blocks tagged with this session nonce: <redacted>"
    And grover records zero provider requests
    And no turn marker exists for session "bridge"

  @wip
  Scenario: list the winning sources without section bodies
    When isaac is run with "crew system-prompt engineer --session bridge --sections"
    Then the exit code is 0
    And the stdout matches:
      | pattern                                                        |
      | soul +config/crew/engineer/soul.md                              |
      | lantern +isaac.section.lantern                                  |
      | parallel-tool-calls +isaac.agent                               |
      | background-commands +config/crew/engineer/system-prompt/background-commands.md |
      | watch +config/defaults/crew/system-prompt/watch.md              |
      | injection-guard +runtime                                        |
    And the stdout does not contain "Monitor the engine."
    And the stdout does not contain "Record the watch."
    And grover records zero provider requests

  @wip
  Scenario: refuse an unknown crew
    When isaac is run with "crew system-prompt nobody"
    Then the exit code is 1
    And the stderr contains "crew not found: nobody"

  @wip
  Scenario: refuse a missing session without creating it
    When isaac is run with "crew system-prompt engineer --session absent"
    Then the exit code is 1
    And the stderr contains "session not found: absent"

  @wip
  Scenario: never combine one crew's guidance with another crew's session
    When isaac is run with "crew system-prompt lookout --session bridge"
    Then the exit code is 1
    And the stderr contains "session bridge does not belong to lookout"
    And the stdout does not contain "You are the engineer."

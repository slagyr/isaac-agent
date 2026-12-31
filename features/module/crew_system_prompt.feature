Feature: Customize crew system prompts with Markdown
  A crew replaces only the sections it names. Tool settings still control
  whether a section applies.

  Background:
    Given an Isaac root at "target/test-state"
    And the built-in tools are registered
    And the isaac EDN file "config/models/local.edn" exists with:
      | path           | value      |
      | model          | test-model |
      | provider       | grover     |
      | context-window | 1000000    |

  @wip
  Scenario: a crew replaces one default, inherits another and adds its own section
    Given the isaac file "config/defaults/crew/system-prompt/watch.md" exists with:
      """
      Record the watch.
      """
    And the isaac file "config/defaults/crew/system-prompt/briefing.md" exists with:
      """
      Send a short briefing.
      """
    And the isaac EDN file "config/crew/engineer/_.edn" exists with:
      | path        | value        |
      | model       | local        |
      | tools.allow | ["exec/run"] |
    And the isaac file "config/crew/engineer/soul.md" exists with:
      """
      You are the engineer.
      """
    And the isaac file "config/crew/engineer/system-prompt/briefing.md" exists with:
      """
      Include fuel levels.
      """
    And the isaac file "config/crew/engineer/system-prompt/logbook.md" exists with:
      """
      Sign the logbook.
      """
    And the isaac file "config/crew/engineer/system-prompt/background-commands.md" exists with:
      """
      Check the engine while we talk.
      """
    And the isaac file "config/crew/lookout.md" exists with:
      """
      ---
      model: local
      ---
      You are the lookout.
      """
    And the following sessions exist:
      | name   | crew     |
      | engine | engineer |
      | deck   | lookout  |
    And the following model responses are queued:
      | type | content | model      |
      | text | Ready.  | test-model |
      | text | Ready.  | test-model |
    And system prompt composition is observed for the next turn
    When the user sends "Status?" on session "engine"
    Then the assembled system prompt includes these sections in order:
      | section             | text                            |
      | soul                | You are the engineer.           |
      | parallel-tool-calls | Tool discipline                 |
      | background-commands | Check the engine while we talk. |
      | briefing            | Include fuel levels.            |
      | logbook             | Sign the logbook.               |
      | watch               | Record the watch.               |
      | session-identity    | Session: engine                 |
    And the system prompt contains "Include fuel levels."
    And the system prompt does not contain "Send a short briefing."
    And the system prompt does not contain "an explicit request to wait takes priority"
    When the user sends "Status?" on session "deck"
    Then the system prompt contains "You are the lookout."
    And the system prompt contains "Send a short briefing."
    And the system prompt contains "Record the watch."
    And the system prompt does not contain "Sign the logbook."
    And the system prompt does not contain "Include fuel levels."

  @wip
  Scenario: tool guidance stays inapplicable when the crew lacks the corresponding tools
    Given the isaac EDN file "config/crew/lookout.edn" exists with:
      | path        | value       |
      | model       | local       |
      | tools.allow | ["fs/read"] |
    And the isaac file "config/defaults/crew/system-prompt/background-commands.md" exists with:
      """
      Check the engine.
      """
    And the isaac file "config/defaults/crew/system-prompt/subagent-delegation.md" exists with:
      """
      Delegate a patrol.
      """
    And the following sessions exist:
      | name | crew    |
      | deck | lookout |
    And the following model responses are queued:
      | type | content | model      |
      | text | Ready.  | test-model |
    When the user sends "Status?" on session "deck"
    Then the system prompt contains "Tool discipline"
    And the system prompt does not contain "Check the engine."
    And the system prompt does not contain "Delegate a patrol."

  @wip
  Scenario: a section must contain text
    Given the isaac file "config/crew/lookout.edn" exists with:
      """
      {:model :local :system-prompt {:briefing 42}}
      """
    When the config is loaded
    Then the config has validation errors matching:
      | key                                 | value  |
      | crew.lookout.system-prompt.briefing | string |

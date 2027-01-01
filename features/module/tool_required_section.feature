Feature: Show module guidance only for tools available on this turn
  A section can require a tool without granting it. Replacing its text keeps that condition.

  Background:
    Given an Isaac root at "target/test-state"
    And the built-in tools are registered
    And the isaac file "isaac.edn" exists with:
      """
      {:modules {:isaac.section.buoy {:local/root "modules/isaac.section.buoy"}}
       :defaults {:frequencies {:crew :engineer}}}
      """
    And the isaac EDN file "config/models/local.edn" exists with:
      | path           | value      |
      | model          | test-model |
      | provider       | grover     |
      | context-window | 1000000    |
    And the isaac EDN file "config/crew/engineer.edn" exists with:
      | path        | value        |
      | model       | local        |
      | tools.allow | ["exec/run"] |
    And the isaac EDN file "config/crew/lookout.edn" exists with:
      | path        | value       |
      | model       | local       |
      | tools.allow | ["fs/read"] |

  @wip
  Scenario: Guidance reaches only the provider request that advertises the tool
    Given the following sessions exist:
      | name   | crew     |
      | engine | engineer |
      | bridge | lookout  |
    And the following model responses are queued:
      | type | content | model      |
      | text | Ready.  | test-model |
      | text | Ready.  | test-model |
    When the user sends "Status?" on session "engine"
    Then the system prompt contains "Run the buoy diagnostics."
    When the user sends "Status?" on session "bridge"
    Then the system prompt contains "The buoy is afloat."
    And the system prompt does not contain "Run the buoy diagnostics."

  @wip
  Scenario: A replacement inherits the requirement in a prompt preview
    Given the isaac file "config/defaults/crew/system-prompt/buoy-diagnostics.md" exists with:
      """
      Check the battery before running diagnostics.
      """
    When isaac is run with "crew system-prompt engineer"
    Then the exit code is 0
    And the stdout contains "Check the battery before running diagnostics."
    When isaac is run with "crew system-prompt lookout"
    Then the exit code is 0
    And the stdout does not contain "Check the battery before running diagnostics."
    And the stdout contains "The buoy is afloat."

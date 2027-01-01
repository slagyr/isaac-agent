Feature: Explicit validation suggests likely prompt section names
  Background:
    Given an Isaac root at "target/test-state"
    And the isaac file "config/isaac.edn" exists with:
      """
      {:defaults {:frequencies {:crew :engineer}}
       :models {:local {:model "test-model" :provider :anthropic}}
       :providers {:anthropic {}}}
      """
    And the isaac file "config/crew/engineer/_.edn" exists with:
      """
      {:model :local}
      """

  @wip
  Scenario: Each explicit check warns without changing either section
    Given the isaac file "config/crew/engineer/system-prompt/background-comands.md" exists with:
      """
      Watch the engine.
      """
    When isaac is run with "config validate"
    Then the exit code is 0
    And the stderr contains "crew.engineer.system-prompt.background-comands"
    And the stderr contains "background-commands"
    When isaac is run with "config validate --edn"
    Then the exit code is 0
    And the stdout contains "background-comands"
    And the stdout contains "background-commands"
    When isaac is run with "crew system-prompt engineer --sections"
    Then the exit code is 0
    And the stderr does not contain "Did you mean"

  @wip
  Scenario: A crew misspells an inherited section while a default misspells built-in guidance
    Given the isaac file "config/defaults/crew/system-prompt/briefing.md" exists with:
      """
      Report tides.
      """
    And the isaac file "config/defaults/crew/system-prompt/background-comands.md" exists with:
      """
      Check the engine.
      """
    And the isaac file "config/crew/engineer/system-prompt/briefng.md" exists with:
      """
      Report weather.
      """
    When isaac is run with "config validate"
    Then the exit code is 0
    And the stderr contains "defaults.crew.system-prompt.background-comands"
    And the stderr contains "crew.engineer.system-prompt.briefng"
    And the stderr contains "briefing"

  @wip
  Scenario: Exact overrides, a tie and an unrelated custom section are quiet
    Given the isaac file "config/isaac.edn" exists with:
      """
      {:defaults {:frequencies {:crew :engineer}
                  :crew {:system-prompt {:watcher "Deck" :watches "Dock"}}}
       :models {:local {:model "test-model" :provider :anthropic}}
       :providers {:anthropic {}}}
      """
    And the isaac file "config/crew/engineer/_.edn" exists with:
      """
      {:model :local :system-prompt {:watched "Tied" :logbook "Record" :background-commands "Wait"}}
      """
    When isaac is run with "config validate"
    Then the exit code is 0
    And the stderr does not contain "Did you mean"

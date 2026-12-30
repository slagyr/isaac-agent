Feature: What setting up the agent gives a new installation
  Foundation runs a module's setup on install and upgrade. The agent's lets
  every crew speak to the person mid-turn (comm__say), unless the
  installation has already said which tools its crews get (isaac-nczk).

  Background:
    Given the user home directory is "/tmp/user"

  @wip
  Scenario: a new installation lets every crew speak mid-turn
    Given an empty Isaac root at "/tmp/isaac"
    And Isaac root "/tmp/isaac" contains config:
      """
      {:tz "America/Chicago"}
      """
    When isaac is run with "modules setup isaac.agent"
    Then the exit code is 0
    And the isaac file "config/isaac.edn" EDN contains:
      | path                      | value       |
      | defaults.crew.tools.allow | [:comm/say] |

  @wip
  Scenario: an installation's own choice of default tools is left alone
    Given an empty Isaac root at "/tmp/isaac"
    And Isaac root "/tmp/isaac" contains config:
      """
      {:defaults {:crew {:tools {:allow [:fs/read]}}}}
      """
    When isaac is run with "modules setup isaac.agent"
    Then the exit code is 0
    And the isaac file "config/isaac.edn" EDN contains:
      | path                      | value      |
      | defaults.crew.tools.allow | [:fs/read] |

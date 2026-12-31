Feature: Inspect the system prompt assembled for a turn
  Inspection uses the same ordered contributions that went to the provider.
  Reading an assembled prompt must not call a dynamic contributor again.

  @wip
  Scenario: the greenhouse turn has one composition with the sources of its sections
    Given an Isaac root at "target/test-state"
    And the isaac file "isaac.edn" exists with:
      """
      {:modules {:isaac.section.beacon  {:local/root "modules/isaac.section.beacon"}
                 :isaac.section.lantern {:local/root "modules/isaac.section.lantern"}}}
      """
    And the isaac EDN file "config/models/claude.edn" exists with:
      | path           | value            |
      | model          | claude           |
      | provider       | grover:anthropic |
      | context-window | 200000           |
    And the isaac EDN file "config/crew/hieronymus.edn" exists with:
      | path  | value                                    |
      | model | claude                                   |
      | soul  | You are Hieronymus, the ship's botanist. |
    And the isaac file "prompts/rules/airlock.md" exists with:
      """
      ---
      type: rule
      description: Airlock discipline
      ---
      Seal both doors before cycling.
      """
    And the following sessions exist:
      | name       | crew       |
      | greenhouse | hieronymus |
    And the following model responses are queued:
      | type | content | model  |
      | text | Ready.  | grover |
    And system prompt composition is observed for the next turn
    When the user sends "Status?" on session "greenhouse"
    Then the assembled system prompt matches the cached system text sent to the provider
    And the assembled system prompt includes these sections in order:
      | section | text                                      |
      | soul    | You are Hieronymus, the ship's botanist.  |
      | rules   | Seal both doors before cycling.           |
      | beacon  | Beacon lit for hieronymus.                |
      | lantern | Lantern lit on greenhouse.                |
    And the assembled system prompt has these module contributions:
      | section | module                | calls |
      | beacon  | isaac.section.beacon  | 1     |
      | lantern | isaac.section.lantern | 1     |

  @wip
  Scenario: two modules cannot own the same public section name
    Given an Isaac root at "target/test-state"
    And the isaac file "isaac.edn" exists with:
      """
      {:modules {:isaac.section.beacon {:local/root "modules/isaac.section.beacon"}
                 :isaac.section.buoy   {:local/root "modules/isaac.section.buoy"}}}
      """
    When the config is loaded
    Then the duplicate system section "beacon" is reported as a validation error naming "isaac.section.beacon" and "isaac.section.buoy"

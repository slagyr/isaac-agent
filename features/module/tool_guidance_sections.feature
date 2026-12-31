Feature: Agent supplies tool guidance from Markdown
  The tool list and the kind of turn select the guidance. Editing the prose
  cannot grant the crew a tool.

  @wip
  Scenario: a chat with command and delegation tools gets each applicable resource once
    Given default Grover setup
    And the built-in tools are registered
    And the crew "main" allows tools: "exec/run,subagent/spawn"
    And the following sessions exist:
      | name   | crew |
      | bridge | main |
    And the following model responses are queued:
      | type | content | model |
      | text | Ready.  | echo  |
    And system prompt composition is observed for the next turn
    When the user sends "Check stock" on session "bridge"
    Then the assembled system prompt uses exactly these Agent Markdown sections in order:
      | section             | resource               |
      | parallel-tool-calls | parallel-tool-calls.md |
      | background-commands | background-commands.md |
      | subagent-delegation | subagent-delegation.md |
    And the system prompt contains "an explicit request to wait takes priority"
    And the system prompt does not contain "Someone is waiting for how this turn ends."

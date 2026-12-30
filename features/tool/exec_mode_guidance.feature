Feature: Choose how a shell command returns its result
  Both loops should explain when to keep a conversation available and
  when to wait. A single completion does not require a monitor.

  Background:
    Given default Grover setup
    And the built-in tools are registered
    And the crew "main" allows tools: "exec/run"
    And the following sessions exist:
      | name   | crew |
      | bridge | main |

  @wip
  Scenario: the native model can distinguish a slow check from quick work and a request to wait
    Given the isaac EDN file "config/models/dock.edn" exists with:
      | path           | value         |
      | provider       | grover:ollama |
      | model          | dock          |
      | context-window | 32768         |
    And the isaac EDN file "config/crew/main.edn" exists with:
      | path        | value        |
      | model       | dock         |
      | tools.allow | ["exec/run"] |
    And the following model responses are queued:
      | model | type | content |
      | dock  | text | OK      |
    When the user sends "Check stock" on session "bridge"
    Then the last outbound HTTP request matches:
      | key                                | value                              |
      | body.tools.0.function.name         | exec__run                          |
      | body.tools.0.function.description  | #"(?i).*quick.*wait.*"             |
      | body.tools.0.function.description  | #"(?i).*slow.*background=true.*"   |
      | body.tools.0.function.description  | #"(?i).*timeout.*"                 |
      | body.tools.0.function.description  | #"(?i).*without polling.*"         |
      | body.tools.0.function.description  | #"(?i).*monitor=true.*progress.*"  |

  @wip
  Scenario: the provider sees the same choice without needing to list monitors first
    Given a turn "dock" is registered for session "bridge"
    When an MCP request is handled for turn "dock":
      """
      {"jsonrpc":"2.0","id":1,"method":"tools/list"}
      """
    Then the MCP response matches:
      | key                                | value                              |
      | result.tools[0].name               | exec__run                          |
      | result.tools[0].description        | #"(?i).*quick.*wait.*"             |
      | result.tools[0].description        | #"(?i).*slow.*background=true.*"   |
      | result.tools[0].description        | #"(?i).*timeout.*"                 |
      | result.tools[0].description        | #"(?i).*without polling.*"         |
      | result.tools[0].description        | #"(?i).*monitor=true.*progress.*"  |

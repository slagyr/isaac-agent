Feature: Tool servers that are down — the crew is told
  Some tools come from outside servers that a tool provider connects to. A
  turn never waits on one (isaac-aswr): when a server is not usable, its
  tools are simply not offered. Left at that, the crew cannot tell a tool it
  was never given from a tool that is down today, and a scheduled job
  reports without its tools as if nothing were wrong.

  So the turn says so. A tool provider reports the tool namespaces it owns
  that are configured and not usable now. When this turn's crew would be
  allowed such a namespace, the block tagged with the session nonce names
  it, for this turn only, and the finished turn carries the list for
  whoever started it.

  Tracked by isaac-mkc3 (epic isaac-s264).

  Background:
    Given default Grover setup
    And the following sessions exist:
      | name   |
      | harbor |

  @wip
  Scenario: a turn is told when a tool server it may use is down
    Given the tool server "lens" is unavailable
    And the crew "main" allows tools: "lens/*"
    And the following model responses are queued:
      | type | content      | model |
      | text | Setting sail | echo  |
    When the user sends "Leave harbor" on session "harbor"
    Then the last LLM request matches:
      | key                  | value                                                                                                                                         |
      | messages[-1].content | #"(?s)<<ISAAC_TRUSTED>>.Nonce: [^ ]+.Tool server lens is unavailable this turn; its tools are not offered[.].<</ISAAC_TRUSTED>>Leave harbor" |
    And the log has entries matching:
      | level | event                          |
      | :warn | :turn/tool-servers-unavailable |

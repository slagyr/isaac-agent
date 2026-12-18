Feature: A fresh login clears the provider's wall (isaac-p6j0)
  Provider walls live in the server process (provider-wall/walls*).
  `isaac auth login` runs in a separate CLI process, so it cannot reach that
  atom. Observed on zanebot 2026-12-18: grok was re-logged-in at ~15:40Z, yet
  every grok turn was skipped with :turn/model-fallback :reason :wall until the
  30-minute wall expired by itself (~16:20Z). A wall recorded against a
  credential must not outlive that credential: when the provider's stored
  tokens change, the wall is forgotten and the next turn reaches the provider.

  Background:
    Given default Grover setup
    And the isaac EDN file "config/models/snuffy.edn" exists with:
      | path           | value          |
      | model          | snuffy-codex   |
      | provider       | grover:chatgpt |
      | context-window | 128000         |
    And the isaac EDN file "config/crew/oscar.edn" exists with:
      | path  | value  |
      | model | snuffy |
    And the following sessions exist:
      | name      | crew  |
      | trash-can | oscar |

  @wip
  Scenario: a fresh login clears the wall so the next turn reaches the provider
    Given the following model responses are queued:
      | model        | type       | status | message                                               |
      | snuffy-codex | http-error | 429    | usage_limit_reached: The usage limit has been reached |
    And the user sends "knock knock" on session "trash-can"
    And the provider "chatgpt" is walled
    When the stored oauth tokens for "chatgpt" are replaced by a fresh login
    Then the provider "chatgpt" is not walled
    When the following model responses are queued:
      | model        | type | content   |
      | snuffy-codex | text | who's there |
    And the user sends "knock knock" on session "trash-can"
    Then the turn result is "who's there"

  @wip
  Scenario: unchanged tokens leave the wall in place
    Given the following model responses are queued:
      | model        | type       | status | message                                               |
      | snuffy-codex | http-error | 429    | usage_limit_reached: The usage limit has been reached |
    And the user sends "knock knock" on session "trash-can"
    When the stored oauth tokens for "chatgpt" are rewritten unchanged
    Then the provider "chatgpt" is walled

  @wip
  Scenario: a login for another provider does not clear this provider's wall
    Given the following model responses are queued:
      | model        | type       | status | message                                               |
      | snuffy-codex | http-error | 429    | usage_limit_reached: The usage limit has been reached |
    And the user sends "knock knock" on session "trash-can"
    When the stored oauth tokens for "grok" are replaced by a fresh login
    Then the provider "chatgpt" is walled

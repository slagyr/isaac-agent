Feature: A turn survives its own bookkeeping
  Turn bookkeeping must never decide the outcome of a turn: a named session
  keeps its marker where the sweep looks for it, an advisory bulletin that
  cannot be delivered does not cost the reply, a provider's policy refusal is
  not retried like an auth failure, and a cancel never lets a child turn
  deliver twice or come back to life. (isaac-qiva)

  Background:
    Given default Grover setup

  @wip
  Scenario: a turn on a named session writes its marker under the session's slug
    Given the following sessions exist:
      | name        |
      | Quiet Llama |
    And the following model responses are queued:
      | type | content | model | wait |
      | text | ok      | echo  | true |
    When the user sends "check the beacon" on session "Quiet Llama"
    Then a turn marker exists for session "quiet-llama" with:
      | key        | value |
      | source     | :comm |
      | started-at | #*    |
    When the turn ends on session "Quiet Llama"
    Then no turn marker exists for session "quiet-llama"

  @wip
  Scenario: an interrupted turn on a named session is found and re-driven by its original handle
    Given the following sessions exist:
      | name        |
      | Quiet Llama |
    And a turn marker exists for session "quiet-llama" referencing delivery "hail-7"
    When interrupted turns are resumed at "2026-03-01T18:00:00Z"
    Then the resumed turn is driven with handle "hail-7"
    And no orphaned turn markers remain

  @wip
  Scenario: a lost compaction start notice does not cost the reply
    Given the isaac EDN file "config/models/local.edn" exists with:
      | path           | value      |
      | model          | test-model |
      | provider       | grover     |
      | context-window | 200        |
    And the isaac EDN file "config/crew/main.edn" exists with:
      | path  | value            |
      | model | local            |
      | soul  | You are Atticus. |
    And the following sessions exist:
      | name            | last-input-tokens | compaction.head |
      | stormy-bulletin | 165               | 0.1             |
    And session "stormy-bulletin" has transcript:
      | type    | message.role | message.content                                        |
      | message | user         | Summarize what we discussed about logging and dispatch |
      | message | assistant    | We discussed log levels and dispatch routes            |
    And the following model responses are queued:
      | type | content       | model      |
      | text | Short summary | test-model |
      | text | The report    | test-model |
    And the "compaction/start" bulletin cannot be delivered
    When the user sends "What is the report?" on session "stormy-bulletin" via memory comm
    Then the memory comm has events matching:
      | event | text       |
      | reply | The report |
    And the log has entries matching:
      | level | event                 | session         | kind              | ex-class                        |
      | :warn | :comm/bulletin-failed | stormy-bulletin | :compaction/start | java.lang.IllegalStateException |

  @wip
  Scenario: a 403 that is a policy refusal ends the turn as refused and is not retried
    Given the following model responses are queued:
      | type       | status | code           | message                      | model |
      | http-error | 403    | content_filter | The request was not allowed. | echo  |
    When isaac is run with "prompt -m 'hello'"
    Then the exit code is 1
    And the provider was called 1 time
    And the log has entries matching:
      | level  | event       | status | error-code     |
      | :error | :chat/error | 403    | content_filter |
    And the log has no entries matching:
      | event                        |
      | :chat/provider-auth-rejected |

  @wip
  Scenario: a plain 403 stays an auth failure
    Given the following model responses are queued:
      | type       | status | message                                         | model |
      | http-error | 403    | OAuth2 token missing required scope: api:access | echo  |
    When isaac is run with "prompt -m 'hello'"
    Then the exit code is 1
    And the log has entries matching:
      | level | event                        | status |
      | :warn | :chat/provider-auth-rejected | 403    |

  @wip
  Scenario: a cancel between a claim and a child write does not deliver twice or revive a cancelled replacement
    Given the following sessions exist:
      | name  | crew |
      | scout | main |
    And a child turn "t-orig" on session "scout" is claimed for delivery
    When the turn "t-orig" is cancelled after it was claimed and before its child writes
    And the claimed delivery runs
    Then the delivery for "t-orig" was made 0 times
    And turn "t-orig" is "cancelled"
    And no replacement turn for "t-orig" is running

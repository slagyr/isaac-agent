Feature: Tool argument privacy in execution logs
  A tool can keep its input out of the execution log while retaining diagnostics.

  Background:
    Given config:
      | key        | value  |
      | log.output | memory |
    And a logbook tool that opts out of argument logging

  @wip
  Scenario: The tool still receives the entry
    When tool "logbook" is executed with:
      | entry | meet the pilot |
    Then the tool result contains "meet the pilot"
    And the log has entries matching:
      | level  | event        | tool    |
      | :debug | :tool/start  | logbook |
      | :debug | :tool/result | logbook |
    And the log has no entries matching:
      | arguments.entry |
      | meet the pilot  |

  @wip
  Scenario: Rejected and unrecognized input stays out of the log
    When tool "logbook" is executed with:
      | unknown | take the launch |
    Then the tool result is an error
    And the log has entries matching:
      | level  | event              | tool    |
      | :debug | :tool/start        | logbook |
      | :info  | :tool/error-result | logbook |
    And the log has no entries matching:
      | arguments.unknown |
      | take the launch   |

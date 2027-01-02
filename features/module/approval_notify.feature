Feature: Approval messages — a person hears about a request without looking
  When a module's approval source has a new pending request, Isaac sends
  one message through a configured comm. The source writes the words and
  the link; the agent cannot change them. Any comm will do, and the
  comm's own fields go along, such as a recipient. The message goes
  through the delivery queue, so retries and the comm's allow list apply.

  A source may mark a request quiet, for example when it repeats one that
  just ran out. Quiet requests are listed as usual but not sent.

  Sending a message approves nothing.

  Background:
    Given default Grover setup
    And the comm "stub" returns:
      | ok   |
      | true |
    And config:
      | key                     | value                                                                      |
      | modules                 | {:isaac.approvals.lockbox {:local/root "modules/isaac.approvals.lockbox"}} |
      | approvals.notify.comm   | stub                                                                       |
      | approvals.notify.target | ada@example.com                                                            |

  @wip
  Scenario: a new request is sent once, in the source's words, with its link
    Given the lockbox has these requests:
      | id    | message                             | link                          |
      | req-7 | scrapper wants to sign in to harbor | https://lockbox.example/req-7 |
    When the approval notifier ticks
    And the delivery worker ticks
    Then the comm "stub" was called with:
      | target          | content                                                           |
      | ada@example.com | scrapper wants to sign in to harbor https://lockbox.example/req-7 |
    When the approval notifier ticks
    Then there are no pending comm deliveries

  @wip
  Scenario: a quiet request is not sent
    Given the lockbox has these requests:
      | id    | message                             | link                          | quiet |
      | req-8 | scrapper wants to sign in to harbor | https://lockbox.example/req-8 | true  |
    When the approval notifier ticks
    Then there are no pending comm deliveries

  @wip
  Scenario: without a comm in the settings nothing is sent
    Given config:
      | key              | value |
      | approvals.notify | {}    |
    And the lockbox has these requests:
      | id    | message                             | link                          |
      | req-7 | scrapper wants to sign in to harbor | https://lockbox.example/req-7 |
    When the approval notifier ticks
    Then there are no pending comm deliveries

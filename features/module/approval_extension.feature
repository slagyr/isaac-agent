Feature: Approval extension — a module asks a human, Isaac only relays
  Some actions must wait for a human to approve them, and the approval
  must not pass through the model. Modules that own such actions declare
  :isaac.agent/approval-sources {<id> {:factory …}} in their manifest.
  A source lists its own pending requests, each with an id and a summary
  that the source writes. The summary never comes from the agent. A
  source also decides approve and deny.

  Isaac core is a relay and nothing more. `isaac approvals` lists pending
  requests from every source. `isaac approvals approve <source> <id>`
  reads the client's proof (for example a signed WebAuthn assertion)
  from stdin and gives it to the source unchanged. Core never reads,
  checks, or logs the proof: the transport is untrusted, so only the
  source's own check counts. Core holds no secrets and no grant policy.

  A source that fails is skipped with a warning; it never hides the
  requests of other sources.

  Fixtures: isaac.approvals.lockbox has one pending request, "req-7",
  summarised "login to staging.example (lease 15m)". It approves only
  the proof "stella-signed" and refuses any other proof.
  isaac.approvals.quicksand always throws.

  Tracked by isaac-mqdl.

  Background:
    Given default Grover setup
    And the isaac EDN file "config/isaac.edn" exists with:
      | path       | value                                                                      |
      | log.output | :memory                                                                    |
      | modules    | {:isaac.approvals.lockbox {:local/root "modules/isaac.approvals.lockbox"}} |

  @wip
  Scenario: pending requests are listed with the source's own summary
    When isaac is run with "approvals"
    Then the exit code is 0
    And the stdout matches:
      | lockbox  req-7  login to staging.example (lease 15m) |

  @wip
  Scenario: approve hands the proof from stdin to the source unchanged
    Given stdin is:
      """
      stella-signed
      """
    When isaac is run with "approvals approve lockbox req-7"
    Then the exit code is 0
    And the stdout matches:
      | approved lockbox req-7 |
    And the log has entries matching:
      | level | event              | source  | id    |
      | :info | :approval/approved | lockbox | req-7 |

  @wip
  Scenario: the source's refusal is the answer, and the proof is never logged
    Given stdin is:
      """
      mallory-forged
      """
    When isaac is run with "approvals approve lockbox req-7"
    Then the exit code is 1
    And the stdout matches:
      | refused lockbox req-7 |
    And the log has entries matching:
      | level | event             | source  | id    |
      | :warn | :approval/refused | lockbox | req-7 |
    And the log has 0 entries matching "mallory-forged"

  @wip
  Scenario: deny needs no proof
    Given stdin is empty
    When isaac is run with "approvals deny lockbox req-7"
    Then the exit code is 0
    And the stdout matches:
      | denied lockbox req-7 |

  @wip
  Scenario: an unknown source is an error, not a silent approve
    Given stdin is:
      """
      stella-signed
      """
    When isaac is run with "approvals approve nowhere req-7"
    Then the exit code is 1
    And the stdout matches:
      | unknown approval source: nowhere |

  @wip
  Scenario: a failing source is skipped and the others still list
    Given the isaac EDN file "config/isaac.edn" exists with:
      | path       | value                                                                                                                                                 |
      | log.output | :memory                                                                                                                                               |
      | modules    | {:isaac.approvals.lockbox {:local/root "modules/isaac.approvals.lockbox"} :isaac.approvals.quicksand {:local/root "modules/isaac.approvals.quicksand"}} |
    When isaac is run with "approvals"
    Then the exit code is 0
    And the stdout matches:
      | lockbox  req-7 |
    And the log has entries matching:
      | level | event                   | source    |
      | :warn | :approval/source-failed | quicksand |

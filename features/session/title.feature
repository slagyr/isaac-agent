Feature: Session titles
  A session's id is its key: short, stable, and chosen by whoever opened it
  (`discord-417`, `lido-3f2a`). A title is the human name of the
  conversation, like "Beacon maintenance". It is optional, any person or
  comm may set or change it, and it never changes the key (isaac-hvik).

  Background:
    Given an Isaac root at "target/test-state"

  @wip
  Scenario: an operator titles a session and the title shows with it
    Given default Grover setup
    And the following sessions exist:
      | name | crew |
      | joe  | main |
    When isaac is run with "sessions set joe.title 'Beacon maintenance'"
    Then the exit code is 0
    When isaac is run with "sessions show joe --json"
    Then the stdout JSON contains:
      | path  | value                |
      | id    | "joe"                |
      | title | "Beacon maintenance" |
    And the exit code is 0

  @wip
  Scenario: sessions list shows each session's title
    Given default Grover setup
    And the following sessions exist:
      | name   | crew |
      | joe    | main |
      | harbor | main |
    When isaac is run with "sessions set joe.title 'Beacon maintenance'"
    And isaac is run with "sessions list"
    Then the stdout matches:
      | pattern                    |
      | SESSION .* TITLE           |
      | joe\s+.*Beacon maintenance |
    And the exit code is 0

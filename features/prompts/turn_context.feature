Feature: Add brief module context to a single turn
  A module may show the crew relevant data when its tool is offered.

  @wip
  Scenario: A tide note belongs only to the current message
    Given a tide contributor has a note for the engineer
    When the engineer asks about sailing with the tide tool
    Then only the current user message includes the tide note as data
    And the saved input and the system prompt stay unchanged

  @wip
  Scenario: A withheld tool also withholds its context
    Given a tide contributor has a note for the engineer
    When the engineer asks about sailing without the tide tool
    Then the tide contributor is never called and no note reaches the provider

Feature: The dispatcher acknowledges a turn right away
  With :dispatch {:ack true} the dispatcher's answer carries a one-line
  acknowledgement in the crew's voice. It reaches the comm as a
  dispatch/ack bulletin while the main model works, unless the reply
  arrives within :ack-delay-ms. The ack is logged but kept out of the
  transcript the crew reads. A crew can ack without routing.

  Background:
    Given default Grover setup
    And the isaac EDN file "config/models/quick.edn" exists with:
      | path           | value      |
      | model          | quick-wire |
      | provider       | grover     |
      | context-window | 16384      |
    And the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path                  | value            |
      | model                 | echo             |
      | soul                  | You are Cordelia |
      | dispatch.dispatcher   | quick            |
      | dispatch.ack          | true             |
      | dispatch.ack-delay-ms | 0                |
    And the following sessions exist:
      | name   | crew     |
      | harbor | cordelia |

  @wip
  Scenario: the ack reaches the comm before the reply
    Given the following model responses are queued:
      | type | content                                          | model      |
      | text | {"ack": "On it, checking the beacon logs."}      | quick-wire |
      | text | The beacon has been lit since dusk.              | echo       |
    When the user sends "Check the beacon logs" on session "harbor" via memory comm
    Then the memory comm has events matching:
      | event      | kind         | text                                |
      | turn-start |              |                                     |
      | bulletin   | dispatch/ack | On it, checking the beacon logs.    |
      | reply      |              | The beacon has been lit since dusk. |
      | turn-end   |              |                                     |
    And LLM request 2 matches:
      | key                  | value                 |
      | messages[-1].role    | user                  |
      | messages[-1].content | Check the beacon logs |
    And session "harbor" has transcript matching:
      | type    | message.role | message.content                     | text                             |
      | message | user         | Check the beacon logs               |                                  |
      | ack     |              |                                     | On it, checking the beacon logs. |
      | message | assistant    | The beacon has been lit since dusk. |                                  |
    And the log has entries matching:
      | level | event         | session | text                             |
      | :info | :dispatch/ack | harbor  | On it, checking the beacon logs. |

  @wip
  Scenario: the ack is saved with the session but never sent to the crew
    Given the following model responses are queued:
      | type | content                                     | model      |
      | text | {"ack": "On it, checking the beacon logs."} | quick-wire |
      | text | The beacon has been lit since dusk.         | echo       |
      | text | {"ack": "Looking now."}                     | quick-wire |
      | text | No news from the harbor.                    | echo       |
    When the user sends "Check the beacon logs" on session "harbor" via memory comm
    And the user sends "Any news?" on session "harbor" via memory comm
    Then session "harbor" has transcript matching:
      | type    | message.role | message.content                     | text                             |
      | message | user         | Check the beacon logs               |                                  |
      | ack     |              |                                     | On it, checking the beacon logs. |
      | message | assistant    | The beacon has been lit since dusk. |                                  |
      | message | user         | Any news?                           |                                  |
      | ack     |              |                                     | Looking now.                     |
      | message | assistant    | No news from the harbor.            |                                  |
    And LLM request 4 matches:
      | key                  | value                               |
      | messages[-1].content | Any news?                           |
      | messages[-2].content | The beacon has been lit since dusk. |
      | messages[-3].content | Check the beacon logs               |

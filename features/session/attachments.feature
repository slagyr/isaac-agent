Feature: User attachments are referenced on disk and presented to the model
  Background:
    Given an Isaac root at "target/test-state"
    And the isaac EDN file "config/models/lens.edn" exists with:
      | path           | value            |
      | model          | claude-lens      |
      | provider       | grover:anthropic |
      | context-window | 128000           |
    And the isaac EDN file "config/crew/lens.edn" exists with:
      | path  | value |
      | model | lens  |
    And the following sessions exist:
      | name     | crew |
      | darkroom | lens |

  Scenario: A dispatch carries an image and a PDF without embedding them in the transcript
    Given an image file "pixel.png" exists in the session working directory
    And a file "manual.pdf" exists in the session working directory
    When the attachments "pixel.png,manual.pdf" accompany "Read these" on session "darkroom"
    Then the last outbound HTTP request matches:
      | key                                      | value                              |
      | body.messages.0.content.0.type           | text                               |
      | body.messages.0.content.1.type           | text                               |
      | body.messages.0.content.1.text           | #"^\[attached: manual.pdf, application/pdf, 4 bytes, at /" |
      | body.messages.0.content.2.type           | image                              |
      | body.messages.0.content.2.source.media_type | image/png                       |
      | body.messages.0.content.2.source.data    | #"^iVBORw0KGgo"                 |
    And session "darkroom" has transcript matching:
      | type    | message.role | message.attachments.0.name | message.attachments.1.name | message.attachments.0.media-type | message.attachments.1.media-type | message.attachments.1.bytes | message.attachments.0.path |
      | message | user         | pixel.png                  | manual.pdf                  | image/png                        | application/pdf                   | 4                           | #"^/"                    |
    And session "darkroom" has transcript not matching:
      | type    | message.role | message.attachments.0.data |
      | message | user         | #*                         |

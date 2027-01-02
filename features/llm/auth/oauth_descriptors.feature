Feature: OAuth provider descriptors
  Isaac resolves OAuth device-code providers from manifest templates rather than
  hardcoding OpenAI-only endpoints. ChatGPT remains unchanged; Grok gains the
  same Isaac-native login/refresh path with xAI's issuer and client-id.

  Background:
    Given an Isaac root at "target/test-state"

  Scenario: Grok provider login uses descriptor-driven xAI device endpoints
    Given the provider "grok" is configured with:
      | key  | value |
      | type | grok  |
    When isaac is run with "auth login --provider grok"
    Then the stdout contains "https://accounts.x.ai/oauth2/device"
    And the exit code is 0

  Scenario: ChatGPT login remains on today's OpenAI device endpoints
    Given the provider "chatgpt" is configured with:
      | key  | value |
      | type | chatgpt |
    When isaac is run with "auth login --provider chatgpt"
    Then the stdout contains "https://auth.openai.com/codex/device"
    And the exit code is 0

  Scenario: Grok login asks for the grok-cli scope so the quota meter can read billing
    Given the provider "grok" is configured with:
      | key  | value |
      | type | grok  |
    When isaac is run with "auth login --provider grok"
    Then an outbound HTTP request to "https://auth.x.ai/oauth2/device/code" matches:
      | key        | value                                                                          |
      | body.scope | #"(?=.*\bgrok-cli:access\b)(?=.*\bapi:access\b)(?=.*\boffline_access\b).*"     |

  Scenario: a provider with a name of its own logs in like the family it belongs to
    Given the isaac EDN file "config/providers/harbor-codex.edn" exists with:
      | path     | value                     |
      | auth     | oauth-device              |
      | api      | responses                 |
      | base-url | https://api.openai.com/v1 |
    When isaac is run with "auth login --provider harbor-codex"
    Then the stdout contains "https://auth.openai.com/codex/device"
    And the stdout contains "Tokens saved for harbor-codex"
    And the exit code is 0

  Scenario: a device-login provider that matches no built-in login is rejected when config loads
    Given the isaac file "isaac.edn" exists with:
      """
      {:providers {:lighthouse {:auth     "oauth-device"
                                :api      "responses"
                                :base-url "https://lighthouse.example"}}}
      """
    When the config is loaded
    Then the config has validation errors matching:
      | key                        | value                                   |
      | providers.lighthouse.oauth | is required with :auth .*oauth-device.* |

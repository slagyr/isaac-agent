@wip
Feature: Routers may chain but never loop
  A router (a model alias with :dispatch) points at its :dispatcher and at
  each of its candidates. Chains of routers are allowed. A config in which
  following those links leads back to where it started is rejected, and
  the error names the loop. Tag and :all selections count, so a router
  whose tags match its own selector loops on itself.

  Background:
    Given an Isaac root at "isaac-state"

  Scenario: a chain of routers that ends at a concrete model is valid
    Given config file "isaac.edn" containing:
      """
      {:defaults  {:frequencies {:crew :main} :crew {:model :desk}}
       :crew      {:main {}}
       :providers {:anthropic {}}
       :models    {:quick   {:model "haiku" :provider :anthropic}
                   :scholar {:model "opus" :provider :anthropic}
                   :auto    {:dispatch {:dispatcher :quick :candidates [:scholar]}}
                   :desk    {:dispatch {:dispatcher :quick :candidates [:auto :scholar]}}}}
      """
    When the config is loaded
    Then the config has no validation errors

  Scenario: routers that pick each other are rejected
    Given config file "isaac.edn" containing:
      """
      {:defaults  {:frequencies {:crew :main} :crew {:model :desk}}
       :crew      {:main {}}
       :providers {:anthropic {}}
       :models    {:quick {:model "haiku" :provider :anthropic}
                   :auto  {:dispatch {:dispatcher :quick :candidates [:desk]}}
                   :desk  {:dispatch {:dispatcher :quick :candidates [:auto]}}}}
      """
    When the config is loaded
    Then the config has validation errors matching:
      | key                  | value                           |
      | models.auto.dispatch | router loop: auto → desk → auto |

  Scenario: a loop through a dispatcher is rejected
    Given config file "isaac.edn" containing:
      """
      {:defaults  {:frequencies {:crew :main} :crew {:model :desk}}
       :crew      {:main {}}
       :providers {:anthropic {}}
       :models    {:scholar {:model "opus" :provider :anthropic}
                   :desk    {:dispatch {:dispatcher :desk :candidates [:scholar]}}}}
      """
    When the config is loaded
    Then the config has validation errors matching:
      | key                  | value                    |
      | models.desk.dispatch | router loop: desk → desk |

  Scenario: a router whose tags match its own selector is rejected
    Given config file "isaac.edn" containing:
      """
      {:defaults  {:frequencies {:crew :main} :crew {:model :personal}}
       :crew      {:main {}}
       :providers {:anthropic {}}
       :models    {:quick    {:model "haiku" :provider :anthropic}
                   :scholar  {:model "opus" :provider :anthropic :tags #{:personal}}
                   :personal {:tags #{:personal}
                              :dispatch {:dispatcher :quick :candidates {:tags [:personal]}}}}}
      """
    When the config is loaded
    Then the config has validation errors matching:
      | key                      | value                            |
      | models.personal.dispatch | router loop: personal → personal |

  Scenario: a router may not also name a provider
    Given config file "isaac.edn" containing:
      """
      {:defaults  {:frequencies {:crew :main} :crew {:model :auto}}
       :crew      {:main {}}
       :providers {:anthropic {}}
       :models    {:quick {:model "haiku" :provider :anthropic}
                   :auto  {:provider :anthropic
                           :dispatch {:dispatcher :quick :candidates [:quick]}}}}
      """
    When the config is loaded
    Then the config has validation errors matching:
      | key                  | value                    |
      | models.auto.provider | a router has no provider |

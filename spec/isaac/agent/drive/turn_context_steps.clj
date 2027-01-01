(ns isaac.agent.drive.turn-context-steps
  (:require [gherclj.core :refer [defgiven defwhen defthen helper!]]
            [isaac.agent.drive.turn-context-helpers]))

(helper! isaac.agent.drive.turn-context-helpers)

(defgiven "a tide contributor has a note for the engineer" isaac.agent.drive.turn-context-helpers/ready!)
(defwhen "the engineer asks about sailing with the tide tool" isaac.agent.drive.turn-context-helpers/offered!)
(defwhen "the engineer asks about sailing without the tide tool" isaac.agent.drive.turn-context-helpers/withheld!)
(defthen "only the current user message includes the tide note as data" isaac.agent.drive.turn-context-helpers/current!)
(defthen "the saved input and the system prompt stay unchanged" isaac.agent.drive.turn-context-helpers/unchanged!)
(defthen "the tide contributor is never called and no note reaches the provider" isaac.agent.drive.turn-context-helpers/absent!)

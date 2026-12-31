(ns isaac.agent.features.steps.system-prompt-steps
  (:require
    [gherclj.core :refer [defgiven defthen helper!]]
    [isaac.agent.features.helpers.system-prompt]))

(helper! isaac.agent.features.helpers.system-prompt)

(defgiven "system prompt composition is observed for the next turn"
  isaac.agent.features.helpers.system-prompt/observe-next-composition!)
(defthen "the assembled system prompt matches the cached system text sent to the provider"
  isaac.agent.features.helpers.system-prompt/composed-matches-wire)
(defthen "the assembled system prompt includes these sections in order:"
  isaac.agent.features.helpers.system-prompt/composed-sections-in-order)
(defthen "the assembled system prompt uses exactly these Agent Markdown sections in order:"
  isaac.agent.features.helpers.system-prompt/composed-agent-markdown)
(defthen "the assembled system prompt has these module contributions:"
  isaac.agent.features.helpers.system-prompt/composed-module-contributions)
(defthen "the duplicate system section {section:string} is reported as a validation error naming {module-a:string} and {module-b:string}"
  isaac.agent.features.helpers.system-prompt/duplicate-section-reported)

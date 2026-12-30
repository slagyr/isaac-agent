(ns isaac.agent.config.setup
  "What a fresh installation starts with. Foundation applies these writes on
   install and upgrade, prints each one, and never replaces a value already set.")

(defn setup
  "Every crew may speak to the person mid-turn; a crew's own :deny still wins."
  [_config]
  {:writes [["defaults.crew.tools.allow" [:comm/say]]]})

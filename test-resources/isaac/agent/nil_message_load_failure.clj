(ns isaac.agent.nil-message-load-failure
  "Spec fixture: a namespace whose load throws an exception with no message
   (see nil_message_sites_spec). Under bb the require rethrows it unwrapped;
   on the JVM it arrives as the root cause of a CompilerException.")

(throw (java.net.ConnectException.))

(ns isaac.agent.approval.source
  "Module port for human approvals. A zero-argument manifest factory returns an ApprovalSource.")

(defprotocol ApprovalSource
  (pending [source] "List pending requests as maps with string :id and :summary.")
  (approve [source id proof] "Check the opaque proof string and return :approved or :refused.")
  (deny [source id] "Deny the request without proof. Throw if the denial cannot be performed."))

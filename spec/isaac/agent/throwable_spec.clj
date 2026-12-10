(ns isaac.agent.throwable-spec
  (:require
    [isaac.agent.throwable :as sut]
    [speclj.core :refer [describe it should-not-contain should=]]))

(describe "throwable log fields"

  (it "keeps only the exception class when a message contains a secret"
    (should= {:error "java.net.ConnectException" :ex-class "java.net.ConnectException"}
             (sut/log-fields (java.net.ConnectException. "secret-token-123"))))

  (it "keeps the class when the message is nil"
    (should= {:error "java.lang.NullPointerException" :ex-class "java.lang.NullPointerException"}
             (sut/log-fields (NullPointerException.))))

  (it "names the root cause of a wrapped throwable"
    (let [root (java.net.UnknownHostException. "nowhere.invalid")
          t    (doto (java.net.ConnectException.) (.initCause (RuntimeException. "mid" root)))]
      (should= {:error         "java.net.ConnectException"
                :ex-class      "java.net.ConnectException"
                :root-ex-class "java.net.UnknownHostException"}
               (sut/log-fields t))))

  (it "omits the root cause's message, which may carry unredacted text"
    (let [t (RuntimeException. "outer" (java.io.IOException. "https://h.invalid/?token=x"))]
      (should-not-contain :root-error (sut/log-fields t))))

  (it "omits root fields when there is no cause"
    (should-not-contain :root-ex-class (sut/log-fields (ex-info "x" {}))))

  (it "terminates on a cyclic cause chain"
    (let [a (Exception. "a")
          b (Exception. "b" a)]
      (.initCause a b)
      (should= "java.lang.Exception" (:root-ex-class (sut/log-fields a))))))

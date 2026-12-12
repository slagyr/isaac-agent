(ns isaac.agent.turn.store-steps
  (:require
    [gherclj.core :refer [defgiven defwhen defthen helper!]]
    [isaac.agent.turn.store-helpers]))

(helper! isaac.agent.turn.store-helpers)

(defgiven "a turn store root whose directory is read-only and whose turns directory is writable" store-helpers/read-only-root!)
(defgiven "a queued turn record in a turn store root whose directory is read-only and whose turns directory is writable" store-helpers/queued-read-only-root!)
(defgiven "a queued turn record in a real turn store root" store-helpers/queued-real-root!)
(defgiven "a turn store root whose turns directory does not exist yet" store-helpers/missing-turns!)
(defgiven "a turn store root whose turns directory exists and is not writable" store-helpers/read-only-turns!)
(defwhen "the one-arity and two-arity write paths are asked whether they take the OS lock" store-helpers/check-locks!)
(defwhen "two processes write that record at once, one through each write path" store-helpers/race-write-paths!)
(defwhen "two processes race to claim and to cancel that turn, 200 times" store-helpers/race-claims!)
(defwhen "the first turn record is written" store-helpers/write-record!)
(defwhen "a turn record is written" store-helpers/write-record!)
(defthen "both take the OS lock" store-helpers/both-lock!)
(defthen "exactly one write survives" store-helpers/one-write!)
(defthen "the record holds the surviving write whole" store-helpers/whole-write!)
(defthen "each trial has exactly one winner" store-helpers/one-winner!)
(defthen "no trial ends with the turn both cancelled and running" store-helpers/no-mixed-state!)
(defthen "the write took the OS lock" store-helpers/lock-created!)
(defthen "the turns directory holds the record" store-helpers/record-written!)
(defthen "the write fails with the filesystem's own error" store-helpers/write-failed!)
(defthen "no lock file is created" store-helpers/no-lock-created!)

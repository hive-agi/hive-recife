(ns hive-recife.fixture-models
  "Small recife models whose raw `run-model` results are recorded as EDN
   fixtures under test/fixtures and checked live by
   hive-recife.counterexample-live-test.

   recife compiles every step and property into a TLC operator class loaded by
   namespace name, so these models must live in a file on the classpath (a REPL
   namespace with no file fails in tla-edn.spec/compile-operators).

   Every model is a hive-recife.schema/ModelSpec built by a zero-argument fn."
  (:require [recife.core :as r]
            [recife.helpers :as rh]))

;; SPDX-License-Identifier: MIT
;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>

;; ---------------------------------------------------------------------------
;; Invariant: two invariants, exactly one is violated
;; ---------------------------------------------------------------------------

(defn bump
  "The counter's step: add the chosen `:by` while x is below 4, else stop.
   Pure; the live test replays a counterexample's :steps through it."
  [{:keys [by] :as db}]
  (if (< (::x db) 4)
    (update db ::x + by)
    (r/done db)))

(r/defproc counter
  {:procs #{:counter}
   :local {:pc ::bump}}
  {[::bump {:by #{1 2}}] bump})

(rh/definvariant x-non-negative [db]
  (>= (::x db) 0))

(rh/definvariant x-below-three [db]
  (< (::x db) 3))

(defn invariant-spec
  "Counter bumped by 1 or 2 up to 4: `x-non-negative` holds, `x-below-three`
   is violated (shortest trace 0 -> 2 -> 3 or 0 -> 1 -> 3)."
  []
  {:name       ::invariant
   :init-state {::x 0}
   :components [counter x-non-negative x-below-three]
   :safety     ["x-non-negative" "x-below-three"]
   :liveness   []})

(defn ok-spec
  "The counter with only the invariant that holds: expected :ok."
  []
  {:name       ::ok
   :init-state {::x 0}
   :components [counter x-non-negative]
   :safety     ["x-non-negative"]
   :liveness   []})

;; ---------------------------------------------------------------------------
;; Action property: a step that decreases the counter
;; ---------------------------------------------------------------------------

(r/defproc wobbler
  {:procs #{:wobbler}
   :local {:pc ::wobble}}
  {[::wobble {:delta #{1 -1}}]
   (fn [{:keys [delta] :as db}]
     (if (< -1 (+ (::x db) delta) 3)
       (update db ::x + delta)
       (r/done db)))})

(rh/defaction-property x-never-decreases [db db']
  (<= (::x db) (::x db')))

(defn action-property-spec
  "A process moving x by +1 or -1 inside [0 2]: the action property
   `x-never-decreases` is violated by the first decrement."
  []
  {:name       ::action-property
   :init-state {::x 0}
   :components [wobbler x-non-negative x-never-decreases]
   :safety     ["x-non-negative" "x-never-decreases"]
   :liveness   []})

;; ---------------------------------------------------------------------------
;; Deadlock: a process that stops without calling r/done
;; ---------------------------------------------------------------------------

(r/defproc stopper
  {:procs #{:stopper}
   :local {:pc ::advance}}
  {::advance
   (fn [db]
     (if (< (::x db) 2)
       (update db ::x inc)
       db))})

(defn deadlock-spec
  "x climbs to 2, then the only step returns the state unchanged (recife
   disables it) and the process never calls r/done: TLC reports a deadlock."
  []
  {:name       ::deadlock
   :init-state {::x 0}
   :components [stopper x-non-negative]
   :safety     ["x-non-negative"]
   :liveness   []})

;; ---------------------------------------------------------------------------
;; Liveness: a fair toggle that loops, two temporal properties, one violated
;; ---------------------------------------------------------------------------

(r/defproc ^:fair toggler
  {:procs #{:toggler}
   :local {:pc ::toggle}}
  {::toggle
   (fn [db]
     (update db ::x #(if (= 2 %) 1 (inc %))))})

(rh/defproperty eventually-two [db]
  (rh/eventually (= (::x db) 2)))

(rh/defproperty eventually-three [db]
  (rh/eventually (= (::x db) 3)))

(defn liveness-spec
  "A weakly fair toggle 0 -> 1 -> 2 -> 1 -> 2 ...: `eventually-two` holds,
   `eventually-three` is violated by a lasso looping back between 1 and 2."
  []
  {:name       ::liveness
   :init-state {::x 0}
   :components [toggler x-non-negative eventually-two eventually-three]
   :safety     ["x-non-negative"]
   :liveness   ["eventually-two" "eventually-three"]})

;; ---------------------------------------------------------------------------
;; TLC error: TLC is handed an argument it cannot use
;; ---------------------------------------------------------------------------

(defn tlc-error-spec
  "The passing counter run with an extra TLC argument TLC cannot use: TLC
   throws before exploring, recife answers {:trace :error :trace-info {:error
   :general ...}} with nil state counts, hive-recife answers :skip :tlc-error.
   (A step fn that throws is NOT this case: recife rethrows the exception out
   of run-model.)"
  []
  (assoc (ok-spec) :name ::tlc-error :opts {:tlc-args ["-no-such-tlc-flag"]}))

(ns hive-recife.counterexample-live-test
  "Run the actual TLC checker (like hive-recife.verdict-handoff-test): a model
   with two invariants, one violated, must name exactly that one, and its
   :steps must replay the model's own step fn from the initial state to the
   violating state.

   Needs a classes/ directory on the classpath, created before the JVM starts
   (tla-edn writes operator classes there)."
  (:require [clojure.test :refer [deftest is testing]]
            [hive-recife.core :as core]
            [hive-recife.fixture-models :as fm]))

;; SPDX-License-Identifier: MIT
;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>

(defn- replay
  "Apply one Step to `state` the way recife does for the counter: the step fn
   sees the state merged with the step's arguments; the arguments do not stay
   in the state."
  [state {:keys [args]}]
  (apply dissoc (fm/bump (merge state args)) (keys args)))

(deftest two-invariants-one-violated-names-that-one-and-replays
  (let [result (core/check! (fm/invariant-spec))
        cex    (get-in result [:details :counterexample])
        states (:states cex)]
    (is (= :fail (:status result)) (pr-str result))
    (is (= :safety (:violation-type cex)))
    (is (= :hive-recife.fixture-models/x-below-three (:property cex))
        "x-non-negative holds and is not named")
    (is (pos? (get-in result [:details :distinct-states] 0))
        "state counts are kept on a :fail")
    (is (= (dec (count states)) (count (:steps cex))))
    (testing "each step replays the model's step fn to the next state"
      (is (every? #(= :hive-recife.fixture-models/bump (:action %)) (:steps cex)))
      (is (= (rest states) (rest (reductions replay (first states) (:steps cex))))))
    (testing "the last state violates the named invariant, no earlier one does"
      (is (<= 3 (:hive-recife.fixture-models/x (peek states))))
      (is (every? #(< (:hive-recife.fixture-models/x %) 3) (pop states))))))

(deftest the-same-model-checked-twice-names-the-same-failure
  (let [named #(select-keys (get-in % [:details :counterexample])
                            [:violation-type :property :properties :steps :loop-to :states])
        first-run  (core/check! (fm/invariant-spec))
        second-run (core/check! (fm/invariant-spec))]
    (is (= (named first-run) (named second-run)))
    (is (not= (get-in first-run [:details :spec-path])
              (get-in second-run [:details :spec-path]))
        "the run facts differ; they stay out of the named parts")))

(deftest an-action-property-violation-is-reported-as-such
  (let [cex (get-in (core/check! (fm/action-property-spec)) [:details :counterexample])]
    (is (= :action-property (:violation-type cex)))
    (is (= :hive-recife.fixture-models/x-never-decreases (:property cex)))))

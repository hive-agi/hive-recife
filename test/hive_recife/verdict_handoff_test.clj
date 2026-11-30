(ns hive-recife.verdict-handoff-test
  "Run the actual TLC checker against the verdict handoff."
  (:require [clojure.test :refer [deftest is testing]]
            [hive-recife.core :as core]
            [hive-recife.examples.verdict-handoff :as handoff]))

(deftest a-commit-never-applies-a-stale-verdict
  (let [result (core/check! (handoff/safety-spec))]
    (is (= :ok (:status result)) (pr-str result))
    (is (pos? (or (get-in result [:details :distinct-states]) 0)))))

(deftest a-planned-verdict-eventually-commits-under-fair-recovery-and-commit
  (let [result (core/check! (handoff/liveness-spec))]
    (is (= :ok (:status result)) (pr-str result))
    (is (pos? (or (get-in result [:details :distinct-states]) 0)))))

(deftest a-missing-fairness-assumption-allows-starvation
  (doseq [assumption [:fair-recovery? :fair-commit?]]
    (testing (name assumption)
      (let [result (core/check! (handoff/liveness-spec {assumption false}))
            counterexample (get-in result [:details :counterexample])
            violation (get-in result [:details :trace-info :violation])]
        (is (= :fail (:status result)) (pr-str result))
        (is (= :liveness (:violation-type counterexample)) (pr-str result))
        (is (seq (:states counterexample)))
        (is (contains? #{:stuttering :back-to-state} (:type violation)))))))

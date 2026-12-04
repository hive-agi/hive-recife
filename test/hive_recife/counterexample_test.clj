(ns hive-recife.counterexample-test
  "Pure tests of `normalize` and `build-counterexample` on RECORDED raw recife
   results (test/fixtures/recorded_raw_results.edn, see its header for how each
   was recorded), plus the property that lifting steps and stripping metadata
   loses nothing."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [hive-test.properties :as props]
            [malli.core :as m]
            [malli.generator :as mg]
            [hive-recife.schema :as schema]
            [hive-recife.core :as core]))

;; SPDX-License-Identifier: MIT
;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>

(def ^:private recorded
  (edn/read-string (slurp (io/file "test/fixtures/recorded_raw_results.edn"))))

(def ^:private result? (m/validator schema/ModelCheckResult))

(defn- counterexample [k]
  (get-in (core/normalize (recorded k)) [:details :counterexample]))

(def ^:private x :hive-recife.fixture-models/x)

(defn- xs [cex] (mapv x (:states cex)))

;; ---------------------------------------------------------------------------
;; Every recorded result normalizes to a valid ModelCheckResult
;; ---------------------------------------------------------------------------

(deftest every-recorded-result-conforms
  (doseq [[k raw] recorded]
    (testing k
      (is (result? (core/normalize raw))))))

;; ---------------------------------------------------------------------------
;; One invariant violated out of two
;; ---------------------------------------------------------------------------

(deftest an-invariant-violation-names-exactly-that-invariant
  (let [cex (counterexample :invariant)]
    (is (= :safety (:violation-type cex)))
    (is (= :hive-recife.fixture-models/x-below-three (:property cex))
        "x-non-negative holds; only the violated invariant is named")
    (is (not (contains? cex :properties)))
    (is (not (contains? cex :loop-to)))
    (is (= [0 1 3] (xs cex)))
    (is (= [{:action :hive-recife.fixture-models/bump :process :counter :args {:by 1}}
            {:action :hive-recife.fixture-models/bump :process :counter :args {:by 2}}]
           (:steps cex)))
    (is (= (dec (:length cex)) (count (:steps cex))))
    (is (not-any? #(contains? % :recife/metadata) (:states cex))
        "states compare with the model's states directly")))

;; ---------------------------------------------------------------------------
;; Action property
;; ---------------------------------------------------------------------------

(deftest an-action-property-violation-is-its-own-type
  (let [cex (counterexample :action-property)]
    (is (= :action-property (:violation-type cex)))
    (is (= :hive-recife.fixture-models/x-never-decreases (:property cex)))
    (is (= [0 1 0] (xs cex)))
    (is (= [{:delta 1} {:delta -1}] (mapv :args (:steps cex))))))

;; ---------------------------------------------------------------------------
;; Deadlock: no property refuted, so none is named
;; ---------------------------------------------------------------------------

(deftest a-deadlock-names-no-property
  (let [cex (counterexample :deadlock)]
    (is (= :deadlock (:violation-type cex)))
    (is (not (contains? cex :property)))
    (is (= [0 1 2] (xs cex)))
    (is (= [{:action :hive-recife.fixture-models/advance :process :stopper :args {}}
            {:action :hive-recife.fixture-models/advance :process :stopper :args {}}]
           (:steps cex)))))

;; ---------------------------------------------------------------------------
;; Liveness: a back-to-state lasso and a stuttering tail
;; ---------------------------------------------------------------------------

(deftest a-lasso-names-the-violated-temporal-property-and-its-loop
  (let [cex (counterexample :liveness)]
    (is (= :liveness (:violation-type cex)))
    (is (= #{:hive-recife.fixture-models/eventually-three} (:properties cex))
        "eventually-two holds and is not named")
    (is (not (contains? cex :property)))
    (is (= [0 1 2] (xs cex)))
    (is (= 1 (:loop-to cex)) "the behaviour returns from x=2 to x=1 forever")
    (is (= (dec (:length cex)) (count (:steps cex)))
        "the closing transition back to :loop-to is not a step")))

(deftest a-stuttering-trace-loops-on-its-last-state
  (let [cex (counterexample :stuttering)]
    (is (= :liveness (:violation-type cex)))
    (is (= (dec (:length cex)) (:loop-to cex)))
    (is (not (contains? cex :properties))
        "recife re-checks temporal properties only for back-to-state")
    (is (= [{:action :hive-recife.examples.verdict-handoff/environment-step
             :process :environment :args {}}]
           (:steps cex)))))

;; ---------------------------------------------------------------------------
;; Skip and ok: counts on every status when recife reports them
;; ---------------------------------------------------------------------------

(deftest state-counts-are-kept-on-every-status
  (is (= {:distinct-states 4 :generated-states 5}
         (select-keys (:details (core/normalize (recorded :invariant)))
                      [:distinct-states :generated-states])))
  (is (= {:distinct-states 8 :generated-states 15}
         (select-keys (:details (core/normalize (recorded :ok)))
                      [:distinct-states :generated-states])))
  (testing "a TLC error before exploring reports nil counts: none are invented"
    (let [r (core/normalize (recorded :tlc-error))]
      (is (= :skip (:status r)))
      (is (= :tlc-error (get-in r [:details :reason])))
      (is (not (contains? (:details r) :distinct-states))))))

(deftest an-empty-trace-is-indeterminate-never-ok
  (let [r (core/normalize (recorded :empty-trace))]
    (is (= :skip (:status r)))
    (is (= :indeterminate (get-in r [:details :reason])))))

;; ---------------------------------------------------------------------------
;; Nothing of the run inside :property, :properties, :steps
;; ---------------------------------------------------------------------------

(deftest run-facts-do-not-reach-the-named-parts
  (doseq [k [:invariant :action-property :deadlock :liveness :stuttering]]
    (testing k
      (let [raw   (recorded k)
            rerun (assoc raw :seed 42 :fp 7 :spec-path "/tmp/eita0/spec.tla"
                         :distinct-states 99 :generated-states 100)
            named #(select-keys (get-in (core/normalize %) [:details :counterexample])
                                [:property :properties :steps :loop-to :states])]
        (is (= (named raw) (named rerun)))))))

;; ---------------------------------------------------------------------------
;; Lifting is faithful
;; ---------------------------------------------------------------------------

(deftest recorded-traces-rebuild-exactly
  (doseq [k [:invariant :action-property :deadlock :liveness :stuttering]]
    (testing k
      (is (= (:trace (recorded k)) (core/trace-pairs (counterexample k)))))))

(deftest a-trace-that-cannot-be-lifted-keeps-its-states
  (let [states [{:g/x 0} {:g/x 1}]
        cex    (core/build-counterexample {:trace (mapv vector (range) states)
                                           :trace-info {}})]
    (is (= states (:states cex)))
    (is (not (contains? cex :steps))
        "a successor with no :context gets no guessed step")))

(def ^:private gen-state
  "Global states with no :recife/metadata (recife never writes it on an
   initial state, and a successor's comes from its step)."
  (mg/generator [:map-of {:gen/max 3} :qualified-keyword [:or :int :keyword]]))

(def ^:private gen-step
  "Steps as recife writes them: :args never holds :self (it is the process),
   :metadata only when non-empty and never holding :context."
  (gen/fmap (fn [step]
              (let [step  (update step :args dissoc :self)
                    extra (dissoc (:metadata step) :context)]
                (if (seq extra) (assoc step :metadata extra) (dissoc step :metadata))))
            (mg/generator schema/Step)))

(def ^:private gen-recife-trace
  "recife-shaped [[idx state] ...] traces: an initial state with no metadata,
   then successors each carrying the :recife/metadata of the step that made it."
  (gen/let [initial    gen-state
            successors (gen/vector (gen/tuple gen-state gen-step) 0 4)]
    (core/trace-pairs {:states (into [initial] (map first) successors)
                       :steps  (mapv second successors)})))

(props/defprop-roundtrip lifting-steps-loses-nothing
  #(core/build-counterexample {:trace % :trace-info {}})
  core/trace-pairs
  gen-recife-trace
  {:num-tests 200})

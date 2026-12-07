(ns hive-recife.schema
  "Malli value objects for the recife (TLA+/TLC) model-check adapter, registered
   into the hive-spi schema registry.

   Registered keys (contributed to the schema registry):
     :hive.recife/tlc-opts        the TLC run budget a ModelSpec may carry
     :hive.recife/model-spec      a ModelSpec descriptor
     :hive.recife/raw-result      a permissive model of recife `get-result` output
     :hive.recife/counterexample  a normalized violation trace
     :hive.recife/result          a normalized ModelCheckResult

   ModelCheckResult contract: [:map {:closed true} [:status #{:ok :fail :skip}]
   [:details :map]]. :ok = no violation; :fail = a counterexample exists (in
   :details under :counterexample); :skip = indeterminate (recife/TLC absent, no
   spec, or a TLC error) — never conflate :skip with :ok."
  (:require [hive-spi.schema.registry :as reg]))

;; SPDX-License-Identifier: MIT
;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>

;; ---------------------------------------------------------------------------
;; Enums
;; ---------------------------------------------------------------------------

(def statuses
  "Normalized model-check statuses."
  [:enum :ok :fail :skip])

(def violation-types
  "What a counterexample refutes.

   :safety is a refuted invariant (a property of one state). :action-property
   is a refuted step property (`rh/defaction-property`, a property of a pair of
   consecutive states, TLC's [][P]_vars). :liveness is a refuted temporal
   property (a lasso or a stuttering tail). :deadlock is its own member on
   purpose: TLC raises it for a state with no enabled action, which at the TLA+
   level IS a safety property, but folding it into :safety tells a caller that
   a property THEY wrote was refuted, and none was. A spec whose goal is to
   terminate reaches its goal and is reported as violating it."
  [:enum :safety :action-property :liveness :deadlock])

(def skip-reasons
  "Why a check is :skip (indeterminate, never a pass): :recife-absent (recife
   not resolvable), :no-result (the runner answered a non-map), :tlc-error (TLC
   reported an error, also with a partial trace), :indeterminate (neither a
   counterexample nor a clean verdict: nil or empty trace)."
  [:enum :recife-absent :no-result :tlc-error :indeterminate])

;; A generatable surrogate for opaque global-state values. A recife global-state
;; value is any EDN; a bare :any in a generatable slot is the genbomb — the
;; :gen/schema override bounds generation to small scalars while validation stays
;; permissive.
(def ^:private scalar {:gen/schema [:or :int :boolean :keyword :string]})

(def ^:private GlobalState
  [:map-of {:gen/max 3} :qualified-keyword [:any scalar]])

;; ---------------------------------------------------------------------------
;; Value objects
;; ---------------------------------------------------------------------------

(def TlcOpts
  "The options accepted by recife.core/run-model and passed through by the adapter.
   Closed to misspellings. :tlc-args are extra literal TLC command-line
   arguments, appended last. :isolated runs the spec under a fresh class loader,
   which makes many specs per JVM safe."
  [:map {:closed true}
   [:workers            {:optional true} [:or [:int {:min 1 :max 64}] [:enum :auto]]]
   [:depth              {:optional true} [:int {:min 1 :max 1000000}]]
   [:seed               {:optional true} :int]
   [:fp                 {:optional true} :int]
   [:no-deadlock        {:optional true} :boolean]
   [:isolated           {:optional true} :boolean]
   [:tlc-args           {:optional true} [:sequential {:gen/max 3} [:string {:min 1}]]]
   [:raw-output         {:optional true} :boolean]
   [:run-local          {:optional true} :boolean]
   [:debug              {:optional true} :boolean]
   [:complete-response? {:optional true} :boolean]
   [:async              {:optional true} :boolean]
   [:simulate           {:optional true} [:or :boolean [:map-of :keyword :any]]]
   [:generate           {:optional true} [:map-of :keyword :any]]
   [:continue           {:optional true} :boolean]
   [:trace-example      {:optional true} :boolean]
   [:dump-states        {:optional true} :boolean]])

(def ModelSpec
  "Descriptor of a recife model: the init global-state, the opaque recife
   components (procs/invariants/properties), and the DECLARED names of the
   safety invariants + liveness properties the spec carries. :opts optionally
   carries the TLC run budget (see TlcOpts)."
  [:map {:closed true}
   [:name :keyword]
   [:init-state GlobalState]
   [:components [:sequential {:gen/max 3} [:any {:gen/schema :keyword}]]]
   [:safety   [:sequential [:string {:min 1}]]]
   [:liveness [:sequential [:string {:min 1}]]]
   [:opts {:optional true} TlcOpts]])

(def RawRecifeResult
  "Permissive model of what recife `get-result` returns. The :trace key is the
   status discriminator: :ok (clean) | :error (TLC error) | a vector of
   [idx state] pairs (a counterexample). Modeled for GENERATION of the adapter
   input; open so real recife maps (with :seed/:fp/:simulation/... ) also match."
  [:map {:closed false}
   [:trace [:or
            [:enum :ok :error]
            [:sequential {:gen/min 1 :gen/max 4}
             [:tuple :int GlobalState]]]]
   [:trace-info {:optional true}
    [:maybe [:or :string
             [:map
              [:error {:optional true} [:any {:gen/schema :keyword}]]
              [:violation {:optional true}
               [:map
                [:type [:enum :stuttering :back-to-state :invariant
                        :action-property :deadlock]]
                [:name {:optional true} [:any {:gen/schema :qualified-keyword}]]
                [:state-number {:optional true} [:int {:min 0 :max 5}]]]]]]]]
   [:experimental {:optional true}
    [:map
     [:violated-temporal-properties {:optional true}
      [:map-of {:gen/max 2} :qualified-keyword [:map [:violated? :boolean]]]]]]
   [:distinct-states  {:optional true} [:maybe [:int {:min 0}]]]
   [:generated-states {:optional true} [:maybe [:int {:min 0}]]]])

(def Step
  "One transition of a counterexample: the move that produced the NEXT state.

   Lifted from that state's `:recife/metadata :context`, which recife's
   `process-operator*` writes as [step-id (merge {:self self} extra-args)] on
   every successor (never on an initial state).
     :action    the recife step id (the defproc steps key, e.g. :my.ns/bump)
     :process   `self`, the process instance that fired it (a :procs member)
     :args      the nondeterministic step arguments TLC chose (the keys of a
                [::step {:arg #{..}}] steps key), {} when the step has none
     :metadata  anything else a step wrote under :recife/metadata besides
                :context; present only when non-empty, so :states plus :steps
                rebuild recife's trace exactly.
   Every value comes from the model, never from the run: the same model checked
   twice yields `=` steps."
  [:map {:closed true}
   [:action :keyword]
   [:process [:any {:gen/schema :keyword}]]
   [:args [:map-of {:gen/max 2} :keyword [:any scalar]]]
   [:metadata {:optional true} [:map-of {:gen/max 2} :keyword [:any scalar]]]])

(def CounterexampleTrace
  "A normalized violation trace.

   Always:
     :violation-type  what was refuted (see `violation-types`)
     :length          (count :states), >= 1: a counterexample always has an
                      initial state
     :states          the global-state maps in order (recife's [idx state] pairs,
                      index dropped), with `:recife/metadata` REMOVED when :steps
                      is present, so they compare `=` with the model's states
   When recife establishes it (absent otherwise, never guessed):
     :property    the violated invariant (:safety) or action property
                  (:action-property): recife's trace-info :violation :name, the
                  fully qualified keyword of the recife component
                  (`<ns>/<def name>`). Absent for :deadlock (no property was
                  refuted) and :liveness (TLC does not name the property).
     :properties  :liveness only: the names of the temporal properties recife's
                  re-check marks violated (recife [:experimental
                  :violated-temporal-properties], which the fork CALLS
                  EXPERIMENTAL: TLC does not report it, recife re-evaluates the
                  trace in Clojure). Present only for a back-to-state lasso in
                  run-local mode (the fork re-checks nothing else); #{} means the
                  re-check attributed the violation to no property.
     :steps       one Step per transition: (count steps) = (count states) - 1.
                  For a lasso (:loop-to present) the same holds: the transition
                  from the last state back to :loop-to is NOT included, because
                  recife drops TLC's back-to-state record from the trace (a
                  stuttering lasso closes with a stutter, which is no move).
                  Absent when the trace cannot be lifted faithfully (a successor
                  without a :context, or an initial state with metadata); the
                  states are then as recife gave them.
     :loop-to     :liveness only: the 0-based index into :states of the state the
                  behaviour returns to forever. A back-to-state lasso loops from
                  the last state to it; a stuttering trace stutters on its last
                  state, so :loop-to is (dec :length)."
  [:map {:closed true}
   [:violation-type violation-types]
   [:length [:int {:min 1}]]
   [:states [:sequential {:gen/min 1 :gen/max 4} GlobalState]]
   [:property {:optional true} :qualified-keyword]
   [:properties {:optional true} [:set {:gen/max 2} :qualified-keyword]]
   [:steps {:optional true} [:sequential {:gen/max 3} Step]]
   [:loop-to {:optional true} [:int {:min 0}]]])

(def ^:private state-count [:int {:min 0}])

(def ^:private TraceInfo
  "recife's raw :trace-info map, kept verbatim for diagnosis. Everything a
   consumer needs from it is lifted into CounterexampleTrace."
  [:map-of {:gen/max 2} :keyword [:any scalar]])

(def OkDetails
  "Details of a clean run. The state counts are TLC's distinct and generated
   states, present when recife reports them."
  [:map
   [:distinct-states {:optional true} state-count]
   [:generated-states {:optional true} state-count]
   [:spec-path {:optional true} :string]])

(def FailDetails
  "Details of a refuted run: the normalized counterexample, recife's raw
   trace-info, and the state counts when recife reports them."
  [:map
   [:counterexample CounterexampleTrace]
   [:trace-info TraceInfo]
   [:distinct-states {:optional true} state-count]
   [:generated-states {:optional true} state-count]
   [:spec-path {:optional true} :string]])

(def SkipDetails
  "Details of an indeterminate run: why (see `skip-reasons`), recife's message
   or trace-info when it gave one, and the state counts when recife reports
   them (a TLC error before exploring reports none)."
  [:map
   [:reason skip-reasons]
   [:message {:optional true} [:maybe :string]]
   [:trace-info {:optional true} TraceInfo]
   [:distinct-states {:optional true} state-count]
   [:generated-states {:optional true} state-count]
   [:spec-path {:optional true} :string]])

(def ModelCheckResult
  "The single normalized output of the adapter: {:status s :details d}, the
   details schema chosen by the status, so a :fail always carries a
   counterexample and a :skip always carries a reason."
  [:multi {:dispatch :status}
   [:ok   [:map {:closed true} [:status [:= :ok]]   [:details OkDetails]]]
   [:fail [:map {:closed true} [:status [:= :fail]] [:details FailDetails]]]
   [:skip [:map {:closed true} [:status [:= :skip]] [:details SkipDetails]]]])

;; ---------------------------------------------------------------------------
;; Registry contribution (DIP seam)
;; ---------------------------------------------------------------------------

(def registered-keys
  "The schema keys this ns contributes to the hive-spi registry."
  (reg/register-all!
   {:hive.recife/tlc-opts       TlcOpts
    :hive.recife/model-spec     ModelSpec
    :hive.recife/raw-result     RawRecifeResult
    :hive.recife/counterexample CounterexampleTrace
    :hive.recife/result         ModelCheckResult}))

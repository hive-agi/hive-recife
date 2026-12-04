(ns hive-recife.core
  "recife (TLA+/TLC) model-check adapter.

   Stratified: pure promoters (trace->status, the violation rule-chain) ->
   pure pipeline (normalize a raw recife result into a ModelCheckResult) ->
   effectful boundary (`check!`, which runs a model through an INJECTED effect fn;
   the default lazily resolves recife via requiring-resolve so this ns loads on
   any classpath).

   `normalize` maps recife's `:trace` discriminator to a status:
     :trace :ok               -> {:status :ok}
     :trace [[idx state] ...] -> {:status :fail  :details {:counterexample ...}}
     :trace :error / other    -> {:status :skip}   (indeterminate; never :ok)"
  (:require [malli.core :as m]
            [hive-recife.schema :as schema]
            [clojure.java.io :as io]))

;; SPDX-License-Identifier: MIT
;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>

;; ===========================================================================
;; Promoters (pure) — one function, one decision
;; ===========================================================================

(defn recife-trace->status
  "Map a recife result's :trace value to a normalized status. A non-empty
   vector is a counterexample (:fail); :ok is clean; anything else (:error,
   nil, empty) is indeterminate (:skip)."
  [trace]
  (cond
    (= :ok trace)                      :ok
    (and (sequential? trace) (seq trace)) :fail
    :else                              :skip))

;; ---------------------------------------------------------------------------
;; OCP violation-classification rule-chain (protocol + ordered rules + fold)
;; ---------------------------------------------------------------------------

(defprotocol IViolationRule
  "A rule classifying a recife trace-info map as a safety/liveness refutation."
  (-match? [rule trace-info] "True iff this rule handles `trace-info`.")
  (-violation-class [rule] "The violation-type keyword this rule assigns."))

(defrecord FnViolationRule [match-fn klass]
  IViolationRule
  (-match? [_ ti] (boolean (match-fn ti)))
  (-violation-class [_] klass))

(defn rule
  "A violation rule from a predicate on trace-info and a violation-type."
  [match-fn klass]
  (->FnViolationRule match-fn klass))

(def default-rules
  "Ordered violation rules; first match wins. A temporal (liveness) refutation
   surfaces as a :back-to-state or :stuttering violation; a deadlock is reported
   as itself rather than folded into :safety, because no property the caller
   wrote was refuted by it; a bare finite counterexample with no such marker is
   a safety (invariant) violation."
  [(rule #(= :back-to-state (get-in % [:violation :type])) :liveness)
   (rule #(= :stuttering    (get-in % [:violation :type])) :liveness)
   (rule #(= :deadlock      (get-in % [:violation :type])) :deadlock)
   (rule #(= :action-property (get-in % [:violation :type])) :action-property)
   (rule #(= :invariant     (get-in % [:violation :type])) :safety)
   (rule (constantly true) :safety)])

(defn classify-violation
  "Classify a recife trace-info map as a :safety or :liveness refutation by
   folding the ordered rule-chain (first match wins). OCP: add a rule, not a
   branch. Total on the default chain (the terminal rule matches everything)."
  ([trace-info] (classify-violation trace-info default-rules))
  ([trace-info rules]
   (some->> rules
            (some #(when (-match? % trace-info) %))
            -violation-class)))

;; ===========================================================================
;; Pipeline (pure) — raw recife result -> ModelCheckResult
;; ===========================================================================

;; ---------------------------------------------------------------------------
;; Steps: recife's per-state :recife/metadata lifted into a move list
;; ---------------------------------------------------------------------------

(defn context->step
  "A Step from one recife :context [step-id (merge {:self self} extra-args)]
   (written by recife.core/process-operator* on every successor state)."
  [[action args]]
  {:action  action
   :process (:self args)
   :args    (dissoc args :self)})

(defn- context?
  "True iff `context` has the shape process-operator* writes."
  [context]
  (and (vector? context)
       (= 2 (count context))
       (keyword? (first context))
       (map? (second context))
       (contains? (second context) :self)))

(defn- state-step
  "The Step that produced `state`: its :context lifted, and any other
   :recife/metadata entries kept under :metadata."
  [state]
  (let [metadata (:recife/metadata state)
        extra    (dissoc metadata :context)]
    (cond-> (context->step (:context metadata))
      (seq extra) (assoc :metadata extra))))

(defn liftable?
  "True iff the states can be split into metadata-free states plus one Step
   per transition with nothing lost: the initial state carries no
   :recife/metadata and every successor carries a well-formed :context."
  [states]
  (and (seq states)
       (not (contains? (first states) :recife/metadata))
       (every? #(context? (get-in % [:recife/metadata :context])) (rest states))))

(defn lift-steps
  "Split recife's states into {:states s :steps t}: s are the states with
   :recife/metadata removed, t holds one Step per transition, so (count t) =
   (dec (count s)). States that are not `liftable?` come back unchanged with
   no :steps (never a partial or guessed step list)."
  [states]
  (if (liftable? states)
    {:states (mapv #(dissoc % :recife/metadata) states)
     :steps  (mapv state-step (rest states))}
    {:states (vec states)}))

(defn- step->metadata
  "The :recife/metadata recife wrote for the state a Step produced."
  [{:keys [action process args metadata]}]
  (assoc metadata :context [action (assoc args :self process)]))

(defn trace-pairs
  "The inverse of `lift-steps`: recife's [[idx state] ...] trace rebuilt from a
   CounterexampleTrace (successor states get their :recife/metadata back from
   :steps). A trace with no :steps is returned with its states as they are."
  [{:keys [states steps]}]
  (let [restore  (fn [state step]
                   (assoc state :recife/metadata (step->metadata step)))
        restored (if steps
                   (into [(first states)] (map restore (rest states) steps))
                   (vec states))]
    (vec (map-indexed vector restored))))

;; ---------------------------------------------------------------------------
;; What failed: property names and the loop of a lasso
;; ---------------------------------------------------------------------------

(def ^:private named-violation-types
  "Violation types whose recife :violation :name names the refuted property."
  #{:safety :action-property})

(defn violated-property
  "The refuted invariant or action property: recife's trace-info :violation
   :name when the violation type names one and the name is a qualified
   keyword; nil otherwise (deadlock, liveness, missing name)."
  [trace-info violation-type]
  (let [property (get-in trace-info [:violation :name])]
    (when (and (named-violation-types violation-type) (qualified-keyword? property))
      property)))

(defn violated-temporal-properties
  "The set of temporal property names recife's EXPERIMENTAL re-check marks
   violated ([:experimental :violated-temporal-properties], a map name ->
   {:violated? bool}), or nil when recife did not re-check (it only does for a
   back-to-state lasso in run-local mode)."
  [raw]
  (let [checked (get-in raw [:experimental :violated-temporal-properties])]
    (when (map? checked)
      (into #{}
            (comp (filter (comp true? :violated? val))
                  (map key)
                  (filter qualified-keyword?))
            checked))))

(defn loop-to
  "The 0-based index into a trace of `length` states that a liveness
   counterexample loops back to: recife's back-to-state :state-number (already
   0-based: recife decrements TLC's 1-based number), or the last state for a
   stuttering trace. nil when there is no loop or the index is out of range."
  [trace-info length]
  (let [{:keys [type state-number]} (:violation trace-info)
        index (case type
                :back-to-state state-number
                :stuttering    (dec length)
                nil)]
    (when (and (int? index) (< -1 index length))
      index)))

(defn build-counterexample
  "Build a CounterexampleTrace from a recife result whose :trace is a
   counterexample vector of [idx state] pairs (index dropped, as
   recife.helpers/get-trace does): classified, with the violated property (or
   temporal properties), one Step per transition and, for a lasso, :loop-to.
   Everything comes from the model and recife's verdict, nothing from the run
   (no time, run id or path)."
  [{:keys [trace trace-info] :as raw}]
  (let [info           (if (map? trace-info) trace-info {})
        violation-type (classify-violation info)
        {:keys [states steps]} (lift-steps (mapv second trace))
        length         (max 1 (count states))
        property       (violated-property info violation-type)
        properties     (when (= :liveness violation-type)
                         (violated-temporal-properties raw))
        loop-index     (when (= :liveness violation-type)
                         (loop-to info length))]
    (cond-> {:violation-type violation-type
             :length         length
             :states         states}
      property         (assoc :property property)
      properties       (assoc :properties properties)
      steps            (assoc :steps steps)
      loop-index       (assoc :loop-to loop-index))))

;; ---------------------------------------------------------------------------
;; normalize: one details builder per status
;; ---------------------------------------------------------------------------

(defn- execution-error?
  "True iff recife reports a TLC error with no property violation (also when
   it returned a partial trace)."
  [trace-info]
  (and (map? trace-info) (:error trace-info) (nil? (:violation trace-info))))

(defn- raw-status
  "The status of a raw recife map: a TLC execution error is :skip, else the
   :trace discriminator decides."
  [{:keys [trace trace-info]}]
  (if (execution-error? trace-info) :skip (recife-trace->status trace)))

(defn- trace-info-details
  "recife's trace-info as a map: kept verbatim, or {:message s} for a string."
  [trace-info]
  (if (map? trace-info) trace-info {:message (some-> trace-info str)}))

(defmulti ^:private status-details
  "The :details of a raw recife map for its status."
  (fn [status _raw] status))

(defmethod status-details :ok [_ _] {})

(defmethod status-details :fail
  [_ raw]
  {:counterexample (build-counterexample raw)
   :trace-info     (trace-info-details (:trace-info raw))})

(defmethod status-details :skip
  [_ {:keys [trace trace-info]}]
  (if (execution-error? trace-info)
    {:reason :tlc-error :trace-info trace-info}
    {:reason  (if (= :error trace) :tlc-error :indeterminate)
     :message (when-not (map? trace-info) (some-> trace-info str))}))

(defn- run-facts
  "What recife reports about the run itself on every status: the TLC state
   counts (when they are numbers) and the generated spec path."
  [{:keys [distinct-states generated-states spec-path]}]
  (cond-> {}
    (nat-int? distinct-states)  (assoc :distinct-states distinct-states)
    (nat-int? generated-states) (assoc :generated-states generated-states)
    spec-path                   (assoc :spec-path (str spec-path))))

(defn normalize
  "Normalize a raw recife result into a ModelCheckResult. Errors and
   indeterminate traces are :skip, never :ok. The TLC state counts and the
   generated spec.tla location (:spec-path) are carried in :details on every
   status when recife reports them."
  [raw]
  (if-not (map? raw)
    {:status :skip :details {:reason :no-result}}
    (let [status (raw-status raw)]
      {:status  status
       :details (merge (status-details status raw) (run-facts raw))})))

;; ===========================================================================
;; Boundary (effectful) — run a model through an INJECTED effect fn (DIP seam)
;; ===========================================================================

(def recife-absent
  "Sentinel a runner returns when recife/TLC is not on the classpath."
  ::recife-absent)

(defn- resolve-run-model
  "Lazily resolve recife's run-model, or nil when recife is not resolvable.
   Mirrors the requiring-resolve lazy-dep pattern so this ns never hard-depends
   on recife at load time."
  []
  (try (requiring-resolve 'recife.core/run-model)
       (catch Throwable _ nil)))

(def tlc-opt-keys
  "Keys accepted by recife.core/run-model and passed through its options map."
  [:workers :depth :seed :fp :no-deadlock :isolated :tlc-args
   :raw-output :run-local :debug :complete-response? :async :simulate
   :generate :continue :trace-example :dump-states])

(defn tlc-opts
  "Pure: the recife run-model opts map for `model-spec`. Keeps run-model's
   supported options, drops nil values and an empty :tlc-args, and normalizes
   :tlc-args to a vector of strings. A spec with no :opts yields {}."
  [model-spec]
  (let [opts (into {}
                   (remove (comp nil? val))
                   (select-keys (:opts model-spec) tlc-opt-keys))]
    (if (seq (:tlc-args opts))
      (update opts :tlc-args #(mapv str %))
      (dissoc opts :tlc-args))))

(defn default-runner
  "Effect fn: run `model-spec` through recife, returning its raw result and the
   absolute path to generated spec.tla, or `recife-absent` when recife is
   unresolvable. `:opts` are passed directly to run-model as its third argument."
  [{:keys [init-state components] :as model-spec}]
  (if-let [run-model (resolve-run-model)]
    (let [tmp-dir (io/file (System/getProperty "java.io.tmpdir"))
          generated-spec-paths (fn []
                                 (into #{}
                                       (keep (fn [^java.io.File dir]
                                               (let [spec (io/file dir "spec.tla")]
                                                 (when (.isFile spec)
                                                   (.getAbsolutePath spec)))))
                                       (filter #(and (.isDirectory ^java.io.File %)
                                                     (.startsWith (.getName ^java.io.File %) "eita"))
                                               (or (seq (.listFiles tmp-dir)) []))))
          before (generated-spec-paths)
          ret (run-model init-state (set components) (tlc-opts model-spec))
          result (if (instance? clojure.lang.IDeref ret) (deref ret) ret)
          spec-path (or (:spec-path result)
                        (first (remove before (generated-spec-paths))))]
      (cond-> result spec-path (assoc :spec-path spec-path)))
    recife-absent))

(defn check!
  "Model-check `model-spec`, returning a normalized ModelCheckResult. The effect
   is INJECTED: `run-fn` maps the model spec and run options to a raw recife
   result (default: `default-runner`). Options default to the spec's :opts map.
   `recife-absent`, nil, or a non-map result normalize to :skip, never a pass."
  ([model-spec] (check! model-spec nil default-runner))
  ([model-spec run-fn] (check! model-spec nil run-fn))
  ([model-spec opts run-fn]
   (let [model-spec (if (some? opts) (assoc model-spec :opts opts) model-spec)
         raw (run-fn model-spec)]
     (if (= recife-absent raw)
       {:status :skip :details {:reason :recife-absent}}
       (normalize raw)))))

;; ===========================================================================
;; Contract spine — m/=> (schemas sourced from hive-recife.schema)
;; ===========================================================================

(m/=> tlc-opts [:=> [:cat schema/ModelSpec] schema/TlcOpts])
(m/=> classify-violation
      [:function
       [:=> [:cat [:maybe :map]] [:maybe schema/violation-types]]
       [:=> [:cat [:maybe :map] [:sequential :any]] [:maybe schema/violation-types]]])
(m/=> normalize [:=> [:cat :any] schema/ModelCheckResult])

(m/=> check!
      [:function
       [:=> [:cat schema/ModelSpec] schema/ModelCheckResult]
       [:=> [:cat schema/ModelSpec fn?] schema/ModelCheckResult]
       [:=> [:cat schema/ModelSpec [:maybe schema/TlcOpts] fn?]
        schema/ModelCheckResult]])

(m/=> recife-trace->status [:=> [:cat :any] schema/statuses])

(m/=> build-counterexample [:=> [:cat :map] schema/CounterexampleTrace])

(m/=> context->step [:=> [:cat [:tuple :keyword :map]] schema/Step])
(m/=> liftable? [:=> [:cat [:sequential :map]] :boolean])
(m/=> lift-steps
      [:=> [:cat [:sequential :map]]
       [:map [:states [:vector :map]] [:steps {:optional true} [:vector schema/Step]]]])
(m/=> trace-pairs
      [:=> [:cat [:map [:states [:sequential :map]]
                  [:steps {:optional true} [:sequential schema/Step]]]]
       [:vector [:tuple :int :map]]])
(m/=> violated-property
      [:=> [:cat :map schema/violation-types] [:maybe :qualified-keyword]])
(m/=> violated-temporal-properties
      [:=> [:cat :map] [:maybe [:set :qualified-keyword]]])
(m/=> loop-to [:=> [:cat :map [:int {:min 1}]] [:maybe [:int {:min 0}]]])

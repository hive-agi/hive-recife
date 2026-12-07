# hive-recife

<!-- hive-badges -->

[![Clojars Project](https://img.shields.io/clojars/v/io.github.hive-agi/hive-recife.svg)](https://clojars.org/io.github.hive-agi/hive-recife)
[![cljdoc](https://cljdoc.org/badge/io.github.hive-agi/hive-recife)](https://cljdoc.org/d/io.github.hive-agi/hive-recife/CURRENT)
[![release](https://github.com/hive-agi/hive-recife/actions/workflows/release.yml/badge.svg)](https://github.com/hive-agi/hive-recife/actions/workflows/release.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](https://opensource.org/licenses/MIT)

<!-- /hive-badges -->

A small Clojure adapter over [recife](https://github.com/pfeodrippe/recife) (Clojure → TLA⁺/TLC model checker) that normalizes a model-check run into a single, uniform result value with classified counterexample traces.

recife lets you write a TLA⁺ specification in Clojure and check it with TLC. `hive-recife` sits one layer above: it runs a spec and maps recife's raw output into a closed `ModelCheckResult`

```clojure
{:status :ok | :fail | :skip
 :details { … }}
```

- `:ok` — no property was violated.
- `:fail` — a counterexample exists; `:details :counterexample` carries the classified violation, the violated property, the state sequence and the moves that fired (see [Result shape](#result-shape)).
- `:skip` — the check was **indeterminate**: recife/TLC is not on the classpath, there was no spec, or TLC errored. A `:skip` is **never** conflated with `:ok` — absence of evidence is not a pass.

## Why

recife's raw result shape is easy to get wrong. In run-local mode `run-model` returns the result map directly; only the async path returns a derefable. A clean run yields `{:trace :ok …}`; a violation puts the counterexample under `:trace` with a `:trace-info` violation marker. `hive-recife` folds those cases into one total function so callers get a predictable value on every path — including the failure paths.

## Install

deps.edn:

```clojure
io.github.hive-agi/hive-recife {:mvn/version "0.1.0"}
```

recife itself is resolved lazily (`requiring-resolve`), so `hive-recife.core` loads on any classpath; a check simply returns `:skip` when recife/TLC is absent.

## Usage

```clojure
(require '[hive-recife.core :as mc])

;; A ModelSpec is a plain map: the initial global state, the recife
;; components (processes, invariants, temporal properties), and the declared
;; names of the safety / liveness properties it carries.
(mc/check! spec)
;; => {:status :ok :details {:distinct-states 12 :generated-states 29}}
```

The effect is **injected**: `check!` takes an optional `run-fn` (a function from a spec to a raw recife result), so the pure normalization pipeline is testable with no recife/TLC on the classpath:

```clojure
(mc/check! spec (fn [_] {:trace :ok}))                 ;; => {:status :ok …}
(mc/check! spec (fn [_] {:trace [[0 s0] [1 s1]] :trace-info {}}))
;; => {:status :fail :details {:counterexample {:violation-type :safety …}}}
```

### Result shape

`ModelCheckResult` is `{:status s :details d}`; the schema of `:details` is chosen by the status (`hive-recife.schema`):

| status | `:details` |
|---|---|
| `:ok` | `:distinct-states`, `:generated-states`, `:spec-path` (each when recife reports it) |
| `:fail` | `:counterexample` (a `CounterexampleTrace`), `:trace-info` (recife's raw verdict, for diagnosis), plus the counts and `:spec-path` |
| `:skip` | `:reason` (`:recife-absent` `:no-result` `:tlc-error` `:indeterminate`), `:message` or `:trace-info` when recife gave one, plus the counts and `:spec-path` when reported |

A `CounterexampleTrace` says what failed and how it was reached:

| key | when | meaning |
|---|---|---|
| `:violation-type` | always | `:safety` (invariant), `:action-property` (step property, `rh/defaction-property`), `:liveness`, `:deadlock` |
| `:length` | always | number of states, at least 1 |
| `:states` | always | the global states in order, with `:recife/metadata` removed, so they compare `=` with the model's own states |
| `:property` | `:safety`, `:action-property` | the violated invariant or action property: the recife component keyword (`<ns>/<def name>`) |
| `:properties` | `:liveness`, back-to-state lasso | the temporal properties recife's re-check marks violated. recife calls this re-check **experimental**: TLC does not name a liveness property, recife re-evaluates the trace in Clojure |
| `:steps` | whenever the trace can be lifted | one `{:action step-id :process self :args {...}}` per transition: `(count steps) = (dec (count states))`. For a lasso the closing transition back to `:loop-to` is not a step |
| `:loop-to` | `:liveness` | index of the state the behaviour returns to forever (the last state for a stuttering trace) |

Everything under `:property`, `:properties`, `:steps`, `:loop-to` and `:states` comes from the model: the same model checked twice gives `=` values there (the seed, fp and `:spec-path` differ and stay out). `hive-recife.core/trace-pairs` rebuilds recife's raw `[[idx state] ...]` trace from `:states` and `:steps`.

A failed check (a counter bumped by 1 or 2, with invariants `x-non-negative`, which holds, and `x-below-three`, which does not):

```clojure
{:status :fail
 :details
 {:counterexample
  {:violation-type :safety
   :length 3
   :states [{:my.model/x 0 :recife.core/procs {:counter {:pc :my.model/bump}}}
            {:my.model/x 1 :recife.core/procs {:counter {:pc :my.model/bump}}}
            {:my.model/x 3 :recife.core/procs {:counter {:pc :my.model/bump}}}]
   :property :my.model/x-below-three
   :steps [{:action :my.model/bump :process :counter :args {:by 1}}
           {:action :my.model/bump :process :counter :args {:by 2}}]}
  :trace-info {:violation {:type :invariant :name :my.model/x-below-three}}
  :distinct-states 4
  :generated-states 5
  :spec-path "/tmp/eita12870032331279240230/spec.tla"}}
```

### Violation classification

Counterexamples are classified by an ordered, open rule chain (first match wins), so new cases are added as rules rather than edits:

| recife `:trace-info` marker | classified as |
|---|---|
| `:back-to-state`, `:stuttering` | `:liveness` |
| `:deadlock` | `:deadlock` |
| `:action-property` | `:action-property` |
| `:invariant` (or a bare finite counterexample) | `:safety` |

## Example

`hive-recife.examples.verdict-handoff` models a compare-and-swap plan→commit handoff as a recife spec with a safety invariant (a stale/expired verdict is never applied). See `src/hive_recife/examples/verdict_handoff.clj`.

## Development

```bash
clojure -M:test        # run the suite (recife/TLC resolved on the :test classpath)
clojure -M:nrepl       # nREPL for iterating a live spec
```

The value objects are [malli](https://github.com/metosin/malli) schemas; the pure functions carry `m/=>` contracts sourced from them.

## License

MIT © 2026 Pedro Gomes Branquinho. See [LICENSE](LICENSE).

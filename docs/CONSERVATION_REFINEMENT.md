# Conservation refinement (experimental)

This branch implements the Java-side exploration of [the formal conservation
model](FORMAL_VERIFICATION.md). It does not alter the existing default floating
ledger or legacy escrow controller, and does not require a quota control plane.
The regional entitlement is still static, or separately authenticated and fenced
when the optional leased mode is used. Offered regional traffic cannot enlarge
that entitlement.

## Fixed-point admission

`RatebraidLimiter.builder().withConservationLedger()` (also on the API facade)
uses one unit of 10^9 nano-permits, with signed-long bounded arithmetic. A
policy's exact binary-double rate/share product is rounded down once per grant;
the allocated cap is rounded down to whole permits. The existing accepted-debt
mirror and atomic prepare/commit transaction still control keyed composition.
The primitive hot cache stores integer debt in this mode. No new object or
Cartesian-product key is required per check.

For a continuous grant, virtual time advances by the floor of
`(elapsedNs * rateNanoPermitsPerSecond + remainder) / 10^9`; the remainder
is retained. A debt is anchored at the **ceiling** of virtual time after
saturation, so previously discarded fractional credit cannot be spent again.
This is the `ceilingAnchor` Lean lemma. Huge elapsed intervals are capped before
multiplication can overflow; rebasing by a common amount and discarding cold
cache entries is conservative. A new lease generation discards credit, cached
debt cannot bypass the generation's empty-start floor, and no previous lease's
refill can be retroactively credited.

Rates below one nano-permit/second round to zero. The fixed-point path may be
more conservative than the old path, especially at fractional boundary times,
on grant transitions, and with sketch collisions. Retry estimates can be
conservative by a quantization quantum. The API's established static minimum
one-permit burst convention is retained; sub-permit **allocated** capacities
deny. Empty start and finite arithmetic are tested, not a claim that the entire
JVM implementation has been mechanically proved.

## Eliminate a redundant parent only in a closed partition

For a parent with rate R and cap B, if every admitted request spends exactly
one child (or more), the sum of child rates is at most R and the sum of child
caps is at most B, then the children enforce the parent's interval envelope.
For any interval of duration t, their combined admitted permits are bounded by
`sum(B_i + R_i*t) <= B + R*t`. This does **not** license deleting arbitrary
overlapping mandatory budgets or removing a parent that covers other traffic.

Example:

```java
var limiter = RatebraidLimiter.builder().withConservationLedger().build();
var lanes = AdmissionLanes.partitioned(limiter,
    new AdmissionLanes.Lane(new LimitPolicy("anon", 100, 20, 60), 1),
    new AdmissionLanes.Lane(new LimitPolicy("protected", 60, 12, 60), 1),
    new AdmissionLanes.Lane(new LimitPolicy("open", 20, 4, 60), 1),
    new AdmissionLanes.Lane(new LimitPolicy("excess", 20, 4, 60), 1));
var batch = limiter.newBatch();
lanes.add(batch, eligibleFromTrustedContext);
batch.add(accountBudget, accountHash); // still mandatory
long retry = batch.checkNanos(System.nanoTime());
```

All four IDs must be new. The root ID is reserved, never allocated a physical
ledger, and cannot be independently spent. Each child is pinned to its
canonical key; a different key fails closed. The stated coverage of the
parent's traffic is the application's responsibility. This factory rejects
leased allocation and local escrow (their lazy or generation-specific credit
origins need a separate refinement). Ordinary composition and the existing
`AdmissionLanes` constructor continue to charge all specified budgets.

Child-only admission preserves the mathematical envelope, not necessarily
bitwise equality with a rounded physical parent on every possible trace.
The finite unit test compares both outcomes and selected alternatives on
60,000 decisions.

## Simplify local escrow

`RatebraidLimiter.builder().withConservationEscrow(workers)` implies the exact
ledger and opts pinned aggregates into the new controller. It eliminates the
operator's reclaim-batch setting and the legacy controller's time-window,
rebalance interval, skew thresholds, fractional reserve divisor and weight cap
from its allocation decision. It retains the existing conservative
eight-permit-per-worker scalar fallback; this is an empirical threshold, not
a theorem or new knob exposed by the conservation API.

Given N workers, burst B in whole permits, and committed observations c[i]:

* Keep one permit of future cap for each worker.
* Divide the remaining B-N across workers proportionally to c[i].
* Partition the grant's rate proportionally to the resulting cap.
* Assign integer rounding residual to the final shard, so both cap and rate
  sums are exact. Retain only integer credit when changing ownership.
* Reconsider ownership after a successful peer reclaim once at least B
  committed observations have accumulated (each worker is capped at B
  observations). No timer or background thread.
* Reclaim no more than the local shard's unused cap and actual peer credit,
  under the existing all-shard transaction. Rejected demand is not a sample.

Worker count, rate and burst remain meaningful physical/policy parameters.
The sample threshold is derived from burst, not a tuning parameter. The
stationary mismatch bound in the formal model is not a migration bound; it
does not guarantee legitimate goodput if an adversary and honest request are
indistinguishable. Eligibility must still come from the application.

## Validation and reproduction

Run `bash benchmarks/run-conservation-regressions.sh`. This runs the existing
full traffic, anonymous lane and escrow replays, then JMH with identical
workloads on the same JVM, changing only engine selection. The dedicated CI
workflow uploads raw replay CSV and JMH JSON. The replay assertions are
unchanged. All timings from local short JMH runs are exploratory, not a
production performance SLA.

The original core/API unit suite and new refinement tests cover rational
oracle arithmetic, cold/hot mirror and saturation rounding, closed partition
guards, generation/atomic rejection and concurrent phases. The proof is
about the mathematical model; the Java-to-model link is a tested refinement,
not a complete Java operational-semantics proof.

### Local results, December 19, 2026

The [evidence](https://github.com/amrith92/ratebraid/tree/main/benchmarks/analysis/conservation-evidence) includes both
replay CSVs and a machine-readable JMH summary. All existing scenario checks
passed. On the candidate:

* Full traffic-shape replay: 35,337,600 offered events, zero admissions outside
  the exact oracle, every existing 99% reference-fidelity and regional
  isolation assertion passed. Verified legitimate admissions were
  2,253,270 of 2,318,400 vs 2,253,333 before; anonymous legitimate admissions
  386,766 of 484,920 vs 386,902 before. These are summed over trials, including
  deliberate overload, not a claim of normal-traffic availability.
* Anonymous lane replay: 144,820,800 offered events, zero admitted outside the
  mandatory/selected-lane shadow envelopes. In the flood scenario,
  shared-excess eligible legitimate goodput was 99.79% before and after;
  all legitimate goodput 94.33% -> 94.34%. Under severe eligibility leakage,
  all legitimate goodput fell from 51.24% to 50.69%. On benign spiky load,
  all legitimate goodput in shared-excess configuration was 71.23% -> 71.24%.
  The test does not identify indistinguishable traffic by intent.
* Escrow replay: 3,640,632 offered events across 144 trials, 18 trials with the
  new controller; zero unsafe admissions. The prior adaptive-16 mode remains
  a strong comparison, especially when load migrates.

| Escrow shape (3 seeds) | Legitimate goodput old | New | Slow admits old → new | Rebalances old → new |
|---|---:|---:|---:|---:|
| Balanced | 99.95% | 99.95% | 78 → 72 | 22 → 4 |
| Skewed | 99.95% | 99.95% | 33 → 69 | 22 → 18 |
| Migrating | 99.95% | 99.95% | 151 → 698 | 141 → 182 |
| Spiky | 99.07% | 99.14% | 162 → 269 | 65 → 58 |
| Open flood | 80.25% | 80.25% | 6,015 → 6,049 | 2,755 → 247 |
| Indistinguishable | 99.02% | 98.89% | 949 → 749 | 672 → 177 |

JMH 1.37, Java 21, one fork, one warmup and two measurement iterations of
one second each. These are short same-host experiments. The untouched base
was also run separately; variation between it and same-tree legacy illustrates
the noise and possible cost of retaining both engines. No measured workload
denied requests.

| Single-thread mean (ns/op) | Untouched base | Same-tree legacy | Fixed-point | Elided parent |
|---|---:|---:|---:|---:|
| Bound hot | 59 | 57 | 58 | — |
| Bound unique | 372 | 250 | 264 | — |
| Bound composition | 417 | 423 | 346 | — |
| Bound lanes | 743 | 508 | 545 | 475 |

| Four-thread p99 | Untouched base | Same-tree legacy | Candidate |
|---|---:|---:|---:|
| Bound hot | 36.35 µs | 37.23 µs | 36.81 µs |
| Bound composition | 42.62 µs | 41.60 µs | 51.63 µs |
| Bound lanes, physical parent | 78.46 µs | 72.45 µs | 82.82 µs |
| Bound lanes, elided parent | 78.46 µs | 72.45 µs | 113.41 µs |
| Integrated escrow, two aggregates | 350 ns | 311 ns | 721 ns |
| Integrated escrow, mixed keyed | 1.84 µs | 6.48 µs | 3.48 µs |

Candidate single-thread normalized allocation was 0.0004–0.0040 B/op;
four-thread sample mode reported up to 2.712 B/op, including profiler/sampler
effects. No exact-zero claim, no production p99 claim, and no universal
speedup: the mixed and shared-scalar tails remain problematic. Elision
removes a real transaction target; it does not eliminate keyed locks.
The first run before the final defensive validation refactor reported lane
elision p99 65.22 µs vs 73.09 µs and two-aggregate escrow p99 231 ns vs 602 ns;
neither improvement replicated in the final short run (113.41 µs vs 72.45 µs,
and 721 ns vs 311 ns respectively). Mixed keyed escrow reversed direction
between runs, too. Both summaries are retained. These results are
inconclusive for tail latency, and the final run's adverse p99s must not be
hidden by selectively picking the earlier timing.
The migration-heavy reclaim regression is particularly important: a
count-triggered controller can react slowly to shifting admitted load.
**Keep all three features opt-in and the controller experimental** until
longer dedicated-host repetitions and a migration-specific improvement.

Local verification: 105 core/API tests passed from the API module directory; the six new tests
passed again after the final defensive batch-validation change, 37 audited
Lean theorems checked with warnings as errors, no new TLA behavior modeled. The parent formal CI TLC job passed; its Lean job
initially failed before checking proofs because the manifest was missing.
The generated dependency-free manifest has been committed to the parent branch.
Gradle adapter builds, Java 17 runtime tests and hosted CI remain to be
verified. Parent TLA models establish their finite-state invariants, not
JVM refinement completeness or real-world goodput.

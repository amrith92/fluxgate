# Conservation ledger and budget compilation

Use the fixed-point ledger and [compiler optimization](POLICY_REFERENCE.md#compiling-redundant-aggregate-budgets)
independently of the experimental escrow controller. Existing defaults remain
unchanged. The [formal model](FORMAL_VERIFICATION.md) covers the arithmetic and
the [synchronization study](SYNCHRONIZATION.md) quantifies global work under migration.
The regional entitlement is still static, or separately authenticated and fenced
when the optional leased mode is used. Offered regional traffic cannot enlarge
that entitlement.

## Decision after the migration study

Keep the production defaults. The conservation law is useful for checking
safety independently of controller policy. It does not predict legitimate
goodput, CPU cost, or contended latency. The initial JMH comparison had
one fork per case and even reversed direction on repetition. The hosted
[initial replay and JMH job](https://github.com/amrith92/ratebraid/actions/runs/50478593005)
also had a different result. It measured 4.94 µs lane p99 with elision versus
15.55 µs with the fixed physical parent. That merits further investigation.
The integrated JMH workloads have ample capacity and seldom need to reclaim,
so they cannot establish controller responsiveness.

## Tail latency after parent elimination

When two pinned targets collapse to one, the admission session takes the
single-budget path. It used to go straight to a blocking lock while a physical
composition spun briefly on its first lock. The closed child now uses the
same bounded wait (up to 256 spin hints on a multicore JVM) before blocking.
Ordinary single checks retain their previous default. Both builders accept
`withPinnedWaitSpins(0)` to restore blocking single checks. No lock is
removed from the surviving debit and contention alone never rejects a request.

`CompiledPlanBenchmark` compiles the same YAML in three modes. Physical keeps
the parent. Blocking explicitly sets zero spins on the reduced plan to
isolate the old wait policy. Elided uses the new default. All use the exact
ledger, three reusable class contexts plus fallback, independent sessions
and ample quota. The setup verifies the eliminated ID. For the local runs,
JMH 1.37 on JDK 21 used three forks, 2 × 1 s warmup and 3 × 1 s measurement
per case in each order, with a 256 MiB heap. All measured requests succeeded.

| Metric, forward / reverse order | Physical | Blocking | Elided |
|---|---:|---:|---:|
| 1 thread mean, ns | 287 / 262 | 186 / 181 | 200 / 185 |
| 4 threads p50, ns | 932 / 811 | 270 / 241 | 361 / 330 |
| 4 threads p99, µs | 17.06 / 9.71 | 33.02 / 27.07 | 2.63 / 1.33 |
| 4 threads p99.9, µs | 134.65 / 156.81 | 117.38 / 123.00 | 54.96 / 59.30 |

The fix traded some median and single-thread cost versus blocking for a
shorter tail. A separate unpaced four-worker probe saw median JVM waited
counts fall from 37,430 to 88 per two million offers. This counter is a proxy
for waiting. At a paced 250k/s, median service p99 rose from 691 to 772 ns.
At 750k/s it fell from 622 to 571 ns, but delay measured from scheduled
arrival was noisy and sometimes worse. Benchmark actual CPU quotas and arrival
rates before enabling elision. The mixed keyed `boundLanes` benchmark keeps
multiple locks and exercises a different path. Its historical variation below
cannot be attributed to the single-target fix.

Use `bash benchmarks/run-conservation-regressions.sh` for the CI smoke run.
For the longer test run the JMH jar with `CompiledPlanBenchmark.admit -t 4
-bm sample -tu ns -f 3 -wi 2 -i 3 -w 1s -r 1s -p mode=physical,blocking,elided
-jvmArgsAppend "-Xms256m -Xmx256m"`. Reverse the parameter order and repeat
with `-t 1 -bm avgt` for single-thread means. Timing is observational.
The regression gates check successful admissions and the paired migration
work and goodput counters described in [the study](SYNCHRONIZATION.md).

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
is retained. At saturation, a keyed debt anchors at the exact pair of
whole nano-permits and fractional residue. The sketch minimum, mirrored
maximum and hot cache all compare or store the whole pair. A pinned clock
can discard its residue when full. Both paths preserve the last permit of
a burst and exclude pre-saturation credit. Empty-start lazy stripes accrue
from the same epoch. Huge advances are capped before multiplication and
rebasing preserves outstanding residues. A rebase still scans the stripe
and clears its hot cache, so measure the resulting latency at high rates.

For fractional static rates and leased keyed policies the extra primitive
storage is four bytes per sketch cell and hot slot, plus array overhead.
Integral static rates and pinned budgets need no such arrays. The sketch
can still overestimate debt after collisions. A new lease generation discards credit, cached
debt cannot bypass the generation's empty-start floor, and no previous lease's
refill can be retroactively credited. When the new cap is smaller, shifting
the origin by max(0, oldCap + 1 - newCap) ensures the new empty floor
dominates every old sketch cell. Otherwise historical debt could suppress
admission long after the first new permit was earned. See `grantResetFloor`.

Rates below one nano-permit/second round to zero. The fixed-point path may be
more conservative than the old path, especially at fractional boundary times,
on grant transitions, and with sketch collisions. The retry calculation rounds up
to the first whole nanosecond that covers the stored deficit at the quantized rate. The API's established static minimum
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
For YAML plans, `withBudgetElimination()` proves coverage and installs
all physical budgets and virtual ID fences together. Check the exposed
`eliminatedPolicyIds()` before enabling a plan on live traffic.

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

### Responding to migration

The proportional controller can assign most capacity to a worker after
traffic has moved away. On a successful reclaim, all balances are already
settled under the worker locks. If a below-average borrower has committed
at least N requests during the sample epoch, it can exchange its cap and rate
with the largest full, above-average peer. The donor keeps the borrower's
former cap b in credit and moves d-b to the borrower, where d is the donor's
old cap. Clear samples and discard fractional residues on the exchanged pair.
This action runs only on a committed shortage. The Lean lemma
`fullOwnerExchange` proves balance conservation and headroom for this step.
The TLA+ model permits any conserved repartition, including this exchange.
The original proportional mismatch bound applies to a proportional
allocation before exchange. It makes no prediction about the exchanged
allocation or the time to detect migration.

We tried moving all available surplus toward a borrower on each shortage.
Balanced slow admissions jumped from 72 to 8,756 in the three original
traces. We discarded that version. We also screened changes to the sample
threshold and reserve on those traces. The chosen exchange retains the
one-permit reserve and uses the worker count as an evidence threshold.
This threshold is a heuristic. Its safety is independent of the trigger.

On the original migration traces, slow admissions fell from 698 to 169,
versus 151 for adaptive-16. All three admitted 15,015 legitimate requests.
The exchange also raised balanced slow admissions from 72 to 77 and spiky
ones from 269 to 272. Each original shape retained the count controller's
legitimate admissions, including its loss of 19 versus adaptive-16 on
indistinguishable traffic.

Five additional seeds, three worker counts (2, 4, 8) and four periods give
60 paired migration traces. Each policy accepted 301,584 of 301,656 offered
legitimate events. Slow admissions include only successful global transactions.
These are standalone local escrow workloads. In the integrated API, the
eight-permit guard can keep small budgets on the scalar path.

| Hot worker changes every | Adaptive-16 | Count only | With exchange |
|---|---:|---:|---:|
| 50 ms | 6,504 | 8,570 | 9,030 |
| 250 ms | 5,170 | 25,553 | 8,424 |
| 2.5 s | 1,296 | 3,367 | 1,199 |
| 10 s | 811 | 806 | 643 |
| **Total** | **13,781** | **38,296** | **19,296** |

The exchange halved aggregate slow admissions versus count only, yet it
still required 40% more than adaptive-16. At 50 ms it regressed versus both
baselines. The relative frequency of these regimes matters. Summing them
does not estimate production traffic. Keep the controller opt-in.

At commit 60ba855 the revised full replays passed the existing gates. The traffic replay
reported zero unsafe admissions in 35,337,600 events and the lane replay
completed 144,820,800 events with no selected-lane or mandatory envelope
violations. The 144-trial escrow replay passed as well. The 108 local tests
include coverage for saturation, a shrinking lease, and an unsuccessful
composition at the exact exchange boundary.

## Validation and reproduction

Run `bash benchmarks/run-conservation-regressions.sh`. This runs the existing
full traffic, anonymous lane and escrow replays, then JMH with identical
workloads on the same JVM, changing only engine selection. The dedicated CI
workflow uploads raw replay CSV and JMH JSON. The original replay assertions remain in force. `check_migration.py`
also checks every held-out trace for class-level goodput loss against
the initial count-only implementation and checks aggregate slow admissions.
The rotating JMH benchmark runs four logical owners on a single driver with
a deterministic clock. It asserts peer reclaim occurred and checks
rebalancing on sustained rotations. Use the existing four-thread integrated
cases to assess contention separately. All timings from local short JMH runs are exploratory, not a
production performance SLA.

The original core/API unit suite and new refinement tests cover rational
oracle arithmetic, cold/hot mirror and saturation rounding, closed partition
guards, generation/atomic rejection and concurrent phases. The proof is
about the mathematical model; the Java-to-model link is a tested refinement,
not a complete Java operational-semantics proof.

### Historical results for the first count-only implementation (094491b)

The evidence in `benchmarks/analysis/conservation-evidence/` includes both
replay CSVs and a machine-readable JMH summary. All existing scenario checks
passed. On the initial count-only candidate, before the exchange:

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

Initial verification at 094491b covered 105 core/API tests passed from the API module directory; the six new tests
passed again after the final defensive batch-validation change, 37 audited
Lean theorems checked with warnings as errors, no new TLA behavior modeled. The parent formal CI TLC job passed; its Lean job
initially failed before checking proofs because the manifest was missing.
The generated dependency-free manifest has been committed to the parent branch.
The original hosted Java builds stopped at Checkstyle. The follow-up
corrects the reported brace formatting. See the PR checks for current
Java 17 and Java 21 status.

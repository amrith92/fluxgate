# Contended admission and local capacity isolation

See [release benchmark visualizations and measured results](BENCHMARKS.md).

Correctness is a hard constraint:
one atomic permit transaction, static regional ownership by default, bounded state,
and no contention-based rejection.

## Shared-budget fast path

- `bindPinned(policy, canonicalKeyHash)` is a construction-time hint for one
  non-evictable, known key per policy. The pinned ledger has scalar GCRA debt and
  an exact observation counter, without hot-cache, sketch writes or a whole-sketch
  rebase. Other keys retain the bounded conservative ledger. All API paths resolve
  that same policy/key to the same ledger; a late hint reuses the existing ledger
  rather than migrating/refilling debt. `Budget.isPinned(key)` reports whether
  the hint took effect. Compiled POLICY scopes use this optimization automatically;
  arbitrary user matchers need not be rewritten.
- Transactions use an immutable numeric lock rank, placing pinned aggregates
  before other stripes. Sketch cell addressing is precomputed outside locks and
  reused during commit. When a later lock is busy, the acquired prefix is released
  and retried twice, with ordered blocking as a progress fallback. Composite lock
  acquisition uses bounded spinning before the JDK's blocking lock. Direct
  pinned checks default to blocking acquisition; `withPinnedWaitSpins(64)`
  is an opt-in tail-latency tuning knob (0–1024). Ordinary direct checks do not
  spin; all spinning is disabled on single-processor JVMs. A spin may reduce
  parking at the cost of CPU and throughput, so benchmark the deployment.
  No new failure/rejection is returned on contention.
- Diagnostic offered-demand counting runs after the admission critical section.
  The allocation snapshot and all debt preparation/commits remain inside it.
  Static and leased grants use the same rules as before. Generic sketch rebasing
  remains unchanged; no new lock-free or wait-free claim is made.

## Admission lanes

Use only an eligibility signal from trusted application context (e.g. validated
continuity credential). Ratebraid does not classify identities, issue credentials,
or infer eligibility from traffic volume. Reserve capacities are hard partitions,
not adaptive allocations based on offered demand. The root aggregate and each
mandatory source/account budget are always charged on successful admission.

```java
var aggregate = new AdmissionLanes.Lane(new LimitPolicy("anon", 200, 40, 60), 1L);
var protectedLane = new AdmissionLanes.Lane(new LimitPolicy("protected", 120, 24, 60), 1L);
var open = new AdmissionLanes.Lane(new LimitPolicy("open", 40, 8, 60), 1L);
var excess = new AdmissionLanes.Lane(new LimitPolicy("excess", 40, 8, 60), 1L);
var lanes = new AdmissionLanes(limiter, aggregate, protectedLane, open, excess);
var sessionBudget = limiter.bind(new LimitPolicy("session", 5, 5, 60));

// Owned by one worker, reused for each request; hashes are resolved by trusted code.
var batch = limiter.newBatch();
lanes.add(batch, trustedEligibility);
batch.add(sessionBudget, canonicalSessionHash);
long retry = batch.checkNanos(System.nanoTime());
var choice = batch.lastChoice(); // PREFERRED/OVERFLOW on success with excess; NONE otherwise.
```

The example uses the same synthetic aggregate hash in distinct policy namespaces.
In a real integration use the canonical domain-separated hash actually used by
other paths for each policy. Configure before admitting traffic. Child rates and
integer burst sizes cannot exceed the aggregate; each region applies its existing
hard share to every budget. With excess configured, the transaction selects exactly
one of the caller's lane and shared excess, preferring its own lane; otherwise
the request charges its own lane only. Common budgets are ANDed with that choice.
A denied transaction debits none. The two reserved lanes cannot consume each
other's reserved permits. The excess may be consumed by either. The low-level
`AdmissionBatch.addAlternative` primitive supports one such choice per batch.
The protected/open labels are not built into the policy language and there is no
mandatory eligibility service or control plane. Keep the batch caller-owned and
exclusive, and clear it if building a request fails.

## Optional fixed worker ownership

`regionalPlan.partition("region-a", workerWeights)` returns absolute global
shares for fixed workers of that region, conservatively rounded so their sum
cannot exceed the parent allocation. Instantiate one limiter per unique worker
with that child plan, use the same policy definitions, and send a request's entire
composition to the chosen worker. Never spend the original parent quota at the
same time; do not overlap process or worker membership. Static plans start empty.

This avoids inter-worker shared-budget serialization, but is **not** dynamically
reclaiming escrow or equivalent to a work-conserving shared bucket. Idle workers
can strand capacity, integer bursts may round down and every worker uses its own
bounded ledger memory; size it accordingly. For optional dynamic credit
reclamation within a single JVM, see
[adaptive local permit escrow](LOCAL_PERMIT_ESCROW.md). Neither mode makes
a lock-free multi-key transaction or incremental generic-rebase guarantee.

## Validation

```sh
./gradlew :core:test
./gradlew :core:trafficShapeExperiment :core:admissionLaneExperiment
./gradlew :benchmarks:jmhJar
```

The regression harness tests pinned/generic identity, late pinning, stale
timestamps, leased grant gaps, atomic branch selection, no partial debits,
concurrent mixed entry points and overlapping lane transactions, and nested
worker partitions. Lane replay uses the prior three-region workload, 40,000
logical additional events/sec in full flood cases, stable synthetic signals and
an independent exact token bucket for every charged budget including the actual
selected lane. It covers normal, spiky benign, sustained/spiky flood, leakage,
and indistinguishable normal-volume controls. The CSV reports legitimate and
eligible/open goodput, abusive admission, and branch charges; peak admission
goodput cannot be confused with downstream success. Unclassified first-time
users still compete with indistinguishable abusive requests. No external network
traffic or classifier is involved.

JMH includes shared pinned hot (blocking and opt-in spinning), generic hot,
unique, shared composition,
lane composition, and explicitly partitioned worker composition. Worker and shared
semantics are intentionally distinguished. CI compares the prior primitive
implementation at 4 threads on the same runner, with GC allocation profiling,
throughput, latency distribution and admission counters. A dependency-free
local contention probe is diagnostic only (closed loop, hosted VM, no JMH
warmup/statistics), not a nanosecond p99 guarantee. Do not assess success by
p99 alone: p99.9, CPU cost, rejection rates, capacity utilization, and legitimate
goodput also matter.

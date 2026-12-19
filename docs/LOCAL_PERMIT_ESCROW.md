# Adaptive JVM-local permit escrow

See [release benchmark visualizations and measured results](BENCHMARKS.md).

## Scope and opt-in integration

Fixed-worker partitioning removes shared-budget serialization but strands idle
capacity. Escrow reclaims existing credits, and adaptive escrow additionally
moves *future* refill and burst ownership toward workers that admit work.
It remains JVM-local: no quota service, network, background timer or gossip.

```java
Ratebraid gate = Ratebraid.builder()
        .withPolicySet(policies)
        .withStaticQuotaPlan(plan, "asia-south1-node-0") // optional; standalone also works
        .withLocalEscrow(4, 16, true) // workers, reclaim batch, adaptive ownership
        .build();

var session = gate.newAdmissionSession(workerIndex);
long retryNanos = session.checkNanos(context, System.nanoTime());
```

The default limiter is unchanged. In opt-in mode:

- Known canonical aggregate keys (compiled POLICY scopes, canonical legacy
  aggregate, or explicit `bindPinned`) use one limiter-owned escrow pool if
  their **regional burst at the configured ceiling** is at least eight permits
  per worker. Smaller bursts retain the existing exact scalar ledger. This
  prevents splitting tiny bursts from degrading goodput. This threshold is a
  conservative experimental default, configurable via the fourth
  `withLocalEscrow(workers, reclaimTokens, adaptive, minimumBurstPerWorker)`
  argument; zero forces escrow even on tiny aggregates. `Budget.isEscrowed(key)`
  distinguishes the paths. Selection is immutable for the bound budget.
- Generic/keyed traffic (including other keys in the same policy) keeps the
  original bounded sketch/hot state, shared across workers. Mixed aggregate,
  pinned-small and keyed budgets, all public check entry points, preferred/overflow
  alternatives and admission lanes use one atomic transaction. A late pin after
  the generic ledger exists does not migrate/reset that ledger.
- The facade binds known aggregates before a caller can accidentally establish
  a second ledger. Explicit affinity is optional; normal checks map the calling
  thread ID to a bounded worker. Do not route unrelated concurrent threads to
  one worker expecting isolation.
- The opt-in limiter samples its own monotonic clock **after acquiring locks**
  for all checks. The legacy caller timestamp argument is retained for source
  compatibility but is ignored in this mode. This prevents independent workers
  from earning refill from inconsistent request timestamps. Lease installation
  still takes a trusted local monotonic issuance time.
- Static escrow starts empty at registration. New lease generations, expiry
  and missing grants reset affected escrow slots to empty at first observation
  under all locks, with no retroactive or cross-generation refill. Fractional
  regional rates round down to one nano-permit/second. Integer bursts round down
  from the exact ceiling/share product. A smaller lease can have a tiny burst
  even if its ceiling qualified for escrow; conservative loss remains possible.
  Conventional ledgers retain their existing initialization/lease semantics.
- Pool is bounded to 64 workers and 256 configured policy slots. The default
  `maxPolicies` is 32; cannot exceed 256 with escrow enabled. No per-identity
  worker copies or Cartesian products. Existing metrics and aggregate diagnostic
  observations remain available; `limiter.escrowStats()` reports pool activity.

The standalone `LocalPermitEscrow` experiment remains available with exclusive
ownership of already allocated budgets; do not spend those same permits through
another limiter or process. Its three-argument constructor retains fixed refill;
the four-argument constructor enables adaptive ownership. In either API, existing
trusted lane classification and hard regional entitlement rules remain essential:
a region or class cannot increase its allocation based on offered traffic.

## Credit representation and protocol

For budget rate R and burst B, one permit is 10^9 integer nano-permits. The
rate is represented as nano-permits/second and split exactly across workers;
cap, integer balance and fractional refill remainder are worker-local. Capped
refill uses overflow-safe quotient/remainder arithmetic, without floating-point
overshoot. The time contract is System.nanoTime elapsed subtraction (intervals
less than 2^63 ns).

1. **Local fast path:** acquire the selected worker lock, preflight every selected
   aggregate, and debit all chosen budgets only if the composite admits.
2. **Known depletion:** on a local miss, an earlier globally observed shortage
   can prove a whole permit cannot yet exist. Return a positive retry delay
   without peer locks. No proof is consulted on a sufficient-credit path.
3. **Global reclaim:** release the local lock and acquire all worker locks in
   ascending order; refresh touched budgets at one observation time and preflight
   against total credit. Spend locally first, debit the remainder from peers,
   and optionally transfer up to K additional existing permits into local
   headroom. Reclaim batch K=0 still spends peer credits directly.
4. **Adaptive ownership:** on successful global admission of a deficient budget,
   at most once per 20 ms per budget, consider recent (100 ms bounded sampling)
   **committed** admissions per worker. A strong concentration of at least four
   observations is required before biasing; otherwise retain/restore equal
   ownership. Allocate a conservative equal reserve and a demand-weighted
   remainder. Use the *same* fixed-point ownership fraction for rate and burst
   to avoid making one worker refill faster than its cap can accommodate.
   Settle all workers with the old rates before changing ownership. Redistribute
   credits from shrinking caps into available headroom; discard only fractional
   remainder. Integer rate/cap rounding residue is assigned conservatively so
   totals remain exact. Existing credits always remain reclaimable.
5. Release locks in reverse order. No partial debit, cross-lane transfer, or
   contention-based denial.

A rejected request never changes ownership based on offered load. This heuristic
is not a classifier, fairness guarantee or regional allocator. Workers in one
budget may compete, but cannot borrow another class's reserve. Shared aggregate
capacity is still a shared scarce resource. A pool is not a scheduler.

### Mixed transaction ordering

The pool worker lock (or all locks in ascending rank) precedes ordinary
`PermitLedger` locks, which retain their immutable policy/stripe order. A local
miss that cannot be resolved by a proof releases *every* acquired lock before
global acquisition. When a keyed stripe is busy, release the acquired prefix
and retry at most twice, then use rank-ordered blocking. No fallback rejects
on lock contention. Preflight uses one grant snapshot and clock observation;
commit occurs under the same locks. Preferred alternatives are chosen only
when globally known available (a local miss cannot incorrectly choose overflow).
An already proven mandatory rejection may return an optimistic positive retry
without resolving other missing budgets; retry is an advisory earliest attempt,
not a guaranteed reservation.

## Safety argument

Within one grant, for each budget, the sum of shard caps equals B, and the sum
of refill rates is R. A shard's conceptual balance is its integer balance plus
its fractional nano-permit remainder. Lazy refill is equivalent to bounded
continuous refill while its ownership is constant; cap saturation discards
excess, so aggregate replenishment never exceeds R × elapsed. The total balance
is at most B. Credits are moved conservatively, never copied. Every accepted
request subtracts exactly one permit from each chosen budget.

At rebalance all shards have been refreshed at a common instant under all
worker locks. Updating rate and cap vectors preserves their separate sums;
surplus from cap reductions is allocated only to free headroom. Total integer
credit stays unchanged, fractional remainder is discarded, and new rates apply
only prospectively. Therefore any number of ownership changes preserves the
per-grant token-bucket envelope. At a new grant old credits are discarded and
the new rates apply only from observation, bounding cross-grant consumption
conservatively. No old-generation cached proof can survive reconfiguration.

For depletion proof let S be the sum of integer nano-permit balances and N
the worker count at time t. Combined fractional remainders are at most N−1
nano-permits. Even assuming no future spending and no discarded refill, a
whole permit cannot exist before

    t + ceil(max(0, 10^9 - S - (N - 1)) * 10^9 / rateNanoPermitsPerSecond).

Publish only a positive deficit and rate. Rebalancing preserves aggregate
rate and does not create credits, so cannot invalidate this lower bound.
Grant change clears it. This is an admissibility proof, not a cooldown,
classification or contention shed. An expired proof triggers normal preflight.

Atomicity follows from holding every chosen ledger lock across preflight and
commit, including global peer state when reclaim is needed. Conventional-only
transactions never acquire an escrow lock; all mixed transactions acquire pool
locks first, then keyed locks in the same order, without lock upgrade. The
internal lock ordering is deadlock-free. These are proof outlines plus
independent tests, not machine-checked proofs or wait-free guarantees.

## Validation and remaining limits

```sh
./gradlew :core:test :api:test :core:localEscrowExperiment :core:trafficShapeExperiment
./gradlew :benchmarks:jmhJar
java -jar benchmarks/build/libs/*-jmh.jar '.*EscrowAdmissionBenchmark.*' \
  -t 4 -bm sample -tu ns -prof gc
```

- Random independent shared-bucket oracle: 800,000 events across fixed/adaptive,
  1/3/8/64 shards and reclaim settings. Concurrent fixed/adaptive phased oracle:
  64,000 events with independent class/root accounting.
- Integrated tests: direct/bound/compiled identity, duplicate keys, mixed
  rollback, preferred/overflow, exact small-burst fallback, fractional regional
  shares, expiry/renewal, concurrent mixed budgets, and paced hot-worker
  migration; previous invariant harnesses remain enabled.
- Expanded replay: six shapes, three seeds, shared/fixed/reclaim and adaptive
  configurations; goodput, peer successes, cached denials and rebalance counts.
  The prior 12 heavy-tail, expected-profile and severe flood patterns also run
  through the actual integrated bound and compiled keyed/aggregate paths with
  migrating worker skew and the same quota/goodput gates. All traffic is synthetic.
- JMH measures the conventional scalar composition, standalone fixed/reclaim/adaptive,
  integrated aggregate and integrated mixed keyed composition, plus a forced
  reclaim workload. Latency and allocation profiling are distinct measurements.

Split caps may discard credit while another shard has headroom; this is
**not an exactly pooled token bucket**. Small-burst fallback is important:
forcing tiny split escrow in the heavier-tailed replay reduced anonymous
goodput beyond the existing 1% reference gate. Conservative under-admission
remains possible for larger bursts, and severe capacity saturation or frequent
migration can still require many O(N) global reclaim transactions. The default
never uses escrow; deployments must benchmark p99/p99.9, goodput, worker routing
and GC allocations before opting in. The hosted JMH smoke is not a deterministic
nanosecond p99 guarantee, and quota isolation is not CPU/network isolation.

Future work: bounded donor-subset reclaim with full fallback, reduced slow-path
lock convoying, dedicated-hardware open-loop tests, incremental keyed sketch
rebase, and formally model-checked mixed transactions. No cross-process adaptive
escrow or quota-control-plane requirement is introduced.

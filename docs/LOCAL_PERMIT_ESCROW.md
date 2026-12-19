# Experimental JVM-local permit escrow

## Goal and scope

The fixed-worker partition in the preceding contention PR removes shared-budget
serialization, but leaves idle capacity stranded. This experiment asks whether
conservative **credit transfer inside the JVM** can recover that capacity while
keeping the common composed admission path worker-local.

This is a separate opt-in aggregate-only engine, not a replacement for the existing
limiter. It has no quota service, network protocol, timer, or background thread.
Use it only for exclusively owned, already geographically allocated integer-rate
and integer-burst budgets. Never enforce the same budget with another limiter or
overlapping process. No dynamic regional allocation, generic/sketched keys,
leases, facade integration, arbitrary AND/OR policy compilation, or Retry-After
calculation is implemented here. Different protected/open budgets may be composed
with a common root; their balances are never interchangeable. A caller is responsible
for trusted lane classification, as in the existing admission-lanes design.

```java
var escrow = new LocalPermitEscrow(4, 16, List.of(
    new LocalPermitEscrow.Budget("root", 400, 80),
    new LocalPermitEscrow.Budget("protected", 300, 60),
    new LocalPermitEscrow.Budget("open", 100, 20)));
var trusted = escrow.compose("root", "protected");
var anonymous = escrow.compose("root", "open");
var worker = escrow.worker(workerIndex); // stable affinity, concurrent reuse is safe
boolean allowed = worker.tryAcquire(trustedEligibility ? trusted : anonymous);
```

The precompiled composition is immutable, deduplicates budget IDs, is shareable,
and allocates nothing per request. Memory is O(workers × configured budgets), with
64 workers and 256 budgets per pool as hard limits. No Cartesian product of keys
or worker-dependent quota duplication. Pool starts empty; every request reads the
internal monotonic clock while holding the relevant lock(s). There is no
caller-supplied time, and no overlapping live owner is supported.

## Algorithm

Each budget with local rate R and burst B is represented by N disjoint shards.
One permit is 10^9 integer nano-permits. Shard caps sum exactly to B × 10^9;
each shard's refill rate is R/N nano-permits per nanosecond, with rational rounding
carried as a remainder until saturation. Overflow-safe saturation arithmetic
handles long idle periods; time comparison follows System.nanoTime's signed
elapsed subtraction (intervals must stay below 2^63 ns).

1. **Local fast path:** lock only the selected worker; update the budgets in the
   compiled conjunction, preflight all, then debit all by one permit on success.
2. **Known depletion:** on a local miss, an earlier globally observed shortage
   can prove the budget cannot yet contain a permit. Return a quota denial;
   no lock on peers. A zero-rate/zero-burst budget is always unavailable.
3. **Reclaim slow path:** release the local lock; acquire all N shard locks in
   canonical order. Observe one clock instant, refresh and preflight every
   selected budget over all shards. If any budget cannot pay, consume nothing.
   Otherwise spend locally first, then debit only the remainder from peers;
   optionally refill the deficient local shards with up to K permits worth of existing
   nano-permits, bounded by their free
   cap. Donors are traversed in worker-relative round-robin order.
4. Release locks in reverse order. No partial spends, contention rejection,
   cross-lane transfers, or credit creation on transfer.

K=0 still permits direct peer spending; K>0 amortizes future peer acquisition,
but can strand transferred credit temporarily or disadvantage another active
worker. Transfers are not revocable reservations: all current credits remain
reclaimable by another slow-path request. There is no fairness guarantee among
workers sharing the same budget. Caller-provided separate protected/open quotas
have the same hard isolation semantics as before.

## Safety argument

For one budget, let the conceptual credit of shard i be its integer balance plus
its fractional refill remainder divided by N. At a given instant, lazy refill is
equivalent to continuously accruing at rate R/N, capped at C_i, because no
mutation of a shard occurs without first refreshing its touched budget. A
saturated shard discards fractional overflow. The sum C_i is exactly B permits.
Therefore total credit is between zero and B, and its aggregate replenishment over
any time interval is at most R times elapsed. Local debits and reclaimed debits
subtract exactly one permit per committed budget; transfers subtract from one
balance exactly what they add to another, preserving total (and the local cap).
A request's accepted work is therefore bounded by the ordinary token-bucket
envelope, independently of worker routing or reclaim batch size.

Local fast-path preflight/commit is protected by one shard lock. Slow-path
preflight/commit holds every shard lock, at a common observation time, and is
serialized against fast and other slow paths. On denial, only lazy refill and
negative metadata can change; no transfers or debit occur. Because no fast path
takes a peer lock, and all slow paths take ascending locks after releasing the
initial local lock, the internal protocol is deadlock-free.

For cached depletion, at the slow-path observation time t, let S be the sum of
integer nano-permit balances and N the shard count. Their combined fractional
remainders are at most N−1 nano-permits. Even if no one spends and no refill is
discarded, the earliest time a new whole permit could exist is bounded below by:

    t + ceil(max(0, 10^9 - S - (N - 1)) / R)

Publish a deadline only for a strictly positive deficit and rate. A local miss
before this deadline can safely deny. Spending and transfers cannot advance that
earliest time. No shared metadata is consulted on a sufficient-credit fast path.
This is a numeric depletion proof, not an arbitrary cooldown or contention shed.
An expired proof merely leads to normal reclaim. Clock intervals still obey the
nanoTime elapsed bound above.

This is a proof outline plus invariant tests, not machine-checked verification.
The split caps can discard refill when one shard is full while another is empty:
therefore the engine is **not exactly equivalent to a pooled token bucket**
and can conservatively under-admit, especially with tiny burst caps, skew and
timing at token boundaries. Even integral rates produce fractional per-shard
credits; the rounding error is bounded by less than one nano-permit per shard.

## Validation and benchmarks

```sh
./gradlew :core:test :core:localEscrowExperiment
./gradlew :benchmarks:jmhJar
java -jar benchmarks/build/libs/*-jmh.jar '.*EscrowAdmissionBenchmark.*' \
  -t 4 -bm sample -tu ns -prof gc
```

- Tests cover fixed and migrating skew, full burst reclaim, no duplicate donor
  spend, all-or-nothing composition, duplicate IDs, zero rates, fractional
  per-shard bursts, clock wrap, overflow and cached-depletion expiry.
- 400,000 randomized logical events against an independent shared token bucket
  for each budget, and 32,000 simultaneous-phase multithreaded events, checking
  actual admitted work and exact burst utilization.
- Replay uses six shapes and three seeds across shared/fixed and K=0/4/16
  configurations: balanced, 95% worker skew, migrating skew, benign spikes,
  saturating open-class traffic and an indistinguishable normal-volume attack.
  Reports legitimate, protected/open and abusive admission, fast/slow successes
  and cached denials. Synthetic traffic only.
- JMH measures equivalent two-aggregate compositions for worker escrow, fixed
  partitions, shared scalar and the existing pinned composition; a tiny-burst
  workload forces reclaim on every request at four threads. Allocation and
  tail distributions are separate measurements. CI smoke is not a production
  latency guarantee.

## Exit criteria and follow-ups

Before integration, require no envelope violations, deadlocks, or partial
transactions; materially improve legitimate goodput over fixed partitions under
skew; and compare p99/p99.9, throughput and B/op under balanced, skewed and
forced-reclaim workloads. This first experiment intentionally retains an O(N)
all-worker slow path and no per-request queueing. Under severe skew or high
contention even with batched reclaim, a substantial fraction of valid requests
can hit that path. Cached depletion avoids repeating global locks during many
quota-denied requests, but does not guarantee CPU or network isolation.

Possible next experiments: adaptive credit ownership/rebalance, bounded donor
subset with validated fallback, cache-line isolation, exact retry reporting,
a transaction protocol for mixed pinned and generic ledgers, and open-loop
latency under sustained load. No promotion into the default path until those
trade-offs are understood. No optional control plane is needed for this prototype.

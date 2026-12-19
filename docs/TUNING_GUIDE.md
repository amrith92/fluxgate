# Ratebraid tuning

| Setting | Meaning |
| --- | --- |
| `withShardCapacity(int)` | Total exact-cache entries **per policy**, split across stripes. |
| `withSketch(depth, width)` | Debt ledger and observation-counter dimensions **per policy**, split across stripes. Increase width to reduce collision rejection; depth provides independent choices. |
| `withCompositeWaitSpins(int)` | Core-only bounded composite lock-wait spins (0–1024; default 256). Trade median latency against tails; measure before changing. |
| `withRotationPeriod(Duration)` | Observation window only. Changing it cannot replenish permits. |
| `withSliceWindow(Duration)` | Core-only override of the observation window. |
| `withMaxPolicies(int)` | Policy registry bound (default 32). Budget RAM for all active policies. |
| `withQuotaShare(double)` | Static per-JVM ceiling and allocation (default 1, local-only). |
| `withStaticQuotaPlan(plan, memberId)` | Fixed normalized weights; no runtime coordination, starts empty by default. |
| `withEmptyStart(boolean)` | Conservative initial debt on first touch of each stripe; no new burst on restart. |
| `withLeasedQuotaShare(double)` | Hard per-JVM ceiling; requires a trusted unexpired lease to admit. |

Debt rows use eight bytes per cell; diagnostic counts plus their epochs use another
16 bytes per cell. At depth 4 and width 65,536 this is about 6 MiB of primitive
arrays per active policy, excluding exact cache entries, frequency/admission metadata,
objects, locks and JVM overhead. Ledgers are created lazily on first use. Capacity and
width are partitioned, not multiplied by stripe count. Policy count, per-policy
capacity and sketch dimensions are trusted deployment config, not request inputs.

Measure false-denial rate against a reference limiter with identical offered workload,
not just hit rate. Include a million unique keys, heavy hitters, Zipf distribution,
rotation boundaries, saturated collisions, evicted hot keys, authenticated versus
anonymous budgets, and 1/8/32/64 concurrent threads. Measure throughput, p50/p95/p99/p999,
allocation/op, GC, resident set, and accepted goodput. Never compare cumulative exact
request attempts against current-window accepted observations. Observe quota share
separately from demand share.

For regional deployments, derive per-JVM ceilings from a reproducible allocation plan;
sum them to at most one. Choose burst large enough to allocate integer tokens at each
desired JVM. Use a static weighted plan by default for multi-JVM quotas and reserve separate
traffic classes where there is a trusted classification. Empty-start mode avoids fresh
bursts on restart at the cost of warmup. Only opt into leases if an existing authenticated
allocator is available and downward adaptation is desired; size TTL to delivery SLO.
Failover/rolling deploys must not overlap old and new member allocations; live transfer
of ceiling or preservation of unused burst at restart is outside coordination-free mode.
Every generated class policy uses its own bounded ledger; budget memory accordingly.

## Example 1: size a high-cardinality policy

Suppose an endpoint receives a million distinct account keys per minute and
has a test error budget of 250 conservative denials per million distinct keys.
Start with a depth-4 sketch and compare widths at fixed workload and hot capacity.

![Measured false denials per million distinct keys as sketch width increases.](assets/benchmarks/cardinality.svg)

In the [release experiment](BENCHMARKS.md#bounded-high-cardinality-state), width
65,536 denied 2,518–2,594 per million; 131,072 denied 190–221; 262,144 denied
7–15. The middle width met this illustrative target in all three sampled JVMs.
That is a starting point for *your* workload test, not a guaranteed error bound.

```java
var gate = Ratebraid.builder()
        .withConfig(Path.of("limits.yaml"))
        .withSketch(4, 131_072)
        .withShardCapacity(65_536)
        .withMaxPolicies(16)
        .build();
```

For eight active generic policy ledgers:

| Width (depth 4) | Per policy | Eight policies |
| ---: | ---: | ---: |
| 65,536 | 6 MiB | 48 MiB |
| 131,072 | 12 MiB | 96 MiB |
| 262,144 | 24 MiB | 192 MiB |

This is primitive-array memory only. Add actual hot-cache/JVM overhead, measure
heap and GC under churn, and reserve headroom for all ledgers that may become
active. Each generated class policy counts toward the policy registry cap;
`withMaxPolicies(16)` is not a heap limit. Tune exact-cache residency independently
for heavy hitters; changing the observation rotation does not reset token debt.

## Example 2: size independent aggregate and keyed budgets

For an illustrative checkout API, apply a 500/s aggregate (burst 100), 25/s
per source (burst 50), and 5/s per account (burst 10), using the independent
policies in [Getting started](GETTING_STARTED.md#2-declare-independent-limits).
An authenticated account making 20 immediate requests may spend at most 10
account permits from a full bucket, subject to the source and aggregate budgets.
Changing source address does not escape the account quota; changing account does
not escape the aggregate quota. If one budget denies, none is debited.

Choose the aggregate rate from measured downstream sustainable throughput and
burst from tolerated short arrivals, separately budget in-flight concurrency, and
verify the trusted identity boundary. Increasing only per-key rate cannot solve
saturation at the aggregate. If a protected population has a trustworthy signal,
try a reserved lane, test open-lane loss and deliberately inject classification
leakage. The [lane results](BENCHMARKS.md#protect-goodput-under-floods) show why
this matters: goodput fell from 94.33% to 51.24% with 0.5% abuse leakage in the
specific model. Do not use those numbers as capacity recommendations.

## Example 3: partition a global budget across Google Cloud regions

For a global 1,000/s, burst 100, suppose three independent live JVMs have weights
5:3:2. Use the same plan and policy configuration on all members:

| Member ID | Ordinary local rate/s | Maximum local burst capacity |
| --- | ---: | ---: |
| `asia-south1-node-0` | 500 | 50 |
| `asia-south1-node-1` | 300 | 30 |
| `asia-south2-node-0` | 200 | 20 |

```java
var plan = StaticQuotaPlan.weighted(Map.of(
        "asia-south1-node-0", 5L,
        "asia-south1-node-1", 3L,
        "asia-south2-node-0", 2L));
var gate = Ratebraid.builder()
        .withConfig(Path.of("limits.yaml"))
        .withStaticQuotaPlan(plan, memberId)
        .build();
```

Static allocations use integer burst flooring (unused rounding residue cannot
increase the global cap) and start empty by default. With a global burst of only
4, the last member would receive zero whole burst permits; choose feasible bursts
and review rejection rates before deployment. A rolling replacement must fence
its predecessor before taking the same ID. A hot region cannot borrow an idle
region's share in static mode; investigate demand imbalance without modifying
entitlement based on offered traffic. See [regional deployment](PRODUCTION_GUIDE.md).

## Example 4: investigate aggregate contention

Start with conventional admission and measure admission operation latency,
throughput, allocation and denied events at representative thread counts and
traffic distributions. A service with four workers and demonstrated contention
on a canonical aggregate (regional burst at least 32) could trial:

```java
var gate = Ratebraid.builder()
        .withConfig(Path.of("limits.yaml"))
        .withLocalEscrow(4, 16, true)
        .build();
```

This is experimental: four workers, up to 16 extra existing permits per reclaim,
adaptive ownership. The default minimum burst is eight permits per worker;
smaller aggregates use the shared scalar path. Generic keyed ledgers remain shared.

![Shared, fixed and adaptive worker goodput across six replay scenarios.](assets/benchmarks/escrow-goodput.svg)

The [escrow benchmark](BENCHMARKS.md#reduce-local-contention-without-stranding-capacity)
shows recovery under skew, but a distinct forced-reclaim case also showed costly
tail latency. Compare with escrow disabled, test migrating hotspots, skewed demand,
small bursts and exhausted budgets, and monitor CPU, p99/p99.9, goodput and reclaim
activity. Use worker-affined reusable sessions only with exclusive ownership.
Core-only pinned wait spinning (`withPinnedWaitSpins`) is another opt-in contention
experiment: evaluate CPU as well as tail latency. Do not combine tuning changes
without establishing separate baselines.

## Rollout checklist

1. Verify policy coverage, rate/burst and trusted metadata on every ingress path.
2. Replay identical traffic against an exact oracle; reject any unsafe admission.
3. Measure conservative denials and goodput by traffic class, member and workload.
4. Measure allocation, JVM residency and GC, CPU, throughput and p50/p99/p99.9.
5. Change one parameter at a time; preserve a baseline and regression workloads.
6. Canary with production-shaped traffic and back out if safety or service SLOs regress.

See the [performance investigation](PERFORMANCE_INVESTIGATION.md) for same-memory sketch depth/width comparisons, composite spin tuning, the escrow burst threshold and leakage sensitivity.

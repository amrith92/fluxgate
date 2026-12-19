# Ratebraid tuning

| Setting | Meaning |
| --- | --- |
| `withShardCapacity(int)` | Total exact-cache entries **per policy**, split across stripes. |
| `withSketch(depth, width)` | Debt ledger and observation-counter dimensions **per policy**, split across stripes. Increase width to reduce collision rejection; depth provides independent choices. |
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

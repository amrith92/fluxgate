# Production deployment and operations

## Know the boundary

Ratebraid performs local admission before expensive work. It is not a concurrency
limiter, queue, bot detector, WAF, load balancer or global consensus service.
A successful admission spends a token even if the work fails. Cold-key collisions
may cause conservative denial; deliberately choose the capacity, memory and
false-denial trade-off. Anonymous attack traffic identical to legitimate traffic
cannot be separated by limits alone. Measure legitimate successful work, not
only rejected requests.

## Deployment decision

| Topology | Configuration | Guarantee / caution |
| --- | --- | --- |
| Single JVM | Default or explicit `withQuotaShare(1)` | Local budget; fresh startup burst unless empty start selected. |
| Multiple JVMs with independent limits | Default per JVM | Total capacity grows with JVM count. |
| Fixed global entitlement | `withStaticQuotaPlan(plan, memberId)` | Sum of non-overlapping allocations at most global quota; no control plane. |
| Manual fixed fractions | `withQuotaShare(share).withEmptyStart(true)` | Operator must ensure fractions sum to at most one, including overlapping deployments. |
| Trusted allocator already exists | `withLeasedQuotaShare(ceiling)` | Missing or expired lease denies; allocator can only reduce/renew within ceiling. |

Example: four active members across `asia-south1` and `asia-south2`
with global 2000/s and burst 400. Allocate
25% each; each member gets 500/s and at most 100 initial burst capacity. Use
one stable unique identity per live process:

```java
var plan = StaticQuotaPlan.weighted(Map.of(
        "asia-south1-node-0", 1L, "asia-south1-node-1", 1L,
        "asia-south2-node-0", 1L, "asia-south2-node-1", 1L));
var gate = Ratebraid.builder().withConfig(Path.of("limits.yaml"))
        .withStaticQuotaPlan(plan, memberId).build();
```

Every member uses the same configuration and plan; static plans start empty
unless explicitly overridden. Deployment needs fencing by the orchestrator:
stop the old owner before activating its replacement. A rolling upgrade with
two live copies of the same identity doubles that share. Autoscaling cannot
silently create quota; reserve unused member slots or make a coordinated
non-overlapping reallocation. Unused capacity elsewhere is intentionally not
borrowed based on offered load. Region assignment and traffic-class assignment
are distinct isolation mechanisms.

### Optional leases

Only use leased mode if authenticated distribution is already available and the
availability cost of expired leases is acceptable. Call `installQuotaLease`
after checking authenticity, issuer, target member, policy/config revision,
freshness and replay outside the library. Generations must increase for that
process; persist or otherwise enforce allocator-side anti-replay across
restarts. Pass a trusted *local* `System.nanoTime()` issuance observation,
not a remote clock value or epoch time; TTL must reflect the grant's **remaining**
validity. Lease expiration fails closed. Monitor remaining TTL outside the
limiter and renew before expiry. Do not switch to full share on failure.

### Escrow (optional)

Measured aggregate contention may justify
`withLocalEscrow(workers, reclaimTokens, adaptive)`. Start with conventional
admission and establish a deployment-specific baseline; escrow is an experimental
opt-in engine mode, not a universal tail latency guarantee. Use session affinity
only with exclusively owned sessions; a reused session or batch is not safe
for concurrent use. Escrow starts empty, observes its own monotonic clock,
and resets credits conservatively on grant change. Small bursts default to shared
scalar enforcement, so not every aggregate becomes worker-local. Configure the
worker count and burst threshold consciously. See [design and limits](LOCAL_PERMIT_ESCROW.md).

## Request boundary

- Canonicalize route templates, source addresses and header names before creating
  a request context. Resolve forwarded addresses only from configured trusted
  proxies; never trust `X-Forwarded-For` from arbitrary callers.
- Authenticate accounts and tenants independently; classification and quota
  ownership must come from trusted server-side facts.
- Missing attributes map to shared fallback keys. Choose explicit aggregate
  limits for all exposed expensive routes, not exclusively per-IP limits.
- Keep context objects immutable or exclusively owned during evaluation.
  A long-lived gate is shareable; reusable sessions and batches have one
  owner at a time. Do not retain request context suppliers beyond their lifetime.
- Do not generate dynamic policy IDs, register new policies or adjust sketch
  sizes based on untrusted requests.
- Authenticate and validate config, fail startup when required policies
  are missing, and test unmatched paths. Treat admission exceptions as errors,
  not automatic authorization. Do not serve upstream work after a failed check.

## HTTP and overload

Use 429 on a known admission denial and rounded-up `Retry-After` where useful.
Treat missing leases or disabled routes as explicit unavailable/deny states
under your service contract; the core outcome does not give a reason enum.
Retry delay is an advisory lower bound, not a reservation. Clients should use
bounded backoff and jitter, avoid retries on permanent denials and re-check on
every attempt. An unlimited attempt queue defeats admission. Protect CPU and
network with ingress/load-balancer limits and protect downstream in-flight work
with a separate bulkhead or concurrency limiter.

## Sizing and telemetry

See [tuning guide](TUNING_GUIDE.md) for memory per active policy. Include generated
class policies in max policy counts. Pre-size for peak cardinality and verify
under churn; do not estimate capacity from hot-cache hit rate alone.

Export periodic process-level deltas of
`gate.limiter().stats().totalRequests()` and `blockedRequests()` (LongAdder
snapshots are not a linearizable pair); reset deltas on process restart.
`quotaShare(System.nanoTime())` is allocation, not demand.
`stats().adaptiveDebugView()` is diagnostic demand telemetry. The core builder
also accepts a `RatebraidMetrics` callback; callbacks must be fast,
nonblocking and not throw. The facade currently uses default metrics.
When enabled, `escrowStats()` exposes pool fast/slow counts and rebalances.
See [escrow guide](LOCAL_PERMIT_ESCROW.md) for interpretation.

Add service-side counters/histograms for offered requests by bounded route and
trusted traffic class, admitted requests, upstream successes/errors, legitimate
goodput, latency p50/p95/p99/p99.9, and service saturation. Do not label metrics
with raw IP/account/key, request ID or unbounded route paths. Measure blocked
requests as distinct from policy evaluation errors. Protector efficacy is the
absolute and fractional success of legitimate requests under offered load,
not the percentage of traffic shed. Compare with an exact reference during
replay; production telemetry cannot know ground-truth attacker labels.

## Rollout checklist

1. Pin the build revision; confirm policy compilation and route coverage in staging.
2. Record normal and spiky workloads and legitimate goodput baseline; include
   churn, heavy tails, normal-looking abuse and severe saturation.
3. Exercise empty-start, restart, duplicate member prevention, lease expiry
   and outage handling. Verify intended responses, retry behavior and caps.
4. Canary a small, fenced subset; compare upstream saturation, goodput,
   latency and false-denial proxies. A shadow evaluation **must use a separate
   non-enforcing gate**; calling check twice on the live gate spends twice.
5. Roll out in increments and monitor RAM, GC, policy registry errors, 429s,
   actual successes and class/regional distribution.
6. Roll back by replacing the gated deployment without overlapping entitlement.
   New limiter state is not transferred; use conservative empty start. Do not
   disable all admission merely to eliminate 429s.

### Troubleshooting

| Symptom | Check |
| --- | --- |
| Unexpected 429 on startup | Empty-start refill, tiny allocated burst, disabled rate, missing lease. |
| Apparent missing protection | Unmatched route; legacy tuple scopes; new gate per request; direct upstream bypass. |
| Legitimate traffic denied during churn | Sketch collision, cache sizing, class reserve or an additional shared budget. |
| Sudden quota multiplication after scaling | Overlapping member identities or default per-process full share. |
| Retry storm | Denial was treated as a normal failure, client retry loop unbounded, no jitter. |
| High tail latency | Hot shared key, quota-saturated global reclaim, thread contention, profiler or GC effects. |
| Memory pressure | Expanded class policies, sketch depth/width and cache size; verify actual heap, not only primitive arrays. |

For evidence see [traffic replay](TRAFFIC_SHAPES.md), [allocation-aware admission](ALLOCATION_AWARE_ADMISSION.md)
and [contended admission](CONTENDED_ADMISSION.md). Benchmark results are not deployment SLOs.

### Experimental incremental escrow

`withIncrementalEscrow(workers)` limits ordinary reclaim to the
borrower and one peer at a time. Slow requests still serialize. Keep
adaptive-16 as the comparison baseline and measure borrower latency
separately from unrelated local admissions. See
[incremental reconciliation](SYNCHRONIZATION.md#incremental-reconciliation)
for the measured work and the remaining pool-wide operations.

# Hardening audit — baseline aeb0628

| Finding | Resolution |
| --- | --- |
| Concurrent sketch increment/check and rotation are not atomic | Authoritative virtual-time debt ledger, protected by striped transaction locks; count sketch is diagnostic only. |
| Cold fixed-window budget admits more than burst and resets at boundaries | Token-debt invariant, continuous refill, no rotation-induced quota. |
| Hot promotion starts fresh GCRA; eviction forgets debt | Seed exact state from cold debt; mirror every accepted hot debit to salted rows. |
| Resident rate fixed at creation; minimum 1 permit/s violates fractional policies | Virtual permit clock, dynamic grant handling, no minimum rate floor. |
| First-match documentation contradicts runtime; partial debit on composite rejection | Independent explicit scopes and atomic all-budget admission; legacy tuples documented. |
| Raw load-derived global share is attack-amplifiable | Demand-independent per-JVM hard ceiling, scaled burst, expiring trusted grants; QPS telemetry only. |
| Key encoding depends on input order, delimiter and namespace collisions | Canonical length-prefixed HMAC, domain-separated dimensions, random default secret. |
| Unsafe YAML/invalid config; duplicate IDs | Safe constructor, strict structure, finite numeric validation, bounded context expansion. |
| DNS on request IP, no IPv6; wildcard suffix ignored | Numeric-only CIDR handling, canonical IPv4/IPv6, complete segment glob semantics. |
| Retry-After floors subsecond durations; adapter retry query can charge another permit | HTTP rounding up; preferred single outcome and compositional adapter. |
| Cache immortal frequency, capacity-one overflow; mutable unordered heavy hitters | Frequency aging, bounded capacity, saturated counters, sorted copied snapshots. |
| Incorrect benchmark clock and mismatched verification populations | Monotonic real clock; measured goodput counts; invalid cumulative-vs-window error no longer reported. |
| Case-sensitive source paths conflict | Unified Tier-A package directory. |
| Duplicate Gradle project block | Removed duplicate. |

## Evidence and acceptance gates

- Local compile: Java 21 compiler module with source/target 17 for core/API/adapter and
  adapter example. SnakeYAML was unavailable; compile-only API stubs were used and
  no YAML parsing was exercised locally.
- Dependency-free admission harness: 13 scenarios, including 12,000 concurrent attempts
  against 17 tokens, 100,000 randomized reference-envelope requests, deliberate single-cell
  collisions, hot promotion/eviction, clock wrap, atomic binding rollback, invalid lease
  replay/ceiling/expiry, three regional allocations under skewed offered traffic, and 10,000 fractional-clock refills.
- Dependency-free policy harness: six assertions against the actual map-to-policy
  compiler, including independent budgets, missing identities, IPv6 and route globs.
- JUnit regression suite includes YAML-defined independent scopes, malicious/malformed
  config, rotating callers and policy compositions.
- Gradle wrapper distribution fetch failed (network unreachable). Full Gradle/JUnit,
  Checkstyle, JaCoCo and JMH have not been run locally. CI must pass before merging.
  Benchmark report from the previous implementation is not comparable.

## Synthetic high-cardinality experiment

Three runs per width, 1,000,000 distinct keys at 60 microsecond logical-time spacing
(1M/minute), one local policy at 1/s with burst 1, depth 4, default hot cache. A reference
exact bucket allows every new identity. No warmup/steady-state JMH claim; this evaluates
conservative rejection under one synthetic traffic distribution.

| Width | Denials across three runs | Denial rate |
| --- | --- | --- |
| 65,536 | 2,467–2,602 | 0.2467–0.2602% |
| 131,072 | 203–222 | 0.0203–0.0222% |
| 262,144 | 14–20 | 0.0014–0.0020% |

The experiment caught a floating-point cancellation bug near an empty bucket; the debt
comparison now subtracts the clock before comparing with burst tolerance. Wider sketches
substantially reduce false denies on this trace, at increased per-policy memory;
results do not establish adversarial worst-case bounds, fairness, or p99 latency.

## Second-stage closure

- Static weighted allocation plan; no network, allocator, persistence or periodic renewal.
  Empty-start mode trades initial burst availability for restart-safe conservation under
  fixed unique membership. Expiring lease mode remains optional.
- Independent class partitions reserve rate and burst without raw-demand-based lending.
  Unknown identities fall into an explicitly configured class; trusted classification
  and an isolated policy ledger are required.
- Request-local HMAC reuse from an initialized service-bound prototype (provider
  fallback, no retained thread-local secrets), allocation-light numeric IPv4 parsing,
  deduplicated sorted transaction targets, striped locks,
  lock-free per-attempt telemetry between rollovers, and concurrent composition tests.
- JMH admission smoke added to Java 21 CI, covering hot, unique and composite
  paths (including the API facade and HMAC) with GC, throughput/goodput and sampled
  latency JSON results.

### Regional fixed-load isolation (local logical-clock experiment)

A 50/30/20 static member allocation, 80/20 verified/anonymous split and empty
startup, 60 simulated seconds. The attacked member receives 1M anonymous requests
against one aggregate route budget; the other members receive normal anonymous
traffic. Verified demand is 50% of each member's configured verified share and
uses distinct account keys in an independent policy. No allocator, network,
storage, or periodic membership updates participate.

| Member | Anonymous admitted/offered | Verified admitted/offered |
| --- | ---: | ---: |
| Attacked (50%) | 6,000 / 1,000,000 | 11,961 / 12,000 (99.675%) |
| Member B (30%) | 1,800 / 1,800 | 7,161 / 7,200 (99.458%) |
| Member C (20%) | 1,200 / 1,200 | 4,760 / 4,800 (99.167%) |

These are one local run, not a real distributed load test. A threshold of 98%
verified goodput including empty-start warmup is asserted in the regression
suite. Salts are random, so exact goodput can vary slightly. Class membership
is predetermined; the experiment does not evaluate attacker classification.
The shared first-observation empty-start epoch avoids penalizing each newly
touched stripe separately without permitting a fresh restart burst.

## Remaining production gates

1. Verify full CI including Java 17 and 21, coverage and Checkstyle. Run JMH and a fixed
   offered-rate workload on representative hardware. Test 1M unique keys/min, skewed
   key and multi-tenant mixes; measure false positives, memory and tail latency, plus
   correctness under concurrent promotion and rebase. Publish raw data.
2. Validate non-overlapping stable member deployment and conservative restart mode.
   Only deployments requiring dynamic grants need an authenticated allocator and
   epoch fencing; this library deliberately does not ship a control-plane service.
3. Validate representative tenant/class fairness and trusted classification. The
   reservation mechanism isolates capacity, not identity authenticity or fairness within
   an exhausted class; a competing shared cap can still starve work.
4. Profile HMAC/predicate evaluation and shared telemetry; consider per-thread samples,
   a compact IP trie and precomputed matcher paths if results justify them.
5. Validate allocation and collision sensitivity; tiny sketches intentionally result
   in conservative rejections. No new academic novelty or latency claim without evidence.

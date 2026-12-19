# Benchmarks: design goals and measured evidence

Ratebraid aims to bound high-cardinality state, enforce composed quotas without
unsafe admissions, preserve legitimate goodput where trusted isolation is
possible, and reduce admission overhead. This page presents measured evidence
for the **1.0.0** release, including adverse results and limits. It is not a
network or production load-test report. See the [follow-up performance investigation](PERFORMANCE_INVESTIGATION.md)
for longer contention measurements and tuning sweeps.

| Goal | Evidence | Result in these workloads |
| --- | --- | --- |
| Bounded state | [Cardinality](#bounded-high-cardinality-state) | 1M distinct keys with fixed sketch dimensions; increasing width reduced conservative denials. |
| Safe, composable enforcement | [Reference fidelity](#enforce-budgets-across-traffic-shapes) | Zero unsafe admissions observed; worst class fidelity 99.68%. |
| Coordination-free isolation | [Regional entitlement and lanes](#protect-goodput-under-floods) | Verified admissions remained unchanged under a synthetic anonymous flood. |
| Low overhead | [Allocation and contention](#reduce-admission-overhead) | Lower mean cost in four matched cases; one measured p99.9 regression. |
| Local scalability | [Adaptive escrow](#reduce-local-contention-without-stranding-capacity) | Adaptive ownership recovered capacity under worker skew; reclaim has a cost. |

## Bounded high-cardinality state

![Conservative denials per million distinct keys decrease as sketch width and primitive-array memory increase; three trials per width.](assets/benchmarks/cardinality.svg)

One million distinct synthetic keys over 60 logical seconds, each with a 1/s
rate and burst 1. Depth 4, exact-cache capacity 65,536. Each width was tested
in three independent JVMs using the published `ratebraid-core:1.0.0` JAR.

| Width | Primitive arrays per active generic policy | Conservative denials / 1M |
| ---: | ---: | ---: |
| 65,536 | 6 MiB | 2,518–2,594 |
| 131,072 | 12 MiB | 190–221 |
| 262,144 | 24 MiB | 7–15 |

Memory is calculated as depth × width × 24 bytes (debt, observation and epoch
arrays), **not measured resident heap**. It excludes hot-cache metadata, objects,
locks and JVM overhead. Distinct keys are logical events, not one million
requests/s. Collision frequency varies with key distribution and random salts.
See [tuning examples](TUNING_GUIDE.md#example-1-size-a-high-cardinality-policy).

## Enforce budgets across traffic shapes

![Worst class and overall exact-oracle reference fidelity by synthetic traffic shape, with the 99% regression gate marked.](assets/benchmarks/reference-fidelity.svg)

The replay covers 12 scenarios, 72 scenario/path/seed combinations across bound,
compiled and adaptive paths. A separate exact shadow checks each actual admission,
and an exact oracle independently admits all work allowed by the configured
budgets. There were **zero unsafe admissions observed** in these trials. The
minimum overall oracle fidelity was 99.74%, and minimum class fidelity was 99.68%.
The chart zooms the vertical percentage range to show small differences.

Fidelity compares actual aggregate admissions to the oracle, within each class
and overall; it does not guarantee the same individual requests get admitted.
For example, during spiky traffic, bound-path legitimate goodput was 72.41% of
legitimate work offered, but captured 99.997% of the oracle's legitimate
admissions in that replay. Policy saturation is distinct from implementation
loss. See [traffic replay methodology](TRAFFIC_SHAPES.md).

## Protect goodput under floods

![Verified legitimate admission percentages before and during distributed anonymous flood remain nearly 100% in all three members, while anonymous legitimate admission is severely reduced.](assets/benchmarks/regional-isolation.svg)

Three independent JVM-model instances with static entitlements 50:30:20 (no
runtime allocator) share 1,000 permits/s and burst 200: verified 800/s and burst
160, anonymous 200/s and burst 40. The sustained distributed flood adds 2.4M
synthetic events over 60 logical seconds, across 65,536 source/account identities,
with offered attack load split 80:15:5. Three bound-path seeds, depth 4, width
65,536, hot capacity 4,096. Verified legitimate goodput remained about
99.85%, 99.73% and 99.58% for the three members, respectively, before and during
the flood. The anonymous class itself was saturated, admitting only 0.30%, 1.05%
and 2.43% of legitimate offered work. Static allocation does not infer attackers
or give unused capacity to hot regions.

![Legitimate admitted share of all offered legitimate requests with shared, reserved, excess and leaking eligibility lanes.](assets/benchmarks/lane-goodput.svg)

A separate three-seed replay with 40,000 extra synthetic anonymous events/s
compares a shared budget to explicitly reserved and shared/excess lanes. The
synthetic stable eligibility signal covers 95% of legitimate work. Total
legitimate goodput was 0.84% shared, 94.32% reserved and 94.33% shared/excess;
with 0.1% or 0.5% of abusive events leaking into eligibility it fell to 81.60%
or 51.24%. Open-lane legitimate traffic still competes with abuse. In the
indistinguishable control, shared/excess admitted 99.76% of abuse and 99.80% of
legitimate work: rate limiting is not classification. These are in-process
replays, not a claim to absorb a network DDoS or guarantee downstream success.
See [admission lanes](ANONYMOUS_GOODPUT.md).

## Reduce admission overhead

![Matched single-thread average admission cost in nanoseconds and allocation bytes per operation for the archived baseline and release.](assets/benchmarks/admission-cost.svg)

Matched single-thread JMH cases on the same runner (archived hardened baseline
versus release): hot-key mean 113.83 → 46.38 ns/op; unique-key 242.17 → 142.69;
composite 423.93 → 207.81; facade 1,780.33 → 693.83. Normalized allocation fell
from 40 to approximately 0 B/op on hot keys, 64 to approximately 0 on unique keys,
504 to 144 on composite, and 3,488 to 368 on facade. Approximately zero means
small nonzero measured allocation, not proof of allocation-free execution.

![Matched four-thread p99 and p99.9 sample-time latency in microseconds for hot, unique and composite paths.](assets/benchmarks/contention-tail.svg)

The four-thread sample-time cases show improved p99 for all three paths;
composite p99.9 fell from 187.03 to 31.97 µs. Unique-key p99.9 **increased** from
24.10 to 34.33 µs. These short JMH smoke measurements use one fork each, not a
statistical cross-machine performance study. All selected cases had zero denied
JMH events and ample configured budget; they measure successful operation cost,
not saturation, network latency or end-to-end SLOs. See
[allocation-aware admission](ALLOCATION_AWARE_ADMISSION.md) and
[contended admission](CONTENDED_ADMISSION.md).

## Reduce local contention without stranding capacity

![Offered legitimate goodput across balanced, skewed, migrating, spiky, flood and indistinguishable workloads for shared, fixed-worker and adaptive-worker modes.](assets/benchmarks/escrow-goodput.svg)

Four-worker replay with three seeds, 20 logical seconds, a root budget of 400/s
(burst 80), protected 300/s (burst 60) and open 100/s (burst 20). Nonbalanced
traffic directs 95% of events to a hot worker; the migrating workload moves the
hot worker every 2.5 seconds. Compared with fixed workers, adaptive goodput rose
from 43.70% to 99.95% under skew, 46.19% to 99.95% under migrating skew, and 39.30%
to 99.07% under spikes. Under open flood it rose from 33.10% to 80.25% but did not
eliminate contention for open-lane quota. The adaptation moves existing capacity;
it cannot manufacture permits or classify traffic.

![Four-thread JMH throughput and p99 latency for two aggregate budgets on a shared pinned path versus integrated adaptive escrow.](assets/benchmarks/escrow-performance.svg)

In one matched two-aggregate, four-thread JMH case, throughput was 4.70 versus
20.60 million operations/s and p99 was 3.36 versus 0.23 µs (no denied events in
either). The distinct forced-reclaim, small-burst case measured 42.69 µs p99 and
3.38 million attempts/s. That case is not a matched speedup comparison; it shows
why reclaim and burst shape must be tested. Escrow is an **experimental opt-in**,
not a universal tail-latency guarantee. See [escrow design](LOCAL_PERMIT_ESCROW.md).

## Data, provenance and reproduction

All charts are generated from checked-in CSVs, not illustrative or extrapolated
values. The CI snapshot is from the successful
[release-source Java 17/21 run](https://github.com/amrith92/ratebraid/actions/runs/50460504934)
on 19 December 2026 at [`434c972`](https://github.com/amrith92/ratebraid/tree/434c97266916e8d4b754346faef101dcaa8579fb).
Java 21 ran the full replay and JMH smoke. The provenance file records artifact
IDs and SHA-256 digests, JMH summary methodology, and the fresh cardinality run.

- [Traffic shapes CSV](assets/benchmarks/data/traffic-shapes.csv)
- [Admission lanes CSV](assets/benchmarks/data/admission-lanes.csv)
- [Escrow replay CSV](assets/benchmarks/data/escrow-replay.csv)
- [JMH summary CSV](assets/benchmarks/data/jmh-summary.csv)
- [Cardinality CSV](assets/benchmarks/data/cardinality.csv)
- [Evidence provenance](assets/benchmarks/data/provenance.json)

From the repository root, install the chart dependencies and regenerate SVGs:

```sh
python3 -m pip install -r benchmarks/analysis/requirements.txt
python3 scripts/render_benchmark_charts.py
```

Use Matplotlib 3.10.8 for the published rendering; font and version changes may
alter output geometry. For running the original performance suite, see the
[benchmark reproduction README](https://github.com/amrith92/ratebraid/blob/main/benchmarks/README.md).
Compare on the same machine, JDK, offered workload, policy, contention level,
measurement mode and budget configuration. Preserve regression cases and do
not interpret a single measurement as a confidence interval or production SLA.

# Admission performance investigation

This follow-up isolates the adverse observations in the [release benchmark
snapshot](BENCHMARKS.md). Measurements were made on a separate shared execution
host on 19 December 2026 with JDK 21.0.13.1, JMH 1.37, a 512 MiB fixed heap,
and nine processors reported to the JVM. The historical contention baseline is
the exact archived [primitive-admission commit](https://github.com/amrith92/ratebraid/tree/01d5612ab08b649abbd8896ad307b5ddd6407e1a);
all 39 compiled Java source blobs matched that commit. The release paths use
the unchanged source in `2d4e90ba62134a1c4eeffab3ab2a6a04cb90528a` (the docs-only
merge into `7e43d6e4d5d4ffd33ceada5a490bfc316f0fe928` did not change runtime code).
Compilation used the JDK 21 compiler targeting Java 17 bytecode; this is not
Java 17 runtime validation.

These numbers are diagnostic, not production latency SLOs or statistically
conclusive hardware comparisons. The original one-fork CI snapshot is retained.
Do not compare absolute nanoseconds across these execution hosts.

## P1: Repeat the exact contention workloads

The longer repeat uses four threads, three independent JVM forks, two 2-second
warmup iterations and three 2-second measurement iterations per fork.

| Operation and percentile | Archived primitive baseline | Release | Change |
| --- | ---: | ---: | ---: |
| Composite p50 | 761 ns | 1,242 ns | +63.2% |
| Composite p99 | 114.43 µs | 24.54 µs | −78.6% |
| Composite p99.9 | 279.04 µs | 192.00 µs | −31.2% |
| Unique-key mean | 799.83 ns | 918.48 ns | +14.8% |
| Unique-key p99 | 12.51 µs | 12.34 µs | −1.4% |
| Unique-key p99.9 | 73.22 µs | 67.84 µs | −7.3% |

Composite median increased in every fork (baseline 701–801 ns, release
1,182–1,292 ns), and p99 improved in every fork. Unique-key p99.9 degradation
did **not** reproduce: baseline fork percentiles 70.02–78.08 µs; release
58.43–79.49 µs. The unique-key mean increase is sensitive to one fork (mean of
its sampled histogram 1,146.5 ns, versus approximately 799–802 ns for the other
release forks); the maximum observed sample was 82.84 ms. No denied events
were observed in either workload. These data do not establish the cause of
the unique-key mean increase; a dedicated host and lock/JFR/GC evidence are
needed before modifying the keyed enforcement path.

### Composite lock-wait control

The core builder now exposes `withCompositeWaitSpins(int)` (0–1024, default
256, zero skips spin waiting). It is independent of `withPinnedWaitSpins`.
Single-CPU JVMs still skip spinning. All settings keep the same ordered
blocking fallback, retry semantics and transactional quota checks.

Matched four-thread composite sweep, two forks, two 1-second warmup and three
2-second measurement iterations:

| Composite spins | p50 (ns) | p99 (µs) | p99.9 (µs) |
| ---: | ---: | ---: | ---: |
| 0 | 431 | 83.58 | 216.83 |
| 32 | 642 | 61.50 | 170.50 |
| 64 | 862 | 58.82 | 167.68 |
| 256 | 1,262 | 14.56 | 146.09 |

![Composite median and tail by lock spin setting](assets/benchmarks/priority-investigation/composite-spins.svg)

32 spins halved the median versus 256 spins in this sweep, but p99 was more
than four times higher. All cases had zero denied events. Preserve the
256-spin default: no setting demonstrated a Pareto improvement. Operators
can choose a lower value after measuring deployment-specific median, tail,
CPU and goodput. The concurrent mixed-admission harness now tests 0, 32, 64,
256 and 1024, including duplicate keys, mixed direct and composite checks,
and ensuring that denied compositions do not partially debit.

## P2: Escrow threshold and small bursts

Matched two-aggregate, four-thread sample-time sweep (two forks, one 1-second
warmup and two 1-second measurement iterations). All paths use equal configured
rate, burst and conservative startup; escrow-enabled modes use the limiter
clock, while standalone scalar accepts supplied monotonic call time. Therefore
this is a configuration-level comparison, not only a lock implementation
comparison. Event counters distinguish attempts from admits.

| Burst | Mode | p99 (µs) | Admitted / attempted events |
| ---: | --- | ---: | ---: |
| 1 | Scalar | 24.54 | 71.05% |
| 1 | Guarded escrow (scalar fallback) | 26.08 | 100% |
| 1 | Forced escrow | 85.89 | 100% |
| 32 | Scalar | 16.02 | 100% |
| 32 | Guarded escrow | 0.95 | 100% |
| 32 | Forced escrow | 0.89 | 100% |

At burst 1 the forced path's tail is costly, even with no denied events.
At burst 32, the default eight-per-worker threshold permits actual escrow
and improves tails in this workload. Preserve the default threshold rather
than forcing escrow on tiny bursts. The differing clock behavior on tiny
bursts can change conservative denials; do not interpret admission percentages
as evidence of increased quota. The exact escrow harness checks the envelope.

## P2: Sketch sizing at fixed primitive-array memory

The mixed-churn logical replay has 900,000 unique keys and 100,000 attempts
across 128 repeated hot identities over 60 logical seconds, rate 1/s and burst
1 per key. Each configuration runs in three independent JVMs with the same
three deterministic workload seeds; cache/sketch salts remain JVM-local.
A shadow following actual admitted history checks each hot-key admission;
every distinct key has an exact available permit. No unsafe admissions were
observed in the 18 runs.

| Depth | Width | Hot capacity | Primitive arrays | Distinct conservative denials / 900k | Hot conservative denials / 100k |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 2 | 131,072 | 65,536 | 6 MiB | 10,548–10,690 | 0–6 |
| 4 | 65,536 | 65,536 | 6 MiB | 1,624–1,668 | 0 |
| 8 | 32,768 | 65,536 | 6 MiB | 328–368 | 0 |
| 4 | 131,072 | 65,536 | 12 MiB | 114–121 | 0 |
| 4 | 262,144 | 65,536 | 24 MiB | 5–10 | 0 |
| 4 | 65,536 | 4,096 | 6 MiB | 1,618–1,657 | 0 |

![False denials for three depth/width pairs at the same primitive-array memory](assets/benchmarks/priority-investigation/same-memory.svg)

The eight-row, narrower sketch substantially reduced conservative denials
at the same estimated primitive-array memory. It performs more hashes and
cell updates; trade-off measurements below use generic keyed admission,
one thread, two forks, two 1-second warmup and three 1-second measurement
iterations, with zero denied events:

| Depth | Generic hot mean (ns/op) | Unique-key mean (ns/op) |
| ---: | ---: | ---: |
| 2 | 68.93 | 180.35 |
| 4 | 76.94 | 231.65 |
| 8 | 92.97 | 337.55 |

Depth 8 reduced distinct conservative denials by roughly 79% versus depth 4
at the same array memory, but increased hot mean cost by 21% and unique-key
mean cost by 46%. Choose depth against both the error budget and CPU budget;
keep the existing default. Estimated memory excludes the exact cache and runtime overhead.
The small cache did not worsen these results, but the trace contains only
128 repeated hot identities and cannot support a universal cache-size claim.

## P3: Eligibility signal leakage

In the exact-shadow sustained anonymous-flood replay, use the same offered
trace, member entitlements and reserved/excess configuration for all seven
thresholds. Three seeds per value, 2.4 million extra events per seed over
60 logical seconds. Each replay verifies actual admissions against exact
mandatory and chosen lane buckets and checks per-member and aggregate quota.
Configured percentages vary slightly from realized abuse eligibility because
the signal is stable per synthetic identity, not independent per event.

| Configured abuse leakage | Measured eligible abuse | Legitimate offered work admitted |
| ---: | ---: | ---: |
| 0% | 0% | 94.33% |
| 0.025% | 0.0240% | 92.13% |
| 0.05% | 0.0495% | 87.82% |
| 0.1% | 0.0974% | 81.60% |
| 0.25% | 0.2218% | 67.56% |
| 0.5% | 0.4784% | 51.24% |
| 1% | 0.9828% | 36.34% |

![Legitimate goodput versus abuse eligibility leakage](assets/benchmarks/priority-investigation/leakage.svg)

For an illustrative 90% legitimate-goodput objective, this specific workload
crossed below the objective between 0.025% and 0.05% configured leakage.
That is not a universal classifier requirement. The signal/attack mixture,
reserve sizes and legitimate offered rate determine the threshold; the
limiter has no basis for inferring intent from indistinguishable inputs.
Retain trusted classification and treat measured real-world confusion rates
as deployment inputs.

## Reproduction and evidence

Run `benchmarks/run-priority-regressions.sh /path/to/results` on an idle
host from a clean checkout with both archived baseline references available.
The opt-in **Admission latency and tuning investigation** GitHub Actions
workflow runs a longer same-runner reproduction and uploads raw JMH JSON,
logs, revision metadata and exact-shadow sizing/leakage data. Its iterations
are intentionally longer than the initial local measurements. It is
separate from correctness CI or release publication.

- [JMH aggregates](assets/benchmarks/data/priority-investigation/jmh-summary.csv)
- [Per-fork histogram summary](assets/benchmarks/data/priority-investigation/jmh-forks.csv)
- [Local raw JMH archive checksums](assets/benchmarks/data/priority-investigation/raw-jmh-sha256.json)
- [Cardinality tuning data](assets/benchmarks/data/priority-investigation/cardinality-tuning.csv)
- [Leakage sweep data](assets/benchmarks/data/priority-investigation/leakage-sweep.csv)
- [Local invariant harness log](assets/benchmarks/data/priority-investigation/safety-harnesses.log)

Regenerate the charts with `python3 scripts/render_priority_charts.py`.
The local raw histograms are summarized in the repository; the workflow
produces full raw remeasurement artifacts. Use
`python3 scripts/summarize_priority_benchmarks.py INPUT OUTPUT` on the local
five-result snapshot to regenerate its aggregate and per-fork summaries.
Sample histogram quantiles use nearest rank per fork, which may differ from
JMH's pooled interpolation. Event counters are event scores rather than
throughput; compute goodput fraction from admissible/total events, and use
throughput mode separately for operations/s.

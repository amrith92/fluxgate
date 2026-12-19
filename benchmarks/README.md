# Ratebraid benchmarks

The JMH module measures local admission paths. Treat throughput as attempted
operations unless the associated admission counters show successful work.
Use matching workloads, JVM settings, CPU allocation and forks when comparing
implementations. Hosted CI smoke runs check for regressions, not production SLOs.

## Build and select workloads

From a pinned checkout with a full JDK:

```bash
./gradlew :benchmarks:clean :benchmarks:jmhJar
JMH_JAR=$(find benchmarks/build/libs -name '*-jmh.jar' -print -quit)
java -jar "$JMH_JAR" -l
```

| Benchmark | Scope |
| --- | --- |
| `AdmissionPathBenchmark` | Hot-key, unique-key, facade, bound, composite, scoped and lane admission. |
| `EscrowAdmissionBenchmark` | Shared, fixed and adaptive worker-local credits, integrated mixed transactions and forced reclaim. |
| `RatebraidLimiterBenchmark.hot`, `.cold` | Seeded hot/cold grouped workloads, optional promotion verification. |
| `TinyLfuCacheBenchmark` | Standalone cache microbenchmarks; not the limiter's admission cost. |

### Throughput and allocation

```bash
mkdir -p benchmarks/results
java -jar "$JMH_JAR" '.*AdmissionPathBenchmark\.(boundHot|boundUnique|boundComposite)$' \
  -bm thrpt -tu s -f 3 -wi 5 -i 5 -w 5s -r 5s -t 4 -prof gc \
  -rf json -rff benchmarks/results/admission-throughput.json
```

### Latency under contention

```bash
java -jar "$JMH_JAR" '.*AdmissionPathBenchmark\.(boundHot|boundUnique|boundComposite)$' \
  -bm sample -tu ns -f 3 -wi 5 -i 5 -w 5s -r 5s -t 4 -prof gc \
  -rf json -rff benchmarks/results/admission-latency.json
```

Repeat with realistic thread counts, key churn and quota settings. Use the
sample-mode percentiles reported by JMH, not percentiles of raw per-iteration
throughput scores. Inspect admitted and denied operations, allocation/op, GC
and memory. The deliberately disabled path is a denial benchmark, not a goodput
baseline. Compare fixed partitions and shared/escrow paths only with their
capacity semantics in mind.

## Seeded verification

The grouped hot/cold workloads expose `sketchDepth` (4), `sketchBuckets` (512),
`shardCapacity` (128), `hotFraction` (0.01), `keySpace` (10000), `seed` (123456)
and `verify` (false) parameters. Verification adds exact-count tracking overhead;
do not compare its timing with uninstrumented admission.

```bash
java -jar "$JMH_JAR" '.*RatebraidLimiterBenchmark\.(hot|cold)$' \
  -bm sample -tu ns -f 1 -wi 3 -i 3 -t 2 \
  -p verify=true -p seed=123456 -p keySpace=20000 -p hotFraction=0.01
```

The legacy log field `promotionPrecision` measures recall@K, not precision.
`meanTierBRelativeError` is unavailable in current verification runs; cumulative
attempts cannot be compared with accepted observations in a rotating window.
Use the invariant harness and a matched-window reference workload for accuracy.
The existing `run-verify.sh` driver and analysis tools retain support for pinned
historical comparison artifacts; keep those results separate from current evidence.

## Deterministic correctness and replay

```bash
./gradlew :core:test :core:trafficShapeExperiment :core:admissionLaneExperiment :core:localEscrowExperiment
```

See [traffic-shape experiments](../docs/TRAFFIC_SHAPES.md),
[contended admission](../docs/CONTENDED_ADMISSION.md) and
[local permit escrow](../docs/LOCAL_PERMIT_ESCROW.md) for workload definitions and
acceptance gates. Replay uses logical workloads and does not measure end-to-end
downstream success.

For CPU instruction hotspots, use the [optional Instructive integration](../docs/PROFILING.md).

## Priority regression investigation

Run `benchmarks/run-priority-regressions.sh /path/to/results` from the repository root for the opt-in longer same-runner contention comparison and parameter sweeps. The manual GitHub Actions workflow also runs the exact-shadow sizing and leakage sweeps. See [measured results and limitations](../docs/PERFORMANCE_INVESTIGATION.md).

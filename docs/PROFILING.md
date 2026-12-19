# Optional instruction-level profiling

[Instructive](https://github.com/richardstartin/instructive) samples CPU execution at
individual instructions in JIT-compiled JVM methods. It complements JMH, JFR and
async-profiler when investigating an identified CPU hotspot. It is **not a runtime
dependency** of Ratebraid or a dependency of ordinary builds. The optional integration
in the benchmarks module writes one recording per JMH measurement iteration; warmup
iterations are not sampled.

## Compatible environment and pinned tool

The integration targets upstream revision
[`95442062c7c30353c77892ab203bae14c9672947`](https://github.com/richardstartin/instructive/tree/95442062c7c30353c77892ab203bae14c9672947).
Upstream documents Linux x86-64 and AArch64 (glibc and musl) on HotSpot JDK 17, 21
and 25, and macOS 11+ on x86-64 and AArch64 with **JDK 25** (earlier macOS JDKs
do not export the required VMStructs). The profiling smoke workflow exercises
Linux on JDK 21. Windows and other JVMs are not supported by this integration.
Build upstream using a full JDK, C++17 compiler, Gradle wrapper and Python 3, or
use a trusted, compatible Instructive CLI distribution containing `lib/agent.jar`.
Prefer the pinned source revision; the reflective integration uses its verified
`Sampler` and `Recorder.create(Path)` interfaces. Do not add it to a production
process by default: the native agent uses CPU timers and SIGPROF, and profiling
overhead depends on environment.

```bash
# From a Ratebraid checkout; use a JDK appropriate to your platform.
git clone https://github.com/richardstartin/instructive.git /tmp/instructive-src
git -C /tmp/instructive-src checkout --detach 95442062c7c30353c77892ab203bae14c9672947
(cd /tmp/instructive-src && ./gradlew :cli:dist)

# Produces a fresh, unique results directory. Do not reuse it.
bash benchmarks/run-instructive.sh \
  /tmp/instructive-src/cli/build/instructive \
  benchmarks/results/instructive-1
```

This command first runs JMH without the agent, then forks the same selected
benchmarks with the native Java agent and measurement-only profiler. The JMH profiler
has no dependency on the agent at compile time: it loads the upstream classes only
when profiling a measurement in a fork. It verifies VMStructs and compiled-method
tracking, resets the CPU counters per window, stops sampling before capturing,
and closes each recording before analysis. The CLI comes from the same distribution
as the agent. For the direct JMH options, after `./gradlew :benchmarks:clean :benchmarks:jmhJar`:

```bash
JMH_JAR=$(find benchmarks/build/libs -name '*-jmh.jar' -print -quit)
java -jar "$JMH_JAR" \
  '.*EscrowAdmissionBenchmark.integratedMixed$' \
  -f 1 -t 4 -wi 3 -w 5s -i 2 -r 5s -bm thrpt -tu s -foe true \
  -jvmArgsAppend '-javaagent:/tmp/instructive-src/cli/build/instructive/lib/agent.jar --enable-native-access=ALL-UNNAMED' \
  -prof 'io.ratebraid.benchmarks.InstructiveProfiler:/tmp/instructive-recordings'
```

The wrapper is recommended: it matches the uninstrumented and profiled JMH cases,
uses a fresh output directory, checks the expected number of recordings and saves
both raw data and decoded reports. Use a prebuilt JMH jar by setting an absolute
`JMH_JAR` path. The wrapper defaults to 4 threads and 1 fork, three 5-second
warmup iterations, and two 5-second measurement iterations. Positive integer
environment overrides are `THREADS`, `FORKS`, `WARMUP_ITERATIONS`, `WARMUP_SECONDS`,
`MEASUREMENT_ITERATIONS`, and `MEASUREMENT_SECONDS`. Set `JAVA_HOME` to select the
same JDK for JMH and CLI analysis.

## Workloads

The default JMH filter selects five existing benchmarks; no synthetic replacement
of the admission paths is introduced:

| EscrowAdmissionBenchmark method | Question |
| --- | --- |
| `pinned` | Conventional shared aggregate composition; are atomics/fences or branches prominent? |
| `adaptive` | Worker-local adaptive escrow; are refill/ownership calculations expensive? |
| `integrated` | Escrow-backed aggregate composition through the core engine; how much of the transaction is inlined? |
| `integratedMixed` | Aggregate plus keyed budget; where are sketch, hash and locking costs? |
| `forcedReclaim` | Tiny burst driving reclaim under concurrency; which slow-path instructions are sampled? |

A custom regex is optional. For example:

```bash
THREADS=1 FORKS=2 WARMUP_SECONDS=10 MEASUREMENT_SECONDS=10 \
  bash benchmarks/run-instructive.sh \
  /tmp/instructive-src/cli/build/instructive benchmarks/results/instructive-hot \
  '.*AdmissionPathBenchmark\.(boundHot|boundUnique|boundComposite|boundDenied)$'
```

Read the JMH auxiliary admission counters alongside operations/sec: attempted
operations are not guaranteed to be admitted. The forced-reclaim benchmark is
intentionally a different capacity regime; do not rank it against plentiful
capacity cases without accounting for the different outcome mix.

## Evidence and interpretation

Every results directory contains:

- `environment.txt`: checkout revision, dirty status, chosen benchmark options,
  OS/CPU/JDK details and SHA-256 identifiers for the JMH JAR, agent and CLI.
- `reference.json`/`reference.log`: uninstrumented JMH run.
- `profiled.json`/`profiled.log`: same JMH cases with the agent. Inspect
  admission outcome counters; profiling changes the workload's timing and may
  change its admission mix.
- `recordings/*.rec`: separate raw instruction profiles, distinguished by
  benchmark, fork process ID, iteration and a unique ID.
- `recordings/*.hotspots.txt`: ranked methods and analysis-rule findings.
- `recordings/*.profile.txt`: instruction listing for the top compiled method.

Inspect the hotspot report for the methods and compilation tiers before selecting
an instruction listing. Since C2 inlines heavily, the benchmark's generated
JMH harness method can contain the gate's instructions. To explore other methods:

```bash
CLI=/tmp/instructive-src/cli/build/instructive/bin/instructive
REC=/absolute/path/to/recording.rec
"$CLI" hotspots "$REC" --top 30
"$CLI" profile "$REC" 1 --bytes
"$CLI" profile "$REC" 1 --all
"$CLI" gantt "$REC" 1 -o /tmp/ratebraid-instructions.html
```

The CI smoke runs the scalar pinned and mixed integrated cases, verifies the
recording count and decodes each recording. It is separate from normal CI,
triggered by changes to these profiling files or manually through workflow
dispatch. It checks functionality, not timing; hosted runners are unsuitable for
nanosecond tail-latency claims. Use dedicated hardware for comparisons.

Useful investigations:

- Atomic updates, fences and cache-line sharing on the local fast path.
- Refill and hash/sketch dependency chains and pointer chasing.
- JIT elimination of admission scratch allocation; compiled matcher dispatch.
- Register spills and branch-heavy conditional paths during composition.

Instruction attribution and predicted instruction throughput are **not**
wall-clock latency or exact hardware event counts. Sampling can miss interpreted
work, blocked threads, unloaded methods, and native operations; a sample can
land after the actual costly instruction. Upstream per-PC counters can saturate
in long windows; keep windows short and inspect compiled-code coverage and
missing counts. Inferred IPC and rule findings are hypotheses, not optimization
proofs. The profiling run is deliberately not a latency benchmark or pass/fail
latency gate. Compare uninstrumented JMH throughput/sample-time results with
allocation data and JFR/async-profiler lock blocking and parking. Preserve
same-hardware controls across repeated runs, rerun independent budget safety
and goodput replays after any optimization, and avoid drawing conclusions from
one CI run. Profiles include machine code, method identifiers and environment
metadata; only export synthetic or appropriately approved recordings.

No measured improvement is claimed by this profiling integration.

# Optional instruction-level profiling

[Instructive](https://github.com/richardstartin/instructive) is an experimental
sampling profiler of compiled JVM instructions. It can complement JMH, JFR
and async-profiler when investigating an already-identified CPU hotspot. It
is not a runtime or build dependency of Ratebraid.

Start with ordinary benchmark throughput, sampled latency and allocation
profiles. Compare the same pinned build, JDK, heap and hardware across runs
with no agent attached. Use JFR/async-profiler for allocation, lock blocking,
parking and safepoints; CPU instruction sampling alone cannot account for
off-CPU time. Then use the upstream Instructive instructions for a compatible
OS/JDK, warm up to C2, capture separately on the scalar, local escrow,
integrated mixed and forced-reclaim workloads, and examine its hotspots
and per-instruction output. Upstream uses a native agent and a separate
recording-analysis tool; validate its platform support and overhead before
using it outside a controlled benchmark.

Useful questions:

- Is the local fast path dominated by atomic operations or memory fences?
- Are refill arithmetic and the hash/sketch loops limited by dependency chains?
- Did C2 eliminate admission scratch allocations and inline compiled matchers?
- Does composed admission show instruction-level branch or dispatch hotspots?

Do not infer a latency improvement from instruction count, samples, or predicted
instruction throughput. Re-run uninstrumented latency/throughput/allocation
measurements, independent budget-safety tests, and goodput replays. Archive
hardware/JDK, artifact SHA, agent version, configuration and raw evidence.
No Instructive profiling runs are claimed in this repository revision.

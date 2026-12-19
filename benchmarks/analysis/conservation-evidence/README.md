# Local evidence — 2026-12-19

The CSVs are unchanged outputs from the existing seeded replay entry points:
legacy and conservation traffic (35,337,600 events each), legacy and
conservation lanes (144,820,800 events each), and the eight-mode escrow replay
(3,640,632 events). `*-final.csv` is the conservation candidate after
closed-partition identity fencing. These are separate synthetic trials, not
production traffic or unique people.

The JMH summary is extracted from short local JMH 1.37 runs. Unit tests
and experiments were compiled with JDK 21's compiler using source/target 17
(the local JDK image lacks the release-17 symbol table). Runs used a Java 21
runtime, not a Java 17 runtime. The hosted CI workflow runs Gradle on Java 17
and 21; this is pending. Each timed benchmark used one fork, one 1-second
warmup, two 1-second measurement iterations and the GC profiler, with 512 MiB
initial/max heap. Four-thread sample-mode results include sampler/profiler
overhead; reported allocation is normalized measured allocation, not a proof
of zero heap allocations. One-thread results are JMH average-time results,
not request percentiles. The work was run on a shared VM, and results are not
suitable for SLA claims or statistical significance claims.

The local baseline comparison switches the legacy mode on in the same
candidate tree. `base-*` uses the untouched pre-refinement Java snapshot of
main (the Java files match the parent formal PR). Neither is a replacement
for long-run replicated benchmarks on a dedicated runner. The CI script
compares modes within the same checkout and uploads the full raw JMH JSON.

Two timing summaries are retained: `jmh-initial-summary.csv` is the initial
candidate run, before the final defensive batch-validation refactor;
`jmh-summary.csv` is the final candidate run. The untouched base is the
same run in both summaries. The wide variance between runs is itself an
adverse result: do not infer a reliable p99 improvement from either alone.

## Exchange follow-up

`escrow-exchange.csv` reruns all original shapes on the revised controller.
`migration-initial.csv` and `migration.csv` use identical held-out synthetic
traces with the old and new LocalPermitEscrow classes. To reproduce the
initial CSV, use the LocalEscrowExperiment driver from 60ba855 with the
LocalPermitEscrow source from commit 094491b7b2936fc18a2b66ee888b154bde3a83a6.
The old driver output with this substitution matched `escrow.csv` byte
for byte. Run `python3 benchmarks/analysis/check_migration.py
benchmarks/analysis/conservation-evidence/migration.csv` from the repository
root to reproduce the paired summary. Each row represents a single 20 s
trace. No extra traffic is introduced by migration.

## Synchronization measurements

The updated `migration.csv` adds audit columns to the historical standalone
matrix. `migration-integrated.csv` exercises the production batch API with
the same input and the default small-burst fallback. Keep both files together
when running the checker. The count-only comparison is standalone only.
See [the definitions and proof scope](../../../docs/SYNCHRONIZATION.md).
The five fields from charges through observations track the conservation sample budget. They are zero
placeholders for adaptive-16 because its controller has different rules.
Older traffic, lane and JMH evidence above predates exact fractional anchors.

The expanded matrices retain every prior row and add coalesced adaptive-16.
The checker also requires `replay.csv`, the nine-mode six-shape suite.
The sample-budget fields are placeholders for both adaptive variants.
The earlier `escrow.csv` remains a historical eight-mode snapshot.
The longer [investigation](../../../docs/CONSERVATION_REFINEMENT.md#tail-latency-after-parent-elimination)
uses a separate compiled benchmark that isolates the single-child lock policy.

The gated comparison adds a tenth mode to `replay.csv` and a fourth mode
to both migration matrices. `lock_calls` includes the coordinator in gated
rows. A slot observation is separate from acquiring an exclusive lock.
The held-out matrix runs with `-PescrowHoldout` and its checker takes
`--holdout` after the migration CSV path. See the
[gated comparison](../../../docs/SYNCHRONIZATION.md#one-coordinator-for-adaptive-16).

The incremental comparison adds an eleventh replay mode and a fifth
migration mode. The original 660 rows match every existing field.
The new worker_visits column counts coordinator activity checks for
incremental mode, including repeat visits. Zero for older modes means
the incremental protocol was disabled. For adaptive-16 the comparable
worker lock count during reclaim is workers × global_attempts. See
[the new comparison](../../../docs/SYNCHRONIZATION.md#incremental-reconciliation).

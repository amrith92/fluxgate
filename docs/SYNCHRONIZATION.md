# Escrow work under changing demand

## What can be guaranteed

One worker can need a global pass on **every request without any migration**.
Start empty with N workers and rate and burst both equal to 8N. Send one
request every 1/(8N) seconds to worker zero. Exactly one permit accrues
across the pool between requests. Every peer retains a positive rate.
The borrower always has less than one permit and every global commit leaves
zero surplus for future local use. The integrated Java test reproduces
1,000 successful global admissions and one ownership change for each of
2, 4 and 8 workers. A bound using only changes of hot worker would miss this.

Two useful bounds survive. One accounts for synchronization along any
eligible demand trace. The second limits ownership updates from the number
of committed charges alone. Both are proved in
[`Synchronization.lean`](https://github.com/amrith92/ratebraid/blob/research/conservation-java/formal/lean/Synchronization.lean).
They make no stationarity or independence assumption.

## Synchronization per trace

Let T count offers, A admissions, S successful global passes, U global
denials and N workers. In a single-driver mandatory composition each offer
takes one local lock. An unresolved shortage triggers at most one additional
pass taking N worker locks in the original controller. Cached and scalar-only denials finish locally.
Thus the number L of worker-lock acquisitions satisfies

```text
L = T + N (S + U) ≤ T + N (H + U) ≤ T (1 + N)
H = min(A, G + C, floor((W + F + D + P_end) / k))
```

This form starts empty with zero ghost balances. For a nonempty interval
subtract the initial potential from the numerator and add the initial
ghost discrepancy count to G + C. The proof holds for any integer k > 0.
The replay fixes k = 4 solely for analysis. No admission parameter changes.

**Refill bound.** Track a one-permit reference balance per worker and budget.
Advance it using the previous local rate and elapsed time between stored
settlements, flooring refill and clipping to the old cap. Clear it on local
charges, including ones served globally. G counts admissions where at least
one charged reference balance falls short before the debit. A second
reference follows the same rules and is also clipped to actual remaining
credit after each uncharged step. C counts such clips. A real local
shortage when the first reference is full requires a prior discrepancy.
Each clip creates at most one outstanding discrepancy and charging clears
it. Summing gives S ≤ G + C. The reference ignores incoming transfers.

**Batch bound.** For each cell take potential p = min(k, floor(stored permits)).
A charged cell with less than one stored permit is cold. Every successful
global pass has at least one cold cell because settling can only increase
credit before a charge. Let q denote the post-event potential.

| Term | Accumulation across worker × budget cells |
|---|---|
| W | One for each charged noncold cell where q falls below p |
| F | k − q for each charged cold cell |
| D | max(0, p − q) for each uncharged cell |
| P_end | Sum of final q across all cells |

A charged noncold cell loses at most one whole unit of potential. A cold
cell starts at zero and k = (k − q) + q. Summing those inequalities and
cancelling intermediate potentials gives kS ≤ W + F + D + P_end.
The terms account for bursty demand, short reclaims and credit moving
away from previous owners. They depend on realized balances and grants.
This is a trace certificate, not a forecast from QPS or rotation period.
The batch term is the useful one in this matrix.

## Ownership changes

For a conservation budget of burst B ≥ N, let J count committed charges,
X full-owner exchanges, R proportional resets and M outstanding samples.
Each charge increments the capped sample sum by at most one. Exchange
clears at least N prior samples before counting the current charge.
Proportional reset clears at least B including the current charge.
Starting at zero, induction gives

```text
N X + B R + M ≤ J
X + R ≤ floor(J / N)
```

An unchanged proportional reset counts toward R. The published rebalances
counter counts only allocation changes. For multiple budgets sum the first
inequality using each budget's own B. Scalar fallbacks generate no escrow
charges. The comparison controller uses different sampling rules.

## Migration evidence

Five seeds × three worker counts × four periods × two controllers × two
APIs gave 240 deterministic 20-second runs. Each row below combines 60
runs and uses the sum of the per-run bounds. Both controllers admitted
301,584 of 301,656 offers per API. All 1,206,624 prefixes passed the Java
premise and inequality checks. Global passes include denials.

| Path | Controller | S | U | Passes / bound | Worker locks / bound |
|---|---|---:|---:|---:|---:|
| Standalone | Adaptive-16 | 13,781 | 60 | 13,841 / 30,187 | 396,562 / 505,956 |
| Standalone | Exchange | 19,296 | 60 | 19,356 / 35,679 | 437,252 / 545,576 |
| Integrated | Adaptive-16 | 6,454 | 36 | 6,490 / 13,087 | 341,390 / 379,292 |
| Integrated | Exchange | 9,329 | 36 | 9,365 / 16,512 | 361,888 / 402,432 |

| Rotation | Standalone exchange passes / bound | Integrated exchange passes / bound | Integrated adaptive passes |
|---|---:|---:|---:|
| 50 ms | 9,045 / 16,570 | 3,919 / 6,774 | 2,930 |
| 250 ms | 8,439 / 13,344 | 4,402 / 6,588 | 2,851 |
| 2.5 s | 1,214 / 3,230 | 634 / 1,670 | 505 |
| 10 s | 658 / 2,535 | 410 / 1,480 | 204 |

The exchange reduced ownership changes but used more global passes in
every integrated period. Its 2,545 exchanges and 338 proportional resets
consumed 37,834 observations with 11,714 remaining, against 482,348
integrated escrow charges. Only 2,870 resets or exchanges changed an
allocation, compared with 5,701 changes for adaptive-16. Keep the controller
experimental. Neither a small update count nor a proven upper bound implies
a latency advantage.

## Coalescing sibling transfers

`withCoalescedEscrow(workers)` on either builder opts into adaptive-16
with one change. When a budget forces a global pass, the existing refill
loop remembers the shard with the most settled credit for each budget.
Only after the entire composition passes, a selected sibling that paid
locally can receive surplus from that shard. Skip self, missing donors,
and transfers below one permit. A donor keeps at least one permit and
half its capacity rounded up. Transfer at most 16 permits and never exceed
receiver headroom. Clear the receiver's fractional residue at saturation.
The operation uses the locks already held, one scratch reference per budget
and no additional traversal. It incurs comparisons during settlement and
can increase transfers. The configured scalar ledger is unchanged.

Lean's `siblingTopUp` checks the guarded integer move after the mandatory
debit, including conservation, bounds and donor reserve. The same pass and
lock bounds apply. Peer withdrawals appear in cuts and drains. The separate
observation bound for the exchange controller does not apply to adaptive-16
or coalescing. On successful global passes the driver reconstructs settled
balances, checks one permit charged per selected escrow budget and verifies
total cap and rate before and after each commit.

| Matrix | Adaptive-16 passes | Coalesced passes / bound | Adaptive-16 locks | Coalesced locks / bound |
|---|---:|---:|---:|---:|
| Standalone | 13,841 | 11,955 / 25,906 | 396,562 | 383,342 / 475,704 |
| Integrated | 6,490 | 6,150 / 12,388 | 341,390 | 340,062 / 376,572 |

Passes include denied attempts. Each path admitted 301,584 of 301,656
offers with both policies. All four period totals improved, with the
largest integrated saving at 250 ms (2,851 to 2,584). The integrated
5.24% pass reduction saved 0.39% of worker locks because every offer
still takes a local lock. Credit moved rose about 1% there. On the six
original shapes, slow admissions fell only from 7,388 to 7,379 while
credit moved grew 17%. Both admitted 88,733 legitimate and 8,821 abusive
offers. More aggressive donor policies lost legitimate admissions in
overload testing and were excluded.

For additional seeds use `./gradlew :core:localEscrowExperiment -PescrowHoldout`.
The separate `local-escrow-holdout` directory covers 10 seeds, 2/4/8 workers
and periods of 25, 100, 500, 1,000 and 5,000 ms. On 150 paired traces per
path both policies admitted 752,235 legitimate offers. Global attempts fell
from 35,004 to 31,424 standalone and 15,606 to 14,563 integrated. At 5 s
the integrated total **rose from 565 to 567**. No protected or open class
lost admissions on any paired migration trace or any of the 60 additional
shape pairs. These are empirical comparisons. Conservation alone gives
no guarantee that moving credit improves future goodput.

The full traffic suite has one aggregate per admission alongside keyed
budgets. This controls for side effects outside sibling transfers. With the
scalar ledger held fixed, all 522 admission counts matched in each of two
comparisons (35,337,600 offers per run, zero unsafe). The two escrow entry
paths together admitted 880,052 legitimate offers with the original ledger
and 880,016 with the exact ledger under either controller. Changing both
settings at once obscures this difference. Keep coalescing experimental.

## One coordinator for adaptive-16

Use `withGatedEscrow(workers)` on either builder, or
`LocalPermitEscrow.gatedAdaptive16(workers, budgets)` for the standalone pool.
The feature is experimental. Switch back with `withLocalEscrow(workers, 16, true)`
when building a fresh limiter with the same scalar ledger. Follow normal
grant fencing and empty-start rules during replacement. Existing builders
and the coalescing experiment keep their original synchronization policy.

A local caller claims its worker slot and **then** reads the writer bit.
If closed, it releases the slot before waiting and retries from the start.
A coordinator claims the writer bit and **then** scans each slot for idle.
Only the coordinator can touch the pool globally until it reopens. The
writer never takes a worker mutex. Observing a busy slot can involve a
queued condition wait. The same protocol covers single checks, mixed
batches, lease resets, snapshots and registration. A local miss releases
its slot and any conventional locks before requesting global access.

The slot and writer bits are volatile synchronizer state. Consider a
caller authorized by a read of the open bit before closure. Its slot
publication precedes closure, so the subsequent scan must observe its
release before proceeding. A new claimant after that scan must see the
closed bit or a subsequent reopening before touching balances. Publication
of local ledger changes happens through slot release. Global changes
become visible through writer release. The argument requires an exclusive
slot for each worker even when threads share a worker index. A failed
composition cannot debit a donor. No approval or credit is cached across
a retry.

For T offers, G global attempts including denials and N workers, the
single-driver experiment changes exclusive acquisitions from T + NG to
T + G. It retains NG slot probes and the existing budget settlement work.
For mixed worker counts sum the per-trace expressions. `gatedWork` applies
the earlier bound to both acquisitions and probes. The replay clock now
checks exclusive ownership inside each prepare pass. The table excludes
diagnostic snapshots, conventional locks and concurrent retries.

| Path | Attempts, either | Adaptive-16 locks | Gated locks | Saved | Legitimate admissions, either |
|---|---:|---:|---:|---:|---:|
| Standalone | 13,841 | 396,562 | 315,497 | 20.44% | 301,584 |
| Integrated | 6,490 | 341,390 | 308,146 | 9.74% | 301,584 |
| Additional standalone | 35,004 | 989,985 | 787,539 | 20.45% | 752,235 |
| Additional integrated | 15,606 | 843,723 | 768,141 | 8.96% | 752,235 |

All other per-trace counters matched adaptive-16, including transfers,
denials and rebalances. Protected and open admissions matched on each
of 420 migration pairs and 78 six-shape pairs. Both full traffic runs
offered 35,337,600 requests with zero unsafe admissions. All 522 row
counts matched, including 440,026 legitimate admissions on each escrow
entry path. These deterministic comparisons cannot predict concurrent
arrival order or queueing.

### Latency under forced reclaim

`GlobalReclaimBenchmark` uses two one-permit bursts. Each worker's share
is too small for local success. The benchmark requires every operation to
succeed globally. The table gives four-thread p99 in µs across two local
run orders, with one JVM fork per order, two one-second warmups and three
one-second measurement iterations on JDK 21. The first series shared the
host with other validation on separate CPU sets. Use these short runs to
identify sensitivity to contention.

| Workers | Adaptive-16 first / second order | Gated first / second order |
|---|---:|---:|
| 4 | 3.36 / 1.22 | 0.46 / 0.55 |
| 16 | 37.87 / 90.82 | 3.18 / 1.36 |
| 64 | 69.59 / 311.81 | 26.43 / 26.91 |

A lower p99 can coexist with long stalls. At 64 workers p99.9 approached
8 ms under both policies. Single-thread forced reclaim at 16 workers
regressed in one order. The existing rotating test at 250 ms moved from
611 to 662 ns in the first order and from 681 to 601 ns in the
reverse order. A coordinator can still wait for a preempted local caller,
and a writer blocks new local admission pool-wide. Assess p99.9, CPU and
throughput on the deployment workload before activating this option.

The [formal checks](FORMAL_VERIFICATION.md) cover the gate and integer
withdrawals separately. Run `bash benchmarks/run-conservation-regressions.sh`
to repeat the paired checks, held-out replays and smoke timings. The
checker enforces equal adaptive-16 admission and work counters except
for the change in exclusive acquisitions. Timings are observational.

## Reproduction and limits

Run `./gradlew :core:localEscrowExperiment` followed by
`python3 benchmarks/analysis/check_migration.py core/build/reports/local-escrow/migration.csv`.
The script checks both migration CSVs and replay.csv, paired class counters, derived work totals,
nonvacuous bounds and coverage. Run `cd formal/lean && lake build --wfail`
to check the proofs. CI also audits kernel dependencies. The
[raw CSVs](https://github.com/amrith92/ratebraid/tree/research/conservation-java/benchmarks/analysis/conservation-evidence)
retain the inputs to every per-trace calculation.

The driver holds time fixed within an offer. A clock read identifies each
prepare pass independently of successful admission counters. The replay clock checks the exclusive locks held during those passes. Diagnostic snapshots, scalar locks, spins,
scheduling and waiting time are excluded. An integrated scalar rejection
can stop locally without being a cached denial. Subtracting cached denials
from total denials would overcount global denials by 32 per integrated mode.
All measured requests include an escrowed root. Contended mixed-lock retries,
concurrent changes between local and global preparation, alternative lanes
and lease transitions require additional accounting. These proofs do not
establish Java memory-model refinement or timing bounds.

## Incremental reconciliation

Opt in with `withIncrementalEscrow(workers)` on either builder or
`LocalPermitEscrow.incrementalAdaptive16(workers, budgets)` for standalone use.
The integrated path keeps the eight-per-worker scalar fallback. The new
mode retains the adaptive-16 reserve and demand controller.

A single coordinator serializes slow requests. It selects the borrower
and at most one peer at a time with a volatile bit mask. The local slot
publishes activity before reading its bit. The coordinator sets the bit
before checking for activity. A peer can resume local work as soon as
its bit clears. A contender waits without holding its worker slot.
In incremental mode all mixed transactions acquire conventional stripes
in canonical order before taking a worker or the coordinator. A local
miss drops both ranks before retry. This order is fixed per pool.

* Visit peers cyclically until the deficit and up to 16 extra permits
  fit, or until all peers have contributed. An unfunded request needs
  the complete scan before it can cache a deficit.
* Remove the same amount from donor credit and cap. This preserves room
  for refund even during concurrent refill. Commit spends one permit
  and restores the lent cap. Abort and unchosen alternatives restore
  credit and cap by addition, preserving intervening local spending.
* At a rebalance reuse prefix samples and read the remaining workers
  individually. Apply decreases first, then increases. Between rounds
  each cap and rate is the smaller of its old and new values. Expanding
  workers start no earlier than the latest old settlement. Discarding
  fractional residues or elapsed refill can be conservative.
* For bursts smaller than the worker count no equal shard holds a full
  permit. Only the coordinator settles those balances. They remain split
  and still incur a full arithmetic sweep on each uncached miss.

Registration, grant transitions and consistent snapshots still fence
the pool. Ordinary reclaim has no pool-wide gate. With two workers a
borrower and a donor already span the pool. A busy selected peer, shared
keyed stripe or another slow request can still delay admission. No
starvation or wall-clock bound follows.

### Measuring the work

In the single-driver replay with T offers and G attempts, exclusive
acquisitions are T + G. The separate worker_visits column counts each
borrower and donor activity check including revisits. For N workers and
at most B short budgets per attempt there are at most
G × (1 + 3B(N − 1)) visits. Reservation and sampling together cover one
traversal, shrink and growth at most two more. Abort needs at most two.
The bound excludes retries, local checks, diagnostic snapshots, grant
fences and keyed locks. Each visit includes mask publication and can
wait. Counting only mutexes understates work.

| Migration matrix | Adaptive-16 mutexes | Incremental mutexes | Incremental visits | Both admitted |
|---|---:|---:|---:|---:|
| Standalone | 396,562 | 315,497 | 222,260 | 301,584 |
| Integrated | 341,390 | 308,146 | 87,410 | 301,584 |
| Additional standalone | 989,985 | 787,539 | 476,187 | 752,235 |
| Additional integrated | 843,723 | 768,141 | 170,815 | 752,235 |

Original integrated adaptive-16 took 39,734 worker locks during reclaim.
The 87,410 incremental visits include repeated selections, so less
simultaneous exclusion does not imply fewer synchronization operations.
All paired admission totals and transfer amounts matched. Lazy settlement
can change intermediate potential and bound counters.

Run `bash benchmarks/run-conservation-regressions.sh` to reproduce the
paired matrices, traffic checks and JMH smoke tests. The new
`SelectiveReclaimBenchmark.overlap` group separates one borrower from
three other callers using a different budget in the same pool. There are
four borrower requests per simulated millisecond, two permits per shard
and a real peer transfer on the third request. This complements the tiny
burst benchmark where all callers need the coordinator. Check both roles
and p99.9 before considering rollout. Synthetic clock time controls refill
only. JMH measures elapsed wall time.

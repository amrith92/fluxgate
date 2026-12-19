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
pass taking N worker locks. Cached and scalar-only denials finish locally.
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

## Reproduction and limits

Run `./gradlew :core:localEscrowExperiment` followed by
`python3 benchmarks/analysis/check_migration.py core/build/reports/local-escrow/migration.csv`.
The script checks both CSVs, their class counters, derived work totals,
nonvacuous bounds and coverage. Run `cd formal/lean && lake build --wfail`
to check the proofs. CI also audits kernel dependencies. The
[raw CSVs](https://github.com/amrith92/ratebraid/tree/research/conservation-java/benchmarks/analysis/conservation-evidence)
retain the inputs to every per-trace calculation.

The driver holds time fixed within an offer. A clock read identifies each
prepare pass independently of successful admission counters. Lock counts
are inferred from those passes. Diagnostic snapshots, scalar locks, spins,
scheduling and waiting time are excluded. An integrated scalar rejection
can stop locally without being a cached denial. Subtracting cached denials
from total denials would overcount global denials by 32 per integrated mode.
All measured requests include an escrowed root. Contended mixed-lock retries,
concurrent changes between local and global preparation, alternative lanes
and lease transitions require additional accounting. These proofs do not
establish Java memory-model refinement or timing bounds.

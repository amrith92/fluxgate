# Conservation laws and formal verification

Ratebraid's admission engine is intended to enforce capacity by conserving
permit credit, rather than predicting traffic. This research track introduces
a formal specification independent of Java performance heuristics.

**Scope:** exact integer-credit models, pure snapshot transactions, static
quota ownership, and a bounded abstract interleaving model. This is not yet a
proof of JVM arithmetic, Java memory-model behavior, delivery of leases,
production goodput or latency. Stable runtime behavior is unchanged.

## The kernel

Use a positive unit of credit per admitted request, integer capacity C and
nonnegative elapsed refill allowance. At any instant the model contains
credit c, cumulative spend S, and cumulative allowance E.

A refill advances E by e and sets c to min(C, c+e); spending u requires c≥u
and subtracts u from c while adding it to S. Expiry or restart may discard
credit but cannot erase historical spend or mint credit.

For every valid transition:

```
S' + c' + E <= S + c + E'
```

Induction over a finite trace yields, for arbitrary endpoints s,t with
c(s)≤C:

```
S(t) - S(s) <= C + E(t) - E(s)
```

The starting point can be any reachable state, not only initialization.
With constant rate R and elapsed interval dt, require
E(t)-E(s)≤R*dt in the chosen units. Rate/clock arithmetic is a separate
refinement obligation. Refill may be conservative. No assumption about
arrival distribution appears in the conservation theorem.

## Lean model obligations

Lean sources: [RatebraidFormal.lean](https://github.com/amrith92/ratebraid/blob/main/formal/lean/RatebraidFormal.lean)
(the branch containing this page has the proposed sources; the main link
will resolve after merge).

| Law | Lean statement | Scope |
| --- | --- | --- |
| Local interval envelope | `intervalDifference`, `constantRateEnvelope` | Unbounded trace length, exact nonnegative integers |
| Admission composition | `compositionCommit`, `compositionReject`, `compositionUntouched` | Pure snapshot transaction, arbitrary index type |
| Conservative sketch debt | `rowMinimumLowerBound`, `mirrorPreservesOwnDebt`, `collisionCannotReduceDebt`, `debtRebaseMonotone`, `conservativeDecision` | Max-mirroring/min-recovery and conservative rebase, conditional on the debt relation |
| Static quotas | `sumDominance`, `partitionEnvelope`, `twoWayFloor` | Sum of local bounds, conservative floor arithmetic |
| Redundant parent | `cappedRefillDominates`, `parentCanAdmitLeft`, `parentCanAdmitRight` | Two exact disjoint child balances; induction/repetition gives the partition argument |
| Worker escrow | `transferConservation`, `transferFits`, `capShrinkConservation`, `sufficientHeadroom` | No minting during individual transfers or cap shrink |
| Structural allocator | `proportionalAllocation`, `proportionalDeficit` | Conservation and stationary fluid mismatch bound in common integer numerator units; not a convergence/throughput theorem |

The model counts spend in credit units. Mapping these to Java's unit-permit
request counts requires a positive fixed unit and exact arithmetic or a
conservative numerical representation.

### Redundant parent

Suppose two child buckets are the only consumers of their parent; every
successful request spends exactly one child. Parent balance p dominates
child balances a+b initially, parent cap dominates their summed caps,
and parent refill dominates their summed refills over each common interval.
The capped refill theorem preserves p≥a+b. If either child can pay, then
the parent can pay; subtracting the same cost from both systems preserves
the relation. By induction, the root cannot deny an otherwise-admissible
child request. This supports a future compiler optimization.

Do not apply this optimization to overlapping selectors, unrelated parent
consumers, independently initialized empty/full ledgers, varying clocks,
approximate parent state, or inadequately specified lease transitions.
No runtime optimization is included in this change.

### Regional isolation and local escrow

Static ceilings must be immutable and non-overlapping. Summing local
envelopes gives an aggregate envelope whenever local caps and elapsed
allowances sum to no more than the global values. Offered traffic is not an
input to these bounds. Arbitrary local worker repartition is allowed when
it conserves the local cap, rate and existing credits; no worker transfer
crosses a region boundary. A generation transition discards old credit
and does not refill across the transition. Authenticity and a durable
generation fence are external assumptions, not implemented by this model.

### Parameter-reduced worker allocation

For n workers, burst B≥n, and nonnegative committed sample counts c_i with
M = sum_i c_i > 0, try cap fractions proportional to the common-denominator
numerators

```
q_i = M + (B-n)*c_i
sum_i q_i = B*M
```

Assign q_i/M permits of burst and q_i/(B*M) of refill entitlement. The
whole-permit reserve per worker is one, independent of the observed skew.
The ideal share is c_i/M, with numerator B*c_i. Its positive shortfall is
max(0, B*c_i-q_i) = max(0, n*c_i-M) ≤ (n-1)*c_i. Thus summed shortfall
divided by B*M is at most (n-1)/B, since the distribution sums to one.
`proportionalAllocation` and `proportionalDeficit` establish the integer
identities/inequalities for arbitrary list length, not just two workers.
This is a bound on idealized allocation mismatch under stationary observed
proportions, before reclaim and rounding; it is not a bound on request-level
denials or worker starvation. A zero sample count needs an equal-share
fallback. Tiny bursts remain on the scalar path until benchmarks support a
change.

## TLA+ bounded models

| Model | What is explored | Checks |
| --- | --- | --- |
| `Composition.tla` | Two workers, up to three independent budgets; interleaved rank-ordered lock acquisition, refill, commit and reject | Type safety, capacity conservation, ordered ownership, atomic decisions, absence of cyclic lock dependency |
| `Escrow.tla` | Two regions with two workers each; arbitrary conserved rebalances, same-region reclaim, expiry, restart and newer/stale lease installation | Regional hard ceiling, local credit conservation, empty-start global envelope, fail-closed inactive grants |
| `EscrowGate.tla` | Two slots with split publication, validation, scan, prepare and commit | Writer exclusion and preservation of settled credit plus committed spending |

A commit is a single *observable* transition under all selected locks.
This models the intended linearization point but does not verify Java's
incremental writes, exceptions, visibility, or lock releases on all paths.
The composition progress invariant is structural, not a fairness or
starvation-freedom theorem. Escrow uses a common discrete tick and integer
units; actual time sampling and fractional remainders are abstracted away.
The escrow model starts empty and tracks cumulative earned credit; the
arbitrary-subinterval guarantee comes from the Lean trace theorem, conditional
on the runtime refinement.

Three negative configurations intentionally violate the design:
partial commit, credit duplication during transfer, and regional
entitlement expansion. The test runner requires each mutation to fail with
its designated invariant, not just exit unsuccessfully. The positive models
must complete without errors. Finite escrow horizons admit terminal states;
deadlock detection is disabled only in escrow configurations (no liveness
claim).

## Reproduction

Lean 4 is pinned in `formal/lean/lean-toolchain` and requires no Mathlib.
With Elan installed:

```sh
cd formal/lean
lake build --wfail
lake env lean -DwarningAsError=true RatebraidFormal.lean
lake env lean -DwarningAsError=true Synchronization.lean
```

For TLA+, install Java 21 and download
[TLC 1.7.4](https://github.com/tlaplus/tlaplus/releases/tag/v1.7.4).
Verify the release checksum and execute from the repository root:

```sh
bash formal/check-tlc.sh /absolute/path/tla2tools.jar
```

The separate Formal verification workflow runs both; it uploads logs rather
than publishing artifacts or modifying quotas. Inspect the jobs for the
exact PR head. A checked-in specification is not evidence of a successful
proof/check run by itself.

## Local verification evidence

On 19 December 2026 the pinned Lean 4.19.0 compiler and Lake completed
successfully with warnings treated as errors. All 36 theorem declarations
were audited: their kernel dependencies were confined to `propext`,
`Quot.sound` and `Classical.choice`; no `sorryAx` was present.

TLC v1.7.4 (TLC 2.19, rev 5a47802, Java 21) completed both positive
configurations and identified each intended negative-control violation:

| Configuration | Generated states | Distinct states | Outcome |
| --- | ---: | ---: | --- |
| Composition | 3,850,949 | 536,687 | No invariant violations, queue exhausted |
| Escrow | 2,988,763 | 93,875 | No invariant violations, queue exhausted |
| CompositionBroken | — | — | AtomicDecision violated |
| EscrowBrokenTransfer | — | — | LocalConservation violated |
| EscrowBrokenIsolation | — | — | RegionalEntitlement violated |

These are bounded, fingerprint-based TLC explorations, not unbounded
temporal proofs. The source hashes and tool provenance are in
[`formal/LOCAL_EVIDENCE.md`](https://github.com/amrith92/ratebraid/blob/main/formal/LOCAL_EVIDENCE.md).
CI must independently reproduce the results at the reviewed head.

## Next proof obligations

1. Refine the Java virtual-time debt ledger, hot promotion/eviction,
   floating-point bounds and monotonic-clock behavior to the exact model.
   Prove the per-key shadow invariant through every state transition.
2. Refine transactional preflight/commit, mixed locks and generation
   snapshots; prove that one observable admission charges every selected
   budget exactly once, including preferred/overflow alternatives.
3. Formalize lease expiry, fencing, deployment membership, and safe
   cross-generation interval accounting. Do not add a mandatory coordinator.
4. Derive conditional sketch false-denial probabilities for independent
   hashes and fixed burst/rate, and separately validate repeated-key and
   malicious-churn behavior. No unconditional false-denial bound is claimed.
5. Refine proportional escrow ownership and its stationary fluid mismatch
   bound to precise fixed-point rounding; use benchmark and replay evidence for
   convergence, latency and legitimate goodput under migrating skew,
   heavy-tailed traffic and abuse. Do not claim a goodput guarantee when
   legitimate and malicious traffic are indistinguishable.

## Java refinement and migration

The [opt-in ledger and compiler](CONSERVATION_REFINEMENT.md) use exact
residue pairs. The main Lean module now audits 44 theorems.
`timestampOrder` connects lexicographic comparison to integer ordering.
`retryMinimal` proves the first sufficient delay for a positive deficit.
`compiledFloors` extends floor dominance to arbitrary finite lists and
`compiledEnvelope` relates their interval envelope to the omitted parent.
Matcher equality, exhaustiveness and canonical key binding remain compiler
obligations covered by Java tests. `ceilingAnchor` describes the earlier
conservative implementation. `grantResetFloor` bounds the new origin for
a shrinking grant and `fullOwnerExchange` proves credit conservation.

The [synchronization proof and measurements](SYNCHRONIZATION.md) add
34 audited theorems. For a pool of arbitrary size `writerExclusion`
rules out any admitted local inside a completed scan. `withdrawTotal`
proves the cyclic peer loop removes at most the requested amount and
`gatedDebit` proves the net debit equals one permit after reclaim.
The integer argument assumes consistent settled balances and successful
preparation. The Lean work bounds apply to the specified trace model.

The additional gate model checks 320 distinct states with two workers
sharing four initial credits in one budget. No new credits are issued
during this interleaving test. A local debit can race a global snapshot
if the writer skips draining or a worker checks the gate before publishing.
TLC finds a violation of `Conservation` in each deliberately broken model.
These are safety checks. They do not verify JVM scheduling, the JDK
synchronizer implementation, starvation freedom or wall-clock latency.

For incremental reconciliation, Lean checks the loan invariant across
arbitrary finite sequences of bounded refill, local spend, reservation
and refund. It derives exact refund and one-permit commit accounting.
The staged share proof assumes componentwise bounds for each phase.
The visit theorem sums per-budget traversal bounds. Java replays
independently reconstruct earned credit from actual settlement times.

The Incremental TLA+ model explores 1,311 states for a borrower, two
peers, bounded concurrent refill, split local spending and commit or
abort. Removing the selected peer drain or refunding a committed loan
violates conservation. The model assumes one coordinator and projects
a failed sibling as an abort. It does not model JVM memory ordering,
lease installation or a complete Java refinement.

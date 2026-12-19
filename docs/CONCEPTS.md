# Ratebraid concepts

Ratebraid is an embedded admission controller. It decides whether a request may
start work now, using independently configured budgets. It does not identify
attackers, queue work, or limit how many requests are already running.

## Rate, burst and admission

A token bucket has a refill rate and a maximum balance (burst). A standalone
budget of 100 permits/s with burst 20 can admit 20 simultaneous requests from a
full bucket. Once depleted, it earns approximately one permit every 10 ms; idle
capacity accumulates only up to 20. Rate limits govern arrivals, not the duration
or success of admitted work.

`checkNanos` spends permits on success and returns zero. A positive result means
admission was denied; its retry delay is advisory, not a reservation. Static
multi-member plans start empty by default, avoiding a new startup burst.

## Independent budgets, one decision

Imagine a checkout API with an aggregate ceiling of 500/s, a per-source ceiling
of 25/s and a per-account ceiling of 5/s. These are three separate policies:
`keyBy: [policy]`, `keyBy: [ip]`, and `keyBy: ['attribute:account']` respectively.
A request must pass all applicable budgets. If its account budget is empty,
no source or aggregate token is spent. This is different from a composite
`(route, account, IP)` key, which would permit each combination its own quota.

Match predicates select *when* a policy applies; key dimensions select *whose*
budget it uses. Use server-authenticated account identities and canonical source
addresses; never accept a classification or quota owner directly from a client.
See [policy configuration](POLICY_REFERENCE.md) and [a runnable example](GETTING_STARTED.md).

## Bounded state for many identities

An exact per-identity map grows with the number of identities it remembers.
Ratebraid uses a bounded, striped debt ledger for generic keys and an exact hot
cache for resident keys. Shared sketch cells conservatively represent debt;
collisions can deny a request that an unbounded exact reference would allow.
They must not create extra permits. Wider sketches trade memory for fewer
conservative denials; more hot entries trade memory for residency.

Canonical aggregate budgets can use an exact pinned scalar path. Do not confuse
bounded generic state with perfectly exact per-key fairness. The
[cardinality experiment](BENCHMARKS.md#bounded-high-cardinality-state) measures
this trade-off over a million distinct keys.

## Three levels of isolation

1. **Budget composition:** a route-wide limit protects total work, while per-source
   and per-account limits constrain individual demand.
2. **Regional entitlement:** three JVMs in Google Cloud regions `asia-south1` and
   `asia-south2` can hold 50%, 30% and 20% of a common budget. Each live member has
   a unique identity, fixed allocation and independent local state. No request
   or traffic spike can give a member another member's reserved quota. A trusted
   external allocator is optional for leased downward adjustments within ceilings.
3. **Traffic lanes:** reserve independent aggregate capacity for a trusted class,
   such as verified sessions. Shared/excess capacity is explicit. Anonymous
   legitimate and abusive requests with indistinguishable signals compete; the
   limiter is not a classifier. The [goodput experiments](BENCHMARKS.md#protect-goodput-under-floods)
   demonstrate the benefit and the effect of classification leakage.

These levels can be composed. If a global class is partitioned across members,
its local share is still bounded by the regional plan. A deployment must fence
old owners before activating replacements. Static mode does not perform live
quota transfer or cross-region borrowing.

## Contention within a JVM

An aggregate may become a hot shared budget under concurrency. The ordinary
admission path is the default; optional adaptive local permit escrow divides
existing aggregate credits into bounded worker-local balances. When needed,
workers reclaim credits and can adapt future refill ownership using committed
admissions. No worker receives new global permits. Keyed state remains shared;
all applicable budgets are checked atomically, including mixed paths.

Escrow is experimental and useful only when profiling shows aggregate contention.
Small bursts default to the scalar path. See [escrow design](LOCAL_PERMIT_ESCROW.md)
and the [measured trade-offs](BENCHMARKS.md#reduce-local-contention-without-stranding-capacity).

## Read the evidence correctly

- **Safety:** admitted requests must fit every applicable exact budget.
- **Reference fidelity:** total admitted permits versus an exact oracle using the
  same quotas. Legitimate goodput can be low even when reference fidelity is high.
- **Legitimate goodput:** admitted legitimate requests divided by offered
  legitimate requests. Admission is not downstream success.
- **Allocation and operation latency:** measured with JMH; they do not include
  network, application processing or queue latency.

Continue with [getting started](GETTING_STARTED.md), [tuning](TUNING_GUIDE.md),
[production deployment](PRODUCTION_GUIDE.md) and [algorithmic guarantees](ALGORITHMIC_DESIGN.md).

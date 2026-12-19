# Ratebraid admission and allocation design

## Contract

For a single local budget with constant rate R and integer effective burst B, the
admitted count over any elapsed interval t must not exceed B + R*t (up to floating-point
time representation). A zero limit or an allocated burst of zero denies all requests.
Positive local policies with configured burst below one retain a one-token initial burst;
allocations floor the effective global burst so fractional regional shares do not each
invent a token. `windowSeconds` is accepted for compatibility but is not an admission
or retry timer. Retry-after reflects token debt at current allocated rate and is a
lower bound if the allocation changes or a competing key consumes future capacity.

## Bounded debt ledger

Each policy splits its configured depth, width and exact cache capacity across up to
64 hash stripes. A stripe serializes admission and keeps a virtual clock in permit units.
Elapsed monotonic time advances the clock at the current grant rate (the smaller of the
previous and new observed rate at a change). This deliberately avoids retroactively
crediting the elapsed interval at a newly increased rate.

For a generic keyed budget, let A be virtual arrival time and T be virtual permit debt (the theoretical
arrival time). The next debt is max(A,T)+1. Admit only when next debt <= A+B.
On commit the exact resident, if any, is updated and **every** salted sketch row at k's
position stores max(previous cell, next debt). On a cold lookup use the minimum of its
cells as T. Therefore existing debt is never reduced by another key's writes. Collision
bias is conservative, not an exact count-min frequency error guarantee.

Hot admission is driven by repeated attempts; the exact resident is seeded from the
conservative debt estimate. An exact resident bypasses collision debt from other keys
while resident. Eviction remains safe because all accepted debt was mirrored. Rebasing
virtual time subtracts the common baseline from sketch cells and discards cached hot
state; a subsequent miss recovers conservative debt. This bounds floating-point
magnitude, but rebasing costs O(depth*width) for one stripe and must be profiled.
No fixed-window reset is used for enforcement. Known aggregate keys can instead use
[pinned scalar admission](CONTENDED_ADMISSION.md) or optional
[JVM-local escrow](LOCAL_PERMIT_ESCROW.md) without changing their quota entitlement.

## Composition

Compile match predicates separately from explicit `keyBy` scopes. All matched policies
produce independent budget bindings. For n independent dimensions (plus m route-group
memberships), explicit planning is linear in n+m, not the product of cardinalities.
A separate policy with `keyBy: [policy]` provides an aggregate ceiling regardless of
caller identity. Legacy tuple semantics are retained for policies without `keyBy` and
bounded to 256 contexts. Ambiguous legacy conjunctions never silently skip enforcement.

A request gathers unique keys by policy and stripe, acquires affected locks in
immutable numeric rank order (pinned aggregates before ordinary stripes), prepares
all decisions, and commits only if all allow. With escrow enabled, escrow locks
precede conventional locks in mixed transactions.
Frequency/cache metadata may change on denied attempts but debt does not. Diagnostic
callbacks run after lock release and cannot retroactively change admission. One matched
request contributes one offered-demand sample and one outcome, not one per binding.

## Regional isolation and adaptation

Let the operator assign ceiling c_i to each JVM i with 0 <= c_i <= 1, and ensure
sum(c_i) <= 1 for every global budget. In static mode a_i=c_i. In leased mode
0 <= a_i(t) <= c_i while the trusted grant is fresh and a_i(t)=0 otherwise.
Locally enforce rate R*a_i and burst floor(B*a_i). Thus at a fixed assignment the
aggregate configured rate and bursts cannot exceed R and B respectively. A region's
offered traffic cannot change its entitlement or reduce other regions' ceilings.
This is intentionally reservation-based: idle quota is not automatically stolen or
borrowed by a busy region.

An allocator can reduce grants based on trusted downstream capacity, health, verified
work and operator policy. It must never infer entitlement directly from raw offered
QPS. Keep grant issuance authenticated and monotonic per JVM; reject stale generations,
out-of-range assignments and TTLs above five minutes. Lease age is measured locally
after verified receipt. The library has no cross-region gossip consensus, transport,
persistent lease epoch or identity authority. The operator must prevent replay across
restarts and overlapping assignments when moving ceilings between JVMs. With static membership, `StaticQuotaPlan.weighted` conservatively normalizes
integer weights and defaults to empty-start admission. All stripes start logically
empty at the first observed request. A lazily initialized stripe earns only the
refill elapsed under the continuously owned static allocation.
This avoids reissuing burst on a crash/restart without any persistent store or
control plane, provided the member is unique and its ceiling and policy remain
unchanged. It sacrifices initial availability. A warm restart that preserves
unused burst, or arbitrary live reassignment, needs coordination or persistent state.
A lease generation transition suppresses refill across the uncertain interval.
Leases are opt-in only, and the static plan operates indefinitely without renewal.

EWMA and cluster QPS hints remain observability signals, with expiring hints and no
influence on admission. `adaptiveState().share()` is a demand ratio; use
`quotaShare(now)` to inspect the actual enforcement share.

## Trade-offs and non-goals

A bounded approximate long-tail ledger necessarily risks false positives as collisions
increase. An aggregate budget protects downstream capacity, but does not guarantee
legitimate-user fairness within a single exhausted budget. Assign independently
reserved budgets to authenticated and anonymous traffic when required. A bounded,
mutually exclusive `partition` compiles to independent class policy IDs and
ledgers with rate/burst floors; classes share neither debt nor exact cache.
Classification is application-trusted and missing or unknown values map to an
explicit fallback. Every generated policy counts against the policy registry
limit. No idle-share borrowing is promised. Collisions can still harm legitimate
traffic within its own class, and intersecting shared budgets can cap its goodput.
Do not use untrusted headers or raw path IDs to derive aggregate budgets.

Exact hot-key operations still serialize within a stripe; all checks consult shared
offered-demand telemetry, with lock-free counters between sample rollovers. HMAC, policy evaluation, locking, memory, collision rates,
rebase tail latency and malicious churn all require fresh benchmarks. This design makes
no unmeasured throughput or p99 claims. Standalone GCRA and count sketches remain
available but are not the enforcement authority.

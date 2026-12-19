# Allocation-aware admission

Performance work is stacked on the hardening change (c2da2e3), not a replacement of
its enforcement algorithm. The same local quota ceilings, lease expiry/fencing,
empty-start epoch, atomic composition, canonical HMAC keys and conservative debt
ledger remain authoritative.

## APIs and ownership

- Existing `Ratebraid.check(RequestContext)` now runs through the compiled admission
  plan and a gate-owned bounded pool of reusable request sessions. Allowed results
  are immutable singletons. A denied object result necessarily allocates.
- `Ratebraid.checkNanos(RequestContext)` returns **zero for admission**, positive
  nanoseconds for denial (`Long.MAX_VALUE` when no finite retry is available).
- `Ratebraid.newAdmissionSession()` is a thread-confined reusable worker scratch.
  Call `session.checkNanos(PolicyContext, System.nanoTime())`. It evaluates the
  same policies, shares exactly the same ledger and quotas with the normal API,
  and does not retain a request context or raw identity. Never share one session
  concurrently across workers. Pooling avoids a per-thread secret retained beyond
  the lifetime of the gate; a contended pool slot may allocate an ephemeral session.
- YAML `keyBy` and programmatic `PolicyMatcher.scoped(predicate, dimensions)`
  compile independent scopes directly; arbitrary custom or legacy matchers retain
  full tuple semantics and can still allocate their own result graph. Canonical
  HMAC-SHA256 output is unchanged; invariant byte prefixes and aggregate/missing
  hashes are precomputed. A short UTF-8 scratch is wiped after encoding; long
  values use ephemeral standard-library encoding. JCA MAC finalization may allocate.
- Trusted integrations that have already resolved budget identity and predicates
  use `limiter.bind(policy)`, then `budget.checkNanos(canonicalKeyHash, now)`.
  For composition create one worker-owned `limiter.newBatch()`, add all applicable
  handles and their domain-separated hashes, and call `batch.checkNanos(now)`.
  The batch is consumed on either outcome. Do not accept a caller-supplied hash or
  use this API to skip applicable policies. The bound path is deliberately a lower
  level of abstraction, not an alternative authorization decision.

## Data structures

The limiter's exact cache is now a fixed-size primitive four-way set-associative
cache with repeated-miss admission and set-local LRU. It may evict a hot key earlier
than the old object-heavy hybrid cache; correctness is independent of residency
because every permit is mirrored in the salted debt rows. The public standalone
HybridHotKeyCache remains available unchanged. Count observations reuse debt-row
indices (diagnostic collisions can differ from older snapshots).

Probe results and normal composite transaction targets are reused; broad
transactions beyond 64 targets use ephemeral scratch, so an exceptional request
cannot permanently grow a pooled session. Static rate/burst arithmetic is computed
once per registered policy. Shared hot budgets still serialize under their stripe
lock, and atomic composition must hold every participating stripe until commit.
No unsupported lock-free or nanosecond tail-latency claim is made.

## Performance evidence

CI runs the pinned baseline and candidate on the same hosted runner with the same
one-thread workloads and GC allocation profiler, and also runs candidate four-thread
throughput and latency sampling. New bound and scoped benchmarks are separate from
the existing comparable cases; they include all applicable budgets. Hot repeated
context and unique identity cases are labeled distinctly. Goodput counters confirm
that rates are not obtained by rejecting work (the deliberately disabled budget is
a separate denial-path benchmark).

For production measurement use dedicated hardware, multiple forks, steady-state
warmup, realistic limits/mixed traffic, high-cardinality churn, bounded memory and
latency distributions. A single hot budget has an inherent contention ceiling;
nanosecond single-thread average cannot be promised for highly contended p99.

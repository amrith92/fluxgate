# Examples

Run the demo server or compositional Resilience4j example using the Gradle examples module.
See [getting started](GETTING_STARTED.md) and [Resilience4j integration](RESILIENCE4J.md) for runnable commands and supported contracts.
See the README for an independent route, account and IP configuration.

A fully evaluated binding list can be passed directly to the core limiter:

```java
var context = new PolicyContext(clientIp, path, trustedAttributes);
var bindings = compiledPolicies.bindings(context, secret);
var outcome = limiter.checkBindings(bindings, System.nanoTime());
```

Prefer the public `Ratebraid.check` facade. If using the adapter, call
`acquireBindings(bindings)` once and inspect the same outcome's retry duration.
For one already resolved policy/key, `adapter.acquire(keyHash)` is the single-call
alternative. The legacy `tryAcquire`/ `retryAfter` pair is only safe for a preceding
same-thread acquisition of the same key; retryAfter does not consume a permit.
Do not use a shared mutable policy cache as request state.

To protect a route from arbitrary identity churn, match its path but specify
`keyBy: [policy]`. To add per-account and per-IP fairness, add independent matching
policies with their own thresholds. For wildcard routes, avoid `keyBy: [route]` if the
path includes IDs, because those IDs would create distinct route budgets.

For regional allocation, set the instance share during application startup and install
fresh trusted quota leases only when configured for leased mode. Raw load samples
are diagnostic and must not be used as a quota grant.

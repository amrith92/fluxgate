# Policy configuration reference

Policies are loaded at construction from YAML or a compiled policy set. Treat
configuration as trusted, code-reviewed input, not request data. A change to a
policy is a deployment operation; no in-place transactional configuration reload
is provided. Building a replacement limiter creates fresh state.

## Schema

| Field | Type | Meaning |
| --- | --- | --- |
| `policies` | list | Required top-level list; empty means no restrictions. |
| `id` | string | Required, unique stable ID. Generated traffic-class IDs must also fit registry bounds. |
| `limitPerSecond` | number | Rate per budget, default 100, inclusive range 0 to 1e9. Zero disables admission. |
| `burst` | number | Burst per budget, default rate; range 0 to 1e9. Use whole tokens for predictable quota partitioning. |
| `windowSeconds` | integer | Positive, default 60; legacy policy metadata, not a fixed-window reset interval. |
| `match` | map/list | Predicate; absent means matches every request. |
| `keyBy` | list of strings | Explicit independent budget dimensions. Prefer this over legacy implicit matching keys. |
| `partition` | map | Optional bounded mutually exclusive traffic-class capacity split. |

A policy's rate and burst describe a budget for each selected key of each dimension,
not a total cap unless an aggregate `policy` dimension is present. To use different
thresholds, declare different policies. Rate 0 denies; local fractional rate is
possible but regional burst must contain at least one whole permit. With a positive
rate the implementation's unallocated scalar burst is normalized to at least one;
use rate 0 for deliberate disablement rather than relying on burst 0.

## Match vs. key

```yaml
policies:
  - id: write-by-tenant
    limitPerSecond: 25
    burst: 50
    match:
      all:
        - route: '/orders/**'
        - attribute: {name: operation, equals: write}
    keyBy: ['attribute:tenant']
```

Only matching requests use the budget. Predicates determine *when*; dimensions
determine *whose* budget. All matching policies apply. Explicit dimensions:
`policy` (canonical aggregate), `ip`, `route`, `geo`, `routeGroup`,
`attribute:<name>`, `header:<name>`. Multiple dimensions produce independent
budgets, not combined keys. Unknown or missing attributes fall into a shared
missing-value budget. Multiple route groups may select multiple budgets.

Matchers support `all`, `any`, `not`, IP/CIDR, path globs, `attributes`,
`attribute`, `headers`, `header`, `geo`, `routeGroup`/`routeGroups`.
Use trusted request metadata. Header names and values must be canonicalized by
the integration; headers are not proof of identity. Match the application's
canonical route; verify path normalization and encoding at the application boundary.
Legacy policies without `keyBy` derive keys from matcher contexts and can
produce tuple keys. Do not use legacy `firstMatch` as an enforcement decision.

## Independent aggregate and identity budgets

```yaml
policies:
  - id: login-global
    limitPerSecond: 1000
    burst: 200
    match: {route: '/login'}
    keyBy: [policy]
  - id: login-client
    limitPerSecond: 10
    burst: 20
    match: {route: '/login'}
    keyBy: [ip, 'attribute:account']
```

A single login checks the global budget and the source/account budgets. Key
cardinality does not multiply across dimensions. Duplicate resolved policy/key
bindings are charged once per transaction. Unmatched requests are allowed;
a blanket deny policy will also deny otherwise matched allow policies.

## Reserve verified capacity

```yaml
policies:
  - id: reset
    limitPerSecond: 1000
    burst: 200
    match: {route: '/reset-password'}
    partition:
      attribute: trustedClass
      shares: {verified: 0.8, anonymous: 0.2}
      fallback: anonymous
```

The selected class receives a separate bounded policy ledger, with rate and integer
burst rounded conservatively. Class names are fixed in configuration. At most 16
classes per partition; proportions must be in [0,1], sum at most 1, and include
the fallback. Unknown/missing classes select the fallback. Additional shared
budgets may remove isolation, so validate the complete composition. Partitioning
does not detect fraud; a client qualifying for the protected class consumes its
reserve. Idle capacity is not automatically lent between partition classes.

Use `Ratebraid.evaluatePolicies(context)` for diagnostics only: it neither admits
nor reserves tokens. For enforcement call `check` or `checkNanos` exactly once.

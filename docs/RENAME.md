# Project rename: Ratebraid

The name Ratebraid supersedes the development name FluxGate before the first
public stable release. This is a source/API namespace rename, not a change to
admission algorithms, rate semantics, or quota ownership. No public Maven
artifact under the old name is being migrated.

| Interface | Former development snapshot | Ratebraid |
| --- | --- | --- |
| Java namespace | `io.fluxgate` | `io.ratebraid` |
| Main facade | `FluxGate` | `Ratebraid` |
| Core limiter and metrics types | `FluxGateLimiter`, `FluxGateMetrics`, `FluxGateStats` | `RatebraidLimiter`, `RatebraidMetrics`, `RatebraidStats` |
| Resilience4j integration | `FluxGateDecorators`, `FluxGateRejectedException` | `RatebraidDecorators`, `RatebraidRejectedException` |
| Spring configuration prefix | `fluxgate.*` | `ratebraid.*` |
| Maven artifact prefix | `fluxgate-` | `ratebraid-` |
| Repository (after owner rename) | `amrith92/fluxgate` | `amrith92/ratebraid` |

Planned Maven coordinates, subject to verification of the owner's namespace:

- `io.github.amrith92:ratebraid-api:1.0.0`
- `io.github.amrith92:ratebraid-core:1.0.0`
- `io.github.amrith92:ratebraid-resilience4j:1.0.0`
- `io.github.amrith92:ratebraid-spring-boot-starter:1.0.0`

These are not published yet. Development users must update imports, names,
configuration keys, integrations and dependency declarations together. There is
no compatibility shim for unpublished snapshot APIs; the policy YAML schema
itself and the HMAC/key encodings are unchanged. The historical benchmark
baseline commits and their artifact names are preserved for comparisons; the
log parser accepts both benchmark naming formats.

Merge and validate the release-preparation and rename changes first, then carry
out the GitHub repository rename and follow [the release guide](RELEASING.md).
The production release workflow requires the final repository name and artifact
prefix, and still requires publishing credentials and approval.

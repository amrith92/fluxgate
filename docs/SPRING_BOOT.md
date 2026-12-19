# Spring Boot integration

The optional starter integrates one long-lived embedded gate into an existing
Spring Boot application. Core and API do not depend on Spring. The starter is
compiled against Java 17 and Spring Boot 3.5.16; the validation matrix also
exercises Boot 4.2.0. Use a currently supported Spring Boot version for new
deployments; Spring Boot 3.5 is past its free OSS support period.

The current source project name and Maven artifact prefix are provisional until
the new public name is selected. The following example uses the source build's
local development coordinates, not an existing Maven Central release.

```sh
./gradlew :core:publishToMavenLocal :api:publishToMavenLocal :adapters:spring-boot-starter:publishToMavenLocal
```

```groovy
repositories {
    mavenLocal()
    mavenCentral()
}
dependencies {
    implementation 'io.github.amrith92:ratebraid-spring-boot-starter:1.0.0-SNAPSHOT'
    // Your application already supplies the appropriate Spring Boot web stack.
}
```

## Enable it

Add to `application.yaml`:

```yaml
ratebraid:
  enabled: true
  policy-location: classpath:rate-limits.yaml
  shard-capacity: 65536
  sketch-depth: 4
  sketch-width: 65536
  max-policies: 32
```

Place the following under `src/main/resources/rate-limits.yaml`:

```yaml
policies:
  - id: orders-route
    limitPerSecond: 100
    burst: 20
    match: {route: '/orders/*'}
    keyBy: [policy]
  - id: orders-account
    limitPerSecond: 5
    burst: 10
    match: {route: '/orders/*'}
    keyBy: ['attribute:account']
```

The MVC interceptor receives the application's matched route pattern, e.g.
`/orders/{id}`, not the request URI `/orders/123`. Policy globs must match the
canonical pattern; here `/orders/*` includes `/orders/{id}`. Route-template
canonicalization is intentionally not a raw-path filter. HTTP method is not
included in the default route identity; use a custom resolver to model method
as a trusted attribute if needed. A path glob with no policy match allows;
validate the entire routing table and use a deliberate catch-all aggregate if
appropriate.

The interceptor runs before controller invocation, after handler mapping and
servlet security filters. An admitted request invokes the controller; a rejected
request returns HTTP 429 with no-store and rounded-up Retry-After when finite.
An indefinite quota denial omits Retry-After. Admission errors propagate rather
than silently allowing upstream; missing mapping metadata fails closed with
503. Static resources, unmapped paths, and error dispatches are not intercepted.
The same admitted asynchronous MVC handler redispatch does not consume a
second permit. A different dispatch/handler is evaluated again.

This starter is for Spring MVC (Servlet). It does not protect WebFlux requests,
Spring functional routes, non-controller work, TLS/network capacity, or pre-MVC
security/filter processing. Use the injected gate explicitly or an ingress
control for those cases.

## Trusted context resolution

By default, the starter supplies the container's remote address and current
servlet Principal name as the `account` attribute. It does not read forwarded
IP, account, tenant, trusted-class, or arbitrary headers. Configure forwarding
trust in the servlet container or explicitly resolve it in trusted application
code; do not enable untrusted forwarded-header parsing.

Override identity metadata with a bean:

```java
@Bean
RatebraidRequestContextResolver rateLimitContext() {
    return (request, route) -> new Ratebraid.RequestContext() {
        public String ip() { return request.getRemoteAddr(); }
        public String route() { return route; }
        public Map<String, String> attributes() {
            // Set only by authenticated application middleware.
            Object tenant = request.getAttribute("verifiedTenant");
            return tenant instanceof String value ? Map.of("tenant", value) : Map.of();
        }
    };
}
```

An omitted account or tenant shares the missing-value budget. Trusted traffic
classification and route groups can likewise be supplied by a custom
resolver; never promote clients based solely on a client-provided field.

A user-defined `Ratebraid` bean replaces the default one. Set
`ratebraid.mvc.enabled=false` for programmatic checks only, or leave
`ratebraid.enabled=false` (default) to disable automatic beans/interception.
An enabled auto-created gate requires a nonempty valid policy file; allowed
locations are `classpath:` or `file:`. Remote policy fetching is not supported.
A user-provided gate owns its configuration and safety validation.

## Regional quotas and escrow

Default operation needs no service. For fixed membership, add:

```yaml
ratebraid:
  member-id: asia-south1-node-0
  member-weights:
    asia-south1-node-0: 3
    asia-south1-node-1: 3
    asia-south2-node-0: 4
```

All live processes must use the same weights and unique member IDs. Empty start
is the default for weighted or partial static shares. Manual `quota-share`
or optional `leased-ceiling` are alternatives, never combine them with each
other or the member plan. In leased mode, application code must authenticate
and install fresh grants; missing/expired grants deny. No control plane is
started by the starter.

Optional worker-local escrow:

```yaml
ratebraid:
  escrow:
    workers: 4
    adaptive: true
    reclaim-tokens: 16
    minimum-burst-per-worker: 8
```

Omit workers or set it to 0 for traditional enforcement. Benchmark before
enabling; see the [escrow design](LOCAL_PERMIT_ESCROW.md).

Other properties: `rotation-period` (duration), `secret` (inject via protected
configuration, not checked into source), `empty-start` (optional explicit
override; avoid disabling it for partitioned quotas), `mvc.order` (MVC
interceptor ordering, not servlet filter security order). Inspect the
generated Spring Boot configuration metadata in the starter JAR.

## Operations

Monitor admission outcomes, actual upstream successes, route/class goodput
and regional quota ceilings as described in the [production guide](PRODUCTION_GUIDE.md).
Export the gate's periodic bounded counters through your existing Micrometer
registry; the starter does not silently add an Actuator dependency or high-cardinality
metric labels. Use the [Resilience4j integration](RESILIENCE4J.md) for outbound
admission, retries and circuit breakers; do not charge the same inbound
budget twice.

Tests cover disabled/invalid configuration, bean override, mode exclusivity,
route-template aggregation, spoofed headers, repeated account denials, atomic
rollback, async redispatch and 429 behavior. Before rollout, repeat with your
security middleware and actual routing configuration.

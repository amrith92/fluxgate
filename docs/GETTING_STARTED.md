# Getting started

Ratebraid is a Java 17+ **embedded admission-control library**. Instantiate it once per
application/independent quota owner. It does not start a server, create a remote quota
store, or require a control plane. It protects work only if every relevant ingress path
calls it before expensive operations.

## 1. Install

Ratebraid 1.0.0 is available from Maven Central. Use Java 17 or newer.

Gradle consumer (`build.gradle`):

```groovy
repositories {
    mavenCentral()
}
dependencies {
    implementation 'io.github.amrith92:ratebraid-api:1.0.0'
    // Optional; not needed for plain Ratebraid:
    implementation 'io.github.amrith92:ratebraid-resilience4j:1.0.0'
}
```

Maven consumer:

```xml
<dependency>
  <groupId>io.github.amrith92</groupId>
  <artifactId>ratebraid-api</artifactId>
  <version>1.0.0</version>
</dependency>
```

The API artifact resolves core transitively. For Spring Boot, see the
[optional starter](SPRING_BOOT.md). Use a dependency manager to resolve the
runtime dependencies; the library JARs are not standalone executables.

### Build from source (development)

Use a full JDK and the Gradle wrapper from a pinned commit or release tag:

```sh
./gradlew build
```

For testing local changes against a consuming application, follow the
[local publication instructions](RELEASING.md#local-verification). Local
development coordinates are distinct from immutable releases. Add
`mavenLocal()` to the development consumer only, and use the same
`releaseVersion` across all locally published modules.

## 2. Declare independent limits

Save as `limits.yaml` (example numbers, not capacity recommendations):

```yaml
policies:
  - id: checkout-global
    limitPerSecond: 500
    burst: 100
    match: {route: '/checkout'}
    keyBy: [policy]
  - id: checkout-account
    limitPerSecond: 5
    burst: 10
    match: {route: '/checkout'}
    keyBy: ['attribute:account']
  - id: checkout-source
    limitPerSecond: 25
    burst: 50
    match: {route: '/checkout'}
    keyBy: [ip]
```

The request must satisfy all three budgets, in one transaction. A denial does
not spend a permit from the other budgets. Unmatched routes **allow** by design;
configure critical routes explicitly and test coverage of your routing table.
For path templates use a canonical route value agreed with the application.

## 3. Integrate

```java
import io.ratebraid.api.Ratebraid;
import java.nio.file.Path;
import java.util.Map;

record Request(String ip, String route, Map<String, String> attributes)
        implements Ratebraid.RequestContext {}

final class Admission {
    private final Ratebraid gate = Ratebraid.builder()
            .withConfig(Path.of("limits.yaml"))
            .build();

    long retryNanos(String verifiedIp, String verifiedAccount) {
        return gate.checkNanos(new Request(verifiedIp, "/checkout",
                Map.of("account", verifiedAccount)));
    }
}
```

In your HTTP adapter, call the check **once**. Zero means admitted; invoke upstream
work only then. A positive delay means denied; return HTTP 429 and a whole-second
`Retry-After` (round up, not down). Alternatively use `gate.check(context)` once
and read `result.retryAfter().seconds()`. For `Long.MAX_VALUE` or a disabled policy,
the delay is not an actionable reservation: avoid automatic retries and choose an
application-specific response budget.

Never expose an authenticated private account ID, secret, or raw key in rejection
messages or high-cardinality metrics. Do not generate a new gate per request.

## 4. Run the examples

```sh
./gradlew :examples:run --args=resilience4j
./gradlew :examples:run --args=server
curl -i http://127.0.0.1:8080/checkout
curl -i http://127.0.0.1:8080/checkout
```

The Resilience4j example should admit accounts a and b once each and deny
the second a and subsequent c. The HTTP server demo binds loopback, uses a
very small default one-per-second limit and returns 429 under immediate repeated
requests. It is a local demonstration, not a hardened public ingress.

## 5. Choose deployment mode

- **One JVM:** default standalone gate. Initial tokens are available on first contact.
- **Several JVMs with a shared cap:** give each live member an immutable portion of
  the global budget and start empty. No runtime service is needed.
- **Existing authenticated quota allocator:** optionally enable expiring leases
  within each member's preassigned hard ceiling.

Continue with [policy reference](POLICY_REFERENCE.md), [production operations](PRODUCTION_GUIDE.md),
[Resilience4j integration](RESILIENCE4J.md), and [tuning](TUNING_GUIDE.md).

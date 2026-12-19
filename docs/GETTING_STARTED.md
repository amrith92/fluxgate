# Getting started

Ratebraid is a Java 17+ **embedded admission-control library**. Instantiate it once per
application/independent quota owner. It does not start a server, create a remote quota
store, or require a control plane. It protects work only if every relevant ingress path
calls it before expensive operations.

## 1. Install

From a checked-out Ratebraid revision, using a JDK (not only a JRE):

```sh
./gradlew build
./gradlew :core:publishToMavenLocal :api:publishToMavenLocal :adapters:resilience4j:publishToMavenLocal
```

The source build's default version is `1.0.0-SNAPSHOT`; for a reproducible revision use a tag
or pin a commit and set `-PreleaseVersion=<your-version>` on all publishing tasks.
Install all three libraries together so their published dependency coordinates agree.

Gradle consumer (`build.gradle`):

```groovy
repositories {
    mavenLocal() // development only; use your approved artifact repository in production
    mavenCentral()
}
dependencies {
    implementation 'io.github.amrith92:ratebraid-api:1.0.0-SNAPSHOT'
    // Optional; not needed for plain Ratebraid:
    implementation 'io.github.amrith92:ratebraid-resilience4j:1.0.0-SNAPSHOT'
}
```

Maven consumer:

```xml
<dependency>
  <groupId>io.github.amrith92</groupId>
  <artifactId>ratebraid-api</artifactId>
  <version>1.0.0-SNAPSHOT</version>
</dependency>
```

These provisional coordinates refer to **locally published** artifacts, not a claim that the
artifacts are on Maven Central. For deployment, publish the same pinned artifacts
and POM metadata to your organization's approved Maven repository. GitHub release
JARs are thin JARs, not standalone distributions: include their runtime
dependencies as resolved from the Gradle build. Do not add the optional adapter
unless you need it.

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

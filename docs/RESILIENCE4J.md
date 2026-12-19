# Resilience4j integration

The optional `ratebraid-resilience4j` library targets Java 17+ and Resilience4j
2.3.0. It uses the actual Resilience4j checked functional interfaces as well as
standard Java interfaces. No Resilience4j dependency is added to core or API.
Install from the [source-build instructions](GETTING_STARTED.md); to use Retry,
CircuitBreaker or Bulkhead, add those Resilience4j modules at the same version.

```groovy
dependencies {
    implementation 'io.github.amrith92:ratebraid-resilience4j:1.0.0-SNAPSHOT'
    implementation 'io.github.resilience4j:resilience4j-circuitbreaker:2.3.0'
    implementation 'io.github.resilience4j:resilience4j-retry:2.3.0'
    implementation 'io.github.resilience4j:resilience4j-bulkhead:2.3.0'
}
```

## One authoritative admission decision

```java
import io.ratebraid.adapters.resilience4j.RatebraidDecorators;
import io.ratebraid.adapters.resilience4j.RatebraidRejectedException;
import java.util.function.Supplier;

// gate: one long-lived Ratebraid instance
// context: trusted metadata for this request, not a client-supplied identity
Supplier<String> call = RatebraidDecorators.decorateSupplier(
        RatebraidDecorators.forContext(gate, () -> context),
        () -> backend.fetch());
try {
    String result = call.get();
    // return result
} catch (RatebraidRejectedException denied) {
    // HTTP 429; use denied.retryAfter() or denied.retryAfterNanos().
    // Convert to a rounded-up Retry-After value at the transport boundary.
}
```

The context supplier runs per invocation. The adapter is stateless; the gate
owns all permit state. No second check to retrieve a delay. A successful
admission is charged even if upstream throws, times out or is cancelled. The
denied call never starts upstream work.

For reusable functions that receive their request as an argument, use
`RatebraidDecorators.decorateFunction(gate, this::trustedContext, backend::handle)`
once rather than capturing a mutable request. For trusted lower-level callers,
`forBudget(budget, keySupplier)` checks an already bound budget, while
`forBindings(limiter, bindingsSupplier)` preserves independent multi-budget
atomicity. Supply canonical, precomputed keys only; a caller must not skip any
required policy. For the full compiled context path prefer `forContext`.

Other adapters: `decorateRunnable`, `decorateCallable`,
`decorateCheckedSupplier`, `decorateCheckedRunnable`, `decorateCompletionStage`.
The checked methods return `io.github.resilience4j.core.functions` types.

## Correct decorator ordering

If Ratebraid denial is scored as an upstream failure, attackers can trip a
CircuitBreaker themselves. If denial is retried immediately, the retry loop
can amplify overload. Configure denial as a distinct, ignored admission error:

```java
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;

var breaker = CircuitBreaker.of("backend", CircuitBreakerConfig.custom()
        .ignoreExceptions(RatebraidRejectedException.class)
        .build());
var retry = Retry.of("backend", RetryConfig.custom()
        .maxAttempts(2)
        .ignoreExceptions(RatebraidRejectedException.class)
        .build());

Supplier<String> upstream = CircuitBreaker.decorateSupplier(breaker, backend::fetch);
Supplier<String> admitted = RatebraidDecorators.decorateSupplier(
        RatebraidDecorators.forContext(gate, () -> context), upstream);
Supplier<String> call = Retry.decorateSupplier(retry, admitted);
```

Invocation order is Retry → Ratebraid → CircuitBreaker → backend.
Every upstream retry goes through admission again; quota denials do not retry.
The breaker only observes upstream attempts; its ignored-exception configuration
is extra protection if ordering changes. Configure the retry predicate for
idempotent operations and bounded backoff; do not retry non-idempotent operations
by default. Use a Bulkhead inside admission when protecting downstream concurrency.
An open breaker or full bulkhead then consumes an admitted attempt; if your
application wants to avoid that charge, put the relevant interceptor outside
Ratebraid and ensure it releases its permit on Ratebraid denial. No order gives
atomic reservations across independent libraries.

## Asynchronous calls

```java
Supplier<CompletionStage<String>> call = RatebraidDecorators.decorateCompletionStage(
        RatebraidDecorators.forContext(gate, () -> context), backend::fetchAsync);
CompletionStage<String> stage = call.get();
```

Admission is performed synchronously before creating upstream work. Denial returns
a failed stage with `RatebraidRejectedException`; it does not throw the denial
synchronously. The admitted stage is returned unchanged, preserving its cancellation
and completion behavior. Synchronous errors from the admission source or operation
still follow Supplier semantics. When handling asynchronous exceptions, unwrap
`CompletionException`/framework wrappers before mapping the underlying
Ratebraid rejection. Retry delay is advisory, not a booking; do not start sleep or
retry from the adapter. Configure asynchronous Retry/CircuitBreaker decorators
using their completion-stage variants and test exception unwrapping in your stack.

## Contract boundaries

Ratebraid is not a drop-in implementation of Resilience4j's `RateLimiter` registry
interface. That interface also supports waiting, reserving future permissions,
multi-permit requests and mutable runtime configuration. Ratebraid exposes
immediate, one-request admission across multiple independent budgets and will not
pretend those other contracts are equivalent.

- No quota waiting, background scheduler, future reservation, or multi-permit acquisition.
- No `RateLimiterRegistry`, annotation/AOP replacement, Reactor or RxJava operator
  in this module; adapt explicitly at your application's subscription/request boundary.
- Rejections use `RatebraidRejectedException`, not Resilience4j
  `RequestNotPermitted`; configure filters and error mappings accordingly.
- Core metrics remain authoritative; the adapter does not maintain unbounded
  per-key registries or double-count permits in a second limiter.
- Old `Resilience4jAdapter.acquire` / `acquireBindings` remain available.
  The older `tryAcquire` / `retryAfter` pair is same-thread/same-key only, consumes
  its cached result once and must not cross async boundaries. Prefer single-call
  decorators/outcomes for new code.

See the executable `Resilience4jAdapterExample` and adapter module tests for real
checked-functions, Retry, CircuitBreaker and Bulkhead composition.

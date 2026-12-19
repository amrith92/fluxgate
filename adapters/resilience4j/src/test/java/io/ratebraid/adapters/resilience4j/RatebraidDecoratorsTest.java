package io.ratebraid.adapters.resilience4j;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.ratebraid.api.Ratebraid;
import io.ratebraid.core.RatebraidLimiter;
import io.ratebraid.core.policy.CompiledPolicySet;
import io.ratebraid.core.policy.KeyDimension;
import io.ratebraid.core.policy.LimitPolicy;
import io.ratebraid.core.policy.PolicyMatcher;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RatebraidDecoratorsTest {

    private record Context(String ip, String route, Map<String, String> attributes)
            implements Ratebraid.RequestContext {
    }

    private static Ratebraid gate(LimitPolicy... policies) {
        return Ratebraid.builder().withPolicies(List.of(policies)).withSecret("test-secret")
                .withShardCapacity(64).withSketch(2, 1024).build();
    }

    private static LimitPolicy policy(String name, KeyDimension key, double burst) {
        return new LimitPolicy(name, 0.001, burst, 60, PolicyMatcher.scoped(c -> true, List.of(key)));
    }

    private static Context context(String account) {
        return new Context("192.0.2.10", "/test", Map.of("account", account));
    }

    @Test
    void supplierAdmissionIsLazyAndPerInvocation() {
        var gate = gate(policy("aggregate", KeyDimension.policy(), 1));
        var lookups = new AtomicInteger();
        var attempts = new AtomicInteger();
        Supplier<String> call = RatebraidDecorators.decorateSupplier(
                RatebraidDecorators.forContext(gate, () -> {
                    lookups.incrementAndGet();
                    return context("a");
                }), () -> {
                    attempts.incrementAndGet();
                    return "ok";
                });
        assertEquals(0, lookups.get());
        assertEquals("ok", call.get());
        var error = assertThrows(RatebraidRejectedException.class, call::get);
        assertTrue(error.retryAfterNanos() > 0);
        assertEquals(Duration.ofNanos(error.retryAfterNanos()), error.retryAfter());
        assertEquals(2, lookups.get());
        assertEquals(1, attempts.get());
        assertThrows(IllegalArgumentException.class, () -> new RatebraidRejectedException(0));
    }

    @Test
    void sharedFunctionKeepsIndependentKeysAndAtomicRollback() {
        var gate = gate(policy("root", KeyDimension.policy(), 2),
                policy("account", KeyDimension.attribute("account"), 1));
        var calls = new AtomicInteger();
        var guarded = RatebraidDecorators.decorateFunction(gate, RatebraidDecoratorsTest::context,
                (String account) -> calls.incrementAndGet());
        assertEquals(1, guarded.apply("a"));
        assertThrows(RatebraidRejectedException.class, () -> guarded.apply("a"));
        assertEquals(2, guarded.apply("b"));
        assertThrows(RatebraidRejectedException.class, () -> guarded.apply("c"));
        assertEquals(2, calls.get());
    }

    @Test
    void existingBudgetAndBindingsUseSameLedger() {
        var limiter = RatebraidLimiter.builder().withShardCapacity(64).withSketch(2, 1024).build();
        var p = new LimitPolicy("shared", 0.001, 1, 60);
        var budget = limiter.bindPinned(p, 41);
        var admission = RatebraidDecorators.forBudget(budget, () -> 41);
        var bindings = RatebraidDecorators.forBindings(limiter,
                () -> List.of(new CompiledPolicySet.PolicyBinding(p, List.of(41L))));
        assertEquals(0, admission.getAsLong());
        assertTrue(bindings.getAsLong() > 0);
        assertTrue(limiter.checkNanos(41, p, System.nanoTime()) > 0);
    }

    @Test
    void actualResilience4jCircuitBreakerRetryAndBulkheadIgnoreDenials() {
        var gate = gate(policy("aggregate", KeyDimension.policy(), 1));
        var checks = new AtomicInteger();
        var calls = new AtomicInteger();
        var breaker = CircuitBreaker.of("test", CircuitBreakerConfig.custom()
                .ignoreExceptions(RatebraidRejectedException.class).build());
        var retry = Retry.of("test", RetryConfig.custom().maxAttempts(3)
                .ignoreExceptions(RatebraidRejectedException.class).build());
        var bulkhead = Bulkhead.ofDefaults("test");
        LongSupplier admission = () -> {
            checks.incrementAndGet();
            return gate.checkNanos(context("a"));
        };
        Supplier<Integer> upstream = calls::incrementAndGet;
        Supplier<Integer> guarded = RatebraidDecorators.decorateSupplier(admission, upstream);
        var decorated = Retry.decorateSupplier(retry, CircuitBreaker.decorateSupplier(breaker,
                Bulkhead.decorateSupplier(bulkhead, guarded)));
        assertEquals(1, decorated.get());
        assertThrows(RatebraidRejectedException.class, decorated::get);
        assertEquals(2, checks.get());
        assertEquals(1, calls.get());
        assertEquals(0, breaker.getMetrics().getNumberOfFailedCalls());
        assertEquals(1, breaker.getMetrics().getNumberOfSuccessfulCalls());
        assertEquals(bulkhead.getBulkheadConfig().getMaxConcurrentCalls(),
                bulkhead.getMetrics().getAvailableConcurrentCalls());
    }

    @Test
    void checkedDecoratorsWorkWithResilience4jAndPreserveFailures() throws Throwable {
        var breaker = CircuitBreaker.ofDefaults("checked");
        var error = new IOException("upstream");
        var calls = new AtomicInteger();
        var checked = RatebraidDecorators.decorateCheckedSupplier(() -> 0L, () -> {
            calls.incrementAndGet();
            throw error;
        });
        var decorated = CircuitBreaker.decorateCheckedSupplier(breaker, checked);
        assertSame(error, assertThrows(IOException.class, decorated::get));
        assertEquals(1, calls.get());
        var runnable = RatebraidDecorators.decorateCheckedRunnable(() -> 0L, calls::incrementAndGet);
        runnable.run();
        assertEquals(2, calls.get());
        var denied = RatebraidDecorators.decorateCheckedRunnable(() -> 3L, calls::incrementAndGet);
        assertThrows(RatebraidRejectedException.class, denied::run);
        assertEquals(2, calls.get());
    }

    @Test
    void callableAndRunnableDoNotRefundOrSwallowUpstreamFailures() {
        var gate = gate(policy("root", KeyDimension.policy(), 1));
        var admission = RatebraidDecorators.forContext(gate, () -> context("a"));
        var error = new IOException("upstream");
        var callable = RatebraidDecorators.decorateCallable(admission, () -> {
            throw error;
        });
        assertSame(error, assertThrows(IOException.class, callable::call));
        var called = new AtomicInteger();
        var denied = RatebraidDecorators.decorateRunnable(admission, called::incrementAndGet);
        assertThrows(RatebraidRejectedException.class, denied::run);
        RatebraidDecorators.decorateRunnable(() -> 0L, called::incrementAndGet).run();
        assertEquals(1, called.get());
        assertThrows(IllegalStateException.class,
                RatebraidDecorators.decorateSupplier(() -> -1L, () -> "bad")::get);
    }

    @Test
    void asyncDenialDoesNotStartUpstreamAndAdmittedStageIsUnchanged() {
        var calls = new AtomicInteger();
        var stage = new CompletableFuture<String>();
        Supplier<CompletableFuture<String>> upstream = () -> {
            calls.incrementAndGet();
            return stage;
        };
        var denied = RatebraidDecorators.decorateCompletionStage(() -> 42L, upstream);
        var error = assertThrows(CompletionException.class, () -> denied.get().toCompletableFuture().join());
        var rejected = assertInstanceOf(RatebraidRejectedException.class, error.getCause());
        assertEquals(42L, rejected.retryAfterNanos());
        assertEquals(0, calls.get());
        var accepted = RatebraidDecorators.decorateCompletionStage(() -> 0L, upstream);
        assertSame(stage, accepted.get());
        assertFalse(stage.isDone());
        stage.cancel(false);
        assertTrue(stage.isCancelled());
        assertEquals(1, calls.get());
        assertThrows(IllegalStateException.class,
                RatebraidDecorators.decorateCompletionStage(() -> -1L, upstream)::get);
    }

    @Test
    void legacyPairUsesSingleAdmissionAndDoesNotKeepStaleOutcome() {
        var policy = new LimitPolicy("legacy", 0.001, 1, 60);
        var adapter = new Resilience4jAdapter(RatebraidLimiter.builder().withShardCapacity(64)
                .withSketch(2, 1024).build(), key -> policy);
        assertTrue(adapter.tryAcquire(1L));
        assertEquals(Duration.ZERO, adapter.retryAfter(1L));
        assertThrows(IllegalStateException.class, () -> adapter.retryAfter(1L));
        assertFalse(adapter.tryAcquire(1L));
        assertTrue(adapter.retryAfter(1L).toNanos() > 0);
        assertTrue(adapter.tryAcquire(2L));
        assertThrows(IllegalStateException.class, () -> adapter.retryAfter(3L));
        assertThrows(IllegalStateException.class, () -> adapter.retryAfter(2L));
        assertFalse(adapter.acquire(1L).allowed());
        assertFalse(adapter.acquireBindings(List.of(new CompiledPolicySet.PolicyBinding(policy, List.of(1L))))
                .allowed());
    }
}

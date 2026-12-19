package io.fluxgate.adapters.resilience4j;

import io.fluxgate.api.FluxGate;
import io.fluxgate.core.FluxGateLimiter;
import io.fluxgate.core.policy.CompiledPolicySet;
import io.fluxgate.core.policy.KeyDimension;
import io.fluxgate.core.policy.LimitPolicy;
import io.fluxgate.core.policy.PolicyMatcher;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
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

class FluxGateDecoratorsTest {

    private record Context(String ip, String route, Map<String, String> attributes)
            implements FluxGate.RequestContext {
    }

    private static FluxGate gate(LimitPolicy... policies) {
        return FluxGate.builder().withPolicies(List.of(policies)).withSecret("test-secret")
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
        Supplier<String> call = FluxGateDecorators.decorateSupplier(
                FluxGateDecorators.forContext(gate, () -> {
                    lookups.incrementAndGet();
                    return context("a");
                }), () -> {
                    attempts.incrementAndGet();
                    return "ok";
                });
        assertEquals(0, lookups.get());
        assertEquals("ok", call.get());
        var error = assertThrows(FluxGateRejectedException.class, call::get);
        assertTrue(error.retryAfterNanos() > 0);
        assertEquals(Duration.ofNanos(error.retryAfterNanos()), error.retryAfter());
        assertEquals(2, lookups.get());
        assertEquals(1, attempts.get());
        assertThrows(IllegalArgumentException.class, () -> new FluxGateRejectedException(0));
    }

    @Test
    void sharedFunctionKeepsIndependentKeysAndAtomicRollback() {
        var gate = gate(policy("root", KeyDimension.policy(), 2),
                policy("account", KeyDimension.attribute("account"), 1));
        var calls = new AtomicInteger();
        var guarded = FluxGateDecorators.decorateFunction(gate, FluxGateDecoratorsTest::context,
                (String account) -> calls.incrementAndGet());
        assertEquals(1, guarded.apply("a"));
        assertThrows(FluxGateRejectedException.class, () -> guarded.apply("a"));
        assertEquals(2, guarded.apply("b"));
        assertThrows(FluxGateRejectedException.class, () -> guarded.apply("c"));
        assertEquals(2, calls.get());
    }

    @Test
    void existingBudgetAndBindingsUseSameLedger() {
        var limiter = FluxGateLimiter.builder().withShardCapacity(64).withSketch(2, 1024).build();
        var p = new LimitPolicy("shared", 0.001, 1, 60);
        var budget = limiter.bindPinned(p, 41);
        var admission = FluxGateDecorators.forBudget(budget, () -> 41);
        var bindings = FluxGateDecorators.forBindings(limiter,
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
                .ignoreExceptions(FluxGateRejectedException.class).build());
        var retry = Retry.of("test", RetryConfig.custom().maxAttempts(3)
                .ignoreExceptions(FluxGateRejectedException.class).build());
        var bulkhead = Bulkhead.ofDefaults("test");
        LongSupplier admission = () -> {
            checks.incrementAndGet();
            return gate.checkNanos(context("a"));
        };
        Supplier<Integer> upstream = calls::incrementAndGet;
        Supplier<Integer> guarded = FluxGateDecorators.decorateSupplier(admission, upstream);
        var decorated = Retry.decorateSupplier(retry, CircuitBreaker.decorateSupplier(breaker,
                Bulkhead.decorateSupplier(bulkhead, guarded)));
        assertEquals(1, decorated.get());
        assertThrows(FluxGateRejectedException.class, decorated::get);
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
        var checked = FluxGateDecorators.decorateCheckedSupplier(() -> 0L, () -> {
            calls.incrementAndGet();
            throw error;
        });
        var decorated = CircuitBreaker.decorateCheckedSupplier(breaker, checked);
        assertSame(error, assertThrows(IOException.class, decorated::get));
        assertEquals(1, calls.get());
        var runnable = FluxGateDecorators.decorateCheckedRunnable(() -> 0L, calls::incrementAndGet);
        runnable.run();
        assertEquals(2, calls.get());
        var denied = FluxGateDecorators.decorateCheckedRunnable(() -> 3L, calls::incrementAndGet);
        assertThrows(FluxGateRejectedException.class, denied::run);
        assertEquals(2, calls.get());
    }

    @Test
    void callableAndRunnableDoNotRefundOrSwallowUpstreamFailures() {
        var gate = gate(policy("root", KeyDimension.policy(), 1));
        var admission = FluxGateDecorators.forContext(gate, () -> context("a"));
        var error = new IOException("upstream");
        var callable = FluxGateDecorators.decorateCallable(admission, () -> {
            throw error;
        });
        assertSame(error, assertThrows(IOException.class, callable::call));
        var called = new AtomicInteger();
        var denied = FluxGateDecorators.decorateRunnable(admission, called::incrementAndGet);
        assertThrows(FluxGateRejectedException.class, denied::run);
        FluxGateDecorators.decorateRunnable(() -> 0L, called::incrementAndGet).run();
        assertEquals(1, called.get());
        assertThrows(IllegalStateException.class,
                FluxGateDecorators.decorateSupplier(() -> -1L, () -> "bad")::get);
    }

    @Test
    void asyncDenialDoesNotStartUpstreamAndAdmittedStageIsUnchanged() {
        var calls = new AtomicInteger();
        var stage = new CompletableFuture<String>();
        Supplier<CompletableFuture<String>> upstream = () -> {
            calls.incrementAndGet();
            return stage;
        };
        var denied = FluxGateDecorators.decorateCompletionStage(() -> 42L, upstream);
        var error = assertThrows(CompletionException.class, () -> denied.get().toCompletableFuture().join());
        var rejected = assertInstanceOf(FluxGateRejectedException.class, error.getCause());
        assertEquals(42L, rejected.retryAfterNanos());
        assertEquals(0, calls.get());
        var accepted = FluxGateDecorators.decorateCompletionStage(() -> 0L, upstream);
        assertSame(stage, accepted.get());
        assertFalse(stage.isDone());
        stage.cancel(false);
        assertTrue(stage.isCancelled());
        assertEquals(1, calls.get());
        assertThrows(IllegalStateException.class, FluxGateDecorators.decorateCompletionStage(() -> -1L, upstream)::get);
    }

    @Test
    void legacyPairUsesSingleAdmissionAndDoesNotKeepStaleOutcome() {
        var policy = new LimitPolicy("legacy", 0.001, 1, 60);
        var adapter = new Resilience4jAdapter(FluxGateLimiter.builder().withShardCapacity(64)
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

package io.fluxgate.adapters.resilience4j;

import io.fluxgate.core.FluxGateLimiter;
import io.fluxgate.core.FluxGateLimiter.RateLimitOutcome;
import io.fluxgate.core.policy.CompiledPolicySet;
import io.fluxgate.core.policy.LimitPolicy;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Legacy adapter exposing a {@link FluxGateLimiter} through a two-step or single-call contract.
 * This module allows optional integrations to depend on FluxGate without forcing the
 * core module to take a dependency on adapter concerns. Prefer {@link FluxGateDecorators}
 * for Resilience4j-compatible functional decorators.
 */
public final class Resilience4jAdapter {

    private final FluxGateLimiter limiter;
    private final Function<Long, LimitPolicy> policyLookup;
    private final ThreadLocal<CachedOutcome> cachedOutcome = new ThreadLocal<>();

    public Resilience4jAdapter(FluxGateLimiter limiter, Function<Long, LimitPolicy> policyLookup) {
        this.limiter = Objects.requireNonNull(limiter, "limiter");
        this.policyLookup = Objects.requireNonNull(policyLookup, "policyLookup");
    }

    public boolean tryAcquire(long keyHash) {
        RateLimitOutcome outcome = acquire(keyHash);
        cachedOutcome.set(new CachedOutcome(keyHash, outcome));
        return outcome.allowed();
    }

    public Duration retryAfter(long keyHash) {
        CachedOutcome cached = cachedOutcome.get();
        if (cached == null || cached.keyHash() != keyHash) {
            cachedOutcome.remove();
            throw new IllegalStateException("retryAfter requires a preceding tryAcquire for the same key");
        }
        CachedOutcome outcome = cached;
        try {
            if (outcome.outcome().allowed()) {
                return Duration.ZERO;
            }
            return Duration.ofNanos(outcome.outcome().retryAfterNanos());
        } finally {
            cachedOutcome.remove();
        }
    }

    /** Preferred single-call API; no ThreadLocal or accidental quota consumption. */
    public RateLimitOutcome acquire(long keyHash) {
        cachedOutcome.remove();
        LimitPolicy policy = policyLookup.apply(keyHash);
        return limiter.check(keyHash, policy, System.nanoTime());
    }

    /** Compositional adapter entry point using the same transaction as the public API. */
    public RateLimitOutcome acquireBindings(List<CompiledPolicySet.PolicyBinding> bindings) {
        cachedOutcome.remove();
        return limiter.checkBindings(bindings, System.nanoTime());
    }

    private record CachedOutcome(long keyHash, RateLimitOutcome outcome) {
    }
}

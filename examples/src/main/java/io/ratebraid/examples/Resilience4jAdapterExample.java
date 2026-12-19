package io.ratebraid.examples;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.ratebraid.adapters.resilience4j.RatebraidDecorators;
import io.ratebraid.adapters.resilience4j.RatebraidRejectedException;
import io.ratebraid.api.Ratebraid;
import io.ratebraid.core.policy.KeyDimension;
import io.ratebraid.core.policy.LimitPolicy;
import io.ratebraid.core.policy.PolicyMatcher;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** Run with ./gradlew :examples:run --args=resilience4j. */
public final class Resilience4jAdapterExample {

    private Resilience4jAdapterExample() {
    }

    private record Context(String ip, String route, Map<String, String> attributes)
            implements Ratebraid.RequestContext {
    }

    public static void main(String[] args) {
        var root = new LimitPolicy("checkout-route", 0.01, 2, 60,
                PolicyMatcher.scoped(ctx -> true, List.of(KeyDimension.policy())));
        var account = new LimitPolicy("checkout-account", 0.01, 1, 60,
                PolicyMatcher.scoped(ctx -> true, List.of(KeyDimension.attribute("account"))));
        var gate = Ratebraid.builder().withPolicies(List.of(root, account))
                .withShardCapacity(1024).withSketch(2, 4096).build();

        var breaker = CircuitBreaker.of("checkout", CircuitBreakerConfig.custom()
                .ignoreExceptions(RatebraidRejectedException.class).build());
        var retry = Retry.of("checkout", RetryConfig.custom().maxAttempts(2)
                .ignoreExceptions(RatebraidRejectedException.class).build());

        // The breaker wraps only upstream work. Admission is inside Retry, so
        // a retry of an upstream failure spends a new permit.
        Supplier<String> upstream = CircuitBreaker.decorateSupplier(breaker, () -> "checkout payload");

        for (String accountId : List.of("a", "a", "b", "c")) {
            var context = new Context("203.0.113.24", "/checkout", Map.of("account", accountId));
            var guarded = RatebraidDecorators.decorateSupplier(
                    RatebraidDecorators.forContext(gate, () -> context), upstream);
            var call = Retry.decorateSupplier(retry, guarded);
            try {
                System.out.println("Account " + accountId + ": " + call.get());
            } catch (RatebraidRejectedException denied) {
                System.out.println("Account " + accountId + ": HTTP 429, retry after " + denied.retryAfter());
            }
        }
    }
}

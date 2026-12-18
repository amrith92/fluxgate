package io.fluxgate.examples;

import io.fluxgate.adapters.resilience4j.Resilience4jAdapter;
import io.fluxgate.api.FluxGate;
import io.fluxgate.core.FluxGateLimiter;
import io.fluxgate.core.policy.CompiledPolicySet;
import io.fluxgate.core.policy.PolicyCompiler;
import io.fluxgate.core.policy.PolicyContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Demonstrates how to prepare request metadata so FluxGate's Resilience4j adapter can be
 * used inside a decorator or filter chain.
 */
public final class Resilience4jAdapterExample {

    private Resilience4jAdapterExample() {
    }

    public static void main(String[] args) {
        Path policyPath = Path.of("config", "limits.yaml");
        if (!Files.exists(policyPath)) {
            policyPath = Path.of("examples", "config", "limits.yaml");
        }

        CompiledPolicySet policies = PolicyCompiler.fromYaml(policyPath);
        FluxGate fluxGate = FluxGate.builder()
                .withPolicySet(policies)
                .withSecret("resilience4j-demo")
                .build();
        FluxGateLimiter limiter = fluxGate.limiter();

        Resilience4jAdapter adapter = new Resilience4jAdapter(limiter, key -> {
            throw new UnsupportedOperationException("use compositional bindings");
        });

        Supplier<String> upstream = () -> "payload";
        Supplier<String> guarded = () -> {
            var context = new PolicyContext("203.0.113.24", "/checkout", Map.of());
            var outcome = adapter.acquireBindings(policies.bindings(context, "resilience4j-demo"));
            if (!outcome.allowed()) {
                Duration retryAfter = Duration.ofNanos(outcome.retryAfterNanos());
                throw new IllegalStateException("Rate limited, retry after " + retryAfter);
            }
            return upstream.get();
        };

        for (int i = 0; i < 3; i++) {
            try {
                System.out.println("Call " + (i + 1) + ": " + guarded.get());
            } catch (IllegalStateException rateLimited) {
                System.out.println(rateLimited.getMessage());
            }
        }
    }

}

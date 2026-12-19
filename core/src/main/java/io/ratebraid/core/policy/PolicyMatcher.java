package io.ratebraid.core.policy;

/**
 * Functional contract for compiled policy matchers. Implementations evaluate request
 * attributes against efficient data structures such as tries to ensure microsecond-level
 * latency under load.
 */
@FunctionalInterface
public interface PolicyMatcher {

    PolicyMatchResult evaluate(PolicyContext context);

    default boolean matches(PolicyContext context) {
        return evaluate(context).matched();
    }

    /** Compile independent scopes without building a KeyContext graph on every request. */
    static PolicyMatcher scoped(java.util.function.Predicate<PolicyContext> predicate,
                                java.util.List<KeyDimension> dimensions) {
        return new ScopedPolicyMatcher(predicate, dimensions);
    }

    static PolicyMatcher always() {
        return scoped(ctx -> true, java.util.List.of(KeyDimension.policy()));
    }
}

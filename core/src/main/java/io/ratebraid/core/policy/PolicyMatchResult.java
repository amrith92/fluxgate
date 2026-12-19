package io.ratebraid.core.policy;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Result returned by a compiled matcher. When {@link #matched()} is {@code true} the
 * accompanying {@link KeyContext} list captures every key dimension combination that must be
 * evaluated for the policy.
 */
public record PolicyMatchResult(boolean matched, List<KeyContext> keyContexts) {

    private static final int MAX_CONTEXTS = 256;
    private static final PolicyMatchResult POLICY_ONLY = new PolicyMatchResult(true, List.of(KeyContext.empty()));
    private static final PolicyMatchResult NOT_MATCHED = new PolicyMatchResult(false, List.of());

    public PolicyMatchResult {
        keyContexts = keyContexts == null ? List.of() : keyContexts.size() <= 1
                ? List.copyOf(keyContexts) : List.copyOf(new LinkedHashSet<>(keyContexts));
        if (keyContexts.size() > MAX_CONTEXTS) {
            throw new IllegalArgumentException("too many policy key contexts");
        }
        if (matched && keyContexts.isEmpty()) {
            keyContexts = List.of(KeyContext.empty());
        }
    }

    public static PolicyMatchResult policyOnly() {
        return POLICY_ONLY;
    }

    public static PolicyMatchResult matched(KeyContext context) {
        if (context.dimensions().isEmpty()) {
            return POLICY_ONLY;
        }
        return new PolicyMatchResult(true, List.of(context));
    }

    public static PolicyMatchResult matched(List<KeyContext> contexts) {
        if (contexts == null || contexts.isEmpty()) {
            return new PolicyMatchResult(true, List.of(KeyContext.empty()));
        }
        return new PolicyMatchResult(true, contexts);
    }

    public static PolicyMatchResult aggregateAll(List<PolicyMatchResult> results) {
        List<KeyContext> contexts = new ArrayList<>();
        contexts.add(KeyContext.empty());
        for (PolicyMatchResult result : results) {
            if (!result.matched()) {
                return notMatched();
            }
            contexts = combine(contexts, result.keyContexts());
            if (contexts.isEmpty()) {
                // All predicates matched but their dimensions cannot form one tuple.
                // Fall back to policy scope, never silently skip a matching policy.
                contexts = List.of(KeyContext.empty());
            }
        }
        return new PolicyMatchResult(true, contexts);
    }

    public static PolicyMatchResult notMatched() {
        return NOT_MATCHED;
    }

    public static PolicyMatchResult union(List<PolicyMatchResult> results) {
        List<KeyContext> contexts = new ArrayList<>();
        boolean matched = false;
        for (PolicyMatchResult result : results) {
            if (result.matched()) {
                matched = true;
                contexts.addAll(result.keyContexts());
                if (contexts.size() > MAX_CONTEXTS) {
                    throw new IllegalArgumentException("too many policy key contexts");
                }
            }
        }
        if (!matched) {
            return notMatched();
        }
        if (contexts.isEmpty()) {
            return new PolicyMatchResult(true, List.of(KeyContext.empty()));
        }
        return new PolicyMatchResult(true, contexts);
    }

    private static List<KeyContext> combine(List<KeyContext> left, List<KeyContext> right) {
        if (left.isEmpty() || right.isEmpty()) {
            return List.of();
        }
        List<KeyContext> combined = new ArrayList<>();
        for (KeyContext l : left) {
            for (KeyContext r : right) {
                l.merge(r).ifPresent(combined::add);
                if (combined.size() > MAX_CONTEXTS) {
                    throw new IllegalArgumentException("too many policy key contexts");
                }
            }
        }
        return combined;
    }

}

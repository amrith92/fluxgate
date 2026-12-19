package io.ratebraid.core.policy;

import io.ratebraid.core.AdmissionLanes;
import io.ratebraid.core.RatebraidLimiter;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import javax.crypto.Mac;

/**
 * Immutable container for compiled policies. Provides evaluation helpers that walk the
 * matcher graph and produce per-policy decisions without additional allocation.
 */
public record CompiledPolicySet(List<LimitPolicy> policies) {

    public CompiledPolicySet {
        policies = List.copyOf(policies);
        var ids = new HashSet<String>();
        for (LimitPolicy policy : policies) {
            if (!ids.add(policy.id())) {
                throw new IllegalArgumentException("duplicate policy ID: " + policy.id());
            }
        }
    }

    public List<PolicyDecision> evaluate(PolicyContext context) {
        List<PolicyDecision> results = new ArrayList<>(policies.size());
        for (LimitPolicy policy : policies) {
            boolean matched = policy.matcher().matches(context);
            results.add(new PolicyDecision(policy.id(), matched));
        }
        return results;
    }

    public Optional<LimitPolicy> firstMatch(PolicyContext context) {
        for (LimitPolicy policy : policies) {
            if (policy.matcher().matches(context)) {
                return Optional.of(policy);
            }
        }
        return Optional.empty();
    }

    public static CompiledPolicySet of(Collection<LimitPolicy> policies) {
        return new CompiledPolicySet(List.copyOf(policies));
    }

    public List<PolicyBinding> bindings(PolicyContext context, String secret) {
        return bindings(context, () -> KeyBuilder.newMac(secret));
    }

    /** Reuses a service-bound factory while keeping each request's digest independent. */
    public List<PolicyBinding> bindingsWithHasher(PolicyContext context, KeyHasher hasher) {
        return bindings(context, hasher::newSession);
    }

    private List<PolicyBinding> bindings(PolicyContext context, java.util.function.Supplier<Mac> factory) {
        List<PolicyBinding> bindings = new ArrayList<>();
        Mac mac = null;
        for (LimitPolicy policy : policies) {
            PolicyMatchResult result = policy.matcher().evaluate(context);
            if (!result.matched()) {
                continue;
            }
            if (mac == null) {
                mac = factory.get();
            }
            List<Long> keys = PolicyKeyBuilder.buildKeys(policy.id(), result, mac);
            if (!keys.isEmpty()) {
                bindings.add(new PolicyBinding(policy, keys));
            }
        }
        return bindings;
    }

    /** Compile per-policy handles and invariant HMAC bytes once, without changing matching semantics. */
    public AdmissionPlan admissionPlan(RatebraidLimiter limiter, KeyHasher hasher) {
        return new AdmissionPlan(limiter, hasher, policies, Set.of());
    }

    /**
     * Compile on a fresh limiter built with {@code withPolicies(List.of())}.
     * Do not pre-register this policy set. With a
     * static conservation ledger and no escrow, reserve provably redundant YAML
     * aggregates as virtual IDs. Unsupported modes keep all physical budgets.
     * The full logical policy list, evaluation and bindings remain unchanged.
     * Use sessions from this plan for admission. Replaying logical bindings
     * against a virtual ID is rejected.
     */
    public AdmissionPlan optimizedAdmissionPlan(RatebraidLimiter limiter, KeyHasher hasher) {
        var certificate = new Certificate(policies, hasher, limiter.supportsBudgetElimination());
        limiter.installCompiledPolicies(certificate);
        var eliminated = certificate.groups.keySet().stream().map(LimitPolicy::id)
                .collect(Collectors.toUnmodifiableSet());
        return new AdmissionPlan(limiter, hasher, certificate.physical, eliminated);
    }

    /** Only the compiler can construct a coverage certificate. */
    public static final class Certificate {
        private final List<LimitPolicy> physical;
        private final Map<LimitPolicy, List<AdmissionLanes.Lane>> groups;

        private Certificate(List<LimitPolicy> policies, KeyHasher hasher, boolean enabled) {
            groups = enabled ? Map.copyOf(BudgetElimination.prove(policies, hasher)) : Map.of();
            var virtual = groups.keySet().stream().map(LimitPolicy::id).collect(Collectors.toSet());
            physical = policies.stream().filter(p -> !virtual.contains(p.id())).toList();
        }

        public List<LimitPolicy> physical() {
            return physical;
        }

        public Map<LimitPolicy, List<AdmissionLanes.Lane>> groups() {
            return groups;
        }
    }

    public static final class AdmissionPlan {
        private final RatebraidLimiter limiter;
        private final KeyHasher hasher;
        private final Entry[] entries;
        private final Set<String> eliminatedPolicyIds;

        private AdmissionPlan(RatebraidLimiter limiter, KeyHasher hasher, List<LimitPolicy> policies,
                              Set<String> eliminatedPolicyIds) {
            this.eliminatedPolicyIds = eliminatedPolicyIds;
            this.limiter = limiter;
            this.hasher = hasher;
            this.entries = new Entry[policies.size()];
            for (int i = 0; i < entries.length; i++) {
                Entry entry = new Entry(policies.get(i), hasher);
                entries[i] = entry;
                // Establish the canonical aggregate before generic callers can
                // create an incompatible ledger. Unseen dynamic keys remain keyed.
                if (limiter.localEscrowEnabled() && (entry.aggregateScope || entry.scopes == null)) {
                    entry.budget = limiter.bindPinned(entry.policy, entry.aggregate);
                }
            }
        }

        /** Immutable set of logical aggregates with no physical debit in this plan. */
        public Set<String> eliminatedPolicyIds() {
            return eliminatedPolicyIds;
        }

        public AdmissionSession newSession() {
            return new AdmissionSession(this, -1);
        }

        public AdmissionSession newSession(int worker) {
            if (worker < 0) {
                throw new IllegalArgumentException("invalid local escrow worker");
            }
            return new AdmissionSession(this, worker);
        }
    }

    private static final class Entry {
        private final LimitPolicy policy;
        private final ScopeHash[] scopes;
        private final long aggregate;
        private final boolean aggregateScope;
        private final byte[] policyPair;
        private volatile RatebraidLimiter.Budget budget;

        Entry(LimitPolicy policy, KeyHasher hasher) {
            this.policy = policy;
            this.aggregate = KeyBuilder.of().policy(policy.id()).buildHash(hasher.newSession());
            this.policyPair = ScopeHash.pair("policy:", policy.id());
            if (policy.matcher() instanceof ScopedPolicyMatcher matcher) {
                aggregateScope = matcher.dimensions().stream().anyMatch(d -> d.type() == KeyDimensionType.POLICY);
                scopes = new ScopeHash[matcher.dimensions().size()];
                for (int i = 0; i < scopes.length; i++) {
                    scopes[i] = new ScopeHash(policy.id(), matcher.dimensions().get(i), hasher);
                }
            } else {
                scopes = null;
                aggregateScope = false;
            }
        }

        long legacyKey(KeyContext key, ScopeHash.Session hasher) {
            if (key.dimensions().isEmpty()) {
                return aggregate;
            }
            if (key.dimensions().size() != 1) {
                return PolicyKeyBuilder.hashContext(policy.id(), key, hasher.mac());
            }
            var dimensionEntry = key.dimensions().entrySet().iterator().next();
            KeyDimension dimension = dimensionEntry.getKey();
            String value = dimensionEntry.getValue();
            if (dimension.type() == KeyDimensionType.POLICY) {
                if (!policy.id().equals(value)) {
                    throw new IllegalArgumentException("policy dimension cannot override policy ID");
                }
                return aggregate;
            }
            if (dimension.type() == KeyDimensionType.IP) {
                value = PatriciaTrie.canonical(value);
            } else if (dimension.type() == KeyDimensionType.ROUTE) {
                value = value.startsWith("/") && !value.endsWith("/") || value.equals("/")
                        ? value : "/" + RouteTrie.normalize(value);
            } else if (dimension.type() == KeyDimensionType.MISSING) {
                value = "";
            }
            return value == null ? aggregate : hasher.hashDynamic(policyPair, ScopeHash.fieldName(dimension), value);
        }

        RatebraidLimiter.Budget budget(RatebraidLimiter limiter) {
            RatebraidLimiter.Budget current = budget;
            if (current == null) {
                synchronized (this) {
                    current = budget;
                    if (current == null) {
                        current = aggregateScope ? limiter.bindPinned(policy, aggregate) : limiter.bind(policy);
                        budget = current;
                    }
                }
            }
            return current;
        }
    }

    /** Exclusive caller-owned scratch. No request contexts or raw identities are retained. */
    public static final class AdmissionSession {
        private final AdmissionPlan plan;
        private final ScopeHash.Session hasher;
        private final RatebraidLimiter.AdmissionBatch batch;
        private boolean busy;

        private AdmissionSession(AdmissionPlan plan, int worker) {
            this.plan = plan;
            this.hasher = new ScopeHash.Session(plan.hasher);
            this.batch = worker < 0 ? plan.limiter.newBatch() : plan.limiter.newBatch(worker);
        }

        public long checkNanos(PolicyContext context, long nowNanos) {
            if (busy) {
                throw new IllegalStateException("admission session is not reentrant");
            }
            busy = true;
            try {
                for (Entry entry : plan.entries) {
                    if (entry.scopes != null) {
                        if (!entry.policy.matcher().matches(context)) {
                            continue;
                        }
                        var budget = entry.budget(plan.limiter);
                        for (ScopeHash scope : entry.scopes) {
                            if (scope.dimension().type() == KeyDimensionType.ROUTE_GROUP
                                    && !context.routeGroups().isEmpty()) {
                                for (int i = 0; i < context.routeGroups().size(); i++) {
                                    batch.add(budget, scope.key(context.routeGroups().get(i), hasher));
                                }
                            } else {
                                batch.add(budget, scope.key(context, hasher));
                            }
                        }
                    } else {
                        // Legacy/custom matchers may return arbitrary key-context tuples.
                        var result = entry.policy.matcher().evaluate(context);
                        if (!result.matched()) {
                            continue;
                        }
                        var budget = entry.budget(plan.limiter);
                        for (int i = 0; i < result.keyContexts().size(); i++) {
                            KeyContext key = result.keyContexts().get(i);
                            batch.add(budget, entry.legacyKey(key, hasher));
                        }
                    }
                }
                return batch.checkNanos(nowNanos);
            } catch (RuntimeException | Error e) {
                hasher.reset();
                throw e;
            } finally {
                batch.clear();
                busy = false;
            }
        }
    }

    public record PolicyBinding(LimitPolicy policy, List<Long> keys) {
        public PolicyBinding {
            keys = List.copyOf(keys);
        }
    }
}

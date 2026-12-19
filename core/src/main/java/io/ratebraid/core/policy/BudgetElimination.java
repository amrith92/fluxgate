package io.ratebraid.core.policy;

import io.ratebraid.core.AdmissionLanes;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Build a static certificate for each omitted aggregate. No per-request work. */
final class BudgetElimination {

    // Identity is intentional. Each YAML declaration creates a fresh group,
    // even when two declarations have identical predicates and class counts.
    static final class Coverage {
        private final Object selector;
        private final int count;

        Coverage(Object selector, int count) {
            this.selector = selector;
            this.count = count;
        }
    }

    private record Envelope(Object selector, List<LimitPolicy> policies, BigDecimal rate, long burst) {
        List<AdmissionLanes.Lane> lanes(KeyHasher hasher) {
            return policies.stream().map(policy -> new AdmissionLanes.Lane(policy,
                    KeyBuilder.of().policy(policy.id()).buildHash(hasher.newSession()))).toList();
        }
    }

    private BudgetElimination() {
    }

    static Map<LimitPolicy, List<AdmissionLanes.Lane>> prove(List<LimitPolicy> policies, KeyHasher hasher) {
        Map<Coverage, List<LimitPolicy>> groups = new LinkedHashMap<>();
        for (var policy : policies) {
            if (policy.matcher() instanceof ScopedPolicyMatcher matcher && matcher.coverage() != null) {
                groups.computeIfAbsent(matcher.coverage(), unused -> new ArrayList<>()).add(policy);
            }
        }
        List<Envelope> envelopes = new ArrayList<>();
        groups.forEach((coverage, group) -> {
            if (group.size() != coverage.count) {
                return;
            }
            // CompiledPolicySet.of can drop classes, or reuse one matcher with
            // another ID. Require each generated predicate exactly once.
            var seen = new HashSet<PolicyMatcher>();
            BigDecimal rate = BigDecimal.ZERO;
            long burst = 0;
            for (var policy : group) {
                if (!seen.add(policy.matcher()) || policy.limitPerSecond() <= 0 || policy.burstTokens() < 1) {
                    return;
                }
                // Exact binary64 values. Scaling by a common static share and
                // flooring each child cannot increase either sum past its parent.
                rate = rate.add(new BigDecimal(policy.limitPerSecond()));
                burst += (long) Math.floor(policy.burstTokens());
            }
            envelopes.add(new Envelope(coverage.selector, group, rate, burst));
        });

        // In ascending rate order, the smallest physical burst seen for the
        // same predicate is a sufficient witness. Resolve ties in favour of a
        // complete partition, then declaration order. Never chain virtual IDs.
        envelopes.sort(Comparator.comparing(Envelope::rate).thenComparingLong(Envelope::burst)
                .thenComparing(e -> e.policies.size() == 1));
        Map<Object, Envelope> best = new HashMap<>();
        Map<LimitPolicy, List<AdmissionLanes.Lane>> result = new LinkedHashMap<>();
        for (var envelope : envelopes) {
            var witness = best.get(envelope.selector);
            if (witness == null || envelope.burst < witness.burst) {
                best.put(envelope.selector, envelope);
            } else if (envelope.policies.size() == 1) {
                result.put(envelope.policies.get(0), witness.lanes(hasher));
            }
        }
        return result;
    }
}

package io.ratebraid.core.policy;

import io.ratebraid.core.RatebraidLimiter;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BudgetEliminationTest {

    private static final KeyHasher HASHER = new KeyHasher("compiler-test");
    private static final String PARTITION = """
            policies:
              - id: envelope
                keyBy: [policy]
                limitPerSecond: 80
                burst: 16
                match: {all: [{route: '/reset/**'}, {not: {geo: US}}]}
              - id: lanes
                limitPerSecond: 80
                burst: 16
                match: {all: [{route: '/reset/**'}, {not: {geo: US}}]}
                partition:
                  attribute: tier
                  shares: {user: 0.5, open: 0.25, partner: 0.25}
                  fallback: open
            """;

    private static RatebraidLimiter.Builder builder() {
        return RatebraidLimiter.builder().withPolicies(List.of()).withConservationLedger().withSketch(2, 2048);
    }

    private static CompiledPolicySet compile(String yaml) {
        return PolicyCompiler.fromYaml(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    }

    private static PolicyContext context(String tier) {
        return new PolicyContext(null, "/reset/1", tier == null ? Map.of() : Map.of("tier", tier));
    }

    @Test
    void collapsedChildSpendsExactlyOneBurstUnderContention() throws Exception {
        for (var config : List.of(builder(), builder().withPinnedWaitSpins(0))) {
            var plan = compile(PARTITION).optimizedAdmissionPlan(config.build(), HASHER);
            assertEquals(Set.of("envelope"), plan.eliminatedPolicyIds());
            var start = new CountDownLatch(1);
            var pool = Executors.newFixedThreadPool(4);
            var results = new java.util.ArrayList<Future<Integer>>();
            try {
                for (int i = 0; i < 4; i++) {
                    results.add(pool.submit(() -> {
                        var session = plan.newSession();
                        var request = context("user");
                        int admitted = 0;
                        start.await();
                        for (int j = 0; j < 1000; j++) {
                            if (session.checkNanos(request, 0) == 0) {
                                admitted++;
                            }
                        }
                        return admitted;
                    }));
                }
                start.countDown();
                int total = 0;
                for (var result : results) {
                    total += result.get(10, TimeUnit.SECONDS);
                }
                assertEquals(8, total);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void closedPartitionMaintainsAdmissionsAtStaticSharesAndBothStartModes() {
        var set = compile(PARTITION);
        PolicyContext[] requests = {context(null), context("unknown"), context("user"), context("partner"),
                new PolicyContext(null, "/health", Map.of()), context("user")};
        for (double share : new double[]{1.0, 0.5, 0.32}) {
            for (boolean empty : new boolean[]{true, false}) {
                var baseline = builder().withPolicySet(set).withQuotaShare(share).withEmptyStart(empty).build();
                var optimized = builder().withQuotaShare(share).withEmptyStart(empty).build();
                var physical = set.admissionPlan(baseline, HASHER);
                var plan = set.optimizedAdmissionPlan(optimized, HASHER);
                assertTrue(physical.eliminatedPolicyIds().isEmpty());
                assertEquals(Set.of("envelope"), plan.eliminatedPolicyIds());
                assertEquals(3, optimized.policies().size());
                var expected = physical.newSession();
                var actual = plan.newSession();
                for (int i = 0; i < 10_000; i++) {
                    long now = i / 16 * 211_000_000L;
                    var request = requests[i % requests.length];
                    assertEquals(expected.checkNanos(request, now) == 0, actual.checkNanos(request, now) == 0);
                }
            }
        }
    }

    @Test
    void virtualIdsAndWitnessesAreFencedEvenOnOtherAdmissionPaths() {
        var set = compile(PARTITION);
        var limiter = builder().withMaxPolicies(4).build();
        set.optimizedAdmissionPlan(limiter, HASHER);
        var bindings = set.bindingsWithHasher(context(null), HASHER);
        assertEquals(2, bindings.size());
        assertEquals("envelope", set.firstMatch(context(null)).orElseThrow().id());
        assertThrows(IllegalArgumentException.class, () -> limiter.checkBindings(bindings, 0));
        assertThrows(IllegalArgumentException.class, () -> limiter.bind(bindings.get(0).policy()));
        var lane = bindings.get(1);
        long key = lane.keys().get(0);
        assertThrows(IllegalArgumentException.class, () -> limiter.checkNanos(key + 1, lane.policy(), 0));
        assertEquals(0L, limiter.checkNanos(key, lane.policy(), 0));
        assertThrows(IllegalArgumentException.class, () -> limiter.registerPolicy(new LimitPolicy("more", 1, 1, 60)));
        assertThrows(IllegalArgumentException.class, () -> set.optimizedAdmissionPlan(limiter, HASHER));

        for (var policy : set.policies()) {
            var occupied = builder().build();
            occupied.registerPolicy(policy);
            assertThrows(IllegalArgumentException.class, () -> set.optimizedAdmissionPlan(occupied, HASHER));
            assertEquals(1, occupied.policies().size());
        }
    }

    @Test
    void denialByAnIndependentMandatoryBudgetDoesNotConsumeTheFallbackLane() {
        var set = compile(PARTITION + """
              - id: account
                limitPerSecond: 1
                burst: 1
                keyBy: ['attribute:account']
            """);
        var plan = set.optimizedAdmissionPlan(builder().build(), HASHER);
        assertEquals(Set.of("envelope"), plan.eliminatedPolicyIds());
        var session = plan.newSession();
        for (int i = 0; i < 4; i++) {
            var request = new PolicyContext(null, "/reset/1", Map.of("account", "account" + i));
            assertEquals(0L, session.checkNanos(request, 0));
            assertTrue(session.checkNanos(request, 0) > 0L);
        }
        assertTrue(session.checkNanos(context("unknown"), 0) > 0);
        assertEquals(0L, session.checkNanos(context("user"), 0));
    }

    @Test
    void onlyACompleteGroupOfDistinctClassPredicatesCanProveCoverage() {
        var policies = compile(PARTITION).policies();
        var first = policies.get(1);
        var duplicate = new LimitPolicy("other", 1, 1, 60, first.matcher());
        var unrelated = compile(PARTITION).policies().get(3);
        for (var subset : List.of(policies.subList(0, 3),
                List.of(policies.get(0), first, policies.get(2), duplicate),
                List.of(policies.get(0), first, policies.get(2), unrelated))) {
            assertTrue(CompiledPolicySet.of(subset).optimizedAdmissionPlan(builder().build(), HASHER)
                    .eliminatedPolicyIds().isEmpty());
        }
    }

    @Test
    void rateAndBurstMustBothDominateOnTheSamePredicate() {
        for (var source : List.of(PARTITION.replaceFirst("80", "79.99999999999999"),
                PARTITION.replaceFirst("16", "15.9"),
                PARTITION.replaceFirst("US", "IN"),
                PARTITION.replaceFirst("keyBy: \\[policy\\]", "keyBy: [policy, ip]"),
                PARTITION.replace("open: 0.25", "open: 0.001"),
                PARTITION.replace("partition:",
                        "keyBy: [policy, routeGroup]\n    partition:"))) {
            assertTrue(compile(source).optimizedAdmissionPlan(builder().build(), HASHER)
                    .eliminatedPolicyIds().isEmpty());
        }
    }

    @Test
    void aSinglePhysicalWitnessCanDominateMultipleAggregatesButNoCustomOrImplicitKeys() {
        var policies = compile("""
                policies:
                  - {id: one, limitPerSecond: 20, burst: 4, keyBy: [policy]}
                  - {id: two, limitPerSecond: 15, burst: 6, keyBy: [policy]}
                  - {id: three, limitPerSecond: 15, burst: 4, keyBy: [policy]}
                  - {id: four, limitPerSecond: 15, burst: 4, keyBy: [policy]}
                  - {id: five, limitPerSecond: 1, burst: 20, keyBy: [policy]}
                  - {id: implicit, limitPerSecond: 1, burst: 1}
                """).policies();
        var all = new java.util.ArrayList<>(policies);
        all.add(new LimitPolicy("custom", 1, 1, 60, PolicyMatcher.scoped(ctx -> true, List.of(KeyDimension.policy()))));
        var plan = CompiledPolicySet.of(all).optimizedAdmissionPlan(builder().build(), HASHER);
        assertEquals(Set.of("one", "two", "four"), plan.eliminatedPolicyIds());
        assertThrows(UnsupportedOperationException.class, () -> plan.eliminatedPolicyIds().clear());
    }

    @Test
    void recursiveMatchAliasesFailBeforeSelectorHashing() {
        for (var cycle : List.of("&cycle [*cycle]", "&cycle {all: [*cycle]}")) {
            assertThrows(IllegalArgumentException.class,
                    () -> compile("policies: [{id: x, keyBy: [policy], match: " + cycle + "}]"));
        }
    }

    @Test
    void leasedAndEscrowPlansKeepAllPhysicalBudgets() {
        var policies = compile(PARTITION);
        for (var limiter : List.of(builder().withLeasedQuotaShare(1).build(),
                builder().withConservationEscrow(2).build(), builder().withLocalEscrow(2, 0, false).build())) {
            var plan = policies.optimizedAdmissionPlan(limiter, HASHER);
            assertTrue(plan.eliminatedPolicyIds().isEmpty());
            assertEquals(policies.policies().size(), limiter.policies().size());
        }
    }

    @Test
    void lateRegistryFailureLeavesNoFencesOrPartialPolicies() {
        var set = compile(PARTITION + """
              - {id: extra, limitPerSecond: 4, burst: 2, keyBy: [ip]}
            """);
        var gate = builder().withMaxPolicies(4).build();
        assertThrows(IllegalArgumentException.class, () -> set.optimizedAdmissionPlan(gate, HASHER));
        assertTrue(gate.policies().isEmpty());
        gate.registerPolicy(set.policies().get(0));
        var occupied = builder().build();
        occupied.registerPolicy(set.policies().get(4));
        assertThrows(IllegalArgumentException.class, () -> set.optimizedAdmissionPlan(occupied, HASHER));
        assertEquals(1, occupied.policies().size());
        occupied.registerPolicy(set.policies().get(0));
    }
}

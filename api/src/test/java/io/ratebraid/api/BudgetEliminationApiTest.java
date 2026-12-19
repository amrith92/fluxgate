package io.ratebraid.api;

import io.ratebraid.core.policy.PolicyContext;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BudgetEliminationApiTest {
    private static Ratebraid.Builder builder() {
        String yaml = """
                policies:
                  - {id: default, keyBy: [policy], limitPerSecond: 10, burst: 2}
                  - {id: physical, keyBy: [policy], limitPerSecond: 5, burst: 1}
                """;
        return Ratebraid.builder().withMaxPolicies(2)
                .withConfig(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void facadePreservesLogicalPoliciesAndUsesOnlyConfiguredIds() {
        var gate = builder().withBudgetElimination().build();
        assertEquals(Set.of("default"), gate.eliminatedPolicyIds());
        assertEquals(1, gate.limiter().policies().size());
        assertEquals(2, gate.evaluatePolicies(new Ratebraid.RequestContext() {
            public String ip() {
                return null;
            }

            public String route() {
                return "/";
            }
        }).size());
        var session = gate.newAdmissionSession();
        var request = new PolicyContext(null, "/", Map.of());
        assertEquals(0, session.checkNanos(request, 0));
        assertEquals(200_000_000L, session.checkNanos(request, 0));
        assertTrue(builder().withConservationLedger().build().eliminatedPolicyIds().isEmpty());
        var leased = builder().withBudgetElimination().withLeasedQuotaShare(1).build();
        assertTrue(leased.eliminatedPolicyIds().isEmpty());
        assertEquals(2, leased.limiter().policies().size());
        assertEquals(Long.MAX_VALUE, leased.newAdmissionSession().checkNanos(request, 0));
    }
}

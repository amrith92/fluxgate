package io.ratebraid.api;

import io.ratebraid.core.adaptive.StaticQuotaPlan;
import io.ratebraid.core.policy.CompiledPolicySet;
import io.ratebraid.core.policy.KeyBuilder;
import io.ratebraid.core.policy.LimitPolicy;
import io.ratebraid.core.policy.PolicyContext;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RatebraidBuilderTest {

    @Test
    void builderUsesDefaultsWhenNoPoliciesProvided() {
        Ratebraid fg = Ratebraid.builder()
                .withSecret("s")
                .build();

        // default policies should be present in the underlying limiter
        assertThat(fg.limiter().policies()).isNotEmpty();
        boolean hasDefault = fg.limiter().policies().stream().anyMatch(p -> "default".equals(p.id()));
        assertThat(hasDefault).isTrue();
    }

    @Test
    void withConfigPathLoadsPoliciesFromYamlFile() throws Exception {
        String yaml = "policies:\n  - id: from-file\n    limitPerSecond: 2\n    burst: 2\n    windowSeconds: 10\n";
        Path tmp = Files.createTempFile("policies", ".yml");
        Files.writeString(tmp, yaml);

        Ratebraid fg = Ratebraid.builder()
                .withConfig(tmp)
                .withSecret("s")
                .build();

        assertThat(fg.limiter().policies()).anyMatch(p -> "from-file".equals(p.id()));

        // cleanup
        Files.deleteIfExists(tmp);
    }

    @Test
    void withConfigInputStreamLoadsPoliciesFromStream() {
        String yaml = "policies:\n  - id: from-stream\n    limitPerSecond: 3\n    burst: 3\n    windowSeconds: 5\n";
        InputStream in = new ByteArrayInputStream(yaml.getBytes());

        Ratebraid fg = Ratebraid.builder()
                .withConfig(in)
                .withSecret("s")
                .build();

        assertThat(fg.limiter().policies()).anyMatch(p -> "from-stream".equals(p.id()));
    }

    @Test
    void withSecretRejectsNull() {
        Ratebraid.Builder b = Ratebraid.builder();
        assertThrows(NullPointerException.class, () -> b.withSecret(null));
    }

    @Test
    void builderWithEmptyPoliciesLeadsToAllowOnCheck() {
        Ratebraid fg = Ratebraid.builder()
                .withPolicies(List.of())
                .withSecret("s")
                .build();

        Ratebraid.RequestContext ctx = new SimpleContext("1.2.3.4", "/x");
        RateLimitResult res = fg.check(ctx);
        assertThat(res.isAllowed()).isTrue();
    }

    @Test
    void builderMutatorsChainAndLimiterAccessible() {
        Ratebraid fg = Ratebraid.builder()
                .withShardCapacity(123)
                .withSketch(2, 32)
                .withRotationPeriod(Duration.ofMillis(500))
                .withSecret("s")
                .build();

        // ensure limiter is accessible and non-null
        assertThat(fg.limiter()).isNotNull();
    }

    @Test
    void staticPlanAndEmptyStartRequireNoCoordinator() {
        var plan = StaticQuotaPlan.weighted(Map.of("a", 1L, "b", 1L));
        var fg = Ratebraid.builder().withPolicySet(CompiledPolicySet.of(List.of(new LimitPolicy("p", 2, 2, 60))))
                .withStaticQuotaPlan(plan, "b").withEmptyStart(true).withMaxPolicies(2).build();
        assertThat(fg.limiter().quotaShare(0)).isEqualTo(0.5);
        var ctx = new SimpleContext("127.0.0.1", "/x");
        assertThat(fg.evaluatePolicies(ctx)).hasSize(1);
        assertThat(fg.check(ctx).isAllowed()).isFalse();
    }

    @Test
    void leasedModeIsExplicitAndQuotaShareCanRestoreLocalMode() {
        var ctx = new SimpleContext("127.0.0.1", "/x");
        var leased = Ratebraid.builder().withLeasedQuotaShare(1d).build();
        assertThat(leased.check(ctx).isAllowed()).isFalse();
        var local = Ratebraid.builder().withLeasedQuotaShare(1d).withQuotaShare(1d).build();
        assertThat(local.check(ctx).isAllowed()).isTrue();
        assertThrows(IllegalArgumentException.class, () -> Ratebraid.builder().withSecret(""));
    }

    @Test
    void primitiveAndReusableSessionShareTheSameLedger() {
        var gate = Ratebraid.builder().withPolicies(List.of(new LimitPolicy("shared", 0.001, 2, 60)))
                .withSecret("test").build();
        var session = gate.newAdmissionSession();
        var context = new PolicyContext("192.0.2.1", "/", Map.of());
        long now = System.nanoTime();
        assertThat(session.checkNanos(context, now)).isZero();
        assertThat(gate.checkNanos(new SimpleContext("192.0.2.1", "/"))).isZero();
        assertThat(session.checkNanos(context, System.nanoTime())).isPositive();
    }

    @Test
    void compiledYamlPartitionKeepsIsolatedCapacity() {
        String yaml = """
                policies:
                  - id: reset
                    limitPerSecond: 1
                    burst: 10
                    match: {route: '/reset/**'}
                    partition:
                      attribute: classification
                      shares: {trusted: 0.8, unknown: 0.2}
                      fallback: unknown
                """;
        var gate = Ratebraid.builder().withConfig(new ByteArrayInputStream(yaml.getBytes()))
                .withSecret("test").build();
        var session = gate.newAdmissionSession();
        var attacker = new PolicyContext("192.0.2.1", "/reset/a", Map.of());
        var trusted = new PolicyContext("192.0.2.2", "/reset/b", Map.of("classification", "trusted"));
        assertThat(session.checkNanos(attacker, 0)).isZero();
        assertThat(session.checkNanos(attacker, 0)).isZero();
        assertThat(session.checkNanos(attacker, 0)).isPositive();
        for (int i = 0; i < 8; i++) {
            assertThat(session.checkNanos(trusted, 0)).isZero();
        }
        assertThat(session.checkNanos(trusted, 0)).isPositive();
    }

    @Test
    void optInEscrowEagerlyBindsCompiledAggregateAndSupportsWorkerSession() {
        var policy = new LimitPolicy("aggregate", 1_000_000_000, 100, 60);
        var gate = Ratebraid.builder().withPolicies(List.of(policy)).withSecret("escrow-test")
                .withLocalEscrow(4, 16, true).build();
        long key = KeyBuilder.of().policy(policy.id()).buildHash("escrow-test");
        assertThat(gate.limiter().localEscrowEnabled()).isTrue();
        assertThat(gate.limiter().bind(policy).isPinned(key)).isTrue();
        var session = gate.newAdmissionSession(3);
        var context = new PolicyContext("192.0.2.1", "/", Map.of());
        assertThat(session.checkNanos(context, 0)).isZero();
        assertThat(gate.checkNanos(new SimpleContext("192.0.2.1", "/"))).isZero();
        assertThat(gate.limiter().escrowStats().fastAllowed()
                + gate.limiter().escrowStats().slowAllowed()).isEqualTo(2);
        assertThrows(IllegalArgumentException.class, () -> gate.newAdmissionSession(4));
        assertThrows(IllegalArgumentException.class, () -> gate.newAdmissionSession(-1));
        assertThat(Ratebraid.builder().build().limiter().localEscrowEnabled()).isFalse();
    }

    @Test
    void coalescedEscrowBindsWorkerSessionsAndKeepsPhysicalBudgets() {
        var policy = new LimitPolicy("aggregate", 1_000_000_000, 100, 60);
        var gate = Ratebraid.builder().withPolicies(List.of(policy)).withBudgetElimination()
                .withCoalescedEscrow(4).build();
        assertThat(gate.limiter().localEscrowEnabled()).isTrue();
        assertThat(gate.eliminatedPolicyIds()).isEmpty();
        assertThat(gate.newAdmissionSession(3).checkNanos(new PolicyContext(null, "/", Map.of()), 0)).isZero();
        assertThrows(IllegalArgumentException.class, () -> gate.newAdmissionSession(4));
    }

    @Test
    void gatedAdaptiveEscrowIsOptIn() {
        var policy = new LimitPolicy("aggregate", 1_000_000_000, 100, 60);
        var gate = Ratebraid.builder().withPolicies(List.of(policy)).withGatedEscrow(4).build();
        assertThat(gate.limiter().localEscrowEnabled()).isTrue();
        assertThat(gate.newAdmissionSession(3).checkNanos(new PolicyContext(null, "/", Map.of()), 0)).isZero();
        assertThrows(IllegalArgumentException.class, () -> Ratebraid.builder().withGatedEscrow(65));
    }

    @Test
    void incrementalAdaptiveEscrowIsOptIn() {
        var policy = new LimitPolicy("aggregate", 1_000_000_000, 100, 60);
        var gate = Ratebraid.builder().withPolicies(List.of(policy)).withIncrementalEscrow(4).build();
        assertThat(gate.limiter().localEscrowEnabled()).isTrue();
        assertThat(gate.newAdmissionSession(3).checkNanos(new PolicyContext(null, "/", Map.of()), 0)).isZero();
        assertThrows(IllegalArgumentException.class, () -> Ratebraid.builder().withIncrementalEscrow(65));
    }

    private record SimpleContext(String ip, String route) implements Ratebraid.RequestContext {
    }
}

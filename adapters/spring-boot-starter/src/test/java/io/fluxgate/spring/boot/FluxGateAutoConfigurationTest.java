package io.fluxgate.spring.boot;

import io.fluxgate.api.FluxGate;
import io.fluxgate.core.policy.LimitPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class FluxGateAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(FluxGateAutoConfiguration.class,
                    FluxGateMvcAutoConfiguration.class))
            .withPropertyValues("fluxgate.shard-capacity=64", "fluxgate.sketch-depth=2",
                    "fluxgate.sketch-width=1024");

    @Test
    void disabledByDefaultAndExplicitly() {
        runner.run(context -> assertThat(context).doesNotHaveBean(FluxGate.class));
        runner.withPropertyValues("fluxgate.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(FluxGate.class));
    }

    @Test
    void enabledLoadsConfigurationWithoutWebOrControlPlane() {
        configured().run(context -> {
            assertThat(context).hasSingleBean(FluxGate.class);
            assertThat(context).doesNotHaveBean(FluxGateMvcInterceptor.class);
            assertThat(context.getBean(FluxGate.class).limiter().policies()).hasSize(2);
            assertThat(context.getBean(FluxGate.class).limiter().quotaShare(System.nanoTime())).isEqualTo(1);
        });
    }

    @Test
    void absentInvalidOrEmptyPolicyFailsStartup() {
        runner.withPropertyValues("fluxgate.enabled=true").run(context -> assertThat(context).hasFailed());
        configured().withPropertyValues("fluxgate.policy-location=https://example.invalid/limits")
                .run(context -> assertThat(context).hasFailed());
        configured().withPropertyValues("fluxgate.policy-location=classpath:missing.yaml")
                .run(context -> assertThat(context).hasFailed());
        configured().withPropertyValues("fluxgate.policy-location=classpath:empty-limits.yaml")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void applicationGateOverridesAutoConfiguration() {
        var custom = FluxGate.builder().withPolicies(List.of(new LimitPolicy("custom", 1, 1, 60))).build();
        runner.withPropertyValues("fluxgate.enabled=true").withBean(FluxGate.class, () -> custom)
                .run(context -> assertThat(context.getBean(FluxGate.class)).isSameAs(custom));
    }

    @Test
    void quotaModesAreExclusiveAndOptional() {
        configured().withPropertyValues("fluxgate.quota-share=0.25")
                .run(context -> assertThat(context.getBean(FluxGate.class).limiter()
                        .quotaShare(System.nanoTime())).isEqualTo(0.25));
        configured().withPropertyValues("fluxgate.member-id=a", "fluxgate.member-weights.a=1",
                        "fluxgate.member-weights.b=3")
                .run(context -> assertThat(context.getBean(FluxGate.class).limiter()
                        .quotaShare(System.nanoTime())).isEqualTo(0.25));
        configured().withPropertyValues("fluxgate.leased-ceiling=0.5")
                .run(context -> assertThat(context.getBean(FluxGate.class).limiter()
                        .quotaShare(System.nanoTime())).isZero());
        configured().withPropertyValues("fluxgate.member-id=missing")
                .run(context -> assertThat(context).hasFailed());
        configured().withPropertyValues("fluxgate.quota-share=0.25", "fluxgate.leased-ceiling=0.5")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void escrowIsAnExplicitOptIn() {
        configured().withPropertyValues("fluxgate.escrow.workers=2", "fluxgate.escrow.reclaim-tokens=8")
                .run(context -> assertThat(context.getBean(FluxGate.class).limiter().localEscrowEnabled()).isTrue());
        configured().withPropertyValues("fluxgate.escrow.workers=-1")
                .run(context -> assertThat(context).hasFailed());
    }

    private ApplicationContextRunner configured() {
        return runner.withPropertyValues("fluxgate.enabled=true",
                "fluxgate.policy-location=classpath:rate-limits.yaml");
    }
}

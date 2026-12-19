package io.ratebraid.spring.boot;

import io.ratebraid.api.Ratebraid;
import io.ratebraid.core.policy.LimitPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RatebraidAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RatebraidAutoConfiguration.class,
                    RatebraidMvcAutoConfiguration.class))
            .withPropertyValues("ratebraid.shard-capacity=64", "ratebraid.sketch-depth=2",
                    "ratebraid.sketch-width=1024");

    @Test
    void disabledByDefaultAndExplicitly() {
        runner.run(context -> assertThat(context).doesNotHaveBean(Ratebraid.class));
        runner.withPropertyValues("ratebraid.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(Ratebraid.class));
    }

    @Test
    void enabledLoadsConfigurationWithoutWebOrControlPlane() {
        configured().run(context -> {
            assertThat(context).hasSingleBean(Ratebraid.class);
            assertThat(context).doesNotHaveBean(RatebraidMvcInterceptor.class);
            assertThat(context.getBean(Ratebraid.class).limiter().policies()).hasSize(2);
            assertThat(context.getBean(Ratebraid.class).limiter().quotaShare(System.nanoTime())).isEqualTo(1);
        });
    }

    @Test
    void absentInvalidOrEmptyPolicyFailsStartup() {
        runner.withPropertyValues("ratebraid.enabled=true").run(context -> assertThat(context).hasFailed());
        configured().withPropertyValues("ratebraid.policy-location=https://example.invalid/limits")
                .run(context -> assertThat(context).hasFailed());
        configured().withPropertyValues("ratebraid.policy-location=classpath:missing.yaml")
                .run(context -> assertThat(context).hasFailed());
        configured().withPropertyValues("ratebraid.policy-location=classpath:empty-limits.yaml")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void applicationGateOverridesAutoConfiguration() {
        var custom = Ratebraid.builder().withPolicies(List.of(new LimitPolicy("custom", 1, 1, 60))).build();
        runner.withPropertyValues("ratebraid.enabled=true").withBean(Ratebraid.class, () -> custom)
                .run(context -> assertThat(context.getBean(Ratebraid.class)).isSameAs(custom));
    }

    @Test
    void quotaModesAreExclusiveAndOptional() {
        configured().withPropertyValues("ratebraid.quota-share=0.25")
                .run(context -> assertThat(context.getBean(Ratebraid.class).limiter()
                        .quotaShare(System.nanoTime())).isEqualTo(0.25));
        configured().withPropertyValues("ratebraid.member-id=a", "ratebraid.member-weights.a=1",
                        "ratebraid.member-weights.b=3")
                .run(context -> assertThat(context.getBean(Ratebraid.class).limiter()
                        .quotaShare(System.nanoTime())).isEqualTo(0.25));
        configured().withPropertyValues("ratebraid.leased-ceiling=0.5")
                .run(context -> assertThat(context.getBean(Ratebraid.class).limiter()
                        .quotaShare(System.nanoTime())).isZero());
        configured().withPropertyValues("ratebraid.member-id=missing")
                .run(context -> assertThat(context).hasFailed());
        configured().withPropertyValues("ratebraid.quota-share=0.25", "ratebraid.leased-ceiling=0.5")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void escrowIsAnExplicitOptIn() {
        configured().withPropertyValues("ratebraid.escrow.workers=2", "ratebraid.escrow.reclaim-tokens=8")
                .run(context -> assertThat(context.getBean(Ratebraid.class).limiter().localEscrowEnabled()).isTrue());
        configured().withPropertyValues("ratebraid.escrow.workers=-1")
                .run(context -> assertThat(context).hasFailed());
    }

    private ApplicationContextRunner configured() {
        return runner.withPropertyValues("ratebraid.enabled=true",
                "ratebraid.policy-location=classpath:rate-limits.yaml");
    }
}

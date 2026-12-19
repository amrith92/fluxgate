package io.fluxgate.spring.boot;

import io.fluxgate.api.FluxGate;
import io.fluxgate.core.adaptive.StaticQuotaPlan;
import io.fluxgate.core.policy.PolicyCompiler;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ResourceLoader;

import java.io.IOException;

/** Programmatic gate for web and non-web Boot applications; no mandatory quota service. */
@AutoConfiguration
@ConditionalOnProperty(prefix = "fluxgate", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(FluxGateProperties.class)
public class FluxGateAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(FluxGate.class)
    FluxGate fluxGate(FluxGateProperties properties, ResourceLoader resources) throws IOException {
        String location = properties.getPolicyLocation();
        if (location == null || location.isBlank()
                || !(location.startsWith("classpath:") || location.startsWith("file:"))) {
            throw new IllegalArgumentException("fluxgate.policy-location must be a classpath: or file: resource");
        }

        var builder = FluxGate.builder()
                .withShardCapacity(properties.getShardCapacity())
                .withSketch(properties.getSketchDepth(), properties.getSketchWidth())
                .withRotationPeriod(properties.getRotationPeriod())
                .withMaxPolicies(properties.getMaxPolicies());
        if (properties.getSecret() != null) {
            builder.withSecret(properties.getSecret());
        }
        configureQuota(builder, properties);
        var escrow = properties.getEscrow();
        if (escrow.getWorkers() != 0) {
            builder.withLocalEscrow(escrow.getWorkers(), escrow.getReclaimTokens(),
                    escrow.isAdaptive(), escrow.getMinimumBurstPerWorker());
        }

        try (var input = resources.getResource(location).getInputStream()) {
            var policies = PolicyCompiler.fromYaml(input);
            if (policies.policies().isEmpty()) {
                throw new IllegalArgumentException("enabled FluxGate requires at least one policy");
            }
            return builder.withPolicySet(policies).build();
        }
    }

    private static void configureQuota(FluxGate.Builder builder, FluxGateProperties properties) {
        boolean weighted = !properties.getMemberWeights().isEmpty() || properties.getMemberId() != null;
        boolean manual = properties.getQuotaShare() != null;
        boolean leased = properties.getLeasedCeiling() != null;
        if ((weighted ? 1 : 0) + (manual ? 1 : 0) + (leased ? 1 : 0) > 1) {
            throw new IllegalArgumentException("configure only one FluxGate quota allocation mode");
        }
        if (weighted) {
            if (properties.getMemberWeights().isEmpty() || properties.getMemberId() == null
                    || properties.getMemberId().isBlank()) {
                throw new IllegalArgumentException("static member weights and member ID are both required");
            }
            builder.withStaticQuotaPlan(StaticQuotaPlan.weighted(properties.getMemberWeights()),
                    properties.getMemberId());
        } else if (manual) {
            builder.withQuotaShare(properties.getQuotaShare());
            builder.withEmptyStart(properties.getQuotaShare() < 1);
        } else if (leased) {
            builder.withLeasedQuotaShare(properties.getLeasedCeiling()).withEmptyStart(true);
        }
        if (properties.getEmptyStart() != null) {
            builder.withEmptyStart(properties.getEmptyStart());
        }
    }
}

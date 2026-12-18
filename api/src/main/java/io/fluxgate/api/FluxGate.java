package io.fluxgate.api;

import io.fluxgate.core.FluxGateLimiter;
import io.fluxgate.core.adaptive.StaticQuotaPlan;
import io.fluxgate.core.policy.CompiledPolicySet;
import io.fluxgate.core.policy.KeyHasher;
import io.fluxgate.core.policy.LimitPolicy;
import io.fluxgate.core.policy.PolicyCompiler;
import io.fluxgate.core.policy.PolicyContext;
import io.fluxgate.core.policy.PolicyDecision;

import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class FluxGate {

    private final FluxGateLimiter limiter;
    private final CompiledPolicySet policySet;
    private final KeyHasher hasher;

    private FluxGate(Builder builder) {
        this.hasher = new KeyHasher(builder.secret);
        CompiledPolicySet compiled = builder.policySet;
        if (compiled == null) {
            if (builder.policyPath != null) {
                compiled = PolicyCompiler.fromYaml(Path.of(builder.policyPath));
            } else if (builder.policyStream != null) {
                compiled = PolicyCompiler.fromYaml(builder.policyStream);
            } else {
                compiled = PolicyCompiler.defaults();
            }
        }

        this.policySet = compiled;
        FluxGateLimiter.Builder engineBuilder = FluxGateLimiter.builder()
                .withPolicySet(compiled)
                .withShardCapacity(builder.shardCapacity)
                .withSketch(builder.sketchDepth, builder.sketchWidth)
                .withRotationPeriod(builder.rotationPeriod)
                .withEmptyStart(builder.emptyOnStart)
                .withMaxPolicies(builder.maxPolicies);
        if (builder.leasedQuota) {
            engineBuilder.withLeasedQuotaShare(builder.quotaShare);
        } else {
            engineBuilder.withQuotaShare(builder.quotaShare);
        }
        this.limiter = engineBuilder.build();
    }

    public RateLimitResult check(RequestContext ctx) {
        Map<String, String> attributes = ctx.attributes();
        PolicyContext context = new PolicyContext(
                ctx.ip(),
                ctx.route(),
                attributes,
                ctx.headers(),
                ctx.geo(),
                ctx.routeGroups());
        List<CompiledPolicySet.PolicyBinding> bindings = policySet.bindingsWithHasher(context, hasher);
        if (bindings.isEmpty()) {
            return RateLimitResult.allowed();
        }
        var outcome = limiter.checkBindings(bindings, System.nanoTime());
        return outcome.allowed() ? RateLimitResult.allowed()
                : RateLimitResult.blocked(RetryAfter.ofNanos(outcome.retryAfterNanos()));
    }

    public List<PolicyDecision> evaluatePolicies(RequestContext ctx) {
        PolicyContext context = new PolicyContext(
                ctx.ip(),
                ctx.route(),
                ctx.attributes(),
                ctx.headers(),
                ctx.geo(),
                ctx.routeGroups());
        return policySet.evaluate(context);
    }

    public FluxGateLimiter limiter() {
        return limiter;
    }

    public static Builder builder() {
        return new Builder();
    }

    public interface RequestContext {
        String ip();

        String route();

        default Map<String, String> attributes() {
            return Map.of();
        }

        default Map<String, String> headers() {
            return Map.of();
        }

        default String geo() {
            return null;
        }

        default List<String> routeGroups() {
            return List.of();
        }
    }

    public static final class Builder {
        private CompiledPolicySet policySet;
        private String policyPath;
        private InputStream policyStream;
        private String secret = java.util.UUID.randomUUID().toString();
        private int shardCapacity = 65_536;
        private int sketchDepth = 4;
        private int sketchWidth = 1 << 16;
        private Duration rotationPeriod = Duration.ofSeconds(1);
        private double quotaShare = 1d;
        private boolean leasedQuota;
        private boolean emptyOnStart;
        private int maxPolicies = 32;

        public Builder withPolicies(Collection<LimitPolicy> policies) {
            this.policyPath = null;
            this.policyStream = null;
            this.policySet = CompiledPolicySet.of(policies);
            return this;
        }

        public Builder withPolicySet(CompiledPolicySet policySet) {
            this.policyPath = null;
            this.policyStream = null;
            this.policySet = Objects.requireNonNull(policySet, "policySet");
            return this;
        }

        public Builder withConfig(Path path) {
            this.policySet = null;
            this.policyStream = null;
            this.policyPath = path.toString();
            return this;
        }

        public Builder withConfig(InputStream stream) {
            this.policySet = null;
            this.policyPath = null;
            this.policyStream = Objects.requireNonNull(stream);
            return this;
        }

        public Builder withSecret(String secret) {
            this.secret = Objects.requireNonNull(secret, "secret");
            if (secret.isEmpty()) {
                throw new IllegalArgumentException("secret must not be empty");
            }
            return this;
        }

        public Builder withShardCapacity(int shardCapacity) {
            this.shardCapacity = shardCapacity;
            return this;
        }

        public Builder withSketch(int depth, int width) {
            this.sketchDepth = depth;
            this.sketchWidth = width;
            return this;
        }

        public Builder withRotationPeriod(Duration period) {
            this.rotationPeriod = period;
            return this;
        }

        public Builder withQuotaShare(double share) {
            this.quotaShare = share;
            this.leasedQuota = false;
            return this;
        }

        public Builder withLeasedQuotaShare(double ceiling) {
            this.quotaShare = ceiling;
            this.leasedQuota = true;
            return this;
        }

        public Builder withStaticQuotaPlan(StaticQuotaPlan plan, String memberId) {
            this.emptyOnStart = true;
            return withQuotaShare(Objects.requireNonNull(plan).shareFor(memberId));
        }

        public Builder withEmptyStart(boolean empty) {
            this.emptyOnStart = empty;
            return this;
        }

        public Builder withMaxPolicies(int count) {
            this.maxPolicies = count;
            return this;
        }

        public FluxGate build() {
            return new FluxGate(this);
        }
    }
}

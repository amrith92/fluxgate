package io.ratebraid.api;

import io.ratebraid.core.RatebraidLimiter;
import io.ratebraid.core.adaptive.StaticQuotaPlan;
import io.ratebraid.core.policy.CompiledPolicySet;
import io.ratebraid.core.policy.KeyHasher;
import io.ratebraid.core.policy.LimitPolicy;
import io.ratebraid.core.policy.PolicyCompiler;
import io.ratebraid.core.policy.PolicyContext;
import io.ratebraid.core.policy.PolicyDecision;

import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;

public final class Ratebraid {

    private final RatebraidLimiter limiter;
    private final CompiledPolicySet policySet;
    private final CompiledPolicySet.AdmissionPlan admissionPlan;
    private final AtomicReferenceArray<CompiledPolicySet.AdmissionSession> sessions =
            new AtomicReferenceArray<>(32);

    private Ratebraid(Builder builder) {
        KeyHasher hasher = new KeyHasher(builder.secret);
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
        RatebraidLimiter.Builder engineBuilder = RatebraidLimiter.builder()
                .withShardCapacity(builder.shardCapacity)
                .withSketch(builder.sketchDepth, builder.sketchWidth)
                .withRotationPeriod(builder.rotationPeriod)
                .withEmptyStart(builder.emptyOnStart)
                .withMaxPolicies(builder.maxPolicies);
        if (builder.eliminateBudgets) {
            engineBuilder.withPolicies(List.of());
        } else {
            engineBuilder.withPolicySet(compiled);
        }
        if (builder.leasedQuota) {
            engineBuilder.withLeasedQuotaShare(builder.quotaShare);
        } else {
            engineBuilder.withQuotaShare(builder.quotaShare);
        }
        if (builder.pinnedWaitSpins >= 0) {
            engineBuilder.withPinnedWaitSpins(builder.pinnedWaitSpins);
        }
        if (builder.conservationLedger) {
            engineBuilder.withConservationLedger();
        }
        if (builder.incrementalEscrow) {
            engineBuilder.withIncrementalEscrow(builder.escrowWorkers);
        } else if (builder.gatedEscrow) {
            engineBuilder.withGatedEscrow(builder.escrowWorkers);
        } else if (builder.coalescedEscrow) {
            engineBuilder.withCoalescedEscrow(builder.escrowWorkers);
        } else if (builder.conservationEscrow) {
            engineBuilder.withConservationEscrow(builder.escrowWorkers);
        } else if (builder.escrowWorkers > 0) {
            engineBuilder.withLocalEscrow(builder.escrowWorkers, builder.escrowReclaim, builder.adaptiveEscrow,
                    builder.minimumBurstPerWorker);
        }
        this.limiter = engineBuilder.build();
        this.admissionPlan = builder.eliminateBudgets
                ? compiled.optimizedAdmissionPlan(limiter, hasher) : compiled.admissionPlan(limiter, hasher);
    }

    public RateLimitResult check(RequestContext ctx) {
        long retry = checkNanos(ctx);
        return retry == 0L ? RateLimitResult.allowed() : RateLimitResult.blocked(RetryAfter.ofNanos(retry));
    }

    /** Primitive result: zero means admitted, positive is retry delay. */
    public long checkNanos(RequestContext ctx) {
        // A gate-owned bounded pool avoids cross-gate ThreadLocal secret retention.
        // Each borrowed session is exclusively owned until returned; saturation
        // allocates an ephemeral session rather than serializing request admission.
        int slot = (int) Thread.currentThread().getId() & (sessions.length() - 1);
        var session = sessions.getAndSet(slot, null);
        if (session == null) {
            session = admissionPlan.newSession();
        }
        try {
            return session.checkNanos(context(ctx), System.nanoTime());
        } finally {
            sessions.compareAndSet(slot, null, session);
        }
    }

    /** For thread-confined request handlers: bypass pooling and reuse the same scratch. */
    public CompiledPolicySet.AdmissionSession newAdmissionSession() {
        return admissionPlan.newSession();
    }

    /** Explicit worker affinity for an exclusively owned escrow admission session. */
    public CompiledPolicySet.AdmissionSession newAdmissionSession(int worker) {
        return admissionPlan.newSession(worker);
    }

    private static PolicyContext context(RequestContext ctx) {
        return new PolicyContext(ctx.ip(), ctx.route(), ctx.attributes(), ctx.headers(), ctx.geo(), ctx.routeGroups());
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

    /** Logical policies retained for evaluation but absent from the physical plan. */
    public java.util.Set<String> eliminatedPolicyIds() {
        return admissionPlan.eliminatedPolicyIds();
    }

    public RatebraidLimiter limiter() {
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
        private int escrowWorkers;
        private long escrowReclaim;
        private boolean adaptiveEscrow;
        private boolean conservationLedger;
        private boolean eliminateBudgets;
        private boolean conservationEscrow;
        private boolean coalescedEscrow;
        private boolean gatedEscrow;
        private boolean incrementalEscrow;
        private int pinnedWaitSpins = -1;
        private long minimumBurstPerWorker = 8;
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

        /**
         * Enable exact accounting and compile out proven redundant YAML aggregate budgets.
         * Dynamic grants, escrow and unproven scopes retain their physical budgets.
         */
        public Builder withBudgetElimination() {
            eliminateBudgets = true;
            return withConservationLedger();
        }

        /** Opt in to integer nano-permit accounting. Leased generations start empty. */
        public Builder withConservationLedger() {
            conservationLedger = true;
            return this;
        }

        /** Override single-budget lock spins, including collapsed plans. Zero selects blocking. */
        public Builder withPinnedWaitSpins(int spins) {
            if (spins < 0 || spins > 1024) {
                throw new IllegalArgumentException("pinned wait spins must be between 0 and 1024");
            }
            pinnedWaitSpins = spins;
            return this;
        }

        /** Experimental adaptive-16 with one selected donor at a time. */
        public Builder withIncrementalEscrow(int workers) {
            withLocalEscrow(workers, 16, true, 8);
            incrementalEscrow = true;
            return this;
        }

        /** Experimental adaptive-16 with one writer gate instead of locking every worker. */
        public Builder withGatedEscrow(int workers) {
            withLocalEscrow(workers, 16, true, 8);
            gatedEscrow = true;
            return this;
        }

        /** Experimental adaptive-16 with sibling transfers. Preserves the configured scalar ledger. */
        public Builder withCoalescedEscrow(int workers) {
            withLocalEscrow(workers, 16, true, 8);
            coalescedEscrow = true;
            return this;
        }

        /** Experimental count-triggered, one-permit-reserve local escrow. */
        public Builder withConservationEscrow(int workers) {
            withLocalEscrow(workers, 0, true, 8);
            conservationEscrow = true;
            return withConservationLedger();
        }

        /** Opt-in JVM-local escrow for pinned policy aggregates. */
        public Builder withLocalEscrow(int workers, long reclaimTokens, boolean adaptive) {
            return withLocalEscrow(workers, reclaimTokens, adaptive, 8);
        }

        public Builder withLocalEscrow(int workers, long reclaimTokens, boolean adaptive,
                                       long minimumBurstPerWorker) {
            if (workers < 1 || workers > 64 || reclaimTokens < 0 || reclaimTokens > 1_000_000_000L
                    || minimumBurstPerWorker < 0 || minimumBurstPerWorker > 1_000_000_000L) {
                throw new IllegalArgumentException("invalid local escrow configuration");
            }
            escrowWorkers = workers;
            escrowReclaim = reclaimTokens;
            adaptiveEscrow = adaptive;
            conservationEscrow = false;
            coalescedEscrow = false;
            gatedEscrow = false;
            incrementalEscrow = false;
            this.minimumBurstPerWorker = minimumBurstPerWorker;
            return this;
        }

        public Builder withMaxPolicies(int count) {
            this.maxPolicies = count;
            return this;
        }

        public Ratebraid build() {
            return new Ratebraid(this);
        }
    }
}

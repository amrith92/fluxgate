package io.fluxgate.core;

import io.fluxgate.core.adaptive.EwmaTrafficEstimator;
import io.fluxgate.core.adaptive.LimitScaler;
import io.fluxgate.core.adaptive.QuotaAllocation;
import io.fluxgate.core.adaptive.StaticQuotaPlan;
import io.fluxgate.core.observability.FluxGateMetrics;
import io.fluxgate.core.observability.FluxGateStats;
import io.fluxgate.core.policy.CompiledPolicySet;
import io.fluxgate.core.policy.LimitPolicy;
import io.fluxgate.core.policy.PolicyCompiler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Local rate limiter. Admission is atomic across all bindings of a request.
 * Policy-local locks protect the exact cache and conservative debt sketch.
 */
public final class FluxGateLimiter {
    private final int maxPolicies;
    private final Map<String, LimitPolicy> policies = new ConcurrentHashMap<>();
    private final Map<String, PolicyLedger> ledgers = new ConcurrentHashMap<>();
    private final FluxGateMetrics metrics;
    private final FluxGateStats stats;
    private final EwmaTrafficEstimator estimator;
    private final LimitScaler limitScaler;
    private final QuotaAllocation allocation;
    private final int capacity;
    private final int depth;
    private final int width;
    private final Duration observationWindow;
    private final boolean emptyOnStart;
    private final AtomicReference<Long> emptyStartEpoch = new AtomicReference<>();

    public FluxGateLimiter(Builder builder) {
        maxPolicies = builder.maxPolicies;
        capacity = builder.shardCapacity;
        depth = builder.sketchDepth;
        width = builder.sketchWidth;
        observationWindow = builder.sliceWindow == null ? builder.rotationPeriod : builder.sliceWindow;
        if (maxPolicies <= 0 || capacity <= 0 || depth <= 0 || width <= 0
                || observationWindow.toNanos() <= 0 || builder.rotationPeriod.toNanos() <= 0) {
            throw new IllegalArgumentException("capacity, sketch dimensions and windows must be positive");
        }
        metrics = Objects.requireNonNull(builder.metrics);
        stats = builder.stats == null ? new FluxGateStats() : builder.stats;
        estimator = builder.estimator == null ? new EwmaTrafficEstimator() : builder.estimator;
        limitScaler = Objects.requireNonNull(builder.limitScaler);
        allocation = new QuotaAllocation(builder.quotaShare, builder.leasedQuota);
        emptyOnStart = builder.emptyOnStart;
        builder.policies.forEach(this::registerPolicy);
    }

    public RateLimitOutcome check(long keyHash, LimitPolicy policy, long nowNanos) {
        if (policy == null) {
            return RateLimitOutcome.allow();
        }
        PermitLedger ledger = ledgerFor(policy).forKey(keyHash);
        ledger.lock.lock();
        RateLimitOutcome outcome;
        EwmaTrafficEstimator.AdaptiveState state;
        try {
            long effectiveNow = ledger.effectiveNow(nowNanos);
            state = estimator.recordLocalPermits(1L, effectiveNow);
            var grant = allocation.snapshot(effectiveNow);
            double share = grant.share();
            double rate = limitScaler.scale(policy.limitPerSecond(), share);
            ledger.advance(effectiveNow, rate, grant.generation(),
                    initialDebt(ledger, policy, grant, effectiveNow, rate));
            PermitLedger.Prepared prepared = ledger.prepare(keyHash, rate, allocatedBurst(policy, share));
            if (prepared.retryNanos() == 0) {
                ledger.commit(prepared);
                outcome = RateLimitOutcome.allow();
            } else {
                outcome = RateLimitOutcome.blocked(prepared.retryNanos());
            }
        } finally {
            ledger.lock.unlock();
        }
        record(outcome, state);
        return outcome;
    }

    /**
     * All matched quota dimensions must allow; rejected requests consume no permits.
     * Locks are acquired in policy ID order and callbacks run outside the locks.
     */
    public RateLimitOutcome checkBindings(List<CompiledPolicySet.PolicyBinding> bindings, long nowNanos) {
        if (bindings.isEmpty()) {
            return RateLimitOutcome.allow();
        }
        if (bindings.size() == 1 && bindings.get(0).keys().size() == 1) {
            var binding = bindings.get(0);
            return check(binding.keys().get(0), binding.policy(), nowNanos);
        }
        List<Target> targets = new ArrayList<>();
        for (var binding : bindings) {
            PolicyLedger policyLedger = ledgerFor(binding.policy());
            for (long key : binding.keys()) {
                int stripe = policyLedger.stripe(key);
                targets.add(new Target(binding.policy(), stripe, key, policyLedger.shards[stripe]));
            }
        }
        targets.sort(Comparator.comparing((Target t) -> t.policy.id())
                .thenComparingInt(t -> t.stripe).thenComparingLong(t -> t.key));
        // Compact duplicates in place before taking locks. Policy IDs cannot refer
        // to different budget parameters (ledgerFor validates every binding).
        int count = 0;
        for (Target target : targets) {
            if (count == 0 || !target.sameKey(targets.get(count - 1))) {
                targets.set(count++, target);
            }
        }
        PermitLedger previous = null;
        for (int i = 0; i < count; i++) {
            PermitLedger ledger = targets.get(i).ledger;
            if (ledger != previous) {
                ledger.lock.lock();
                previous = ledger;
            }
        }

        EwmaTrafficEstimator.AdaptiveState state;
        RateLimitOutcome outcome;
        try {
            long effectiveNow = nowNanos;
            for (int i = 0; i < count; i++) {
                effectiveNow = targets.get(i).ledger.effectiveNow(effectiveNow);
            }
            state = estimator.recordLocalPermits(1L, effectiveNow);
            long retry = 0L;
            var grant = allocation.snapshot(effectiveNow);
            double share = grant.share();
            previous = null;
            double rate = 0d;
            double burst = 0d;
            for (int i = 0; i < count; i++) {
                Target target = targets.get(i);
                if (target.ledger != previous) {
                    rate = limitScaler.scale(target.policy.limitPerSecond(), share);
                    burst = allocatedBurst(target.policy, share);
                    target.ledger.advance(effectiveNow, rate, grant.generation(),
                            initialDebt(target.ledger, target.policy, grant, effectiveNow, rate));
                    previous = target.ledger;
                }
                target.prepared = target.ledger.prepare(target.key, rate, burst);
                retry = Math.max(retry, target.prepared.retryNanos());
            }
            outcome = retry == 0 ? RateLimitOutcome.allow() : RateLimitOutcome.blocked(retry);
            if (outcome.allowed()) {
                for (int i = 0; i < count; i++) {
                    Target target = targets.get(i);
                    target.ledger.commit(target.prepared);
                }
            }
        } finally {
            previous = null;
            for (int i = count - 1; i >= 0; i--) {
                PermitLedger ledger = targets.get(i).ledger;
                if (ledger != previous) {
                    ledger.lock.unlock();
                    previous = ledger;
                }
            }
        }
        record(outcome, state);
        return outcome;
    }

    private static final class Target {
        private final LimitPolicy policy;
        private final int stripe;
        private final long key;
        private final PermitLedger ledger;
        private PermitLedger.Prepared prepared;

        Target(LimitPolicy policy, int stripe, long key, PermitLedger ledger) {
            this.policy = policy;
            this.stripe = stripe;
            this.key = key;
            this.ledger = ledger;
        }

        boolean sameKey(Target other) {
            return ledger == other.ledger && key == other.key;
        }
    }

    private PolicyLedger ledgerFor(LimitPolicy policy) {
        LimitPolicy registered = policies.get(policy.id());
        if (registered != null && !sameBudget(registered, policy)) {
            throw new IllegalArgumentException("cannot change active budget without a new limiter");
        }
        PolicyLedger existing = ledgers.get(policy.id());
        if (existing != null) {
            return existing;
        }
        synchronized (policies) {
            registerPolicy(policy);
            return ledgers.computeIfAbsent(policy.id(),
                    id -> new PolicyLedger(capacity, depth, width, observationWindow));
        }
    }

    private static final class PolicyLedger {

        private final PermitLedger[] shards;

        PolicyLedger(int capacity, int depth, int width, Duration window) {
            int count = Integer.highestOneBit(Math.min(64, Math.min(width, Math.max(1, capacity / 16))));
            shards = new PermitLedger[count];
            for (int i = 0; i < count; i++) {
                int shardCapacity = capacity / count + (i < capacity % count ? 1 : 0);
                int shardWidth = width / count + (i < width % count ? 1 : 0);
                shards[i] = new PermitLedger(shardCapacity, depth, shardWidth, window);
            }
        }

        int stripe(long key) {
            long h = (key ^ (key >>> 33)) * 0xff51afd7ed558ccdL;
            h = (h ^ (h >>> 33)) * 0xc4ceb9fe1a85ec53L;
            return (int) (h ^ (h >>> 33)) & (shards.length - 1);
        }

        PermitLedger forKey(long key) {
            return shards[stripe(key)];
        }
    }

    public void registerPolicy(LimitPolicy policy) {
        Objects.requireNonNull(policy);
        synchronized (policies) {
            if (!policies.containsKey(policy.id()) && policies.size() >= maxPolicies) {
                throw new IllegalArgumentException("maximum number of policies exceeded");
            }
            LimitPolicy existing = policies.putIfAbsent(policy.id(), policy);
            if (existing != null && !sameBudget(existing, policy)) {
                throw new IllegalArgumentException("conflicting policy budget: " + policy.id());
            }
        }
    }

    private static boolean sameBudget(LimitPolicy left, LimitPolicy right) {
        return left.limitPerSecond() == right.limitPerSecond()
                && left.burstTokens() == right.burstTokens() && left.windowSeconds() == right.windowSeconds();
    }

    public Collection<LimitPolicy> policies() {
        return List.copyOf(policies.values());
    }

    public FluxGateMetrics metrics() {
        return metrics;
    }

    public FluxGateStats stats() {
        return stats;
    }

    private double initialDebt(PermitLedger ledger, LimitPolicy policy, QuotaAllocation.Snapshot grant,
                               long now, double rate) {
        if (!emptyOnStart || ledger.initialized()) {
            return 0d;
        }
        double debt = allocatedBurst(policy, allocation.ceiling());
        if (grant.generation() != -1L) {
            // For leases, a lazy stripe has no evidence of continuous ownership.
            return debt;
        }
        Long origin = emptyStartEpoch.get();
        if (origin == null) {
            emptyStartEpoch.compareAndSet(null, now);
            origin = emptyStartEpoch.get();
        }
        // A static allocation is continuously owned from the first observed request.
        // Lazy stripes get exactly the refill they would have had if initialized then.
        long elapsed = Math.max(0L, now - origin);
        return Math.max(0d, debt - elapsed / 1_000_000_000d * rate);
    }

    private static double allocatedBurst(LimitPolicy policy, double share) {
        // Preserve the configured global integer burst envelope across allocations.
        return Math.floor(Math.max(1d, Math.floor(policy.burstTokens())) * share);
    }

    /** A demand-independent grant from a trusted allocator, not a traffic estimate. */
    public void installQuotaLease(double share, long generation, Duration ttl, long nowNanos) {
        allocation.install(share, generation, ttl, nowNanos);
    }

    public double quotaShare(long nowNanos) {
        return allocation.share(nowNanos);
    }

    public void ingestClusterQps(double clusterQps, long nowNanos) {
        publishAdaptiveState(estimator.ingestClusterEstimate(clusterQps, nowNanos));
    }

    public EwmaTrafficEstimator.AdaptiveState adaptiveState(long nowNanos) {
        return estimator.observe(nowNanos);
    }

    private void record(RateLimitOutcome outcome, EwmaTrafficEstimator.AdaptiveState state) {
        // The observer must not change an already committed admission decision.
        if (outcome.allowed()) {
            stats.onAllowed();
        } else {
            stats.onBlocked();
        }
        try {
            if (outcome.allowed()) {
                metrics.recordAllowed();
            } else {
                metrics.recordBlocked();
            }
        } catch (RuntimeException ignored) {
            // User-defined telemetry is best effort.
        }
        publishAdaptiveState(state);
    }

    private void publishAdaptiveState(EwmaTrafficEstimator.AdaptiveState state) {
        if (!stats.updateAdaptiveIfNewer(state)) {
            return;
        }
        try {
            metrics.recordAdaptiveState(state);
        } catch (RuntimeException ignored) {
            // User-defined telemetry is best effort.
        }
    }

    public boolean isHot(long keyHash) {
        for (PolicyLedger policyLedger : ledgers.values()) {
            PermitLedger ledger = policyLedger.forKey(keyHash);
            ledger.lock.lock();
            try {
                if (ledger.isHot(keyHash)) {
                    return true;
                }
            } finally {
                ledger.lock.unlock();
            }
        }
        return false;
    }

    public long sketchEstimate(long keyHash) {
        long estimate = 0;
        for (PolicyLedger policyLedger : ledgers.values()) {
            PermitLedger ledger = policyLedger.forKey(keyHash);
            ledger.lock.lock();
            try {
                estimate = Math.max(estimate, ledger.observations(keyHash));
            } finally {
                ledger.lock.unlock();
            }
        }
        return estimate;
    }

    public record RateLimitOutcome(boolean allowed, long retryAfterNanos) {
        private static final RateLimitOutcome ALLOWED = new RateLimitOutcome(true, 0);

        public static RateLimitOutcome allow() {
            return ALLOWED;
        }

        public static RateLimitOutcome blocked(long retryAfterNanos) {
            return new RateLimitOutcome(false, retryAfterNanos);
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private int shardCapacity = 65_536;
        private int maxPolicies = 32;
        private int sketchDepth = 4;
        private int sketchWidth = 1 << 16;
        private Duration rotationPeriod = Duration.ofSeconds(1);
        private Duration sliceWindow;
        private FluxGateMetrics metrics = FluxGateMetrics.noop();
        private FluxGateStats stats;
        private EwmaTrafficEstimator estimator;
        private LimitScaler limitScaler = new LimitScaler();
        private double quotaShare = 1d;
        private boolean leasedQuota;
        private boolean emptyOnStart;
        private Collection<LimitPolicy> policies = PolicyCompiler.defaults().policies();

        public Builder withShardCapacity(int shardCapacity) {
            this.shardCapacity = shardCapacity;
            return this;
        }

        public Builder withSketch(int depth, int width) {
            this.sketchDepth = depth;
            this.sketchWidth = width;
            return this;
        }

        public Builder withRotationPeriod(Duration rotationPeriod) {
            this.rotationPeriod = rotationPeriod;
            return this;
        }

        public Builder withSliceWindow(Duration sliceWindow) {
            this.sliceWindow = sliceWindow;
            return this;
        }

        public Builder withPolicies(Collection<LimitPolicy> policies) {
            this.policies = policies;
            return this;
        }

        public Builder withPolicySet(CompiledPolicySet policySet) {
            this.policies = policySet.policies();
            return this;
        }

        public Builder withMetrics(FluxGateMetrics metrics) {
            this.metrics = metrics;
            return this;
        }

        public Builder withStats(FluxGateStats stats) {
            this.stats = stats;
            return this;
        }

        public Builder withEstimator(EwmaTrafficEstimator estimator) {
            this.estimator = estimator;
            return this;
        }

        public Builder withLimitScaler(LimitScaler limitScaler) {
            this.limitScaler = limitScaler;
            return this;
        }

        /** Static hard share; the sum across all instances must not exceed one. */
        public Builder withQuotaShare(double share) {
            this.quotaShare = share;
            this.leasedQuota = false;
            return this;
        }

        /** Requires a current trusted lease; no lease or expiry means deny. */
        public Builder withLeasedQuotaShare(double ceiling) {
            this.quotaShare = ceiling;
            this.leasedQuota = true;
            return this;
        }

        /** Applies a deployment-time plan; no runtime coordinator is involved. */
        public Builder withStaticQuotaPlan(StaticQuotaPlan plan, String memberId) {
            this.emptyOnStart = true;
            return withQuotaShare(Objects.requireNonNull(plan).shareFor(memberId));
        }

        /** Start every budget empty, including lazy cold keys, to bound restart bursts. */
        public Builder withEmptyStart(boolean empty) {
            this.emptyOnStart = empty;
            return this;
        }

        public Builder withMaxPolicies(int count) {
            this.maxPolicies = count;
            return this;
        }

        public FluxGateLimiter build() {
            return new FluxGateLimiter(this);
        }
    }
}

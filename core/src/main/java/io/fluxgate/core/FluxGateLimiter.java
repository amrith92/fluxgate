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
import java.util.Arrays;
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
        return outcome(checkNanos(keyHash, policy, nowNanos));
    }

    /** Zero means admitted; a positive value is the retry delay in nanoseconds. */
    public long checkNanos(long keyHash, LimitPolicy policy, long nowNanos) {
        return policy == null ? 0L : checkNanos(keyHash, ledgerFor(policy), nowNanos);
    }

    private long checkNanos(long keyHash, PolicyLedger policyLedger, long nowNanos) {
        PermitLedger ledger = policyLedger.forKey(keyHash);
        ledger.lock.lock();
        long retry;
        EwmaTrafficEstimator.AdaptiveState state;
        try {
            long effectiveNow = ledger.effectiveNow(nowNanos);
            state = estimator.recordLocalPermits(1L, effectiveNow);
            var grant = allocation.snapshot(effectiveNow);
            double rate = grant.generation() == -1L ? policyLedger.staticRate
                    : limitScaler.scale(policyLedger.policy.limitPerSecond(), grant.share());
            double burst = grant.generation() == -1L ? policyLedger.staticBurst
                    : allocatedBurst(policyLedger.policy, grant.share());
            ledger.advance(effectiveNow, rate, grant.generation(),
                    initialDebt(ledger, policyLedger.policy, grant, effectiveNow, rate));
            retry = ledger.prepare(keyHash, rate, burst,
                    ledger.singleProbe);
            if (retry == 0L) {
                ledger.commit(keyHash, ledger.singleProbe);
            }
        } finally {
            ledger.lock.unlock();
        }
        record(retry, state);
        return retry;
    }

    private static RateLimitOutcome outcome(long retry) {
        return retry == 0L ? RateLimitOutcome.allow() : RateLimitOutcome.blocked(retry);
    }

    /**
     * Bind a configured policy once for trusted code that already resolved its budget
     * and canonical key. The handle is tied to this limiter and its immutable policy.
     */
    public Budget bind(LimitPolicy policy) {
        return new Budget(ledgerFor(policy));
    }

    public final class Budget {
        private final PolicyLedger ledger;

        private Budget(PolicyLedger ledger) {
            this.ledger = ledger;
        }

        public long checkNanos(long keyHash, long nowNanos) {
            return FluxGateLimiter.this.checkNanos(keyHash, ledger, nowNanos);
        }
    }

    /** Caller-owned reusable transaction; not safe for concurrent use. */
    public AdmissionBatch newBatch() {
        return new AdmissionBatch();
    }

    public final class AdmissionBatch {
        private final Workspace workspace = new Workspace();

        private AdmissionBatch() {
        }

        public void add(Budget budget, long keyHash) {
            if (workspace.inUse) {
                throw new IllegalStateException("batch is executing");
            }
            if (budget.ledger.owner != FluxGateLimiter.this) {
                throw new IllegalArgumentException("budget belongs to a different limiter");
            }
            workspace.add(budget.ledger, keyHash);
        }

        /** Consumes and clears all targets, even on rejection or exception. */
        public long checkNanos(long nowNanos) {
            if (workspace.inUse) {
                throw new IllegalStateException("batch is executing");
            }
            workspace.inUse = true;
            try {
                return checkWorkspace(workspace, nowNanos);
            } finally {
                workspace.clear();
                workspace.inUse = false;
            }
        }

        public void clear() {
            if (workspace.inUse) {
                throw new IllegalStateException("batch is executing");
            }
            workspace.clear();
        }
    }

    // Only transient targets are retained by this bounded scratch; no limiter/secret
    // references are kept after a request. Rare large batches use ephemeral storage.
    private static final ThreadLocal<Workspace> WORKSPACES = ThreadLocal.withInitial(Workspace::new);

    public RateLimitOutcome checkBindings(List<CompiledPolicySet.PolicyBinding> bindings, long nowNanos) {
        if (bindings.isEmpty()) {
            return RateLimitOutcome.allow();
        }
        if (bindings.size() == 1 && bindings.get(0).keys().size() == 1) {
            var binding = bindings.get(0);
            return check(binding.keys().get(0), binding.policy(), nowNanos);
        }
        Workspace workspace = WORKSPACES.get();
        if (workspace.inUse) {
            workspace = new Workspace();
        }
        workspace.inUse = true;
        try {
            for (var binding : bindings) {
                PolicyLedger ledger = ledgerFor(binding.policy());
                for (long key : binding.keys()) {
                    workspace.add(ledger, key);
                }
            }
            return outcome(checkWorkspace(workspace, nowNanos));
        } finally {
            workspace.clear();
            workspace.inUse = false;
        }
    }

    private long checkWorkspace(Workspace workspace, long nowNanos) {
        int count = workspace.count;
        if (count == 0) {
            return 0L;
        }
        Target[] targets = workspace.targets;
        if (count == 1) {
            return checkNanos(targets[0].key, targets[0].policyLedger, nowNanos);
        }
        // Sort only active entries: insertion sort for common small compositions,
        // library sort for unusually broad requests. Repeated targets debit once.
        if (count <= 16) {
            for (int i = 1; i < count; i++) {
                Target target = targets[i];
                int j = i;
                while (j > 0 && TARGET_ORDER.compare(target, targets[j - 1]) < 0) {
                    targets[j] = targets[j - 1];
                    j--;
                }
                targets[j] = target;
            }
        } else {
            Arrays.sort(targets, 0, count, TARGET_ORDER);
        }
        PermitLedger previous = null;
        for (int i = 0; i < count; i++) {
            PermitLedger ledger = targets[i].ledger;
            if (ledger != previous) {
                ledger.lock.lock();
                previous = ledger;
            }
        }

        EwmaTrafficEstimator.AdaptiveState state;
        long retry = 0L;
        try {
            long effectiveNow = nowNanos;
            for (int i = 0; i < count; i++) {
                effectiveNow = targets[i].ledger.effectiveNow(effectiveNow);
            }
            state = estimator.recordLocalPermits(1L, effectiveNow);
            var grant = allocation.snapshot(effectiveNow);
            previous = null;
            double rate = 0d;
            double burst = 0d;
            for (int i = 0; i < count; i++) {
                Target target = targets[i];
                if (i > 0 && target.sameKey(targets[i - 1])) {
                    continue;
                }
                if (target.ledger != previous) {
                    LimitPolicy policy = target.policyLedger.policy;
                    rate = grant.generation() == -1L ? target.policyLedger.staticRate
                            : limitScaler.scale(policy.limitPerSecond(), grant.share());
                    burst = grant.generation() == -1L ? target.policyLedger.staticBurst
                            : allocatedBurst(policy, grant.share());
                    target.ledger.advance(effectiveNow, rate, grant.generation(),
                            initialDebt(target.ledger, policy, grant, effectiveNow, rate));
                    previous = target.ledger;
                }
                retry = Math.max(retry, target.ledger.prepare(target.key, rate, burst, target.probe));
            }
            if (retry == 0L) {
                for (int i = 0; i < count; i++) {
                    Target target = targets[i];
                    if (i == 0 || !target.sameKey(targets[i - 1])) {
                        target.ledger.commit(target.key, target.probe);
                    }
                }
            }
        } finally {
            previous = null;
            for (int i = count - 1; i >= 0; i--) {
                PermitLedger ledger = targets[i].ledger;
                if (ledger != previous) {
                    ledger.lock.unlock();
                    previous = ledger;
                }
            }
        }
        record(retry, state);
        return retry;
    }

    private static final Comparator<Target> TARGET_ORDER = Comparator
            .comparing((Target t) -> t.policyLedger.policy.id())
            .thenComparingInt(t -> t.stripe).thenComparingLong(t -> t.key);

    private static final class Workspace {
        private Target[] targets = createTargets(8);
        private int count;
        private boolean inUse;

        private static Target[] createTargets(int capacity) {
            Target[] result = new Target[capacity];
            for (int i = 0; i < capacity; i++) {
                result[i] = new Target();
            }
            return result;
        }

        void add(PolicyLedger policyLedger, long key) {
            if (count == targets.length) {
                int length = targets.length;
                targets = Arrays.copyOf(targets, length * 2);
                for (int i = length; i < targets.length; i++) {
                    targets[i] = new Target();
                }
            }
            Target target = targets[count++];
            target.policyLedger = policyLedger;
            target.stripe = policyLedger.stripe(key);
            target.key = key;
            target.ledger = policyLedger.shards[target.stripe];
        }

        void clear() {
            for (int i = 0; i < count; i++) {
                targets[i].policyLedger = null;
                targets[i].ledger = null;
            }
            count = 0;
            if (targets.length > 64) {
                targets = createTargets(8);
            }
        }
    }

    private static final class Target {
        private PolicyLedger policyLedger;
        private int stripe;
        private long key;
        private PermitLedger ledger;
        private final PermitLedger.Probe probe = new PermitLedger.Probe();

        boolean sameKey(Target other) {
            return ledger == other.ledger && key == other.key;
        }
    }

    private PolicyLedger ledgerFor(LimitPolicy policy) {
        PolicyLedger existing = ledgers.get(policy.id());
        if (existing != null) {
            if (existing.policy != policy && !sameBudget(existing.policy, policy)) {
                throw new IllegalArgumentException("cannot change active budget without a new limiter");
            }
            return existing;
        }
        synchronized (policies) {
            registerPolicy(policy);
            return ledgers.computeIfAbsent(policy.id(),
                    id -> new PolicyLedger(this, policy, capacity, depth, width, observationWindow));
        }
    }

    private static final class PolicyLedger {

        private final PermitLedger[] shards;
        private final FluxGateLimiter owner;
        private final LimitPolicy policy;
        private final double staticRate;
        private final double staticBurst;

        PolicyLedger(FluxGateLimiter owner, LimitPolicy policy, int capacity, int depth, int width, Duration window) {
            this.owner = owner;
            this.policy = policy;
            staticRate = owner.limitScaler.scale(policy.limitPerSecond(), owner.allocation.ceiling());
            staticBurst = allocatedBurst(policy, owner.allocation.ceiling());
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

    private void record(long retry, EwmaTrafficEstimator.AdaptiveState state) {
        // The observer must not change an already committed admission decision.
        if (retry == 0L) {
            stats.onAllowed();
        } else {
            stats.onBlocked();
        }
        try {
            if (retry == 0L) {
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

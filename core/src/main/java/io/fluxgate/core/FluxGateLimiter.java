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
    private final int pinnedWaitSpins;
    private final Duration observationWindow;
    private final boolean emptyOnStart;
    private final AtomicReference<Long> emptyStartEpoch = new AtomicReference<>();

    public FluxGateLimiter(Builder builder) {
        maxPolicies = builder.maxPolicies;
        capacity = builder.shardCapacity;
        depth = builder.sketchDepth;
        width = builder.sketchWidth;
        pinnedWaitSpins = builder.pinnedWaitSpins;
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
        ledger.acquire();
        long retry;
        long effectiveNow;
        try {
            effectiveNow = ledger.effectiveNow(nowNanos);
            var grant = allocation.snapshot(effectiveNow);
            double rate = grant.generation() == -1L ? policyLedger.staticRate
                    : limitScaler.scale(policyLedger.policy.limitPerSecond(), grant.share());
            double burst = grant.generation() == -1L ? policyLedger.staticBurst
                    : allocatedBurst(policyLedger.policy, grant.share());
            ledger.advance(effectiveNow, rate, grant.generation(),
                    initialDebt(ledger, policyLedger.policy, grant, effectiveNow, rate));
            ledger.singleProbe.resetCells();
            retry = ledger.prepare(keyHash, rate, burst, ledger.singleProbe);
            if (retry == 0L) {
                ledger.commit(keyHash, ledger.singleProbe);
            }
        } finally {
            ledger.lock.unlock();
        }
        record(retry, estimator.recordLocalPermits(1L, effectiveNow));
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

    /**
     * Construction-time optimization for one known canonical aggregate key per policy.
     * If the policy already has an active ledger (or another pinned key), reuse it unchanged.
     * Both bound and generic paths always resolve to the same authoritative state.
     */
    public Budget bindPinned(LimitPolicy policy, long canonicalKeyHash) {
        return new Budget(ledgerFor(policy, canonicalKeyHash));
    }

    public final class Budget {
        private final PolicyLedger ledger;

        private Budget(PolicyLedger ledger) {
            this.ledger = ledger;
        }

        public long checkNanos(long keyHash, long nowNanos) {
            return FluxGateLimiter.this.checkNanos(keyHash, ledger, nowNanos);
        }

        public boolean isPinned(long keyHash) {
            return ledger.stripe(keyHash) == -1;
        }
    }

    /** The committed alternative, if any, in a successful batch. */
    public enum AdmissionChoice { NONE, PREFERRED, OVERFLOW }

    /** Caller-owned reusable transaction; not safe for concurrent use. */
    public AdmissionBatch newBatch() {
        return new AdmissionBatch();
    }

    public final class AdmissionBatch {
        private final Workspace workspace = new Workspace();
        private AdmissionChoice lastChoice = AdmissionChoice.NONE;

        private AdmissionBatch() {
        }

        public void add(Budget budget, long keyHash) {
            if (workspace.inUse) {
                throw new IllegalStateException("batch is executing");
            }
            if (budget.ledger.owner != FluxGateLimiter.this) {
                throw new IllegalArgumentException("budget belongs to a different limiter");
            }
            workspace.add(budget.ledger, keyHash, 0);
        }

        /**
         * Add one preferred/overflow alternative to the mandatory targets in this transaction.
         * Exactly one alternative is debited on success, preferring the primary. Neither is
         * charged on a failed transaction. A target cannot be both mandatory and alternative.
         */
        public void addAlternative(Budget preferred, long preferredKey, Budget overflow, long overflowKey) {
            if (workspace.inUse || workspace.alternative) {
                throw new IllegalStateException("one alternative per inactive batch");
            }
            if (preferred.ledger.owner != FluxGateLimiter.this || overflow.ledger.owner != FluxGateLimiter.this) {
                throw new IllegalArgumentException("budget belongs to a different limiter");
            }
            if (preferred.ledger == overflow.ledger && preferredKey == overflowKey) {
                throw new IllegalArgumentException("alternative budgets must be distinct");
            }
            workspace.add(preferred.ledger, preferredKey, 1);
            workspace.add(overflow.ledger, overflowKey, 2);
            workspace.alternative = true;
        }

        /** Consumes and clears all targets, even on rejection or exception. */
        public long checkNanos(long nowNanos) {
            if (workspace.inUse) {
                throw new IllegalStateException("batch is executing");
            }
            workspace.inUse = true;
            lastChoice = AdmissionChoice.NONE;
            try {
                long retry = checkWorkspace(workspace, nowNanos);
                lastChoice = workspace.choice;
                return retry;
            } finally {
                workspace.clear();
                workspace.inUse = false;
            }
        }

        /** Read after a check, before clearing or executing the next batch. */
        public AdmissionChoice lastChoice() {
            return lastChoice;
        }

        public void clear() {
            if (workspace.inUse) {
                throw new IllegalStateException("batch is executing");
            }
            workspace.clear();
            lastChoice = AdmissionChoice.NONE;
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
                    workspace.add(ledger, key, 0);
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
        // Validate role conflicts before taking any locks. Duplicates in the mandatory
        // list remain idempotent; a shared logical key cannot be an alternative too.
        if (workspace.alternative) {
            for (int i = 1; i < count; i++) {
                if (targets[i].sameKey(targets[i - 1]) && targets[i].role != targets[i - 1].role) {
                    throw new IllegalArgumentException("target is both mandatory and alternative");
                }
            }
        }
        // Immutable sketch addressing does not require a ledger lock. Move hashing
        // out of the shared aggregate's critical section and reuse the addresses at commit.
        for (int i = 0; i < count; i++) {
            Target target = targets[i];
            if (i == 0 || !target.sameKey(targets[i - 1])) {
                target.probe.resetCells();
                target.ledger.precompute(target.key, target.probe);
            }
        }
        acquireTargets(targets, count);
        PermitLedger previous;
        long effectiveNow = nowNanos;
        long retry = 0L;
        long preferredRetry = 0L;
        long overflowRetry = 0L;
        try {
            for (int i = 0; i < count; i++) {
                effectiveNow = targets[i].ledger.effectiveNow(effectiveNow);
            }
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
                long targetRetry = target.ledger.prepare(target.key, rate, burst, target.probe);
                if (target.role == 0) {
                    retry = Math.max(retry, targetRetry);
                } else if (target.role == 1) {
                    preferredRetry = targetRetry;
                } else {
                    overflowRetry = targetRetry;
                }
            }
            if (workspace.alternative) {
                retry = Math.max(retry, Math.min(preferredRetry, overflowRetry));
            }
            int selected = preferredRetry == 0L ? 1 : 2;
            if (retry == 0L) {
                for (int i = 0; i < count; i++) {
                    Target target = targets[i];
                    if ((target.role == 0 || target.role == selected)
                            && (i == 0 || !target.sameKey(targets[i - 1]))) {
                        target.ledger.commit(target.key, target.probe);
                    }
                }
                if (workspace.alternative) {
                    workspace.choice = selected == 1 ? AdmissionChoice.PREFERRED : AdmissionChoice.OVERFLOW;
                }
            }
        } finally {
            releaseTargets(targets, count);
        }
        record(retry, estimator.recordLocalPermits(1L, effectiveNow));
        return retry;
    }

    private static void acquireTargets(Target[] targets, int count) {
        // The first lock may wait without holding anything. If a later stripe is
        // busy, release the acquired prefix instead of convoying a shared root.
        // Two retries at most; ordered blocking guarantees progress without a
        // contention-based denial or an unbounded spin.
        for (int attempt = 0; attempt < 2; attempt++) {
            PermitLedger previous = null;
            int i = 0;
            for (; i < count; i++) {
                PermitLedger ledger = targets[i].ledger;
                if (ledger == previous) {
                    continue;
                }
                if (previous == null) {
                    ledger.acquireComposite();
                } else if (!ledger.lock.tryLock()) {
                    break;
                }
                previous = ledger;
            }
            if (i == count) {
                return;
            }
            releaseTargets(targets, i);
            Thread.onSpinWait();
        }
        PermitLedger previous = null;
        for (int i = 0; i < count; i++) {
            PermitLedger ledger = targets[i].ledger;
            if (ledger != previous) {
                ledger.acquireComposite();
                previous = ledger;
            }
        }
    }

    private static void releaseTargets(Target[] targets, int count) {
        PermitLedger previous = null;
        for (int i = count - 1; i >= 0; i--) {
            PermitLedger ledger = targets[i].ledger;
            if (ledger != previous) {
                ledger.lock.unlock();
                previous = ledger;
            }
        }
    }

    // Immutable numeric lock ranks: pinned aggregates first, then ordinary stripes.
    // This avoids holding a private identity stripe while waiting for a shared aggregate.
    private static final Comparator<Target> TARGET_ORDER = FluxGateLimiter::compareTargets;

    private static int compareTargets(Target left, Target right) {
        int result = Boolean.compare(left.stripe >= 0, right.stripe >= 0);
        if (result == 0) {
            result = Integer.compare(left.policyLedger.order, right.policyLedger.order);
        }
        if (result == 0) {
            result = Integer.compare(left.stripe, right.stripe);
        }
        return result == 0 ? Long.compare(left.key, right.key) : result;
    }

    private static final class Workspace {
        private Target[] targets = createTargets(8);
        private int count;
        private boolean inUse;
        private boolean alternative;
        private AdmissionChoice choice = AdmissionChoice.NONE;

        private static Target[] createTargets(int capacity) {
            Target[] result = new Target[capacity];
            for (int i = 0; i < capacity; i++) {
                result[i] = new Target();
            }
            return result;
        }

        void add(PolicyLedger policyLedger, long key, int role) {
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
            target.ledger = policyLedger.forStripe(target.stripe);
            target.role = role;
        }

        void clear() {
            for (int i = 0; i < count; i++) {
                targets[i].policyLedger = null;
                targets[i].ledger = null;
            }
            count = 0;
            alternative = false;
            choice = AdmissionChoice.NONE;
            if (targets.length > 64) {
                targets = createTargets(8);
            }
        }
    }

    private static final class Target {
        private PolicyLedger policyLedger;
        private int stripe;
        private int role;
        private long key;
        private PermitLedger ledger;
        private final PermitLedger.Probe probe = new PermitLedger.Probe();

        boolean sameKey(Target other) {
            return ledger == other.ledger && key == other.key;
        }
    }

    private PolicyLedger ledgerFor(LimitPolicy policy) {
        return ledgerFor(policy, null);
    }

    private PolicyLedger ledgerFor(LimitPolicy policy, Long pinnedKey) {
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
                    id -> new PolicyLedger(this, policy, ledgers.size(), pinnedKey));
        }
    }

    private static final class PolicyLedger {

        private volatile PermitLedger[] shards;
        private final int stripeCount;
        private final FluxGateLimiter owner;
        private final LimitPolicy policy;
        private final int order;
        private final long pinnedKey;
        private final PermitLedger pinned;
        private final double staticRate;
        private final double staticBurst;

        PolicyLedger(FluxGateLimiter owner, LimitPolicy policy, int order, Long pinnedKey) {
            this.owner = owner;
            this.policy = policy;
            this.order = order;
            this.pinnedKey = pinnedKey == null ? 0L : pinnedKey;
            pinned = pinnedKey == null ? null : new PermitLedger(owner.observationWindow, owner.pinnedWaitSpins);
            staticRate = owner.limitScaler.scale(policy.limitPerSecond(), owner.allocation.ceiling());
            staticBurst = allocatedBurst(policy, owner.allocation.ceiling());
            stripeCount = Integer.highestOneBit(Math.min(64, Math.min(owner.width, Math.max(1, owner.capacity / 16))));
            // A pure aggregate never allocates sketch arrays. If a caller later
            // uses another key in this policy, create the ordinary stripes once.
            if (pinned == null) {
                shards = createShards();
            }
        }

        private PermitLedger[] createShards() {
            PermitLedger[] result = new PermitLedger[stripeCount];
            for (int i = 0; i < stripeCount; i++) {
                int shardCapacity = owner.capacity / stripeCount + (i < owner.capacity % stripeCount ? 1 : 0);
                int shardWidth = owner.width / stripeCount + (i < owner.width % stripeCount ? 1 : 0);
                result[i] = new PermitLedger(shardCapacity, owner.depth, shardWidth, owner.observationWindow);
            }
            return result;
        }

        int stripe(long key) {
            if (pinned != null && pinnedKey == key) {
                return -1;
            }
            long h = (key ^ (key >>> 33)) * 0xff51afd7ed558ccdL;
            h = (h ^ (h >>> 33)) * 0xc4ceb9fe1a85ec53L;
            return (int) (h ^ (h >>> 33)) & (stripeCount - 1);
        }

        PermitLedger forStripe(int stripe) {
            if (stripe == -1) {
                return pinned;
            }
            PermitLedger[] current = shards;
            if (current == null) {
                synchronized (this) {
                    current = shards;
                    if (current == null) {
                        current = createShards();
                        shards = current;
                    }
                }
            }
            return current[stripe];
        }

        PermitLedger forKey(long key) {
            return forStripe(stripe(key));
        }

        PermitLedger existingForKey(long key) {
            int stripe = stripe(key);
            PermitLedger[] current = shards;
            return stripe == -1 ? pinned : current == null ? null : current[stripe];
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
            PermitLedger ledger = policyLedger.existingForKey(keyHash);
            if (ledger == null) {
                continue;
            }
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
            PermitLedger ledger = policyLedger.existingForKey(keyHash);
            if (ledger == null) {
                continue;
            }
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
        private int pinnedWaitSpins;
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

        /**
         * Optional bounded spin before blocking on a pinned single-budget check.
         * Default zero favors throughput; tune against tail latency and CPU on the
         * actual deployment. No spin can cause denial, and single-core JVMs skip it.
         */
        public Builder withPinnedWaitSpins(int spins) {
            if (spins < 0 || spins > 1024) {
                throw new IllegalArgumentException("pinned wait spins must be between 0 and 1024");
            }
            pinnedWaitSpins = spins;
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

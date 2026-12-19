package io.ratebraid.core;

import io.ratebraid.core.adaptive.EwmaTrafficEstimator;
import io.ratebraid.core.adaptive.LimitScaler;
import io.ratebraid.core.adaptive.QuotaAllocation;
import io.ratebraid.core.adaptive.StaticQuotaPlan;
import io.ratebraid.core.observability.RatebraidMetrics;
import io.ratebraid.core.observability.RatebraidStats;
import io.ratebraid.core.policy.CompiledPolicySet;
import io.ratebraid.core.policy.LimitPolicy;
import io.ratebraid.core.policy.PolicyCompiler;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Local rate limiter. Admission is atomic across all bindings of a request.
 * Policy-local locks protect the exact cache and conservative debt sketch.
 */
public final class RatebraidLimiter {
    private final int maxPolicies;
    private final Map<String, LimitPolicy> policies = new ConcurrentHashMap<>();
    private final Map<String, PolicyLedger> ledgers = new ConcurrentHashMap<>();
    private final RatebraidMetrics metrics;
    private final RatebraidStats stats;
    private final EwmaTrafficEstimator estimator;
    private final LimitScaler limitScaler;
    private final QuotaAllocation allocation;
    private final int capacity;
    private final int depth;
    private final int width;
    private final int pinnedWaitSpins;
    private final Duration observationWindow;
    private final boolean emptyOnStart;
    private final boolean conservationLedger;
    private final boolean leasedQuota;
    // An elided parent is a virtual envelope, not an independently spendable
    // budget. Reserve its ID under the registry lock before exposing the lanes.
    private final HashSet<String> virtualParents = new HashSet<>();
    private final Map<String, Long> closedChildren = new HashMap<>();
    private final LocalPermitEscrow escrow;
    private final long minimumEscrowBurst;
    private final AtomicReference<Long> emptyStartEpoch = new AtomicReference<>();

    public RatebraidLimiter(Builder builder) {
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
        stats = builder.stats == null ? new RatebraidStats() : builder.stats;
        estimator = builder.estimator == null ? new EwmaTrafficEstimator() : builder.estimator;
        limitScaler = Objects.requireNonNull(builder.limitScaler);
        allocation = new QuotaAllocation(builder.quotaShare, builder.leasedQuota);
        emptyOnStart = builder.emptyOnStart;
        conservationLedger = builder.conservationLedger;
        leasedQuota = builder.leasedQuota;
        minimumEscrowBurst = builder.escrowWorkers * builder.minimumBurstPerWorker;
        escrow = builder.escrowWorkers == 0 ? null : new LocalPermitEscrow(builder.escrowWorkers,
                builder.escrowReclaim, builder.adaptiveEscrow, builder.conservationEscrow,
                builder.coalescedEscrow, builder.gatedEscrow, builder.incrementalEscrow, maxPolicies,
                builder.escrowClock,
                observationWindow.toNanos());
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
        policyLedger.validateKey(keyHash);
        if (policyLedger.isEscrowKey(keyHash)) {
            return checkEscrowSingle(policyLedger, escrow.currentWorker());
        }
        PermitLedger ledger = policyLedger.forKey(keyHash);
        ledger.acquire();
        long retry;
        long effectiveNow;
        try {
            effectiveNow = ledger.effectiveNow(escrow == null ? nowNanos : escrow.now());
            var grant = allocation.snapshot(effectiveNow);
            double rate = grant.generation() == -1L ? policyLedger.staticRate
                    : limitScaler.scale(policyLedger.policy.limitPerSecond(), grant.share());
            double burst = grant.generation() == -1L ? policyLedger.staticBurst
                    : allocatedBurst(policyLedger.policy, grant.share());
            advanceLedger(ledger, policyLedger, grant, effectiveNow, rate);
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

    private long checkEscrowSingle(PolicyLedger policy, int worker) {
        long retry;
        long now;
        escrow.lockWorker(worker);
        try {
            now = escrow.now();
            var grant = allocation.snapshot(now);
            retry = escrow.current(policy.escrowIndex, grant.generation())
                    ? escrow.prepareLocal(worker, policy.escrowIndex, now) : LocalPermitEscrow.NEED_GLOBAL;
            if (retry == 0) {
                escrow.commitLocal(worker, policy.escrowIndex, now);
            }
            if (retry != LocalPermitEscrow.NEED_GLOBAL) {
                escrow.record(worker, false, retry, retry > 0);
            }
        } finally {
            escrow.unlockWorker(worker);
        }
        if (retry == LocalPermitEscrow.NEED_GLOBAL) {
            escrow.enterReclaim(worker);
            try {
                now = escrow.now();
                var grant = allocation.snapshot(now);
                ensureEscrowGrant(policy, grant, now);
                retry = escrow.prepareGlobal(policy.escrowIndex, now, false);
                if (retry == 0) {
                    escrow.commitGlobal(worker, policy.escrowIndex, now);
                }
                escrow.record(worker, true, retry, false);
            } finally {
                escrow.leaveReclaim();
            }
        }
        record(retry, estimator.recordLocalPermits(1L, now));
        return retry;
    }

    /** Under global escrow exclusion. Exact conservative fixed-point regional allocation. */
    private void ensureEscrowGrant(PolicyLedger policy, QuotaAllocation.Snapshot grant, long now) {
        if (escrow.current(policy.escrowIndex, grant.generation())) {
            return;
        }
        BigDecimal share = new BigDecimal(grant.share());
        long rate = new BigDecimal(policy.policy.limitPerSecond()).multiply(share).movePointRight(9)
                .setScale(0, RoundingMode.DOWN).longValueExact();
        long burst = escrowBurst(policy.policy, grant.share()) * LocalPermitEscrow.ONE;
        escrow.configure(policy.escrowIndex, rate, burst, grant.generation(), now);
    }

    private static long escrowBurst(LimitPolicy policy, double share) {
        return BigDecimal.valueOf((long) Math.floor(policy.burstTokens())).multiply(new BigDecimal(share))
                .setScale(0, RoundingMode.DOWN).longValueExact();
    }

    /** Opt-in diagnostics, not a request-path operation. */
    public LocalPermitEscrow.Stats escrowStats() {
        if (escrow == null) {
            throw new IllegalStateException("local escrow is not enabled");
        }
        return escrow.stats();
    }

    long escrowWorkerVisits() {
        return escrow.workerVisits();
    }

    int escrowExclusiveCount() {
        return escrow.exclusiveCount();
    }

    LocalPermitEscrow.Balance[] escrowBalances() {
        return escrow.balances();
    }

    public boolean localEscrowEnabled() {
        return escrow != null;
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
            return RatebraidLimiter.this.checkNanos(keyHash, ledger, nowNanos);
        }

        public boolean isPinned(long keyHash) {
            return ledger.stripe(keyHash) == -1;
        }

        public boolean isEscrowed(long keyHash) {
            return ledger.isEscrowKey(keyHash);
        }
    }

    /** The committed alternative, if any, in a successful batch. */
    public enum AdmissionChoice { NONE, PREFERRED, OVERFLOW }

    /** Caller-owned reusable transaction; not safe for concurrent use. */
    public AdmissionBatch newBatch() {
        return new AdmissionBatch(-1);
    }

    /** Optional explicit worker affinity for an exclusively owned reusable batch. */
    public AdmissionBatch newBatch(int worker) {
        if (escrow == null || worker < 0 || worker >= escrow.workerCount()) {
            throw new IllegalArgumentException("invalid local escrow worker");
        }
        return new AdmissionBatch(worker);
    }

    public final class AdmissionBatch {
        private final Workspace workspace;
        private AdmissionChoice lastChoice = AdmissionChoice.NONE;

        private AdmissionBatch(int worker) {
            workspace = new Workspace(worker);
        }

        public void add(Budget budget, long keyHash) {
            if (workspace.inUse) {
                throw new IllegalStateException("batch is executing");
            }
            if (budget.ledger.owner != RatebraidLimiter.this) {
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
            if (preferred.ledger.owner != RatebraidLimiter.this || overflow.ledger.owner != RatebraidLimiter.this) {
                throw new IllegalArgumentException("budget belongs to a different limiter");
            }
            if (preferred.ledger == overflow.ledger && preferredKey == overflowKey) {
                throw new IllegalArgumentException("alternative budgets must be distinct");
            }
            // Validate both before mutating the reusable transaction.
            preferred.ledger.validateKey(preferredKey);
            overflow.ledger.validateKey(overflowKey);
            workspace.addValidated(preferred.ledger, preferredKey, 1);
            workspace.addValidated(overflow.ledger, overflowKey, 2);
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
            Target target = targets[0];
            if (target.escrowIndex >= 0) {
                return checkEscrowSingle(target.policyLedger, workerFor(workspace));
            }
            return checkNanos(target.key, target.policyLedger, nowNanos);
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
            if (target.ledger != null && (i == 0 || !target.sameKey(targets[i - 1]))) {
                target.probe.resetCells();
                target.ledger.precompute(target.key, target.probe);
            }
        }
        if (workspace.hasEscrow) {
            return checkEscrowWorkspace(workspace);
        }
        acquireTargets(targets, count);
        PermitLedger previous;
        long effectiveNow = escrow == null ? nowNanos : escrow.now();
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
                    advanceLedger(target.ledger, target.policyLedger, grant, effectiveNow, rate);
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

    private int workerFor(Workspace workspace) {
        return workspace.worker < 0 ? escrow.currentWorker() : workspace.worker;
    }

    private long checkEscrowWorkspace(Workspace workspace) {
        int worker = workerFor(workspace);
        Target[] targets = workspace.targets;
        int count = workspace.count;
        // Incremental mixed transactions rank conventional locks first. Other
        // pools rank escrow first. Never upgrade a worker lock in place.
        if (workspace.hasConventional) {
            acquireMixed(targets, count, worker, false);
        } else {
            escrow.lockWorker(worker);
        }
        long retry;
        try {
            retry = attemptEscrowWorkspace(workspace, worker, false);
            if (retry != LocalPermitEscrow.NEED_GLOBAL) {
                escrow.record(worker, false, retry, workspace.cachedDenial);
            }
        } finally {
            if (workspace.hasConventional) {
                releaseTargets(targets, count);
            }
            escrow.unlockWorker(worker);
        }
        if (retry == LocalPermitEscrow.NEED_GLOBAL) {
            if (workspace.hasConventional) {
                acquireMixed(targets, count, worker, true);
            } else {
                escrow.enterReclaim(worker);
            }
            try {
                retry = attemptEscrowWorkspace(workspace, worker, true);
                escrow.record(worker, true, retry, false);
            } finally {
                if (workspace.hasConventional) {
                    releaseTargets(targets, count);
                }
                escrow.leaveReclaim();
            }
        }
        record(retry, estimator.recordLocalPermits(1L, workspace.effectiveNow));
        return retry;
    }

    private void acquireMixed(Target[] targets, int count, int worker, boolean global) {
        // Incremental visits can occur after keyed preparation. All mixed
        // operations in this pool take keyed stripes first, so no worker
        // waits for a stripe while a writer waits for that worker.
        if (escrow.incremental()) {
            acquireTargets(targets, count);
            if (global) {
                escrow.enterReclaim(worker);
            } else {
                escrow.lockWorker(worker);
            }
            return;
        }
        // Avoid convoying a worker or the entire pool while a keyed stripe is
        // occupied. Bound retries; blocking in total rank order is the fallback.
        for (int attempt = 0; attempt < 2; attempt++) {
            if (global) {
                escrow.enterGlobal();
            } else {
                escrow.lockWorker(worker);
            }
            PermitLedger previous = null;
            int i = 0;
            for (; i < count; i++) {
                PermitLedger ledger = targets[i].ledger;
                if (ledger == null || ledger == previous) {
                    continue;
                }
                if (!ledger.lock.tryLock()) {
                    break;
                }
                previous = ledger;
            }
            if (i == count) {
                return;
            }
            releaseTargets(targets, i);
            if (global) {
                escrow.leaveGlobal();
            } else {
                escrow.unlockWorker(worker);
            }
            Thread.onSpinWait();
        }
        if (global) {
            escrow.enterGlobal();
        } else {
            escrow.lockWorker(worker);
        }
        acquireTargets(targets, count);
    }

    private long attemptEscrowWorkspace(Workspace workspace, int worker, boolean global) {
        Target[] targets = workspace.targets;
        int count = workspace.count;
        long now = escrow.now();
        if (workspace.hasConventional) {
            for (int i = 0; i < count; i++) {
                if (targets[i].ledger != null) {
                    now = targets[i].ledger.effectiveNow(now);
                }
            }
        }
        workspace.effectiveNow = now;
        workspace.cachedDenial = false;
        var grant = allocation.snapshot(now);
        long mandatory = 0;
        long preferred = 0;
        long overflow = 0;
        boolean unresolved = false;
        boolean preferredCached = false;
        boolean overflowCached = false;
        PermitLedger previous = null;
        double rate = 0;
        double burst = 0;
        for (int i = 0; i < count; i++) {
            Target target = targets[i];
            if (i > 0 && target.sameKey(targets[i - 1])) {
                continue;
            }
            long retry;
            if (target.escrowIndex >= 0) {
                if (global) {
                    ensureEscrowGrant(target.policyLedger, grant, now);
                    retry = escrow.prepareGlobal(target.escrowIndex, now, count > 1);
                } else if (escrow.current(target.escrowIndex, grant.generation())) {
                    retry = escrow.prepareLocal(worker, target.escrowIndex, now);
                } else {
                    retry = LocalPermitEscrow.NEED_GLOBAL;
                }
            } else {
                if (previous != target.ledger) {
                    LimitPolicy policy = target.policyLedger.policy;
                    rate = grant.generation() == -1L ? target.policyLedger.staticRate
                            : limitScaler.scale(policy.limitPerSecond(), grant.share());
                    burst = grant.generation() == -1L ? target.policyLedger.staticBurst
                            : allocatedBurst(policy, grant.share());
                    advanceLedger(target.ledger, target.policyLedger, grant, now, rate);
                    previous = target.ledger;
                }
                retry = target.ledger.prepare(target.key, rate, burst, target.probe);
            }
            if (target.role == 0) {
                if (retry == LocalPermitEscrow.NEED_GLOBAL) {
                    unresolved = true;
                } else {
                    mandatory = Math.max(mandatory, retry);
                    workspace.cachedDenial |= !global && target.escrowIndex >= 0 && retry > 0;
                }
            } else if (target.role == 1) {
                preferred = retry;
                preferredCached = !global && target.escrowIndex >= 0 && retry > 0;
            } else {
                overflow = retry;
                overflowCached = !global && target.escrowIndex >= 0 && retry > 0;
            }
        }
        // A positive mandatory result already proves rejection. Otherwise
        // resolve every mandatory miss and preserve global preferred precedence.
        if (mandatory > 0) {
            if (workspace.alternative && preferred >= 0 && overflow >= 0) {
                mandatory = Math.max(mandatory, Math.min(preferred, overflow));
            }
            return mandatory;
        }
        if (unresolved || (workspace.alternative && (preferred == LocalPermitEscrow.NEED_GLOBAL
                || (preferred > 0 && overflow == LocalPermitEscrow.NEED_GLOBAL)))) {
            return LocalPermitEscrow.NEED_GLOBAL;
        }
        if (workspace.alternative && preferred > 0 && overflow > 0) {
            workspace.cachedDenial = preferredCached || overflowCached;
            return Math.min(preferred, overflow);
        }
        int selected = preferred == 0 ? 1 : 2;
        for (int i = 0; i < count; i++) {
            Target target = targets[i];
            if ((target.role == 0 || target.role == selected)
                    && (i == 0 || !target.sameKey(targets[i - 1]))) {
                if (target.escrowIndex >= 0) {
                    if (global) {
                        escrow.commitGlobal(worker, target.escrowIndex, now);
                    } else {
                        escrow.commitLocal(worker, target.escrowIndex, now);
                    }
                } else {
                    target.ledger.commit(target.key, target.probe);
                }
            }
        }
        if (workspace.alternative) {
            workspace.choice = selected == 1 ? AdmissionChoice.PREFERRED : AdmissionChoice.OVERFLOW;
        }
        return 0;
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
                if (ledger == null || ledger == previous) {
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
            if (ledger != null && ledger != previous) {
                ledger.acquireComposite();
                previous = ledger;
            }
        }
    }

    private static void releaseTargets(Target[] targets, int count) {
        PermitLedger previous = null;
        for (int i = count - 1; i >= 0; i--) {
            PermitLedger ledger = targets[i].ledger;
            if (ledger != null && ledger != previous) {
                ledger.lock.unlock();
                previous = ledger;
            }
        }
    }

    // Immutable numeric lock ranks: pinned aggregates first, then ordinary stripes.
    // This avoids holding a private identity stripe while waiting for a shared aggregate.
    private static final Comparator<Target> TARGET_ORDER = RatebraidLimiter::compareTargets;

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
        private final int worker;
        private int count;
        private boolean hasEscrow;
        private boolean hasConventional;
        private long effectiveNow;
        private boolean cachedDenial;
        private boolean inUse;
        private boolean alternative;
        private AdmissionChoice choice = AdmissionChoice.NONE;

        Workspace() {
            this(-1);
        }

        Workspace(int worker) {
            this.worker = worker;
        }

        private static Target[] createTargets(int capacity) {
            Target[] result = new Target[capacity];
            for (int i = 0; i < capacity; i++) {
                result[i] = new Target();
            }
            return result;
        }

        void add(PolicyLedger policyLedger, long key, int role) {
            policyLedger.validateKey(key);
            addValidated(policyLedger, key, role);
        }

        private void addValidated(PolicyLedger policyLedger, long key, int role) {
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
            target.escrowIndex = target.stripe == -1 ? policyLedger.escrowIndex : -1;
            hasEscrow |= target.escrowIndex >= 0;
            hasConventional |= target.escrowIndex < 0;
            target.ledger = target.escrowIndex >= 0 ? null : policyLedger.forStripe(target.stripe);
            target.role = role;
        }

        void clear() {
            for (int i = 0; i < count; i++) {
                targets[i].policyLedger = null;
                targets[i].ledger = null;
            }
            count = 0;
            hasEscrow = false;
            hasConventional = false;
            effectiveNow = 0;
            cachedDenial = false;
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
        private int escrowIndex;
        private int role;
        private long key;
        private PermitLedger ledger;
        private final PermitLedger.Probe probe = new PermitLedger.Probe();

        boolean sameKey(Target other) {
            return policyLedger == other.policyLedger && key == other.key;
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
            if (pinnedKey != null) {
                existing.validateKey(pinnedKey);
            }
            return existing;
        }
        synchronized (policies) {
            registerPolicy(policy);
            Long exclusiveKey = closedChildren.get(policy.id());
            if (exclusiveKey != null && pinnedKey != null && !exclusiveKey.equals(pinnedKey)) {
                throw new IllegalArgumentException("closed child key must be canonical: " + policy.id());
            }
            return ledgers.computeIfAbsent(policy.id(),
                    id -> new PolicyLedger(this, policy, ledgers.size(),
                            exclusiveKey != null ? exclusiveKey : pinnedKey, exclusiveKey != null));
        }
    }

    private static final class PolicyLedger {

        private volatile PermitLedger[] shards;
        private final int stripeCount;
        private final RatebraidLimiter owner;
        private final LimitPolicy policy;
        private final int order;
        private final long pinnedKey;
        private final boolean hasPinned;
        private final boolean closedChild;
        private final int escrowIndex;
        private final PermitLedger pinned;
        private final double staticRate;
        private final double staticBurst;
        private final FixedPointQuota.Grant fixedStatic;
        private volatile FixedPointQuota.Grant fixedRecent;

        PolicyLedger(RatebraidLimiter owner, LimitPolicy policy, int order, Long pinnedKey, boolean closedChild) {
            this.owner = owner;
            this.policy = policy;
            this.order = order;
            this.pinnedKey = pinnedKey == null ? 0L : pinnedKey;
            hasPinned = pinnedKey != null;
            this.closedChild = closedChild;
            // Small burst pools lose meaningful goodput when their capacity is
            // split; keep the existing exact shared scalar for them. Selection is
            // immutable for the budget's lifetime (including lease changes).
            escrowIndex = hasPinned && owner.escrow != null
                    && escrowBurst(policy, owner.allocation.ceiling()) >= owner.minimumEscrowBurst ? order : -1;
            pinned = hasPinned && escrowIndex < 0
                    ? new PermitLedger(owner.observationWindow, owner.pinnedWaitSpins,
                            owner.conservationLedger, closedChild) : null;
            staticRate = owner.limitScaler.scale(policy.limitPerSecond(), owner.allocation.ceiling());
            staticBurst = allocatedBurst(policy, owner.allocation.ceiling());
            fixedStatic = owner.conservationLedger
                    ? FixedPointQuota.grant(policy, owner.allocation.ceiling(), -1L) : null;
            stripeCount = Integer.highestOneBit(Math.min(64, Math.min(owner.width, Math.max(1, owner.capacity / 16))));
            // A pure aggregate never allocates sketch arrays. If a caller later
            // uses another key in this policy, create the ordinary stripes once.
            if (!hasPinned) {
                shards = createShards();
            } else if (escrowIndex >= 0) {
                owner.escrow.enterGlobal();
                try {
                    long now = owner.escrow.now();
                    owner.ensureEscrowGrant(this, owner.allocation.snapshot(now), now);
                } finally {
                    owner.escrow.leaveGlobal();
                }
            }
        }

        FixedPointQuota.Grant fixedGrant(QuotaAllocation.Snapshot snapshot) {
            if (snapshot.generation() == -1L) {
                return fixedStatic;
            }
            FixedPointQuota.Grant current = fixedRecent;
            if (current == null || current.generation() != snapshot.generation()) {
                current = FixedPointQuota.grant(policy, snapshot.share(), snapshot.generation());
                fixedRecent = current;
            }
            return current;
        }

        void validateKey(long key) {
            if (closedChild && key != pinnedKey) {
                throw new IllegalArgumentException("closed child key must be canonical: " + policy.id());
            }
        }

        boolean isEscrowKey(long key) {
            return escrowIndex >= 0 && key == pinnedKey;
        }

        private PermitLedger[] createShards() {
            PermitLedger[] result = new PermitLedger[stripeCount];
            for (int i = 0; i < stripeCount; i++) {
                int shardCapacity = owner.capacity / stripeCount + (i < owner.capacity % stripeCount ? 1 : 0);
                int shardWidth = owner.width / stripeCount + (i < owner.width % stripeCount ? 1 : 0);
                result[i] = new PermitLedger(shardCapacity, owner.depth, shardWidth,
                        owner.observationWindow, owner.conservationLedger,
                        fixedStatic != null && (owner.leasedQuota || fixedStatic.rate() % FixedPointQuota.ONE != 0));
            }
            return result;
        }

        int stripe(long key) {
            if (hasPinned && pinnedKey == key) {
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
            if (virtualParents.contains(policy.id())) {
                throw new IllegalArgumentException("virtual aggregate cannot be independently spent: " + policy.id());
            }
            if (!policies.containsKey(policy.id()) && policies.size() + virtualParents.size() >= maxPolicies) {
                throw new IllegalArgumentException("maximum number of policies exceeded");
            }
            LimitPolicy existing = policies.putIfAbsent(policy.id(), policy);
            if (existing != null && !sameBudget(existing, policy)) {
                throw new IllegalArgumentException("conflicting policy budget: " + policy.id());
            }
        }
    }

    /** Only a common, static grant on exact ledgers supports the dominance proof. */
    public boolean supportsBudgetElimination() {
        return conservationLedger && !leasedQuota && escrow == null;
    }

    /** Install the entire physical plan and its fences as one registry operation. */
    public void installCompiledPolicies(CompiledPolicySet.Certificate certificate) {
        installPolicies(certificate.groups(), certificate.physical());
    }

    void reserveVirtualParents(Map<LimitPolicy, List<AdmissionLanes.Lane>> groups) {
        installPolicies(groups, List.of());
    }

    /**
     * Reserve fresh aggregate IDs and fence their mandatory children to one key each.
     * The compiler or partition factory must establish traffic coverage. This method
     * independently checks capacity and identity before changing the registry.
     */
    private void installPolicies(Map<LimitPolicy, List<AdmissionLanes.Lane>> groups, List<LimitPolicy> physical) {
        if (!groups.isEmpty() && !supportsBudgetElimination()) {
            throw new IllegalStateException("parent elimination requires static fixed-point allocation without escrow");
        }
        var parents = new HashSet<String>();
        var children = new HashMap<String, AdmissionLanes.Lane>();
        for (var group : groups.entrySet()) {
            var parent = group.getKey();
            var witnesses = List.copyOf(group.getValue());
            if (!parents.add(parent.id()) || witnesses.isEmpty()) {
                throw new IllegalArgumentException("expected unique parents with mandatory children");
            }
            AdmissionLanes.validateEnvelope(parent, witnesses);
            for (var child : witnesses) {
                var prior = children.putIfAbsent(child.policy().id(), child);
                if (prior != null && !prior.equals(child)) {
                    throw new IllegalArgumentException("conflicting child definition: " + child.policy().id());
                }
            }
        }
        synchronized (policies) {
            var ids = new HashSet<>(children.keySet());
            physical.forEach(policy -> ids.add(policy.id()));
            int count = ids.size() + parents.size();
            ids.addAll(parents);
            if (ids.size() != count
                    || ids.stream().anyMatch(id -> policies.containsKey(id) || virtualParents.contains(id))) {
                throw new IllegalArgumentException("aggregate and child IDs must be new and disjoint");
            }
            if (ids.size() > maxPolicies - policies.size() - virtualParents.size()) {
                throw new IllegalArgumentException("maximum number of policies exceeded");
            }
            virtualParents.addAll(parents);
            physical.forEach(policy -> policies.put(policy.id(), policy));
            children.forEach((id, child) -> {
                policies.put(id, child.policy());
                closedChildren.put(id, child.canonicalKeyHash());
            });
        }
    }

    private static boolean sameBudget(LimitPolicy left, LimitPolicy right) {
        return left.limitPerSecond() == right.limitPerSecond()
                && left.burstTokens() == right.burstTokens() && left.windowSeconds() == right.windowSeconds();
    }

    public Collection<LimitPolicy> policies() {
        return List.copyOf(policies.values());
    }

    public RatebraidMetrics metrics() {
        return metrics;
    }

    public RatebraidStats stats() {
        return stats;
    }

    private void advanceLedger(PermitLedger ledger, PolicyLedger policy, QuotaAllocation.Snapshot grant,
                               long now, double legacyRate) {
        if (!conservationLedger) {
            ledger.advance(now, legacyRate, grant.generation(),
                    initialDebt(ledger, policy.policy, grant, now, legacyRate));
            return;
        }
        FixedPointQuota.Grant fixed = policy.fixedGrant(grant);
        long debt = 0;
        if (!ledger.initialized()) {
            if (grant.generation() != -1L) {
                // Initial leased observation, like renewal, begins empty.
                debt = fixed.cap();
            } else if (emptyOnStart) {
                Long origin = emptyStartEpoch.get();
                if (origin == null) {
                    emptyStartEpoch.compareAndSet(null, now);
                    origin = emptyStartEpoch.get();
                }
                long elapsed = Math.max(0L, now - origin);
                debt = fixed.cap();
                if (elapsed > 0) {
                    // Advance from the common origin so lazy stripes retain fractional refill.
                    ledger.advanceFixed(origin, fixed, debt);
                }
            }
        }
        ledger.advanceFixed(now, fixed, debt);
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
            if (policyLedger.isEscrowKey(keyHash) && escrow.isHot(policyLedger.escrowIndex)) {
                return true;
            }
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
            if (policyLedger.isEscrowKey(keyHash)) {
                estimate = Math.max(estimate, escrow.observations(policyLedger.escrowIndex));
            }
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
        private int pinnedWaitSpins = -1; // No explicit wait policy.
        private int escrowWorkers;
        private long escrowReclaim;
        private boolean adaptiveEscrow;
        private boolean conservationEscrow;
        private boolean coalescedEscrow;
        private boolean gatedEscrow;
        private boolean incrementalEscrow;
        private boolean conservationLedger;
        private long minimumBurstPerWorker = 8;
        private LongSupplier escrowClock = System::nanoTime;
        private Duration rotationPeriod = Duration.ofSeconds(1);
        private Duration sliceWindow;
        private RatebraidMetrics metrics = RatebraidMetrics.noop();
        private RatebraidStats stats;
        private EwmaTrafficEstimator estimator;
        private LimitScaler limitScaler = new LimitScaler();
        private double quotaShare = 1d;
        private boolean leasedQuota;
        private boolean emptyOnStart;
        private Collection<LimitPolicy> policies = PolicyCompiler.defaults().policies();

        /**
         * Optional bounded spin before blocking on a pinned single-budget check.
         * Ordinary single checks default to blocking. A fenced child left by
         * parent elimination retains the composite wait policy. An explicit
         * value (including zero) overrides either default on single checks.
         * No spin can cause denial, and single-core JVMs skip it.
         */
        public Builder withPinnedWaitSpins(int spins) {
            if (spins < 0 || spins > 1024) {
                throw new IllegalArgumentException("pinned wait spins must be between 0 and 1024");
            }
            pinnedWaitSpins = spins;
            return this;
        }

        /** Opt in to integer nano-permit accounting. Leased generations start empty. */
        public Builder withConservationLedger() {
            conservationLedger = true;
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

        /** Experimental count-triggered, one-permit-reserve local escrow.
         * Retains the existing scalar fallback guard and implies the exact ledger. */
        public Builder withConservationEscrow(int workers) {
            withLocalEscrow(workers, 0, true, 8);
            conservationEscrow = true;
            return withConservationLedger();
        }

        /**
         * Opt in to escrow for pinned aggregate keys, with atomic mixed keyed
         * compositions. Uses the limiter's monotonic clock at admission (not
         * caller-supplied timestamps); grants and aggregates start empty.
         */
        public Builder withLocalEscrow(int workers, long reclaimTokens, boolean adaptive) {
            return withLocalEscrow(workers, reclaimTokens, adaptive, 8);
        }

        /** A zero minimum explicitly opts tiny bursts into conservative split escrow. */
        public Builder withLocalEscrow(int workers, long reclaimTokens, boolean adaptive,
                                       long minimumBurstPerWorker) {
            if (workers < 1 || workers > LocalPermitEscrow.MAX_SHARDS
                    || reclaimTokens < 0 || reclaimTokens > LocalPermitEscrow.ONE
                    || minimumBurstPerWorker < 0 || minimumBurstPerWorker > LocalPermitEscrow.ONE) {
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

        Builder withEscrowClock(LongSupplier clock) {
            escrowClock = Objects.requireNonNull(clock);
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

        public Builder withMetrics(RatebraidMetrics metrics) {
            this.metrics = metrics;
            return this;
        }

        public Builder withStats(RatebraidStats stats) {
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

        public RatebraidLimiter build() {
            return new RatebraidLimiter(this);
        }
    }
}

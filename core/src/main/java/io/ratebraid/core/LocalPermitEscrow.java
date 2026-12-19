package io.ratebraid.core;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Bounded, exclusively owned JVM-local aggregate budgets. Local checks touch one
 * worker lock; reclaim settles participating shards before moving credit or
 * refill entitlement. No external coordination or background task.
 */
public final class LocalPermitEscrow {
    static final long ONE = 1_000_000_000L;
    static final long NEED_GLOBAL = -1L;
    static final int MAX_SHARDS = 64;
    static final int MAX_BUDGETS = 256;
    private static final long SAMPLE_NANOS = 100_000_000L;
    private static final long REBALANCE_NANOS = 20_000_000L;
    private static final long MAX_WEIGHT = 1_000_000L;
    private static final int RESERVE_DIVISOR = 6;
    private static final long SHARE_SCALE = 1_000_000L;

    /** Integral, already geographically allocated rates and bursts. Zero disables a budget. */
    public record Budget(String id, long permitsPerSecond, long burst) {
        public Budget {
            if (id == null || id.isBlank() || permitsPerSecond < 0 || permitsPerSecond > ONE
                    || burst < 0 || burst > ONE) {
                throw new IllegalArgumentException("invalid local aggregate budget");
            }
        }
    }

    /** Immutable, reusable set of mandatory budgets. */
    public static final class Composition {
        private final LocalPermitEscrow owner;
        private final int[] indexes;

        private Composition(LocalPermitEscrow owner, int[] indexes) {
            this.owner = owner;
            this.indexes = indexes;
        }
    }

    public record Stats(long fastAllowed, long slowAllowed, long denied, long cachedDenied,
                        long transferredNanoPermits, long rebalances) {
    }

    private final Shard[] shards;
    private final Worker[] workers;
    private final EscrowGate gate;
    private final Reconciliation incremental;
    // Rates are nano-permits/second, caps and credits are nano-permits.
    private final long[] rates;
    private final long[] caps;
    private final long[] generations;
    private final long[] lastRebalance;
    private final boolean[] biased;
    private final long[] weights;
    private final Map<String, Integer> indexes;
    private final long reclaimLimit;
    private final boolean adaptive;
    private final boolean conservation;
    // Scratch protected by global exclusion, valid only between prepare and commit.
    private final Shard[] richest;
    private final AtomicLongArray emptyUntil;
    private final LongSupplier clock;
    private final long observationNanos;

    /** Original fixed-refill escrow, starting empty. */
    public LocalPermitEscrow(int workerCount, long reclaimTokens, List<Budget> budgets) {
        this(workerCount, reclaimTokens, false, budgets);
    }

    /** Opt in to demand-weighted local refill and burst ownership. Starts empty. */
    public LocalPermitEscrow(int workerCount, long reclaimTokens, boolean adaptive, List<Budget> budgets) {
        this(workerCount, reclaimTokens, adaptive, budgets, System::nanoTime);
    }

    LocalPermitEscrow(int workerCount, long reclaimTokens, List<Budget> budgets, LongSupplier clock) {
        this(workerCount, reclaimTokens, false, budgets, clock);
    }

    LocalPermitEscrow(int workerCount, long reclaimTokens, boolean adaptive, List<Budget> budgets,
                      LongSupplier clock) {
        this(workerCount, reclaimTokens, adaptive, false, budgets, clock);
    }

    LocalPermitEscrow(int workerCount, long reclaimTokens, boolean adaptive, boolean conservation,
                      List<Budget> budgets, LongSupplier clock) {
        this(workerCount, reclaimTokens, adaptive, conservation, false, budgets, clock);
    }

    LocalPermitEscrow(int workerCount, long reclaimTokens, boolean adaptive, boolean conservation,
                      boolean coalesced, List<Budget> budgets, LongSupplier clock) {
        this(workerCount, reclaimTokens, adaptive, conservation, coalesced, false, budgets, clock);
    }

    /** Adaptive-16 with a single coordinator for peer reclaim. */
    public static LocalPermitEscrow gatedAdaptive16(int workers, List<Budget> budgets) {
        return new LocalPermitEscrow(workers, 16, true, false, false, true, budgets, System::nanoTime);
    }

    /** Incremental adaptive-16. Only selected workers yield to the coordinator. */
    public static LocalPermitEscrow incrementalAdaptive16(int workers, List<Budget> budgets) {
        return new LocalPermitEscrow(workers, 16, true, false, false, false, true, budgets, System::nanoTime);
    }

    LocalPermitEscrow(int workerCount, long reclaimTokens, boolean adaptive, boolean conservation,
                      boolean coalesced, boolean gated, List<Budget> budgets, LongSupplier clock) {
        this(workerCount, reclaimTokens, adaptive, conservation, coalesced, gated, false, budgets, clock);
    }

    LocalPermitEscrow(int workerCount, long reclaimTokens, boolean adaptive, boolean conservation,
                      boolean coalesced, boolean gated, boolean selective, List<Budget> budgets, LongSupplier clock) {
        this(workerCount, reclaimTokens, adaptive, conservation, coalesced, gated, selective, definitions(budgets),
                clock, ONE, budgets.size());
        long now = clock.getAsLong();
        for (Budget budget : budgets) {
            configure(indexes.get(budget.id()), budget.permitsPerSecond() * ONE,
                    budget.burst() * ONE, -1L, now);
        }
    }

    /** Internal pool: slots assigned to immutable pinned policy ledger ranks. */
    LocalPermitEscrow(int workerCount, long reclaimTokens, boolean adaptive, boolean conservation,
                      boolean coalesced, boolean gated, boolean selective, int capacity,
                      LongSupplier clock, long observationNanos) {
        this(workerCount, reclaimTokens, adaptive, conservation, coalesced, gated, selective, Map.of(),
                clock, observationNanos, capacity);
    }

    private LocalPermitEscrow(int workerCount, long reclaimTokens, boolean adaptive, boolean conservation,
                              boolean coalesced, boolean gated, boolean selective, Map<String, Integer> indexes,
                              LongSupplier clock, long observationNanos, int capacity) {
        if (workerCount < 1 || workerCount > MAX_SHARDS || reclaimTokens < 0 || reclaimTokens > ONE
                || capacity < 1 || capacity > MAX_BUDGETS || observationNanos <= 0) {
            throw new IllegalArgumentException("invalid escrow configuration");
        }
        this.clock = Objects.requireNonNull(clock);
        this.indexes = indexes;
        this.adaptive = adaptive;
        this.conservation = conservation;
        if (selective && (gated || coalesced || conservation || !adaptive || reclaimTokens != 16)) {
            throw new IllegalArgumentException("incremental mode requires adaptive-16");
        }
        gate = gated || selective ? new EscrowGate(workerCount, selective) : null;
        incremental = selective ? new Reconciliation(capacity, workerCount) : null;
        richest = coalesced ? new Shard[capacity] : null;
        this.observationNanos = observationNanos;
        reclaimLimit = reclaimTokens * ONE;
        rates = new long[capacity];
        caps = new long[capacity];
        generations = new long[capacity];
        lastRebalance = new long[capacity];
        biased = new boolean[capacity];
        Arrays.fill(generations, Long.MIN_VALUE);
        shards = new Shard[workerCount];
        workers = new Worker[workerCount];
        weights = new long[workerCount];
        long now = clock.getAsLong();
        emptyUntil = new AtomicLongArray(capacity);
        for (int b = 0; b < capacity; b++) {
            emptyUntil.set(b, now);
        }
        for (int w = 0; w < workerCount; w++) {
            if (gate != null) {
                gate.initialize(w);
            }
            Shard shard = new Shard(capacity, now, gate != null);
            shards[w] = shard;
            workers[w] = new Worker(w);
        }
    }

    private static Map<String, Integer> definitions(List<Budget> budgets) {
        var definitions = List.copyOf(budgets);
        var names = new HashMap<String, Integer>();
        for (Budget budget : definitions) {
            if (names.putIfAbsent(budget.id(), names.size()) != null) {
                throw new IllegalArgumentException("duplicate budget");
            }
        }
        return Map.copyOf(names);
    }

    int workerCount() {
        return shards.length;
    }

    long now() {
        return clock.getAsLong();
    }

    int currentWorker() {
        return (int) Math.floorMod(Thread.currentThread().getId(), (long) shards.length);
    }

    boolean current(int budget, long generation) {
        return generations[budget] == generation;
    }

    /**
     * First registration or new grant. Caller has global exclusion (or is
     * constructing the unpublished pool). Discard old credits and all unearned
     * refill across the transition; never carry a previous grant's entitlement.
     */
    void configure(int budget, long rate, long cap, long generation, long now) {
        boolean fence = incremental != null && incremental.worker >= 0;
        if (fence) {
            gate.fenceGrant();
        }
        if (cap < ONE) {
            rate = 0;
        }
        rates[budget] = rate;
        caps[budget] = cap;
        generations[budget] = generation;
        lastRebalance[budget] = now;
        biased[budget] = false;
        emptyUntil.set(budget, now);
        for (int w = 0; w < shards.length; w++) {
            Shard shard = shards[w];
            shard.credit[budget] = 0;
            shard.cap[budget] = equalShare(cap, w);
            setRate(shard, budget, equalShare(rate, w));
            shard.last[budget] = now;
            shard.remainder[budget] = 0;
            shard.sampleStart[budget] = now;
            shard.samples[budget] = 0;
        }
        if (fence) {
            gate.resumePeers();
        }
    }

    private long equalShare(long total, int worker) {
        return total / shards.length + (worker < total % shards.length ? 1 : 0);
    }

    private static void setRate(Shard shard, int budget, long rate) {
        shard.rateWhole[budget] = rate / ONE;
        shard.rateFraction[budget] = rate % ONE;
        shard.multiplyLimit[budget] = shard.rateWhole[budget] == 0
                ? Long.MAX_VALUE : Long.MAX_VALUE / shard.rateWhole[budget];
    }

    /** Precompile once, independent of request identity. Duplicate IDs debit only once. */
    public Composition compose(String... budgetIds) {
        Objects.requireNonNull(budgetIds);
        if (budgetIds.length == 0 || budgetIds.length > MAX_BUDGETS) {
            throw new IllegalArgumentException("invalid composition size");
        }
        int[] selected = new int[budgetIds.length];
        for (int i = 0; i < budgetIds.length; i++) {
            Integer index = indexes.get(budgetIds[i]);
            if (index == null) {
                throw new IllegalArgumentException("unknown budget");
            }
            selected[i] = index;
        }
        Arrays.sort(selected);
        int count = 1;
        for (int i = 1; i < selected.length; i++) {
            if (selected[i] != selected[count - 1]) {
                selected[count++] = selected[i];
            }
        }
        return new Composition(this, Arrays.copyOf(selected, count));
    }

    public Worker worker(int index) {
        return workers[index];
    }

    public final class Worker {
        private final int index;

        private Worker(int index) {
            this.index = index;
        }

        public boolean tryAcquire(Composition composition) {
            if (composition.owner != LocalPermitEscrow.this) {
                throw new IllegalArgumentException("composition belongs to another escrow pool");
            }
            int[] selected = composition.indexes;
            lockWorker(index);
            try {
                long now = clock.getAsLong();
                boolean needsGlobal = false;
                long retry = 0;
                for (int b : selected) {
                    long result = prepareLocal(index, b, now);
                    if (result == NEED_GLOBAL) {
                        needsGlobal = true;
                    } else {
                        retry = Math.max(retry, result);
                    }
                }
                if (retry > 0) {
                    record(index, false, retry, true);
                    return false;
                }
                if (!needsGlobal) {
                    for (int b : selected) {
                        commitLocal(index, b, now);
                    }
                    record(index, false, 0, false);
                    return true;
                }
            } finally {
                unlockWorker(index);
            }
            enterReclaim(index);
            try {
                long now = clock.getAsLong();
                for (int b : selected) {
                    long retry = prepareGlobal(b, now, selected.length > 1);
                    if (retry > 0) {
                        record(index, true, retry, false);
                        return false;
                    }
                }
                for (int b : selected) {
                    commitGlobal(index, b, now);
                }
                record(index, true, 0, false);
                return true;
            } finally {
                leaveReclaim();
            }
        }
    }

    // Prepare and commit require local or coordinator exclusion. The
    // enclosing limiter may combine these with its ordinary ledger locks.
    long prepareLocal(int worker, int budget, long now) {
        Shard local = shards[worker];
        // A sub-permit partition can never grant a local permit. Only the
        // coordinator touches its cells, so even a full sweep needs no drain.
        if (!coordinatorOnly(budget)) {
            refill(local, budget, now);
        }
        if (rates[budget] == 0) {
            return Long.MAX_VALUE;
        }
        if (!coordinatorOnly(budget) && local.credit[budget] >= ONE) {
            return 0;
        }
        if (shards.length == 1) {
            return retry(rates[budget], ONE - local.credit[budget]);
        }
        long remaining = emptyUntil.get(budget) - now;
        return remaining > 0 ? remaining : NEED_GLOBAL;
    }

    long prepareGlobal(int budget, long now, boolean composite) {
        if (rates[budget] == 0) {
            return Long.MAX_VALUE;
        }
        if (incremental != null && !coordinatorOnly(budget)) {
            return incremental.prepare(budget, now);
        }
        long total = 0;
        Shard best = null;
        for (Shard shard : shards) {
            refill(shard, budget, now);
            total += shard.credit[budget];
            if (richest != null && composite && (best == null || shard.credit[budget] > best.credit[budget])) {
                best = shard;
            }
        }
        if (richest != null) {
            richest[budget] = best;
        }
        if (total >= ONE) {
            return 0;
        }
        return insufficient(budget, now, total);
    }

    private long insufficient(int budget, long now, long total) {
        // Remainders sum to less than N nano-permits. Optimistic deficit
        // bound is safe for a shared negative proof, even during rebalance.
        long missing = ONE - total - (shards.length - 1);
        long delay = retry(rates[budget], missing);
        if (missing > 0) {
            emptyUntil.set(budget, now + delay);
        }
        return delay;
    }

    private static long retry(long rate, long missing) {
        if (rate == 0) {
            return Long.MAX_VALUE;
        }
        // missing <= ONE, so the numerator <= 10^18; avoid ceil overflow.
        long numerator = Math.max(0L, missing) * ONE;
        return Math.max(1L, numerator / rate + (numerator % rate == 0 ? 0 : 1));
    }

    void commitLocal(int worker, int budget, long now) {
        Shard local = shards[worker];
        local.credit[budget] -= ONE;
        observe(local, budget, now);
    }

    void commitGlobal(int worker, int budget, long now) {
        Shard local = shards[worker];
        if (incremental != null && !coordinatorOnly(budget)) {
            incremental.commit(budget, now);
            return;
        }
        if (conservation && local.credit[budget] < ONE) {
            exchangeFullOwner(local, budget);
        }
        long localDebit = Math.min(ONE, local.credit[budget]);
        local.credit[budget] -= localDebit;
        long missing = ONE - localDebit;
        if (missing != 0) {
            debitPeers(worker, budget, missing);
        }
        observe(local, budget, now);
        if (conservation && missing != 0) {
            rebalanceConservation(worker, budget);
        }
        if (missing != 0) {
            // The conservation controller derives reclaim from owned headroom,
            // not from a separate operator-supplied batch parameter.
            long headroom = local.cap[budget] - local.credit[budget];
            long wanted = conservation ? headroom : Math.min(reclaimLimit, headroom);
            long moved = debitPeers(worker, budget, wanted);
            local.credit[budget] += moved;
            local.transferred = saturatingAdd(local.transferred, moved);
        }
        if (richest != null && missing == 0) {
            topUpSibling(local, richest[budget], budget);
        }
        if (incremental == null && !conservation && adaptive && missing != 0
                && now - lastRebalance[budget] >= REBALANCE_NANOS) {
            rebalance(worker, budget, now);
        }
    }

    // Another budget already paid for this all-worker pass. On a successful
    // composition, move existing credit only. Keep at least half of the donor's
    // capacity (and one permit), and avoid transfers smaller than one permit.
    private void topUpSibling(Shard local, Shard donor, int b) {
        if (donor == null || donor == local) {
            return;
        }
        long reserve = Math.max(ONE, donor.cap[b] - donor.cap[b] / 2);
        long limit = Math.min(reclaimLimit, local.cap[b] - local.credit[b]);
        long move = Math.min(limit, donor.credit[b] - reserve);
        if (move >= ONE) {
            donor.credit[b] -= move;
            local.credit[b] += move;
            if (local.credit[b] == local.cap[b]) {
                local.remainder[b] = 0;
            }
            local.transferred = saturatingAdd(local.transferred, move);
        }
    }

    private void observe(Shard local, int budget, long now) {
        if (conservation) {
            // Bound each worker's evidence by one burst. Count only committed
            // work; no wall-clock sample window or rejected-demand signal.
            local.samples[budget] = Math.min(caps[budget] / ONE, local.samples[budget] + 1);
        } else if (adaptive) {
            if (now - local.sampleStart[budget] >= SAMPLE_NANOS) {
                local.sampleStart[budget] = now;
                local.samples[budget] = 0;
            }
            local.samples[budget] = Math.min(MAX_WEIGHT, local.samples[budget] + 1);
        }
        long epoch = Math.floorDiv(now, observationNanos);
        if (epoch != local.epoch[budget]) {
            local.epoch[budget] = epoch;
            local.observations[budget] = 1;
        } else {
            local.observations[budget] = saturatingAdd(local.observations[budget], 1);
        }
    }

    /**
     * Rebalance only after successful global admission. The incremental
     * path settles each shard when installing decreases. Other modes settle
     * at now in prepareGlobal. Partition future refill and cap exactly; preserve
     * existing integer balances by moving cap-shrink surplus into headroom.
     * Unused fractional credit is discarded, never carried into a new rate.
     */
    private void rebalance(int worker, int budget, long now) {
        lastRebalance[budget] = now;
        long totalWeight = 0;
        long maxWeight = 0;
        for (int i = 0; i < shards.length; i++) {
            if (incremental == null) {
                Shard shard = shards[i];
                weights[i] = now - shard.sampleStart[budget] < SAMPLE_NANOS ? shard.samples[budget] : 0;
            }
            totalWeight += weights[i];
            maxWeight = Math.max(maxWeight, weights[i]);
        }
        // A noisy small sample should not break balanced ownership. Strong
        // concentration is required before biasing; otherwise restore equality.
        boolean skew = totalWeight >= 4 && maxWeight >= 3 && maxWeight * 2 >= totalWeight
                && maxWeight * 2 * shards.length > totalWeight * 3;
        if (!skew && !biased[budget]) {
            return;
        }
        biased[budget] = skew;
        long assignedRate = 0;
        long assignedCap = 0;
        long surplus = 0;
        long rate = rates[budget];
        long cap = caps[budget];
        // Use the same ownership fraction for rate and cap. Otherwise a cold
        // shard can hold a large empty burst but too little refill, while a hot
        // shard discards its extra refill at a smaller cap.
        long minimum = Math.min(SHARE_SCALE / shards.length, (2 * ONE * SHARE_SCALE + cap - 1) / cap);
        long floor = Math.max(SHARE_SCALE / (shards.length * RESERVE_DIVISOR), minimum);
        long dynamic = SHARE_SCALE - floor * shards.length;
        long assignedShare = 0;
        for (int i = 0; i < shards.length; i++) {
            Shard shard = shards[i];
            long share = skew ? floor + dynamic * weights[i] / totalWeight : 0;
            assignedShare += share;
            if (i == shards.length - 1 && skew) {
                share += SHARE_SCALE - assignedShare;
            }
            long nextRate = skew ? scaledShare(rate, share) : equalShare(rate, i);
            long nextCap = skew ? scaledShare(cap, share) : equalShare(cap, i);
            assignedRate += nextRate;
            assignedCap += nextCap;
            if (i == shards.length - 1) {
                // Integer rounding residual is < N; conserve both totals exactly.
                nextRate += rate - assignedRate;
                nextCap += cap - assignedCap;
            }
            if (incremental != null) {
                incremental.nextRates[i] = nextRate;
                incremental.nextCaps[i] = nextCap;
                continue;
            }
            setRate(shard, budget, nextRate);
            shard.cap[budget] = nextCap;
            shard.remainder[budget] = 0;
            long extra = Math.max(0, shard.credit[budget] - nextCap);
            shard.credit[budget] -= extra;
            surplus += extra;
        }
        if (incremental != null) {
            incremental.redistribute(budget, now);
        }
        for (int step = 0; step < shards.length && surplus > 0; step++) {
            Shard shard = shards[(worker + step) % shards.length];
            long moved = Math.min(surplus, shard.cap[budget] - shard.credit[budget]);
            shard.credit[budget] += moved;
            surplus -= moved;
            shards[worker].transferred = saturatingAdd(shards[worker].transferred, moved);
        }
        shards[worker].rebalances = saturatingAdd(shards[worker].rebalances, 1);
    }

    /**
     * A migrating hot worker can need capacity well before B observations.
     * At a successful global commit all balances are settled and locked.
     * Exchange a below-average allocation with a full above-average peer
     * after N committed observations on the borrower. The donor retains its
     * new full cap. Neither the grant nor total integer credit changes.
     */
    private void exchangeFullOwner(Shard local, int b) {
        long average = caps[b] / shards.length;
        if (local.cap[b] >= average || local.samples[b] < shards.length) {
            return;
        }
        Shard donor = null;
        for (Shard peer : shards) {
            if (peer.cap[b] > average && peer.credit[b] == peer.cap[b]
                    && (donor == null || peer.cap[b] > donor.cap[b])) {
                donor = peer;
            }
        }
        if (donor == null) {
            return;
        }
        long delta = donor.cap[b] - local.cap[b];
        long donorRate = donor.rateWhole[b] * ONE + donor.rateFraction[b];
        setRate(donor, b, local.rateWhole[b] * ONE + local.rateFraction[b]);
        setRate(local, b, donorRate);
        donor.cap[b] -= delta;
        local.cap[b] += delta;
        donor.credit[b] -= delta;
        local.credit[b] += delta;
        donor.remainder[b] = 0;
        local.remainder[b] = 0;
        // End the old sample epoch so it cannot immediately undo the swap.
        for (Shard peer : shards) {
            peer.samples[b] = 0;
        }
        local.transferred = saturatingAdd(local.transferred, delta);
        local.rebalances = saturatingAdd(local.rebalances, 1);
    }

    /**
     * q_i = 1 + (B-N) * count_i / sum(counts). Rebalance only on a successful
     * reclaim after at least one burst's worth of committed observations.
     * Total cap/rate exactly conserved, each worker retains >= one permit.
     * For a grant too small for that floor, retain its equal split.
     */
    private void rebalanceConservation(int worker, int budget) {
        long cap = caps[budget];
        long burst = cap / ONE;
        if (burst < shards.length) {
            return;
        }
        long total = 0;
        for (int i = 0; i < shards.length; i++) {
            weights[i] = shards[i].samples[budget];
            total += weights[i];
        }
        if (total < burst) {
            return;
        }
        long dynamicCap = cap - shards.length * ONE;
        long assignedCap = 0, assignedRate = 0, surplus = 0;
        boolean changed = false;
        for (int i = 0; i < shards.length; i++) {
            Shard shard = shards[i];
            long nextCap = i == shards.length - 1 ? cap - assignedCap
                    : ONE + FixedPointQuota.proportional(dynamicCap, weights[i], total);
            assignedCap += nextCap;
            long nextRate = i == shards.length - 1 ? rates[budget] - assignedRate
                    : FixedPointQuota.proportional(rates[budget], nextCap, cap);
            assignedRate += nextRate;
            shard.samples[budget] = 0;
            if (nextCap != shard.cap[budget]
                    || nextRate != shard.rateWhole[budget] * ONE + shard.rateFraction[budget]) {
                changed = true;
                setRate(shard, budget, nextRate);
                shard.cap[budget] = nextCap;
                // Discard the sub-nano-permit residue, never mint credit.
                shard.remainder[budget] = 0;
                long extra = Math.max(0, shard.credit[budget] - nextCap);
                shard.credit[budget] -= extra;
                surplus += extra;
            }
        }
        for (int step = 0; step < shards.length && surplus > 0; step++) {
            Shard shard = shards[(worker + step) % shards.length];
            long moved = Math.min(surplus, shard.cap[budget] - shard.credit[budget]);
            shard.credit[budget] += moved;
            surplus -= moved;
            shards[worker].transferred = saturatingAdd(shards[worker].transferred, moved);
        }
        if (changed) {
            shards[worker].rebalances = saturatingAdd(shards[worker].rebalances, 1);
        }
    }

    private static long scaledShare(long total, long share) {
        // Quotient/remainder arithmetic avoids overflow for the 10^18 maximum.
        return (total / SHARE_SCALE) * share + (total % SHARE_SCALE) * share / SHARE_SCALE;
    }

    private long debitPeers(int worker, int budget, long amount) {
        long remaining = amount;
        for (int step = 1; step < shards.length && remaining > 0; step++) {
            Shard donor = shards[(worker + step) % shards.length];
            long debit = Math.min(remaining, donor.credit[budget]);
            donor.credit[budget] -= debit;
            remaining -= debit;
        }
        return amount - remaining;
    }

    /** Exact integer refill, with fractional nano-permits carried below capacity. */
    private void refill(Shard shard, int b, long now) {
        shard.seen[b] = true;
        long elapsed = now - shard.last[b];
        if (elapsed <= 0) {
            return;
        }
        shard.last[b] = now;
        long room = shard.cap[b] - shard.credit[b];
        if (room == 0) {
            shard.remainder[b] = 0;
            return;
        }
        long whole = shard.rateWhole[b];
        long fraction = shard.rateFraction[b];
        long add = elapsed > shard.multiplyLimit[b] ? room : Math.min(room, elapsed * whole);
        if (fraction != 0 && add < room) {
            long residual = (elapsed % ONE) * fraction + shard.remainder[b];
            long extra = (elapsed / ONE) * fraction + residual / ONE;
            add += Math.min(room - add, extra);
            shard.remainder[b] = add == room ? 0 : residual % ONE;
        } else {
            shard.remainder[b] = 0;
        }
        shard.credit[b] += add;
    }

    private boolean coordinatorOnly(int b) {
        return incremental != null && shards.length > 1 && caps[b] < shards.length * ONE;
    }

    boolean incremental() {
        return incremental != null;
    }

    // Sequential replay only. Counts borrower and every peer drain, even
    // revisits for refunds, demand sampling and ownership changes.
    long workerVisits() {
        return incremental == null ? 0 : gate.visits();
    }

    void enterReclaim(int worker) {
        if (incremental == null) {
            enterGlobal();
        } else {
            gate.begin(worker);
            incremental.worker = worker;
        }
    }

    void leaveReclaim() {
        if (incremental == null) {
            leaveGlobal();
        } else {
            incremental.abortRemaining();
            incremental.worker = -1;
            gate.finish();
        }
    }

    /**
     * Single slow writer. Peers remain available between visits. A loan
     * removes equal credit and cap, so a concurrent local refill cannot
     * consume the space needed to refund an aborted composition. Workspaces
     * are bounded by the pool configuration and reused under the writer.
     */
    private final class Reconciliation {
        private final long[][] loans;
        private final long[][] evidence;
        private final int[] extent;
        private final long[] reserved;
        private final long[] watermark;
        private final int[] pending;
        private final long[] nextRates;
        private final long[] nextCaps;
        private int count;
        private int worker = -1;

        Reconciliation(int capacity, int n) {
            loans = new long[capacity][n];
            evidence = new long[capacity][n];
            extent = new int[capacity];
            reserved = new long[capacity];
            watermark = new long[capacity];
            pending = new int[capacity];
            nextRates = new long[n];
            nextCaps = new long[n];
        }

        long prepare(int b, long now) {
            Shard local = shards[worker];
            refill(local, b, now);
            long due = ONE - local.credit[b];
            if (due <= 0) {
                return 0;
            }
            pending[count++] = b;
            watermark[b] = local.last[b];
            boolean sample = now - lastRebalance[b] >= REBALANCE_NANOS;
            long target = due + Math.min(reclaimLimit, local.cap[b]);
            long sum = 0;
            for (int step = 1; step < shards.length && sum < target; step++) {
                int i = (worker + step) % shards.length;
                gate.visit(i);
                Shard donor = shards[i];
                refill(donor, b, now);
                long move = Math.min(target - sum, donor.credit[b]);
                loans[b][i] = move;
                if (sample) {
                    evidence[b][i] = weight(donor, b, now);
                }
                donor.credit[b] -= move;
                donor.cap[b] -= move;
                if (move != 0 && donor.last[b] - watermark[b] > 0) {
                    watermark[b] = donor.last[b];
                }
                sum += move;
                gate.releasePeer(i);
                extent[b] = step;
            }
            reserved[b] = sum;
            return sum >= due ? 0 : insufficient(b, now, local.credit[b] + sum);
        }

        void commit(int b, long now) {
            Shard local = shards[worker];
            if (local.credit[b] >= ONE) {
                commitLocal(worker, b, now);
                return;
            }
            long moved = reserved[b] - (ONE - local.credit[b]);
            local.credit[b] = moved;
            local.last[b] = watermark[b];
            local.transferred = saturatingAdd(local.transferred, moved);
            observe(local, b, now);
            boolean due = now - lastRebalance[b] >= REBALANCE_NANOS;
            if (due) {
                // Samples only guide future ownership. Reuse evidence from
                // the reservation prefix and read only the untouched suffix.
                weights[worker] = weight(local, b, now);
                for (int step = 1; step < shards.length; step++) {
                    int i = (worker + step) % shards.length;
                    if (step <= extent[b]) {
                        weights[i] = evidence[b][i];
                    } else {
                        gate.visit(i);
                        weights[i] = weight(shards[i], b, now);
                        gate.releasePeer(i);
                    }
                }
                rebalance(worker, b, now);
            }
            finish(b, false);
        }

        private long weight(Shard shard, int b, long now) {
            return now - shard.sampleStart[b] < SAMPLE_NANOS ? shard.samples[b] : 0;
        }

        void abortRemaining() {
            while (count > 0) {
                int b = pending[--count];
                if (extent[b] != 0) {
                    finish(b, true);
                }
            }
        }

        private void finish(int b, boolean refund) {
            for (int step = 1; step <= extent[b]; step++) {
                int i = (worker + step) % shards.length;
                long amount = loans[b][i];
                if (amount != 0) {
                    gate.visit(i);
                    shards[i].cap[b] += amount;
                    if (refund) {
                        shards[i].credit[b] += amount;
                    }
                    gate.releasePeer(i);
                }
            }
            extent[b] = 0;
        }

        // Apply every decrease before any increase. The intermediate rate
        // and cap are componentwise minima. Shrinking peers can spend and
        // refill immediately. Expanding peers start no earlier than the
        // latest settled old rate, even if another caller advanced time.
        void redistribute(int b, long now) {
            long surplus = 0;
            long cutoff = now;
            long grow = 0;
            for (int step = 0; step < shards.length; step++) {
                int i = (worker + step) % shards.length;
                if (i != worker) {
                    gate.visit(i);
                }
                Shard peer = shards[i];
                if (step > 0 && step <= extent[b]) {
                    peer.cap[b] += loans[b][i];
                }
                refill(peer, b, now);
                if (peer.last[b] - cutoff > 0) {
                    cutoff = peer.last[b];
                }
                long rate = peer.rateWhole[b] * ONE + peer.rateFraction[b];
                if (rate < nextRates[i] || peer.cap[b] < nextCaps[i]) {
                    grow |= 1L << i;
                }
                long extra = Math.max(0, peer.credit[b] - nextCaps[i]);
                surplus += extra;
                peer.credit[b] -= extra;
                peer.cap[b] = Math.min(peer.cap[b], nextCaps[i]);
                peer.remainder[b] = 0;
                setRate(peer, b, Math.min(rate, nextRates[i]));
                if (i != worker) {
                    gate.releasePeer(i);
                }
            }
            extent[b] = 0;
            for (int step = 0; step < shards.length && (grow != 0 || surplus != 0); step++) {
                int i = (worker + step) % shards.length;
                long bit = 1L << i;
                if ((grow & bit) == 0 && surplus == 0) {
                    continue;
                }
                if (i != worker) {
                    gate.visit(i);
                }
                Shard peer = shards[i];
                if ((grow & bit) != 0) {
                    grow &= ~bit;
                    if (cutoff - peer.last[b] > 0) {
                        peer.last[b] = cutoff;
                    }
                    peer.cap[b] = nextCaps[i];
                    peer.remainder[b] = 0;
                    setRate(peer, b, nextRates[i]);
                }
                long moved = Math.min(surplus, peer.cap[b] - peer.credit[b]);
                // A later donor must not backdate a surplus transfer, even
                // to a worker whose ownership did not increase.
                if (moved > 0 && cutoff - peer.last[b] > 0) {
                    peer.last[b] = cutoff;
                    peer.remainder[b] = 0;
                }
                peer.credit[b] += moved;
                surplus -= moved;
                shards[worker].transferred = saturatingAdd(shards[worker].transferred, moved);
                if (i != worker) {
                    gate.releasePeer(i);
                }
            }
        }
    }

    // Called only by the single-driver replay clock, inside a prepare pass.
    int exclusiveCount() {
        if (gate != null) {
            return gate.exclusiveCount();
        }
        int held = 0;
        for (Shard shard : shards) {
            if (shard.lock.isHeldByCurrentThread()) {
                held++;
            }
        }
        return held;
    }

    void lockWorker(int worker) {
        if (gate != null) {
            gate.enter(worker);
        } else {
            shards[worker].lock.lock();
        }
    }

    void unlockWorker(int worker) {
        if (gate != null) {
            gate.leave(worker);
        } else {
            shards[worker].lock.unlock();
        }
    }

    void enterGlobal() {
        if (gate != null) {
            gate.close();
            return;
        }
        for (Shard shard : shards) {
            shard.lock.lock();
        }
    }

    void leaveGlobal() {
        if (gate != null) {
            gate.open();
            return;
        }
        for (int i = shards.length - 1; i >= 0; i--) {
            shards[i].lock.unlock();
        }
    }

    void record(int worker, boolean global, long retry, boolean cached) {
        Shard shard = shards[worker];
        if (retry != 0) {
            shard.denied = saturatingAdd(shard.denied, 1);
            if (cached && shards.length > 1) {
                shard.cachedDenied = saturatingAdd(shard.cachedDenied, 1);
            }
        } else if (global) {
            shard.slowAllowed = saturatingAdd(shard.slowAllowed, 1);
        } else {
            shard.fastAllowed = saturatingAdd(shard.fastAllowed, 1);
        }
    }

    boolean isHot(int budget) {
        enterGlobal();
        try {
            for (Shard shard : shards) {
                if (shard.seen[budget]) {
                    return true;
                }
            }
            return false;
        } finally {
            leaveGlobal();
        }
    }

    long observations(int budget) {
        enterGlobal();
        try {
            long epoch = Math.floorDiv(clock.getAsLong(), observationNanos);
            long result = 0;
            for (Shard shard : shards) {
                if (shard.epoch[budget] == epoch) {
                    result = saturatingAdd(result, shard.observations[budget]);
                }
            }
            return result;
        } finally {
            leaveGlobal();
        }
    }

    // Read-only projection for the sequential migration replay. No admission-path hooks.
    record Balance(long credit, long last, long rate, long cap, long remainder, long samples) {
    }

    Balance[] balances() {
        enterGlobal();
        try {
            var result = new Balance[shards.length * rates.length];
            int i = 0;
            for (var shard : shards) {
                for (int b = 0; b < rates.length; b++) {
                    result[i++] = new Balance(shard.credit[b], shard.last[b],
                            shard.rateWhole[b] * ONE + shard.rateFraction[b], shard.cap[b],
                            shard.remainder[b], shard.samples[b]);
                }
            }
            return result;
        } finally {
            leaveGlobal();
        }
    }

    public Stats stats() {
        enterGlobal();
        try {
            long fast = 0;
            long slow = 0;
            long denied = 0;
            long cachedDenied = 0;
            long transferred = 0;
            long rebalances = 0;
            for (Shard shard : shards) {
                fast = saturatingAdd(fast, shard.fastAllowed);
                slow = saturatingAdd(slow, shard.slowAllowed);
                denied = saturatingAdd(denied, shard.denied);
                cachedDenied = saturatingAdd(cachedDenied, shard.cachedDenied);
                transferred = saturatingAdd(transferred, shard.transferred);
                rebalances = saturatingAdd(rebalances, shard.rebalances);
            }
            return new Stats(fast, slow, denied, cachedDenied, transferred, rebalances);
        } finally {
            leaveGlobal();
        }
    }

    private static long saturatingAdd(long a, long b) {
        return Long.MAX_VALUE - a < b ? Long.MAX_VALUE : a + b;
    }

    private static final class Shard {
        final ReentrantLock lock;
        final long[] cap;
        final long[] credit;
        final long[] last;
        final long[] rateWhole;
        final long[] rateFraction;
        final long[] multiplyLimit;
        final long[] remainder;
        final long[] sampleStart;
        final long[] samples;
        final long[] epoch;
        final long[] observations;
        final boolean[] seen;
        long fastAllowed;
        long slowAllowed;
        long denied;
        long cachedDenied;
        long transferred;
        long rebalances;

        Shard(int budgets, long now, boolean gated) {
            lock = gated ? null : new ReentrantLock();
            cap = new long[budgets];
            credit = new long[budgets];
            last = new long[budgets];
            Arrays.fill(last, now);
            rateWhole = new long[budgets];
            rateFraction = new long[budgets];
            multiplyLimit = new long[budgets];
            remainder = new long[budgets];
            sampleStart = new long[budgets];
            samples = new long[budgets];
            epoch = new long[budgets];
            observations = new long[budgets];
            seen = new boolean[budgets];
        }
    }
}

package io.fluxgate.core;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Experimental, exclusively owned JVM-local aggregate budgets. A credit is backed
 * by one shard's refill, and moves between shards without changing total credit.
 * Compositions are all-or-nothing. No external coordinator or background task.
 * Do not admit the same budget through another limiter or an overlapping JVM.
 */
public final class LocalPermitEscrow {
    static final long ONE = 1_000_000_000L;
    private static final int MAX_SHARDS = 64;
    private static final int MAX_BUDGETS = 256;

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
                        long transferredNanoPermits) {
    }

    private final Shard[] shards;
    private final Worker[] workers;
    private final long[] rates;
    private final long[] integralRates;
    private final long[] multiplyLimits;
    private final Map<String, Integer> indexes;
    private final long reclaimLimit;
    private final AtomicLongArray emptyUntil;
    private final LongSupplier clock;

    /**
     * Starts empty. Reclaim limit bounds the extra credits transferred per deficient
     * budget on a successful slow path; 0 still enables direct remote-shard spending.
     */
    public LocalPermitEscrow(int workerCount, long reclaimTokens, List<Budget> budgets) {
        this(workerCount, reclaimTokens, budgets, System::nanoTime);
    }

    // Deterministic monotonic clock for tests. Public callers cannot supply timestamps.
    LocalPermitEscrow(int workerCount, long reclaimTokens, List<Budget> budgets, LongSupplier clock) {
        if (workerCount < 1 || workerCount > MAX_SHARDS || reclaimTokens < 0 || reclaimTokens > ONE) {
            throw new IllegalArgumentException("invalid escrow configuration");
        }
        var definitions = List.copyOf(budgets);
        if (definitions.isEmpty() || definitions.size() > MAX_BUDGETS) {
            throw new IllegalArgumentException("invalid aggregate budget count");
        }
        this.clock = Objects.requireNonNull(clock);
        reclaimLimit = reclaimTokens * ONE;
        rates = new long[definitions.size()];
        integralRates = new long[rates.length];
        multiplyLimits = new long[rates.length];
        var names = new HashMap<String, Integer>();
        for (int b = 0; b < definitions.size(); b++) {
            Budget definition = definitions.get(b);
            if (names.put(definition.id(), b) != null) {
                throw new IllegalArgumentException("duplicate budget");
            }
            rates[b] = definition.burst() == 0 ? 0 : definition.permitsPerSecond();
            if (rates[b] > 0) {
                integralRates[b] = rates[b] % workerCount == 0 ? rates[b] / workerCount : 0;
                long multiplier = integralRates[b] == 0 ? rates[b] : integralRates[b];
                multiplyLimits[b] = (Long.MAX_VALUE - MAX_SHARDS) / multiplier;
            }
        }
        indexes = Map.copyOf(names);
        shards = new Shard[workerCount];
        workers = new Worker[workerCount];
        long now = clock.getAsLong();
        emptyUntil = new AtomicLongArray(rates.length);
        for (int b = 0; b < rates.length; b++) {
            emptyUntil.set(b, now);
        }
        for (int w = 0; w < workerCount; w++) {
            Shard shard = new Shard(definitions.size(), now);
            for (int b = 0; b < rates.length; b++) {
                long capacity = definitions.get(b).burst() * ONE;
                // Preserve the full integer burst, even when burst < workerCount.
                shard.cap[b] = capacity / workerCount + (w < capacity % workerCount ? 1 : 0);
            }
            shards[w] = shard;
            workers[w] = new Worker(w, shard);
        }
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

    /** Stable worker handle; concurrent use is safe but shares one local lock. */
    public Worker worker(int index) {
        return workers[index];
    }

    public final class Worker {
        private final int index;
        private final Shard local;

        private Worker(int index, Shard local) {
            this.index = index;
            this.local = local;
        }

        /**
         * No allocation or global lock on the sufficient-local-credit path.
         * The slow path blocks rather than denying due to lock contention.
         */
        public boolean tryAcquire(Composition composition) {
            if (composition.owner != LocalPermitEscrow.this) {
                throw new IllegalArgumentException("composition belongs to another escrow pool");
            }
            int[] selected = composition.indexes;
            local.lock.lock();
            try {
                long now = clock.getAsLong();
                boolean available = true;
                for (int b : selected) {
                    refill(local, b, now);
                    available &= local.credit[b] >= ONE;
                }
                if (available) {
                    for (int b : selected) {
                        local.credit[b] -= ONE;
                    }
                    local.fastAllowed = saturatingAdd(local.fastAllowed, 1);
                    return true;
                }
                // Only consult shared denial metadata after a local miss. A
                // negative proof is valid regardless of intervening spending or transfers.
                for (int b : selected) {
                    if (local.credit[b] < ONE && (rates[b] == 0 || emptyUntil.get(b) - now > 0)) {
                        local.denied = saturatingAdd(local.denied, 1);
                        local.cachedDenied = saturatingAdd(local.cachedDenied, 1);
                        return false;
                    }
                }
                // A single shard already observed all available credits.
                if (shards.length == 1) {
                    local.denied = saturatingAdd(local.denied, 1);
                    return false;
                }
            } finally {
                local.lock.unlock();
            }
            return reclaimAndAcquire(index, selected);
        }
    }

    private boolean reclaimAndAcquire(int worker, int[] selected) {
        // Never acquire a peer while holding a worker lock. All slow paths use
        // ascending order; the local fast path takes precisely one of these locks.
        lockAll();
        try {
            long now = clock.getAsLong();
            Shard local = shards[worker];
            for (int b : selected) {
                long total = 0;
                for (Shard shard : shards) {
                    refill(shard, b, now);
                    total += shard.credit[b]; // sum <= configured burst * ONE
                }
                if (total < ONE) {
                    publishEmptyUntil(b, total, now);
                    local.denied = saturatingAdd(local.denied, 1);
                    return false; // no spending or transfers on any failed composition
                }
            }
            for (int b : selected) {
                long localDebit = Math.min(ONE, local.credit[b]);
                local.credit[b] -= localDebit;
                long missing = ONE - localDebit;
                if (missing != 0) {
                    debitPeers(worker, b, missing);
                    // Move extra existing credit only into available local headroom.
                    // This is a transfer, not a second reservation or new refill.
                    long wanted = Math.min(reclaimLimit, local.cap[b] - local.credit[b]);
                    long moved = debitPeers(worker, b, wanted);
                    local.credit[b] += moved;
                    local.transferred = saturatingAdd(local.transferred, moved);
                }
            }
            local.slowAllowed = saturatingAdd(local.slowAllowed, 1);
            return true;
        } finally {
            unlockAll();
        }
    }

    /**
     * While all shards are locked, bound the earliest instant any request can
     * spend this budget. Every residual fractional nano-permit is counted in the
     * optimistic upper bound; transfers conserve credit and spends only reduce it.
     * A stale proof may expire early but cannot extend a denial past that instant.
     */
    private void publishEmptyUntil(int budget, long total, long now) {
        long rate = rates[budget];
        long missing = ONE - total - (shards.length - 1);
        if (rate > 0 && missing > 0) {
            long delay = (missing + rate - 1) / rate;
            emptyUntil.set(budget, now + delay);
        }
    }

    /** Returns actual amount debited. The initial debit is backed by the preflight. */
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

    /**
     * Exact integer rational refill: elapsed * globalRate / shardCount in
     * nano-permits, with sub-unit remainder carried only while below capacity.
     * Saturation checks avoid overflow even after a long idle period.
     */
    private void refill(Shard shard, int b, long now) {
        long elapsed = now - shard.last[b];
        if (elapsed <= 0) {
            return;
        }
        shard.last[b] = now;
        long rate = rates[b];
        long room = shard.cap[b] - shard.credit[b];
        if (room == 0 || rate == 0) {
            shard.remainder[b] = 0;
            return;
        }
        long integral = integralRates[b];
        if (integral != 0) {
            // Common case: integer rate per worker, no division or remainder in the hot path.
            long add = elapsed > multiplyLimits[b] ? room : Math.min(room, elapsed * integral);
            shard.credit[b] += add;
            return;
        }
        if (elapsed <= multiplyLimits[b]) {
            long numerator = elapsed * rate + shard.remainder[b];
            long add = Math.min(room, numerator / shards.length);
            shard.credit[b] += add;
            shard.remainder[b] = add == room ? 0 : numerator % shards.length;
            return;
        }
        // Large elapsed times: split the numerator before multiplication.
        long whole = elapsed / shards.length;
        if (whole > room / rate) {
            shard.credit[b] = shard.cap[b];
            shard.remainder[b] = 0;
            return;
        }
        long refill = whole * rate;
        long fraction = (elapsed % shards.length) * rate + shard.remainder[b];
        refill += Math.min(room - refill, fraction / shards.length);
        shard.credit[b] += refill;
        shard.remainder[b] = refill == room ? 0 : fraction % shards.length;
    }

    private void lockAll() {
        for (Shard shard : shards) {
            shard.lock.lock();
        }
    }

    private void unlockAll() {
        for (int i = shards.length - 1; i >= 0; i--) {
            shards[i].lock.unlock();
        }
    }

    /** Diagnostic only: locks all shards, not intended for per-request use. */
    public Stats stats() {
        lockAll();
        try {
            long fast = 0;
            long slow = 0;
            long denied = 0;
            long cachedDenied = 0;
            long transferred = 0;
            for (Shard shard : shards) {
                fast = saturatingAdd(fast, shard.fastAllowed);
                slow = saturatingAdd(slow, shard.slowAllowed);
                denied = saturatingAdd(denied, shard.denied);
                cachedDenied = saturatingAdd(cachedDenied, shard.cachedDenied);
                transferred = saturatingAdd(transferred, shard.transferred);
            }
            return new Stats(fast, slow, denied, cachedDenied, transferred);
        } finally {
            unlockAll();
        }
    }

    private static long saturatingAdd(long a, long b) {
        return Long.MAX_VALUE - a < b ? Long.MAX_VALUE : a + b;
    }

    private static final class Shard {
        final ReentrantLock lock = new ReentrantLock();
        final long[] cap;
        final long[] credit;
        final long[] last;
        final long[] remainder;
        long fastAllowed;
        long slowAllowed;
        long denied;
        long cachedDenied;
        long transferred;

        Shard(int budgets, long now) {
            cap = new long[budgets];
            credit = new long[budgets];
            last = new long[budgets];
            Arrays.fill(last, now);
            remainder = new long[budgets];
        }
    }
}

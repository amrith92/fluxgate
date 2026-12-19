package io.ratebraid.core;

import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static io.ratebraid.core.LocalPermitEscrow.ONE;
import static io.ratebraid.core.LocalPermitEscrowHarness.require;

/** Check the premises and bounds in formal/lean/Synchronization.lean on every replay prefix. */
final class SynchronizationAudit {
    static final String HEADER = ",global_denied,short,cuts,warm_drops,shortfall,drains,p_end,k,global_attempts,"
            + "attempt_bound,lock_calls,lock_bound,charges,exchanges,resets,reset_cost,observations,worker_visits";
    private static final long K = 4;
    // A clock read starts each prepare pass in both implementations. Count
    // them independently of the admission statistics, including rejected work.
    static final class Clock implements LongSupplier {
        private long now;
        private int reads;
        private int locks;
        private IntSupplier count;

        void inspect(IntSupplier exclusiveCount) {
            count = exclusiveCount;
        }

        void set(long nanos) {
            now = nanos;
            reads = 0;
            locks = 0;
        }

        @Override
        public long getAsLong() {
            if (count != null) {
                locks += count.getAsInt();
            }
            reads++;
            return now;
        }
    }

    private final Supplier<LocalPermitEscrow.Balance[]> balances;
    private final Supplier<LocalPermitEscrow.Stats> counters;
    private final int workers;
    private final int budgets;
    private final int globalLocks;
    private final LongSupplier visits;
    private long lockCalls;
    private long previousVisits;
    private final long[] actual;
    private final long[] ideal;
    private LocalPermitEscrow.Balance[] before;
    private long shortOffers;
    private long cuts;
    private long warmDrops;
    private long shortfall;
    private long drains;
    private long potential;
    private long slow;
    private long attempts;
    private long globalDenied;
    private long bound;
    private long offers;
    private final boolean conservation;
    private long charges;
    private long exchanges;
    private long resets;
    private long resetCost;
    private long observations;
    private long changes;

    SynchronizationAudit(int workers, int budgets, boolean conservation,
                         Supplier<LocalPermitEscrow.Balance[]> balances,
                         Supplier<LocalPermitEscrow.Stats> counters) {
        this(workers, budgets, conservation, false, balances, counters);
    }

    SynchronizationAudit(int workers, int budgets, boolean conservation, boolean gated,
                         Supplier<LocalPermitEscrow.Balance[]> balances,
                         Supplier<LocalPermitEscrow.Stats> counters) {
        this(workers, budgets, conservation, gated, balances, counters, () -> 0);
    }

    SynchronizationAudit(int workers, int budgets, boolean conservation, boolean gated,
                         Supplier<LocalPermitEscrow.Balance[]> balances,
                         Supplier<LocalPermitEscrow.Stats> counters, LongSupplier visits) {
        this.visits = visits;
        this.workers = workers;
        globalLocks = gated ? 1 : workers;
        this.conservation = conservation;
        this.balances = balances;
        this.counters = counters;
        this.budgets = budgets;
        before = balances.get();
        require(before.length == workers * budgets, "unexpected projection shape");
        actual = new long[before.length];
        ideal = new long[before.length];
        for (var cell : before) {
            require(cell.credit() == 0, "migration must start empty");
        }
    }

    // Single driver with a frozen clock throughout each tryAcquire call. Snapshots
    // never settle lazy balances. Count only admission locks, excluding audit reads.
    void observe(Clock clock, int worker, int lane, boolean allowed) {
        var after = balances.get();
        var stats = counters.get();
        require(clock.reads == 1 || clock.reads == 2, "unexpected prepare passes");
        boolean global = clock.reads == 2;
        long currentVisits = visits.getAsLong();
        long delta = currentVisits - previousVisits;
        if (currentVisits != 0 || previousVisits != 0) {
            require(global ? delta >= 1 && delta <= 1 + 6L * (workers - 1) : delta == 0,
                    "wrong incremental worker visit count");
        }
        previousVisits = currentVisits;
        int expected = 1 + (global ? globalLocks : 0);
        require(clock.count == null || clock.locks == expected, "wrong number of exclusive escrow locks");
        lockCalls += clock.count == null ? expected : clock.locks;
        attempts += global ? 1 : 0;
        globalDenied += global && !allowed ? 1 : 0;
        require(stats.slowAllowed() == slow + (global && allowed ? 1 : 0), "global pass accounting");
        boolean witness = false;
        boolean gap = false;
        potential = 0;
        for (int i = 0; i < before.length; i++) {
            var pre = before[i];
            var post = after[i];
            // Unconfigured slots have zero cap when a small budget uses the scalar fallback.
            boolean selected = pre.cap() > 0 && i / budgets == worker && (i % budgets == 0 || i % budgets == lane);
            boolean charged = allowed && selected;
            long dt = post.last() - pre.last();
            require(dt >= 0 && pre.credit() <= pre.cap() && actual[i] <= pre.credit(), "invalid pre-state");
            long earned = FixedPointQuota.earned(dt, pre.rate(), 0, pre.cap());
            long x = Math.min(ONE, Math.min(pre.cap(), actual[i] + earned));
            long y = Math.min(ONE, Math.min(pre.cap(), ideal[i] + earned));
            long p = Math.min(K, pre.credit() / ONE);
            long q = Math.min(K, post.credit() / ONE);
            potential += q;
            require(post.credit() >= 0 && post.credit() <= post.cap(), "invalid credit");
            if (selected) {
                require(post.last() == clock.now, "worker was not settled");
                long refill = FixedPointQuota.earned(dt, pre.rate(), pre.remainder(), pre.cap());
                witness |= Math.min(pre.cap(), pre.credit() + refill) < ONE;
            }
            if (charged) {
                require(pre.credit() <= post.credit() + ONE, "multiple local debits");
                gap |= y < ONE;
                if (pre.credit() < ONE) {
                    shortfall += K - q;
                } else if (p > q) {
                    warmDrops++;
                }
                actual[i] = 0;
                ideal[i] = 0;
            } else {
                drains += Math.max(0L, p - q);
                cuts += post.credit() < x ? 1 : 0;
                actual[i] = Math.min(x, post.credit());
                ideal[i] = y;
            }
        }
        if (global && allowed) {
            verifyDebit(after, 0, clock.now);
            verifyDebit(after, lane, clock.now);
        }
        require(!global || witness, "global pass without a deficit witness");
        shortOffers += gap ? 1 : 0;
        slow = stats.slowAllowed();
        long demand = shortOffers + cuts;
        long batch = (warmDrops + shortfall + drains + potential) / K;
        require(slow <= demand && slow <= batch, "synchronization bound violated");
        require(globalDenied <= stats.denied() - stats.cachedDenied(), "cached denial counted globally");
        bound = Math.min(stats.fastAllowed() + slow, Math.min(demand, batch)) + globalDenied;
        offers++;
        require(offers == stats.fastAllowed() + slow + stats.denied(), "event accounting");
        if (conservation) {
            epochs(after, worker, lane, allowed, global);
            require(stats.rebalances() == changes, "ownership change accounting");
        }
        before = after;
    }

    // Reconstruct all settled balances independently of the transfer counters.
    private void verifyDebit(LocalPermitEscrow.Balance[] after, int budget, long now) {
        long settled = 0, remaining = 0, capacity = 0, rate = 0, nextCapacity = 0, nextRate = 0;
        for (int i = budget; i < before.length; i += budgets) {
            var old = before[i];
            var next = after[i];
            require(next.last() == now || ((old.cap() == 0 || previousVisits > 0) && old.equals(next)),
                    "unsettled peer changed");
            long refill = FixedPointQuota.earned(next.last() - old.last(), old.rate(), old.remainder(), old.cap());
            settled += Math.min(old.cap(), old.credit() + refill);
            remaining += next.credit();
            capacity += old.cap();
            nextCapacity += next.cap();
            rate += old.rate();
            nextRate += next.rate();
        }
        require(capacity == nextCapacity && rate == nextRate, "ownership totals changed");
        require(remaining + (capacity == 0 ? 0 : ONE) == settled, "global debit or transfer mismatch");
    }

    // Recover the controller transition from the sample vectors. A reset
    // counts even if proportional allocation happened to stay unchanged.
    private void epochs(LocalPermitEscrow.Balance[] after, int worker, int lane, boolean allowed, boolean global) {
        observations = 0;
        for (int b = 0; b < budgets; b++) {
            long pre = 0, post = 0, cap = 0;
            boolean changed = false;
            for (int i = b; i < before.length; i += budgets) {
                pre += before[i].samples();
                post += after[i].samples();
                cap += before[i].cap();
                changed |= before[i].cap() != after[i].cap() || before[i].rate() != after[i].rate();
            }
            observations += post;
            if (!allowed || cap == 0 || (b != 0 && b != lane)) {
                require(!changed && pre == post, "uncommitted observation");
                continue;
            }
            charges++;
            long burst = cap / ONE;
            require(burst >= workers, "insufficient capacity for observation bound");
            if (post == 0) {
                require(global && pre + 1 >= burst, "premature proportional reset");
                resets++;
                resetCost += burst;
            } else if (changed) {
                require(global && post == 1 && before[worker * budgets + b].samples() >= workers,
                        "premature exchange");
                exchanges++;
                resetCost += workers;
            } else {
                require(pre <= post && post <= pre + 1, "unexpected observation count");
            }
            changes += changed ? 1 : 0;
        }
        require(resetCost + observations <= charges && exchanges + resets <= charges / workers,
                "ownership bound violated");
    }

    String columns() {
        return "," + globalDenied + "," + shortOffers + "," + cuts + "," + warmDrops + "," + shortfall + "," + drains
                + "," + potential + "," + K + "," + attempts + "," + bound
                + "," + lockCalls + "," + (offers + globalLocks * bound)
                + "," + charges + "," + exchanges + "," + resets + "," + resetCost + "," + observations
                + "," + visits.getAsLong();
    }
}

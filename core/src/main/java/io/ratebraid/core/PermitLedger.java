package io.ratebraid.core;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A policy-local, bounded virtual-time debt ledger. Pinned keys have scalar state.
 * For other keys, every accepted permit is mirrored to all sketch rows,
 * including permits granted by an exact hot entry.
 * A cold key uses the minimum of its cells; collisions can only increase debt.
 * All accesses (including diagnostics) must hold lock.
 */
final class PermitLedger {

    private static final double REBASE_AT = 1_000_000_000d;
    private static final boolean MULTICORE = Runtime.getRuntime().availableProcessors() > 1;

    private static final int COMPOSITE_SPINS = MULTICORE ? 256 : 0;
    private final boolean pinned;
    private final boolean fixed;
    private final int pinnedSpins;
    private double pinnedTat;
    private long pinnedCount;
    private long pinnedEpoch;
    final ReentrantLock lock = new ReentrantLock();
    private final double[][] debt;
    private final long[][] fixedDebt;
    private final long[] salts;
    private final PrimitiveHotCache hot;
    private final long[][] counts;
    private final long[][] epochs;
    private final long observationNanos;
    private final int width;
    private final int widthMask;
    private long observationEpoch;
    final Probe singleProbe = new Probe();
    private boolean initialized;
    private long lastNanos;
    private double virtualNow;
    private double previousRate;
    private long previousGeneration;
    private double initialDebt;
    private long fixedNow;
    private long fixedPinnedTat;
    private long fixedInitialDebt;
    private long fixedRate;
    private long fixedCap;
    private long fixedRemainder;

    PermitLedger(int capacity, int depth, int width, Duration observationWindow, boolean fixed) {
        this.fixed = fixed;
        this.pinned = false;
        this.pinnedSpins = 0;
        this.hot = new PrimitiveHotCache(capacity);
        this.width = width;
        this.widthMask = (width & (width - 1)) == 0 ? width - 1 : -1;
        this.counts = new long[depth][width];
        this.epochs = new long[depth][width];
        this.observationNanos = observationWindow.toNanos();
        this.debt = fixed ? null : new double[depth][width];
        this.fixedDebt = fixed ? new long[depth][width] : null;
        this.salts = new long[depth];
        for (int i = 0; i < depth; i++) {
            salts[i] = ThreadLocalRandom.current().nextLong();
        }
    }

    /** A construction-time, non-evictable aggregate key. No sketch or hot-cache state. */
    PermitLedger(Duration observationWindow, int spins, boolean fixed) {
        this.fixed = fixed;
        pinned = true;
        pinnedSpins = MULTICORE ? spins : 0;
        observationNanos = observationWindow.toNanos();
        width = 0;
        widthMask = -1;
        hot = null;
        counts = null;
        epochs = null;
        debt = null;
        fixedDebt = null;
        salts = null;
    }

    // A short critical section commonly completes before an AQS park/unpark.
    // Bound the spin and retain the blocking fallback; never reject on contention.
    void acquire() {
        if (pinnedSpins > 0) {
            acquireWithSpins(pinnedSpins);
        } else {
            lock.lock();
        }
    }

    void acquireComposite() {
        acquireWithSpins(COMPOSITE_SPINS);
    }

    private void acquireWithSpins(int spins) {
        if (lock.tryLock()) {
            return;
        }
        for (int i = 0; i < spins; i++) {
            Thread.onSpinWait();
            if (!lock.isLocked() && lock.tryLock()) {
                return;
            }
        }
        lock.lock();
    }

    boolean initialized() {
        return initialized;
    }

    long effectiveNow(long now) {
        return initialized && now - lastNanos < 0 ? lastNanos : now;
    }

    void advance(long now, double rate, long generation, double coldStartDebt) {
        if (!initialized) {
            initialized = true;
            lastNanos = now;
            observationEpoch = Math.floorDiv(now, observationNanos);
            previousRate = rate;
            previousGeneration = generation;
            initialDebt = coldStartDebt;
            pinnedTat = coldStartDebt;
            return;
        }
        long elapsed = now - lastNanos;
        if (elapsed > 0) {
            // No retroactive refill over an unknown gap between distinct grants.
            if (previousGeneration == generation) {
                virtualNow += elapsed / 1_000_000_000d * Math.min(previousRate, rate);
            }
            lastNanos = now;
            observationEpoch = Math.floorDiv(now, observationNanos);
            if (virtualNow >= REBASE_AT) {
                if (pinned) {
                    pinnedTat = Math.max(0d, pinnedTat - virtualNow);
                } else {
                    // The mirrored ledger is authoritative on every cache miss.
                    for (double[] row : debt) {
                        for (int i = 0; i < row.length; i++) {
                            row[i] = Math.max(0d, row[i] - virtualNow);
                        }
                    }
                    hot.clear();
                    initialDebt = Math.max(0d, initialDebt - virtualNow);
                }
                virtualNow = 0d;
            }
        }
        previousRate = rate;
        previousGeneration = generation;
    }

    void precompute(long key, Probe probe) {
        if (pinned) {
            return;
        }
        int size = salts.length;
        if (probe.cells == null || probe.cells.length < size) {
            probe.cells = new int[size];
        }
        for (int row = 0; row < size; row++) {
            probe.cells[row] = index(key, row);
        }
        probe.cellsReady = true;
    }

    /**
     * Integer refinement of the virtual-time debt model. Fixed rates are rounded
     * DOWN once per grant. Carry fractional refill only across a continuous
     * generation, cap a huge elapsed interval at MAX (enough to drain every
     * possible outstanding debt), and rebase before any addition can overflow.
     */
    void advanceFixed(long now, FixedPointQuota.Grant grant, long coldStartDebt) {
        if (!initialized) {
            initialized = true;
            lastNanos = now;
            observationEpoch = Math.floorDiv(now, observationNanos);
            fixedRate = grant.rate();
            fixedCap = grant.cap();
            previousGeneration = grant.generation();
            fixedInitialDebt = coldStartDebt;
            fixedPinnedTat = coldStartDebt;
            return;
        }
        long elapsed = now - lastNanos;
        if (previousGeneration != grant.generation()) {
            // Never carry fractional earned credit across a grant boundary.
            fixedRemainder = 0;
            // A new grant starts empty. Move the virtual origin past any
            // old debt in excess of the new cap (including the ceiling
            // quantum). No stale cell can charge the smaller grant twice.
            fixedNow += Math.max(0L, fixedCap + 1 - grant.cap());
            fixedInitialDebt = fixedNow + grant.cap();
            if (pinned) {
                fixedPinnedTat = fixedInitialDebt;
            } else {
                hot.clear();
            }
        } else if (elapsed > 0) {
            long rate = Math.min(fixedRate, grant.rate());
            long advance = FixedPointQuota.earned(elapsed, rate, fixedRemainder, FixedPointQuota.MAX);
            fixedRemainder = advance == FixedPointQuota.MAX ? 0
                    : FixedPointQuota.remainder(elapsed, rate, fixedRemainder);
            fixedNow += advance;
        }
        if (elapsed > 0) {
            lastNanos = now;
            observationEpoch = Math.floorDiv(now, observationNanos);
        }
        // This clock belongs to exactly one pinned key. Discard residue
        // at saturation so an entire integer burst is immediately usable.
        // A keyed stripe shares its clock and must keep the ceiling rule.
        if (pinned && fixedPinnedTat <= fixedNow) {
            fixedRemainder = 0;
        }
        if (fixedNow >= FixedPointQuota.MAX) {
            if (pinned) {
                fixedPinnedTat = Math.max(0L, fixedPinnedTat - fixedNow);
            } else {
                for (long[] row : fixedDebt) {
                    for (int i = 0; i < row.length; i++) {
                        row[i] = Math.max(0L, row[i] - fixedNow);
                    }
                }
                hot.clear();
            }
            fixedInitialDebt = Math.max(0L, fixedInitialDebt - fixedNow);
            fixedNow = 0;
        }
        fixedRate = grant.rate();
        fixedCap = grant.cap();
        previousGeneration = grant.generation();
    }

    private long prepareFixed(long key, Probe probe) {
        if (fixedRate == 0 || fixedCap < FixedPointQuota.ONE) {
            return Long.MAX_VALUE;
        }
        long tat;
        if (pinned) {
            tat = fixedPinnedTat;
        } else {
            int slot = hot.find(key);
            if (slot >= 0) {
                tat = hot.fixedTat(slot);
                hot.touch(slot);
            } else {
                if (!probe.cellsReady) {
                    precompute(key, probe);
                }
                tat = Long.MAX_VALUE;
                for (int row = 0; row < salts.length; row++) {
                    tat = Math.min(tat, fixedDebt[row][probe.cells[row]]);
                }
                tat = Math.max(fixedInitialDebt, tat);
                if (hot.repeated(key)) {
                    slot = hot.insertFixed(key, Math.max(tat, fixedNow));
                }
            }
            probe.slot = slot;
        }
        if (tat <= fixedNow) {
            // An idle/full bucket can spend immediately. Anchor the new debt at
            // ceil(actual virtual time), not floor: otherwise a fraction earned
            // BEFORE the bucket was full leaks into the following interval.
            probe.fixedNextTat = fixedNow + (fixedRemainder == 0 ? 0 : 1) + FixedPointQuota.ONE;
            return 0;
        }
        probe.fixedNextTat = tat + FixedPointQuota.ONE;
        return FixedPointQuota.retry(probe.fixedNextTat - fixedNow - fixedCap, fixedRate);
    }

    long prepare(long key, double rate, double burst, Probe probe) {
        if (fixed) {
            return prepareFixed(key, probe);
        }
        if (rate <= 0d || burst < 1d) {
            return Long.MAX_VALUE;
        }
        if (pinned) {
            double tat = Math.max(pinnedTat, virtualNow);
            probe.nextTat = tat + 1d;
            return retry((tat - virtualNow) - (burst - 1d), rate);
        }
        int slot = hot.find(key);
        double tat;
        if (slot >= 0) {
            tat = hot.tat(slot);
            hot.touch(slot);
        } else {
            if (!probe.cellsReady) {
                precompute(key, probe);
            }
            tat = estimateTat(probe);
            if (hot.repeated(key)) {
                slot = hot.insert(key, Math.max(tat, virtualNow));
            }
        }
        tat = Math.max(tat, virtualNow);
        probe.slot = slot;
        probe.nextTat = tat + 1d;
        double excess = (tat - virtualNow) - (burst - 1d);
        return retry(excess, rate);
    }

    private static long retry(double excess, double rate) {
        return excess > 0d ? Math.max(1L, (long) Math.ceil(excess / rate * 1_000_000_000d)) : 0L;
    }

    void commit(long key, Probe probe) {
        if (pinned) {
            if (fixed) {
                fixedPinnedTat = probe.fixedNextTat;
            } else {
                pinnedTat = probe.nextTat;
            }
            if (pinnedEpoch != observationEpoch) {
                pinnedEpoch = observationEpoch;
                pinnedCount = 1;
            } else if (pinnedCount != Long.MAX_VALUE) {
                pinnedCount++;
            }
            return;
        }
        if (fixed) {
            hot.commitFixed(probe.slot, key, probe.fixedNextTat);
        } else {
            hot.commit(probe.slot, key, probe.nextTat);
        }
        if (!probe.cellsReady) {
            precompute(key, probe);
        }
        for (int row = 0; row < salts.length; row++) {
            int cell = probe.cells[row];
            if (fixed) {
                fixedDebt[row][cell] = Math.max(fixedDebt[row][cell], probe.fixedNextTat);
            } else {
                debt[row][cell] = Math.max(debt[row][cell], probe.nextTat);
            }
            if (epochs[row][cell] != observationEpoch) {
                epochs[row][cell] = observationEpoch;
                counts[row][cell] = 1;
            } else if (counts[row][cell] != Long.MAX_VALUE) {
                counts[row][cell]++;
            }
        }
    }

    boolean isHot(long key) {
        return pinned ? initialized : hot.find(key) >= 0;
    }

    long observations(long key) {
        if (pinned) {
            return pinnedEpoch == observationEpoch ? pinnedCount : 0L;
        }
        long min = Long.MAX_VALUE;
        for (int row = 0; row < salts.length; row++) {
            int cell = index(key, row);
            min = Math.min(min, epochs[row][cell] == observationEpoch ? counts[row][cell] : 0L);
        }
        return min;
    }

    private double estimateTat(Probe probe) {
        double min = Double.POSITIVE_INFINITY;
        for (int row = 0; row < debt.length; row++) {
            min = Math.min(min, debt[row][probe.cells[row]]);
        }
        return Math.max(initialDebt, min);
    }

    private int index(long key, int row) {
        long hash = PrimitiveHotCache.mix(key ^ salts[row]);
        return widthMask >= 0 ? (int) hash & widthMask : Math.floorMod(hash, width);
    }

    static final class Probe {
        private int slot;
        private double nextTat;
        private long fixedNextTat;
        private int[] cells;
        private boolean cellsReady;

        void resetCells() {
            cellsReady = false;
        }
    }
}

package io.fluxgate.core;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A policy-local, bounded virtual-time debt ledger. Every accepted permit is
 * mirrored to all sketch rows, including permits granted by an exact hot entry.
 * A cold key uses the minimum of its cells; collisions can only increase debt.
 * All accesses (including diagnostics) must hold lock.
 */
final class PermitLedger {

    private static final double REBASE_AT = 1_000_000_000d;
    final ReentrantLock lock = new ReentrantLock();
    private final double[][] debt;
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

    PermitLedger(int capacity, int depth, int width, Duration observationWindow) {
        this.hot = new PrimitiveHotCache(capacity);
        this.width = width;
        this.widthMask = (width & (width - 1)) == 0 ? width - 1 : -1;
        this.counts = new long[depth][width];
        this.epochs = new long[depth][width];
        this.observationNanos = observationWindow.toNanos();
        this.debt = new double[depth][width];
        this.salts = new long[depth];
        for (int i = 0; i < depth; i++) {
            salts[i] = ThreadLocalRandom.current().nextLong();
        }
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
                // The mirrored ledger is authoritative on every cache miss.
                for (double[] row : debt) {
                    for (int i = 0; i < row.length; i++) {
                        row[i] = Math.max(0d, row[i] - virtualNow);
                    }
                }
                hot.clear();
                initialDebt = Math.max(0d, initialDebt - virtualNow);
                virtualNow = 0d;
            }
        }
        previousRate = rate;
        previousGeneration = generation;
    }

    long prepare(long key, double rate, double burst, Probe probe) {
        if (rate <= 0d || burst < 1d) {
            return Long.MAX_VALUE;
        }
        int slot = hot.find(key);
        double tat;
        if (slot >= 0) {
            tat = hot.tat(slot);
            hot.touch(slot);
        } else {
            tat = estimateTat(key);
            if (hot.repeated(key)) {
                slot = hot.insert(key, Math.max(tat, virtualNow));
            }
        }
        tat = Math.max(tat, virtualNow);
        probe.slot = slot;
        probe.nextTat = tat + 1d;
        double excess = (tat - virtualNow) - (burst - 1d);
        return excess > 0d ? Math.max(1L, (long) Math.ceil(excess / rate * 1_000_000_000d)) : 0L;
    }

    void commit(long key, Probe probe) {
        hot.commit(probe.slot, key, probe.nextTat);
        for (int row = 0; row < debt.length; row++) {
            int cell = index(key, row);
            debt[row][cell] = Math.max(debt[row][cell], probe.nextTat);
            if (epochs[row][cell] != observationEpoch) {
                epochs[row][cell] = observationEpoch;
                counts[row][cell] = 1;
            } else if (counts[row][cell] != Long.MAX_VALUE) {
                counts[row][cell]++;
            }
        }
    }

    boolean isHot(long key) {
        return hot.find(key) >= 0;
    }

    long observations(long key) {
        long min = Long.MAX_VALUE;
        for (int row = 0; row < debt.length; row++) {
            int cell = index(key, row);
            min = Math.min(min, epochs[row][cell] == observationEpoch ? counts[row][cell] : 0L);
        }
        return min;
    }

    private double estimateTat(long key) {
        double min = Double.POSITIVE_INFINITY;
        for (int row = 0; row < debt.length; row++) {
            min = Math.min(min, debt[row][index(key, row)]);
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
    }
}

package io.fluxgate.core;

import io.fluxgate.core.tierA.HybridHotKeyCache;
import io.fluxgate.core.tierB.CountMinLogSketch;
import io.fluxgate.core.tierB.HeavyKeeper;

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
    private static final int PROMOTION_ATTEMPTS = 8;
    final ReentrantLock lock = new ReentrantLock();
    private final double[][] debt;
    private final long[] salts;
    private final int capacity;
    private HybridHotKeyCache<Long, HotState> hot;
    private final HeavyKeeper frequency;
    private final CountMinLogSketch observations;
    private boolean initialized;
    private long lastNanos;
    private double virtualNow;
    private double previousRate;
    private long previousGeneration;
    private double initialDebt;

    PermitLedger(int capacity, int depth, int width, Duration observationWindow) {
        this.capacity = capacity;
        this.frequency = new HeavyKeeper(Math.min(1024, Math.max(16, capacity)), 0.9);
        this.hot = new HybridHotKeyCache<>(capacity);
        this.debt = new double[depth][width];
        this.salts = new long[depth];
        for (int i = 0; i < depth; i++) {
            salts[i] = ThreadLocalRandom.current().nextLong();
        }
        this.observations = new CountMinLogSketch(depth, width, observationWindow);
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
            if (virtualNow >= REBASE_AT) {
                // The mirrored ledger is authoritative on every cache miss.
                for (double[] row : debt) {
                    for (int i = 0; i < row.length; i++) {
                        row[i] = Math.max(0d, row[i] - virtualNow);
                    }
                }
                hot = new HybridHotKeyCache<>(capacity);
                initialDebt = Math.max(0d, initialDebt - virtualNow);
                virtualNow = 0d;
            }
        }
        previousRate = rate;
        previousGeneration = generation;
    }

    Prepared prepare(long key, double rate, double burst) {
        frequency.offer(key);
        HotState exact = hot.getIfPresent(key);
        double tat = exact == null ? estimateTat(key) : exact.tat;
        tat = Math.max(tat, virtualNow);
        if (exact == null && frequency.estimate(key) >= PROMOTION_ATTEMPTS) {
            final double seed = tat;
            exact = hot.getOrCompute(key, () -> new HotState(seed));
        }

        if (rate <= 0d || burst < 1d) {
            return new Prepared(key, exact, tat, Long.MAX_VALUE);
        }
        double next = tat + 1d;
        double excess = (tat - virtualNow) - (Math.floor(burst) - 1d);
        long retry = excess > 0d
                ? Math.max(1L, (long) Math.ceil(excess / rate * 1_000_000_000d))
                : 0L;
        return new Prepared(key, exact, next, retry);
    }

    void commit(Prepared prepared) {
        if (prepared.exact != null) {
            prepared.exact.tat = prepared.nextTat;
        }
        for (int row = 0; row < debt.length; row++) {
            int cell = index(prepared.key, row);
            debt[row][cell] = Math.max(debt[row][cell], prepared.nextTat);
        }
        observations.increment(prepared.key, lastNanos);
    }

    boolean isHot(long key) {
        return hot.isHot(key);
    }

    long observations(long key) {
        return observations.estimate(key, lastNanos);
    }

    private double estimateTat(long key) {
        double min = Double.POSITIVE_INFINITY;
        for (int row = 0; row < debt.length; row++) {
            min = Math.min(min, debt[row][index(key, row)]);
        }
        return Math.max(initialDebt, min);
    }

    private int index(long key, int row) {
        long h = key ^ salts[row];
        h = (h ^ (h >>> 33)) * 0xff51afd7ed558ccdL;
        h = (h ^ (h >>> 33)) * 0xc4ceb9fe1a85ec53L;
        return Math.floorMod(h ^ (h >>> 33), debt[row].length);
    }

    record Prepared(long key, HotState exact, double nextTat, long retryNanos) {
    }

    private static final class HotState {
        private double tat;

        HotState(double tat) {
            this.tat = tat;
        }
    }
}

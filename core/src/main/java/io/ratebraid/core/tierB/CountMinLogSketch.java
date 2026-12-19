package io.ratebraid.core.tierB;

import java.time.Duration;
import java.util.Arrays;
import java.util.Random;

/**
 * Probabilistic count-min sketch with small counters.
 */
public final class CountMinLogSketch {

    private final int depth;
    private final int width;
    private final long[][] counters;
    private final long[][] epochs;
    private final long[] seeds;
    private final long sliceNanos;
    private long currentEpoch;
    private boolean initialized;

    public CountMinLogSketch(int depth, int width, Duration sliceWindow) {
        if (depth <= 0 || width <= 0 || sliceWindow.toNanos() <= 0) {
            throw new IllegalArgumentException("positive sketch dimensions and window required");
        }
        this.depth = depth;
        this.width = width;
        this.sliceNanos = sliceWindow.toNanos();
        this.counters = new long[depth][width];
        this.epochs = new long[depth][width];
        this.seeds = new long[depth];
        Random random = new Random(42L);
        for (int i = 0; i < depth; i++) {
            seeds[i] = random.nextLong();
        }
    }

    public synchronized void increment(long key, long nowNanos) {
        advance(nowNanos);
        for (int i = 0; i < depth; i++) {
            int index = indexFor(key, i);
            long epoch = epochs[i][index];
            long window = currentEpoch;
            if (epoch != window) {
                counters[i][index] = 0;
                epochs[i][index] = window;
            }
            if (counters[i][index] != Long.MAX_VALUE) {
                counters[i][index]++;
            }
        }
    }

    public synchronized long estimate(long key) {
        long min = Long.MAX_VALUE;
        for (int i = 0; i < depth; i++) {
            int index = indexFor(key, i);
            min = Math.min(min, epochs[i][index] == currentEpoch ? counters[i][index] : 0L);
        }
        return min;
    }

    public synchronized long estimate(long key, long nowNanos) {
        advance(nowNanos);
        return estimate(key);
    }

    private void advance(long nowNanos) {
        long epoch = Math.floorDiv(nowNanos, sliceNanos);
        if (!initialized || epoch > currentEpoch) {
            initialized = true;
            currentEpoch = epoch;
        }
    }

    public synchronized void reset() {
        initialized = false;
        currentEpoch = 0L;
        for (int i = 0; i < depth; i++) {
            Arrays.fill(counters[i], 0);
            Arrays.fill(epochs[i], 0);
        }
    }

    int indexFor(long key, int depthIndex) {
        long hash = key ^ seeds[depthIndex];
        hash ^= (hash >>> 33);
        hash *= 0xff51afd7ed558ccdL;
        hash ^= (hash >>> 33);
        hash *= 0xc4ceb9fe1a85ec53L;
        hash ^= (hash >>> 33);
        return (Math.floorMod(hash, width));
    }
}

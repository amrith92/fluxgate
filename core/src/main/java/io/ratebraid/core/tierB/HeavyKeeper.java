package io.ratebraid.core.tierB;

import java.util.Arrays;
import java.util.Comparator;

/**
 * Simplified HeavyKeeper implementation capturing frequent keys.
 */
public final class HeavyKeeper {

    private final Entry[] entries;
    private final double decay;

    public HeavyKeeper(int capacity, double decay) {
        if (capacity <= 0 || !Double.isFinite(decay) || decay <= 0 || decay >= 1) {
            throw new IllegalArgumentException("positive capacity and decay in (0, 1) required");
        }
        this.entries = new Entry[capacity];
        this.decay = decay;
    }

    public synchronized void offer(long key) {
        int index = index(key);
        Entry entry = entries[index];
        if (entry == null) {
            entries[index] = new Entry(key, 1);
            return;
        }
        if (entry.key == key) {
            if (entry.count < Integer.MAX_VALUE) {
                entry.count++;
            }
            return;
        }
        entry.count = Math.max(1, (int) (entry.count * decay));
        if (entry.count == 1) {
            entry.key = key;
        }
    }

    public synchronized int estimate(long key) {
        int index = index(key);
        Entry entry = entries[index];
        if (entry == null) {
            return 0;
        }
        return entry.key == key ? entry.count : 0;
    }

    private int index(long key) {
        long mixed = (key ^ (key >>> 33)) * 0xff51afd7ed558ccdL;
        mixed = (mixed ^ (mixed >>> 33)) * 0xc4ceb9fe1a85ec53L;
        return Math.floorMod(mixed ^ (mixed >>> 33), entries.length);
    }

    public synchronized Entry[] topK() {
        return Arrays.stream(entries).filter(e -> e != null && e.count > 0)
                .map(e -> new Entry(e.key, e.count))
                .sorted(Comparator.comparingInt(Entry::count).reversed())
                .toArray(Entry[]::new);
    }

    public static final class Entry {
        long key;
        int count;

        public Entry(long key, int count) {
            this.key = key;
            this.count = count;
        }

        public long key() {
            return key;
        }

        public int count() {
            return count;
        }
    }
}

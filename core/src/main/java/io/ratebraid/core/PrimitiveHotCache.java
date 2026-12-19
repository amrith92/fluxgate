package io.ratebraid.core;

import java.util.Arrays;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Bounded four-way set-associative exact cache. Owned by a single locked ledger.
 * Only repeated misses are admitted; replacement is set-local LRU. Eviction never
 * discards authoritative debt because every debit is mirrored in the debt sketch.
 */
final class PrimitiveHotCache {

    private final long[] keys;
    private final long[] touched;
    private final long[] tats;
    private final int[] residues;
    private final int sets;
    private final int setMask;
    private int lastSlot = -1;
    private final long salt = ThreadLocalRandom.current().nextLong();
    private final long[] frequencyKeys;
    private final int[] frequencies;
    private final long frequencySalt = ThreadLocalRandom.current().nextLong();
    private long tick;

    PrimitiveHotCache(int capacity, boolean fractional) {
        keys = new long[capacity];
        touched = new long[capacity];
        tats = new long[capacity];
        residues = fractional ? new int[capacity] : null;
        sets = (capacity + 3) / 4;
        setMask = (sets & (sets - 1)) == 0 ? sets - 1 : -1;
        int frequencySize = Integer.highestOneBit(Math.max(16, Math.min(1024, capacity)));
        frequencyKeys = new long[frequencySize];
        frequencies = new int[frequencySize];
    }

    int find(long key) {
        if (lastSlot >= 0 && touched[lastSlot] != 0 && keys[lastSlot] == key) {
            return lastSlot;
        }
        int start = setStart(key);
        int stop = Math.min(start + 4, keys.length);
        for (int i = start; i < stop; i++) {
            if (touched[i] != 0 && keys[i] == key) {
                return i;
            }
        }
        return -1;
    }

    double tat(int slot) {
        return Double.longBitsToDouble(tats[slot]);
    }

    long fixedTat(int slot) {
        return tats[slot];
    }

    int residue(int slot) {
        return residues == null ? 0 : residues[slot];
    }

    void touch(int slot) {
        touched[slot] = ++tick;
        lastSlot = slot;
    }

    /** Frequency filtering is exact for its resident candidate, not a quota authority. */
    boolean repeated(long key) {
        int index = (int) mix(key ^ frequencySalt) & (frequencies.length - 1);
        int count = frequencies[index];
        if (count == 0 || frequencyKeys[index] == key) {
            frequencyKeys[index] = key;
            frequencies[index] = Math.min(8, count + 1);
            return frequencies[index] == 8;
        }
        if (count <= 1) {
            frequencyKeys[index] = key;
            frequencies[index] = 1;
        } else {
            frequencies[index] = count - 1;
        }
        return false;
    }

    int insert(long key, double tat) {
        return insertFixed(key, Double.doubleToRawLongBits(tat), 0);
    }

    int insertFixed(long key, long tat, int residue) {
        int start = setStart(key);
        int stop = Math.min(start + 4, keys.length);
        int victim = start;
        for (int i = start; i < stop; i++) {
            if (touched[i] == 0) {
                victim = i;
                break;
            }
            if (tick - touched[i] > tick - touched[victim]) {
                victim = i;
            }
        }
        keys[victim] = key;
        tats[victim] = tat;
        if (residues != null) {
            residues[victim] = residue;
        }
        touch(victim);
        return victim;
    }

    void commit(int slot, long key, double tat) {
        commitFixed(slot, key, Double.doubleToRawLongBits(tat), 0);
    }

    void commitFixed(int slot, long key, long tat, int residue) {
        // Another target in the same transaction may have evicted this slot.
        if (slot >= 0 && touched[slot] != 0 && keys[slot] == key) {
            tats[slot] = tat;
            if (residues != null) {
                residues[slot] = residue;
            }
        }
    }

    void clear() {
        Arrays.fill(touched, 0L);
        tick = 0L;
        lastSlot = -1;
    }

    private int setStart(long key) {
        long hash = mix(key ^ salt);
        return (setMask >= 0 ? (int) hash & setMask : Math.floorMod(hash, sets)) * 4;
    }

    static long mix(long h) {
        h = (h ^ (h >>> 33)) * 0xff51afd7ed558ccdL;
        h = (h ^ (h >>> 33)) * 0xc4ceb9fe1a85ec53L;
        return h ^ (h >>> 33);
    }
}

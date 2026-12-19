package io.ratebraid.core;

import io.ratebraid.core.policy.LimitPolicy;

import java.util.Locale;
import java.util.SplittableRandom;

/** Mixed churn and hot identities with an exact actual-admission-history shadow. */
public final class CardinalityTuningExperiment {

    private static final int EVENTS = 1_000_000;
    private static final int HOT_KEYS = 128;
    private static final long INTERVAL_NANOS = 60_000L;
    private static final long SECOND = 1_000_000_000L;

    private CardinalityTuningExperiment() {
    }

    public static void main(String[] args) {
        int depth = Integer.parseInt(args[0]);
        int width = Integer.parseInt(args[1]);
        int capacity = Integer.parseInt(args[2]);
        long seed = Long.parseLong(args[3]);
        var gate = RatebraidLimiter.builder().withSketch(depth, width).withShardCapacity(capacity).build();
        var budget = gate.bind(new LimitPolicy("mixed", 1d, 1d, 60));
        var rng = new SplittableRandom(seed);
        long[] nextHotPermit = new long[HOT_KEYS];
        int distinct = 0;
        int hot = 0;
        int distinctDenied = 0;
        int hotPolicyDenied = 0;
        int hotConservativeDenied = 0;
        int hotAccepted = 0;
        for (int i = 0; i < EVENTS; i++) {
            long now = i * INTERVAL_NANOS;
            boolean repeated = i % 10 == 0;
            int identity = repeated ? rng.nextInt(HOT_KEYS) : i;
            long key = repeated ? -1L - identity : identity;
            boolean exactAllow = !repeated || now >= nextHotPermit[identity];
            boolean allowed = budget.checkNanos(key, now) == 0L;
            if (allowed && !exactAllow) {
                throw new AssertionError("admission exceeds exact actual-history budget");
            }
            if (repeated) {
                hot++;
                if (allowed) {
                    hotAccepted++;
                    nextHotPermit[identity] = now + SECOND;
                } else if (exactAllow) {
                    hotConservativeDenied++;
                } else {
                    hotPolicyDenied++;
                }
            } else {
                distinct++;
                distinctDenied += allowed ? 0 : 1;
            }
        }
        long arrayBytes = Math.multiplyExact(Math.multiplyExact((long) depth, width), 24L);
        System.out.printf(Locale.ROOT, "%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d%n",
                seed, depth, width, capacity, arrayBytes, distinct, distinctDenied, hot, hotAccepted,
                hotPolicyDenied, hotConservativeDenied);
    }
}

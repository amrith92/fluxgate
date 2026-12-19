package io.ratebraid.core;

import io.ratebraid.core.policy.LimitPolicy;

/** Synthetic trace: one million distinct keys over 60 seconds of logical time. */
public final class CardinalityExperiment {

    private CardinalityExperiment() {
    }

    public static void main(String[] args) {
        int size = 1_000_000;
        int width = args.length == 0 ? 65_536 : Integer.parseInt(args[0]);
        var limiter = RatebraidLimiter.builder().withSketch(4, width).build();
        var policy = new LimitPolicy("unique", 1d, 1d, 60);
        int accepted = 0;
        long wallStart = System.nanoTime();
        for (int i = 0; i < size; i++) {
            if (limiter.check(i, policy, i * 60_000L).allowed()) {
                accepted++;
            }
        }
        long wallElapsed = System.nanoTime() - wallStart;
        System.out.printf("width=%d unique=%d accepted=%d conservativeDenials=%d denialRate=%.6f%% elapsedMs=%.1f%n",
                width, size, accepted, size - accepted, 100d * (size - accepted) / size, wallElapsed / 1_000_000d);
    }
}

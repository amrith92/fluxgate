package io.ratebraid.core.tierA;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

/** Standalone lock-free GCRA with monotonic nanoTime differences. */
public final class GcraLimiter {

    private final long interval;
    private final long burstAllowance;
    private final boolean disabled;
    private final AtomicReference<Long> tatNanos = new AtomicReference<>();

    public GcraLimiter(double permitsPerSecond, double burstTokens) {
        this(Duration.ofSeconds(1).toNanos(), permitsPerSecond, burstTokens);
    }

    public GcraLimiter(long periodNanos, double permitsPerSecond, double burstTokens) {
        if (periodNanos <= 0 || !Double.isFinite(permitsPerSecond) || permitsPerSecond < 0
                || !Double.isFinite(burstTokens) || burstTokens < 0) {
            throw new IllegalArgumentException("invalid GCRA parameters");
        }
        disabled = permitsPerSecond == 0d;
        double intervalValue = disabled ? 1d : Math.ceil(periodNanos / permitsPerSecond);
        double burst = Math.max(1d, Math.floor(burstTokens));
        if (intervalValue * burst >= Long.MAX_VALUE / 2d) {
            throw new IllegalArgumentException("GCRA debt exceeds representable range");
        }
        interval = Math.max(1L, (long) intervalValue);
        burstAllowance = interval * ((long) burst - 1L);
    }

    public Outcome tryAcquire(long nowNanos) {
        if (disabled) {
            return new Outcome(false, Long.MAX_VALUE);
        }
        while (true) {
            Long last = tatNanos.get();
            long debt = last == null ? 0L : Math.max(0L, last - nowNanos);
            if (debt > burstAllowance) {
                return new Outcome(false, debt - burstAllowance);
            }
            long next = nowNanos + debt + interval;
            if (tatNanos.compareAndSet(last, next)) {
                return new Outcome(true, 0);
            }
        }
    }

    public record Outcome(boolean allowed, long retryAfterNanos) {
    }
}

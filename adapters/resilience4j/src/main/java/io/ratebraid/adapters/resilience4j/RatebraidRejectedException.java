package io.ratebraid.adapters.resilience4j;

import java.time.Duration;

/**
 * An immediate Ratebraid admission denial, not an upstream failure.
 * The delay is advisory and is not a future reservation.
 */
public final class RatebraidRejectedException extends RuntimeException {

    private final long retryAfterNanos;

    public RatebraidRejectedException(long retryAfterNanos) {
        super("Ratebraid admission denied; retry after " + retryAfterNanos + " ns");
        if (retryAfterNanos <= 0L) {
            throw new IllegalArgumentException("positive retry delay required");
        }
        this.retryAfterNanos = retryAfterNanos;
    }

    public long retryAfterNanos() {
        return retryAfterNanos;
    }

    public Duration retryAfter() {
        return Duration.ofNanos(retryAfterNanos);
    }
}

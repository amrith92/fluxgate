package io.ratebraid.api;

import java.time.Duration;

public record RetryAfter(Duration duration) {

    public RetryAfter {
        if (duration == null || duration.isNegative()) {
            throw new IllegalArgumentException("nonnegative retry duration required");
        }
    }

    public static RetryAfter zero() {
        return new RetryAfter(Duration.ZERO);
    }

    public static RetryAfter ofSeconds(long seconds) {
        return new RetryAfter(Duration.ofSeconds(seconds));
    }

    public static RetryAfter ofNanos(long nanos) {
        return new RetryAfter(Duration.ofNanos(nanos));
    }

    public long seconds() {
        long seconds = duration.getSeconds();
        return duration.getNano() == 0 || seconds == Long.MAX_VALUE ? seconds : seconds + 1;
    }
}

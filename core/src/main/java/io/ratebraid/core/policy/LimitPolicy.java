package io.ratebraid.core.policy;

public record LimitPolicy(String id,
                          double limitPerSecond,
                          double burstTokens,
                          long windowSeconds,
                          PolicyMatcher matcher) {

    public LimitPolicy {
        if (id == null || id.isBlank() || !Double.isFinite(limitPerSecond) || limitPerSecond < 0d
                || limitPerSecond > 1_000_000_000d || !Double.isFinite(burstTokens)
                || burstTokens < 0d || burstTokens > 1_000_000_000d || windowSeconds <= 0) {
            throw new IllegalArgumentException("invalid rate policy");
        }
        matcher = matcher == null ? PolicyMatcher.always() : matcher;
    }

    public LimitPolicy(String id, double limitPerSecond, double burstTokens, long windowSeconds) {
        this(id, limitPerSecond, burstTokens, windowSeconds, PolicyMatcher.always());
    }
}

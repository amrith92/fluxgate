package io.ratebraid.api;

public record RateLimitResult(boolean isAllowed, RetryAfter retryAfter) {

    private static final RateLimitResult ALLOWED = new RateLimitResult(true, RetryAfter.zero());

    public static RateLimitResult allowed() {
        return ALLOWED;
    }

    public static RateLimitResult blocked(RetryAfter retryAfter) {
        return new RateLimitResult(false, retryAfter);
    }
}

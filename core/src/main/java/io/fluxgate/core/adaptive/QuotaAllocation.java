package io.fluxgate.core.adaptive;

import java.time.Duration;

/**
 * Trusted, bounded allocation of an instance's share of a global rate and burst.
 * Offered traffic is deliberately not an input. An optional allocator may grant
 * a smaller share, with a monotonically increasing generation and short lease.
 */
public final class QuotaAllocation {

    private static final Duration MAX_TTL = Duration.ofMinutes(5);
    private final double ceiling;
    private final boolean leased;
    private volatile Lease lease;

    public QuotaAllocation(double ceiling, boolean leased) {
        validateShare(ceiling);
        this.ceiling = ceiling;
        this.leased = leased;
    }

    public double share(long nowNanos) {
        if (!leased) {
            return ceiling;
        }
        Lease current = lease;
        return current != null && nowNanos - current.issuedNanos >= 0
                && nowNanos - current.issuedNanos < current.ttlNanos ? current.share : 0d;
    }

    /** Caller must authenticate the allocator and validate the grant's freshness before installation. */
    public synchronized void install(double share, long generation, Duration ttl, long nowNanos) {
        validateShare(share);
        if (!leased || share > ceiling || generation < 0 || ttl.isZero()
                || ttl.isNegative() || ttl.compareTo(MAX_TTL) > 0) {
            throw new IllegalArgumentException("invalid quota lease");
        }
        Lease current = lease;
        if (current != null && (generation <= current.generation || nowNanos - current.issuedNanos < 0)) {
            throw new IllegalArgumentException("stale quota lease");
        }
        lease = new Lease(share, generation, nowNanos, ttl.toNanos());
    }

    private static void validateShare(double share) {
        if (!Double.isFinite(share) || share < 0d || share > 1d) {
            throw new IllegalArgumentException("quota share must be in [0, 1]");
        }
    }

    private record Lease(double share, long generation, long issuedNanos, long ttlNanos) {
    }
}

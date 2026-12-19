package io.ratebraid.core.adaptive;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/** Local offered-demand EWMA with optional, expiring cluster hints. */
public final class EwmaTrafficEstimator {

    private static final double ALPHA = 0.2d;
    private static final double MIN_QPS = 1d;
    private static final long SAMPLE_INTERVAL_NANOS = Duration.ofSeconds(1).toNanos();
    private static final long HINT_TTL_NANOS = Duration.ofSeconds(10).toNanos();

    private final LongAdder pendingPermits = new LongAdder();
    private volatile long lastSampleNanos;
    private volatile long hintNanos;
    private volatile boolean initialized;
    private volatile boolean hasHint;
    private double clusterHint = MIN_QPS;
    private volatile AdaptiveState state = new AdaptiveState(MIN_QPS, MIN_QPS, 0L);

    public AdaptiveState observe(long nowNanos) {
        maybeFlush(nowNanos);
        return state;
    }

    /** Records offered requests, including denied requests; one sample per request. */
    public AdaptiveState recordLocalPermits(long permits, long nowNanos) {
        if (permits < 0) {
            throw new IllegalArgumentException("permits must be nonnegative");
        }
        maybeFlush(nowNanos);
        pendingPermits.add(permits);
        return state;
    }

    public synchronized AdaptiveState ingestClusterEstimate(double clusterQps, long nowNanos) {
        if (!Double.isFinite(clusterQps) || clusterQps <= 0d) {
            throw new IllegalArgumentException("cluster QPS must be finite and positive");
        }
        flushSamples(nowNanos);
        if (!hasHint || nowNanos - hintNanos >= 0L) {
            clusterHint = hasHint ? smooth(clusterHint, clusterQps) : clusterQps;
            hasHint = true;
            hintNanos = nowNanos;
            publish(state.localQps(), nowNanos);
        }
        return state;
    }

    private void maybeFlush(long nowNanos) {
        if (!initialized || nowNanos - lastSampleNanos >= SAMPLE_INTERVAL_NANOS
                || (hasHint && nowNanos - hintNanos >= HINT_TTL_NANOS)) {
            synchronized (this) {
                flushSamples(nowNanos);
            }
        }
    }

    private void flushSamples(long nowNanos) {
        if (!initialized) {
            initialized = true;
            lastSampleNanos = nowNanos;
            publish(MIN_QPS, nowNanos);
            return;
        }
        long elapsed = nowNanos - lastSampleNanos;
        if (elapsed >= SAMPLE_INTERVAL_NANOS) {
            // Telemetry only: concurrent additions at a window edge may belong to either
            // sample; no admission entitlement depends on this approximate counter.
            double sample = Math.max(0L, pendingPermits.sumThenReset()) / (elapsed / 1_000_000_000d);
            lastSampleNanos = nowNanos;
            publish(smooth(state.localQps(), sample), nowNanos);
        } else if (hasHint && nowNanos - hintNanos >= HINT_TTL_NANOS) {
            publish(state.localQps(), nowNanos);
        }
    }

    private void publish(double local, long now) {
        if (hasHint && now - hintNanos >= HINT_TTL_NANOS) {
            hasHint = false;
        }
        double cluster = hasHint ? Math.max(local, clusterHint) : local;
        state = new AdaptiveState(local, cluster, now);
    }

    private double smooth(double previous, double sample) {
        return ALPHA * Math.max(MIN_QPS, sample) + (1 - ALPHA) * previous;
    }

    public double instanceShare() {
        return state.share();
    }

    public record AdaptiveState(double localQps, double clusterQps, long updatedAtNanos) {

        public double share() {
            return Math.min(1d, Math.max(0d, localQps / Math.max(MIN_QPS, clusterQps)));
        }

        public Map<String, Double> debugView() {
            return Map.of("localQps", localQps, "clusterQps", clusterQps, "share", share());
        }
    }
}

package io.ratebraid.core.observability;

import io.ratebraid.core.adaptive.EwmaTrafficEstimator;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

public final class RatebraidStats {

    private final LongAdder totalRequests = new LongAdder();
    private final LongAdder blockedRequests = new LongAdder();
    private final AtomicReference<EwmaTrafficEstimator.AdaptiveState> adaptiveState =
            new AtomicReference<>();

    public void onAllowed() {
        totalRequests.increment();
    }

    public void onBlocked() {
        blockedRequests.increment();
        totalRequests.increment();
    }

    public void onAdaptiveUpdate(EwmaTrafficEstimator.AdaptiveState state) {
        updateAdaptiveIfNewer(state);
    }

    /** Publishes a new diagnostic snapshot once, rather than writing a shared cache line per request. */
    public boolean updateAdaptiveIfNewer(EwmaTrafficEstimator.AdaptiveState state) {
        for (;;) {
            var previous = adaptiveState.get();
            if (previous == state || (previous != null && state.updatedAtNanos() - previous.updatedAtNanos() < 0)) {
                return false;
            }
            if (adaptiveState.compareAndSet(previous, state)) {
                return true;
            }
        }
    }

    public long totalRequests() {
        return totalRequests.sum();
    }

    public long blockedRequests() {
        return blockedRequests.sum();
    }

    public EwmaTrafficEstimator.AdaptiveState adaptiveState() {
        return adaptiveState.get();
    }

    public Map<String, Double> adaptiveDebugView() {
        EwmaTrafficEstimator.AdaptiveState state = adaptiveState.get();
        if (state == null) {
            return Map.of();
        }
        return state.debugView();
    }
}

package io.ratebraid.core.observability;

import io.ratebraid.core.adaptive.EwmaTrafficEstimator;

public interface RatebraidMetrics {

    void recordAllowed();

    void recordBlocked();

    default void recordAdaptiveState(EwmaTrafficEstimator.AdaptiveState state) {
        // no-op by default
    }

    static RatebraidMetrics noop() {
        return new RatebraidMetrics() {
            @Override
            public void recordAllowed() {
                // do nothing
            }

            @Override
            public void recordBlocked() {
                // do nothing
            }

            @Override
            public void recordAdaptiveState(EwmaTrafficEstimator.AdaptiveState state) {
                // do nothing
            }
        };
    }
}

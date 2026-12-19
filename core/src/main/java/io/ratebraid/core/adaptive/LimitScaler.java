package io.ratebraid.core.adaptive;

import java.util.Objects;

public final class LimitScaler {

    public double scale(double globalLimit, EwmaTrafficEstimator.AdaptiveState state) {
        Objects.requireNonNull(state, "state");
        return scale(globalLimit, state.share());
    }

    public double scale(double globalLimit, double instanceShare) {
        if (!Double.isFinite(globalLimit) || globalLimit < 0d
                || !Double.isFinite(instanceShare) || instanceShare < 0d || instanceShare > 1d) {
            throw new IllegalArgumentException("invalid rate or share");
        }
        return globalLimit * instanceShare;
    }
}

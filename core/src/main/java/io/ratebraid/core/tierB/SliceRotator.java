package io.ratebraid.core.tierB;

import java.time.Duration;
import java.util.Objects;

/** Legacy explicit observation-window rotation; not used for admission debt. */
public final class SliceRotator {

    private final CountMinLogSketch sketch;
    private final long rotationPeriodNanos;
    private long nextRotation;

    public SliceRotator(CountMinLogSketch sketch, Duration rotationPeriod) {
        this.sketch = Objects.requireNonNull(sketch);
        this.rotationPeriodNanos = rotationPeriod.toNanos();
        if (rotationPeriodNanos <= 0) {
            throw new IllegalArgumentException("positive rotation period required");
        }
        nextRotation = rotationPeriodNanos;
    }

    public synchronized void rotateIfNeeded(long nowNanos) {
        if (nowNanos - nextRotation >= 0) {
            sketch.reset();
            nextRotation = nowNanos + rotationPeriodNanos;
        }
    }
}

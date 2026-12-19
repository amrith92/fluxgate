package io.ratebraid.core;

import io.ratebraid.core.adaptive.EwmaTrafficEstimator;
import io.ratebraid.core.adaptive.LimitScaler;
import io.ratebraid.core.observability.RatebraidMetrics;
import io.ratebraid.core.observability.RatebraidStats;
import io.ratebraid.core.policy.LimitPolicy;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class RatebraidLimiterTest {

    @Test
    void checkAllowsRequestWhenTokensAvailable() {
        // Arrange
        TestMetrics metrics = new TestMetrics();
        RatebraidStats stats = new RatebraidStats();
        RatebraidLimiter limiter = RatebraidLimiter.builder()
                .withMetrics(metrics)
                .withStats(stats)
                .withEstimator(new EwmaTrafficEstimator())
                .withLimitScaler(new LimitScaler())
                .withShardCapacity(4)
                .withSketch(2, 16)
                .withRotationPeriod(Duration.ofMillis(5))
                .build();
        LimitPolicy policy = new LimitPolicy("ip", 5d, 5d, 60);

        // Act
        RatebraidLimiter.RateLimitOutcome outcome = limiter.check(42L, policy, 0L);

        // Assert
        assertThat(outcome.allowed()).isTrue();
        assertThat(metrics.allowed.get()).isEqualTo(1);
        assertThat(metrics.blocked.get()).isZero();
        assertThat(stats.totalRequests()).isEqualTo(1);
        assertThat(stats.blockedRequests()).isZero();
        assertThat(metrics.lastAdaptiveState.get()).isNotNull();
        assertThat(stats.adaptiveDebugView()).containsKeys("localQps", "clusterQps", "share");
    }

    @Test
    void checkBlocksWhenBurstExhausted() {
        // Arrange
        TestMetrics metrics = new TestMetrics();
        RatebraidStats stats = new RatebraidStats();
        RatebraidLimiter limiter = RatebraidLimiter.builder()
                .withMetrics(metrics)
                .withStats(stats)
                .withEstimator(new EwmaTrafficEstimator())
                .withLimitScaler(new LimitScaler())
                .withShardCapacity(4)
                .withSketch(2, 16)
                .withRotationPeriod(Duration.ofMillis(5))
                .build();
        LimitPolicy policy = new LimitPolicy("ip", 2d, 2d, 60);

        // Act
        limiter.check(99L, policy, 0L);
        limiter.check(99L, policy, 0L);
        limiter.check(99L, policy, 0L);
        limiter.check(99L, policy, 0L);
        RatebraidLimiter.RateLimitOutcome blocked = limiter.check(99L, policy, 0L);

        // Assert
        assertThat(blocked.allowed()).isFalse();
        assertThat(blocked.retryAfterNanos()).isPositive();
        assertThat(metrics.allowed.get()).isEqualTo(2);
        assertThat(metrics.blocked.get()).isEqualTo(3);
        assertThat(stats.totalRequests()).isEqualTo(5);
        assertThat(stats.blockedRequests()).isEqualTo(3);
    }

    @Test
    void longRotationsDoNotDoubleCountBurstTokens() {
        TestMetrics metrics = new TestMetrics();
        RatebraidLimiter limiter = RatebraidLimiter.builder()
                .withMetrics(metrics)
                .withStats(new RatebraidStats())
                .withEstimator(new EwmaTrafficEstimator())
                .withLimitScaler(new LimitScaler())
                .withShardCapacity(4)
                .withSketch(2, 16)
                .withRotationPeriod(Duration.ofSeconds(2))
                .build();
        LimitPolicy policy = new LimitPolicy("ip", 3d, 3d, 60);

        for (int i = 0; i < 3; i++) {
            RatebraidLimiter.RateLimitOutcome outcome = limiter.check(1L, policy, 0L);
            assertThat(outcome.allowed()).as("request %s should be allowed", i + 1).isTrue();
        }

        RatebraidLimiter.RateLimitOutcome seventh = limiter.check(1L, policy, 0L);

        assertThat(seventh.allowed()).isFalse();
        assertThat(metrics.allowed.get()).isEqualTo(3);
        assertThat(metrics.blocked.get()).isEqualTo(1);
    }

    @Test
    void subSecondRotationsGrantScaledLimitFloor() {
        RatebraidLimiter limiter = RatebraidLimiter.builder()
                .withEstimator(new EwmaTrafficEstimator())
                .withLimitScaler(new LimitScaler())
                .withRotationPeriod(Duration.ofMillis(100))
                .build();
        LimitPolicy policy = new LimitPolicy("client", 0.5d, 0d, 5);

        RatebraidLimiter.RateLimitOutcome first = limiter.check(33L, policy, 0L);
        RatebraidLimiter.RateLimitOutcome second = limiter.check(33L, policy, 0L);

        assertThat(first.allowed()).isTrue();
        assertThat(second.allowed()).isFalse();
    }

    @Test
    void zeroLimitPolicyBlocksImmediately() {
        TestMetrics metrics = new TestMetrics();
        RatebraidStats stats = new RatebraidStats();
        RatebraidLimiter limiter = RatebraidLimiter.builder()
                .withMetrics(metrics)
                .withStats(stats)
                .withEstimator(new EwmaTrafficEstimator())
                .withLimitScaler(new LimitScaler())
                .withShardCapacity(4)
                .withSketch(2, 16)
                .withRotationPeriod(Duration.ofMillis(5))
                .build();
        LimitPolicy policy = new LimitPolicy("ip", 0d, 0d, 60);

        RatebraidLimiter.RateLimitOutcome outcome = limiter.check(101L, policy, 0L);

        assertThat(outcome.allowed()).isFalse();
        assertThat(outcome.retryAfterNanos()).isPositive();
        assertThat(metrics.allowed.get()).isZero();
        assertThat(metrics.blocked.get()).isEqualTo(1);
        assertThat(stats.totalRequests()).isEqualTo(1);
        assertThat(stats.blockedRequests()).isEqualTo(1);
    }

    @Test
    void coldKeysAreThrottledProbabilistically() {
        TestMetrics metrics = new TestMetrics();
        RatebraidStats stats = new RatebraidStats();
        RatebraidLimiter limiter = RatebraidLimiter.builder()
                .withMetrics(metrics)
                .withStats(stats)
                .withEstimator(new EwmaTrafficEstimator())
                .withLimitScaler(new LimitScaler())
                .withShardCapacity(4)
                .withSketch(2, 16)
                .withRotationPeriod(Duration.ofMillis(5))
                .build();
        LimitPolicy policy = new LimitPolicy("ip", 1d, 1d, 5);

        RatebraidLimiter.RateLimitOutcome first = limiter.check(7L, policy, 0L);
        RatebraidLimiter.RateLimitOutcome second = limiter.check(7L, policy, 0L);
        RatebraidLimiter.RateLimitOutcome third = limiter.check(7L, policy, 0L);

        assertThat(first.allowed()).isTrue();
        assertThat(second.allowed()).isFalse();
        assertThat(third.allowed()).isFalse();
        assertThat(limiter.isHot(7L)).isFalse();
        assertThat(metrics.allowed.get()).isEqualTo(1);
        assertThat(metrics.blocked.get()).isEqualTo(2);
    }

    @Test
    void retryAfterForSketchBlocksIsConservative() {
        RatebraidLimiter limiter = RatebraidLimiter.builder()
                .withRotationPeriod(Duration.ofMillis(5))
                .build();
        LimitPolicy policy = new LimitPolicy("client", 1d, 1d, 5);

        limiter.check(11L, policy, 0L);
        limiter.check(11L, policy, 0L);
        RatebraidLimiter.RateLimitOutcome blocked = limiter.check(11L, policy, 0L);

        long expectedMinimum = Duration.ofSeconds(1).toNanos();
        assertThat(blocked.retryAfterNanos()).isGreaterThanOrEqualTo(expectedMinimum);
    }

    @Test
    void ingestClusterQpsPublishesAdaptiveState() {
        TestMetrics metrics = new TestMetrics();
        RatebraidStats stats = new RatebraidStats();
        RatebraidLimiter limiter = RatebraidLimiter.builder()
                .withMetrics(metrics)
                .withStats(stats)
                .withEstimator(new EwmaTrafficEstimator())
                .withLimitScaler(new LimitScaler())
                .withShardCapacity(4)
                .withSketch(2, 16)
                .withRotationPeriod(Duration.ofMillis(5))
                .build();

        limiter.ingestClusterQps(250d, Duration.ofSeconds(1).toNanos());

        assertThat(metrics.lastAdaptiveState.get()).isNotNull();
        assertThat(stats.adaptiveState()).isNotNull();
        assertThat(stats.adaptiveState().clusterQps()).isGreaterThanOrEqualTo(1d);
    }

    @Test
    void registerPolicyStoresPolicyForIntrospection() {
        // Arrange
        RatebraidLimiter limiter = RatebraidLimiter.builder().build();
        LimitPolicy policy = new LimitPolicy("route", 10d, 15d, 120);

        // Act
        limiter.registerPolicy(policy);

        // Assert
        assertThat(limiter.policies()).contains(policy);
    }

    @Test
    void checkReturnsAllowedWhenPolicySupplierReturnsNull() {
        // Arrange
        RatebraidLimiter limiter = RatebraidLimiter.builder().build();

        // Act
        RatebraidLimiter.RateLimitOutcome outcome = limiter.check(1L, null, 0L);

        // Assert
        assertThat(outcome.allowed()).isTrue();
    }

    private static final class TestMetrics implements RatebraidMetrics {

        private final AtomicInteger allowed = new AtomicInteger();
        private final AtomicInteger blocked = new AtomicInteger();
        private final AtomicReference<EwmaTrafficEstimator.AdaptiveState> lastAdaptiveState = new AtomicReference<>();

        @Override
        public void recordAllowed() {
            allowed.incrementAndGet();
        }

        @Override
        public void recordBlocked() {
            blocked.incrementAndGet();
        }

        @Override
        public void recordAdaptiveState(EwmaTrafficEstimator.AdaptiveState state) {
            lastAdaptiveState.set(state);
        }
    }
}

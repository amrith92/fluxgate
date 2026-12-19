package io.ratebraid.core;

import io.ratebraid.core.adaptive.StaticQuotaPlan;
import io.ratebraid.core.observability.RatebraidMetrics;
import io.ratebraid.core.policy.CompiledPolicySet;
import io.ratebraid.core.policy.KeyBuilder;
import io.ratebraid.core.policy.LimitPolicy;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Deterministic, dependency-free admission correctness checks; also invoked by JUnit. */
public final class AdmissionInvariantHarness {

    private static final long SECOND = 1_000_000_000L;

    private AdmissionInvariantHarness() {
    }

    public static void main(String[] args) throws Exception {
        burstAndFractionalRate();
        fractionalClockBoundary();
        rebasePreservesDebt();
        promotionAndEviction();
        collisionsAreConservative();
        atomicBindings();
        concurrentBurst();
        concurrentComposite();
        independentPolicies();
        adaptiveHotKey();
        regionalIsolation();
        staticPlanAndRestart();
        leaseGapAndPolicyConflict();
        randomizedEnvelope();
        monotonicClock();
        telemetryIsolation();
        keyCanonicalization();
        System.out.println("PASS: 17 admission invariant scenarios");
    }

    private static RatebraidLimiter limiter(int capacity, int width) {
        return RatebraidLimiter.builder().withShardCapacity(capacity).withSketch(4, width)
                .withRotationPeriod(Duration.ofMillis(5)).build();
    }

    private static void concurrentComposite() throws Exception {
        var limiter = limiter(128, 4096);
        var a = new LimitPolicy("a", 1, 31, 60);
        var b = new LimitPolicy("b", 1, 31, 60);
        var bindingsA = new CompiledPolicySet.PolicyBinding(a, List.of(13L, 13L, 19L));
        var bindingsB = new CompiledPolicySet.PolicyBinding(b, List.of(42L));
        var forward = List.of(bindingsA, bindingsB, bindingsA);
        var reverse = List.of(bindingsB, bindingsA);
        var accepted = new AtomicInteger();
        var pool = Executors.newFixedThreadPool(8);
        try {
            var start = new CountDownLatch(1);
            var done = new CountDownLatch(8);
            for (int i = 0; i < 8; i++) {
                final var targets = i % 2 == 0 ? forward : reverse;
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int j = 0; j < 1_000; j++) {
                            if (limiter.checkBindings(targets, 0).allowed()) {
                                accepted.incrementAndGet();
                            }
                        }
                    } finally {
                        done.countDown();
                    }
                    return null;
                });
            }
            start.countDown();
            check(done.await(30, TimeUnit.SECONDS), "reversed lock order must not deadlock");
            check(accepted.get() == 31, "concurrent duplicate dimensions must charge once");
            check(!limiter.check(13, a, 0).allowed() && !limiter.check(19, a, 0).allowed()
                    && !limiter.check(42, b, 0).allowed(), "all composite budgets must be spent");
        } finally {
            pool.shutdownNow();
        }
    }

    private static void burstAndFractionalRate() {
        var limiter = limiter(4, 256);
        var policy = new LimitPolicy("fraction", 0.5, 2, 60);
        check(limiter.check(1, policy, 0).allowed(), "first permit");
        check(limiter.check(1, policy, 0).allowed(), "second permit");
        check(!limiter.check(1, policy, 5_000_000).allowed(), "rotation must not mint permits");
        check(!limiter.check(1, policy, SECOND).allowed(), "sub-one QPS must not be rounded up");
        check(limiter.check(1, policy, 2 * SECOND).allowed(), "fractional refill");
        check(!limiter.check(1, policy, 2 * SECOND).allowed(), "refill bounded");
    }

    private static void fractionalClockBoundary() {
        var limiter = limiter(1, 1);
        var policy = new LimitPolicy("precision", 1, 1, 60);
        long now = 0;
        for (int i = 0; i < 10_000; i++) {
            now += SECOND + 12_345L + i;
            check(limiter.check(1, policy, now).allowed(), "fully refilled bucket must admit");
        }
    }

    private static void rebasePreservesDebt() {
        var limiter = limiter(4, 4096);
        var policy = new LimitPolicy("rebase", 1_000_000_000, 2, 60);
        check(limiter.check(1, policy, 0).allowed(), "initial rebase test permit");
        int admitted = 0;
        for (int i = 0; i < 20; i++) {
            admitted += limiter.check(1, policy, SECOND - 1).allowed() ? 1 : 0;
        }
        check(admitted == 2, "hot key charged just before rebase");
        check(limiter.check(1, policy, SECOND).allowed(), "one permit earned across rebase");
        check(!limiter.check(1, policy, SECOND).allowed(), "rebase must not reset consumed burst");
        check(limiter.check(1, policy, SECOND + 1).allowed(), "refill continues after rebase");
        check(!limiter.check(1, policy, SECOND + 1).allowed(), "rebased debt matches one-token refill");
    }

    private static void promotionAndEviction() {
        var limiter = limiter(3, 4096);
        var policy = new LimitPolicy("churn", 1, 10, 60);
        int accepted = 0;
        for (int i = 0; i < 40; i++) {
            accepted += limiter.check(1, policy, 0).allowed() ? 1 : 0;
        }
        check(accepted == 10, "promotion must preserve charged debt");
        check(limiter.isHot(1), "hot key promoted");
        for (long key = 2; key < 250; key++) {
            for (int i = 0; i < 30; i++) {
                limiter.check(key, policy, 0);
            }
        }
        check(!limiter.check(1, policy, 0).allowed(), "eviction must preserve charged debt");
    }

    private static void collisionsAreConservative() {
        var limiter = limiter(1, 1);
        var policy = new LimitPolicy("collision", 1, 1, 60);
        check(limiter.check(1, policy, 0).allowed(), "first admitted");
        check(!limiter.check(2, policy, 0).allowed(), "collisions may reject, never mint capacity");
        check(!limiter.check(1, policy, 0).allowed(), "original key remains throttled");
        check(limiter.check(1, policy, SECOND).allowed(), "debt refills");
    }

    private static void atomicBindings() {
        var limiter = limiter(4, 4096);
        var route = new LimitPolicy("route", 1, 1, 60);
        var tenant = new LimitPolicy("tenant", 1, 1, 60);
        check(limiter.check(10, tenant, 0).allowed(), "tenant exhausted");
        var request = List.of(new CompiledPolicySet.PolicyBinding(route, List.of(20L)),
                new CompiledPolicySet.PolicyBinding(tenant, List.of(10L)));
        check(!limiter.checkBindings(request, 0).allowed(), "tenant denies request");
        check(limiter.check(20, route, 0).allowed(), "denied transaction does not charge route");
        check(limiter.stats().totalRequests() == 3, "one metric per request");
        check(limiter.stats().blockedRequests() == 1, "one block per request");
    }

    private static void concurrentBurst() throws Exception {
        var limiter = limiter(64, 4096);
        var policy = new LimitPolicy("parallel", 10, 17, 60);
        var pool = Executors.newFixedThreadPool(12);
        var start = new CountDownLatch(1);
        var accepted = new AtomicInteger();
        try {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int t = 0; t < 12; t++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 1000; i++) {
                        if (limiter.check(42, policy, 0).allowed()) {
                            accepted.incrementAndGet();
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (var future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        check(accepted.get() == 17, "concurrent burst must admit exactly 17");
        check(limiter.stats().totalRequests() == 12_000, "concurrent accounting");
    }

    private static void independentPolicies() {
        var limiter = limiter(1, 1);
        var first = new LimitPolicy("first", 1, 1, 60);
        var second = new LimitPolicy("second", 1, 1, 60);
        check(limiter.check(1, first, 0).allowed(), "first policy");
        check(limiter.check(1, second, 0).allowed(), "equal caller hash in another policy independent");
        check(!limiter.check(1, first, 0).allowed(), "first policy debt preserved");
    }

    private static void adaptiveHotKey() {
        var limiter = RatebraidLimiter.builder().withShardCapacity(8).withSketch(2, 256)
                .withLeasedQuotaShare(0.25).build();
        var policy = new LimitPolicy("adaptive", 40, 4, 60);
        check(!limiter.check(1, policy, 0).allowed(), "no lease denies");
        limiter.installQuotaLease(0.25, 1, Duration.ofSeconds(60), 0);
        for (int i = 0; i < 10; i++) {
            limiter.check(1, policy, 0);
        }
        check(limiter.isHot(1), "resident before hint");
        limiter.ingestClusterQps(1000, 0);
        check(limiter.quotaShare(0) == 0.25, "attack demand cannot change owned share");
        limiter.installQuotaLease(0.125, 2, Duration.ofSeconds(1), 0);
        check(!limiter.check(1, policy, SECOND / 2).allowed(), "fractional burst allocation denies");
        check(!limiter.check(1, policy, SECOND).allowed(), "expired grant denies");
        try {
            limiter.installQuotaLease(0.75, 3, Duration.ofSeconds(1), SECOND);
            throw new AssertionError("grant above ceiling");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            limiter.installQuotaLease(0.125, 2, Duration.ofSeconds(1), SECOND);
            throw new AssertionError("replayed generation");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        check(limiter.adaptiveState(20 * SECOND).share() == 1d, "stale telemetry hint expires");
    }

    private static void regionalIsolation() {
        var policy = new LimitPolicy("global", 100, 100, 60);
        double[] shares = {0.5, 0.3, 0.2};
        int[] attempts = {100_000, 100, 100};
        int total = 0;
        for (int i = 0; i < shares.length; i++) {
            var region = RatebraidLimiter.builder().withQuotaShare(shares[i])
                    .withShardCapacity(8).withSketch(2, 256).build();
            region.ingestClusterQps(i == 0 ? 1_000_000d : 100d, 0);
            int admitted = 0;
            for (int j = 0; j < attempts[i]; j++) {
                admitted += region.check(1, policy, 0).allowed() ? 1 : 0;
            }
            check(admitted == (int) (100 * shares[i]), "region cannot exceed assigned burst");
            total += admitted;
        }
        check(total == 100, "aggregate regional bursts bounded");
    }

    private static void staticPlanAndRestart() {
        var plan = StaticQuotaPlan.weighted(Map.of(
                "asia-south1-node-1", 5L, "asia-south2-node-1", 3L, "asia-south1-node-2", 2L));
        BigDecimal sum = plan.shares().values().stream().map(BigDecimal::new)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        check(sum.compareTo(BigDecimal.ONE) <= 0, "floating point shares conserve capacity");
        var policy = new LimitPolicy("restart", 10, 10, 60);
        for (int restart = 0; restart < 10; restart++) {
            var gate = RatebraidLimiter.builder().withStaticQuotaPlan(plan, "asia-south1-node-1")
                    .withShardCapacity(16).withSketch(2, 32).build();
            // No fresh burst on a restarted process, regardless of observed request volume.
            for (int i = 0; i < 100; i++) {
                check(!gate.check(1, policy, 0).allowed(), "empty start denies an immediate herd");
            }
            check(!gate.check(2, policy, 0).allowed(), "empty start applies to unseen keys");
            check(!gate.check(1, policy, 199_999_999L).allowed(), "no early refill");
            check(gate.check(1, policy, 200_000_000L).allowed(), "one permit refills");
            check(!gate.check(1, policy, 200_000_000L).allowed(), "no excess refill");
        }
        var lazy = RatebraidLimiter.builder().withStaticQuotaPlan(plan, "asia-south1-node-1")
                .withShardCapacity(128).withSketch(4, 4096).build();
        check(!lazy.check(1, policy, 0).allowed(), "cold epoch starts empty");
        var secondPolicy = new LimitPolicy("lazy-policy", 10, 10, 60);
        check(!lazy.check(30, secondPolicy, 199_999_999L).allowed(), "lazy policy cannot pre-refill");
        check(lazy.check(31, secondPolicy, SECOND).allowed(), "lazy stripe receives elapsed static refill");
        var newPolicy = new LimitPolicy("third-policy", 10, 10, 60);
        int permits = 0;
        for (int i = 0; i < 10; i++) {
            permits += lazy.check(77, newPolicy, SECOND).allowed() ? 1 : 0;
        }
        check(permits == 5, "late first touch may receive only earned static burst");
        try {
            plan.shareFor("unknown");
            throw new AssertionError("unknown plan member");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            StaticQuotaPlan.weighted(Map.of("bad", -1L));
            throw new AssertionError("invalid plan");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static void leaseGapAndPolicyConflict() {
        var gate = RatebraidLimiter.builder().withLeasedQuotaShare(1).withShardCapacity(4)
                .withSketch(2, 64).build();
        var policy = new LimitPolicy("lease-gap", 1, 1, 60);
        gate.installQuotaLease(1, 1, Duration.ofSeconds(1), 0);
        check(gate.check(1, policy, 0).allowed(), "initial grant");
        gate.installQuotaLease(1, 2, Duration.ofSeconds(5), 10 * SECOND);
        check(!gate.check(1, policy, 10 * SECOND).allowed(), "grant gap cannot retroactively refill");
        check(gate.check(1, policy, 11 * SECOND).allowed(), "grant refills with continuous ownership");
        check(!gate.check(1, policy, 15 * SECOND).allowed(), "expiry denies");
        check(!gate.check(1, policy, 11 * SECOND).allowed(), "old sample cannot revive expired grant");
        try {
            gate.check(1, new LimitPolicy("lease-gap", 100, 100, 60), 15 * SECOND);
            throw new AssertionError("policy ID must not be reused with different limits");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static void randomizedEnvelope() {
        var limiter = limiter(8, 32);
        var policy = new LimitPolicy("random", 5, 7, 60);
        Random random = new Random(114358L);
        double[] tokens = new double[256];
        long[] last = new long[256];
        java.util.Arrays.fill(tokens, 7d);
        long now = 0;
        for (int i = 0; i < 100_000; i++) {
            now += random.nextInt(3_000_000);
            int key = random.nextInt(256);
            tokens[key] = Math.min(7d, tokens[key] + (now - last[key]) / (double) SECOND * 5);
            last[key] = now;
            if (limiter.check(key, policy, now).allowed()) {
                check(tokens[key] >= 1d - 1e-8, "exceeded reference token envelope");
                tokens[key]--;
            }
        }
    }

    private static void monotonicClock() {
        var limiter = limiter(8, 16);
        var policy = new LimitPolicy("clock", 1, 1, 60);
        long now = Long.MAX_VALUE - SECOND / 2;
        check(limiter.check(1, policy, now).allowed(), "initial near wrap");
        check(!limiter.check(1, policy, now - SECOND).allowed(), "out of order time");
        check(limiter.check(1, policy, now + SECOND).allowed(), "nanoTime wrap");
    }

    private static void telemetryIsolation() {
        var limiter = RatebraidLimiter.builder().withShardCapacity(4).withSketch(2, 16)
                .withMetrics(new RatebraidMetrics() {
                    public void recordAllowed() {
                        throw new IllegalStateException("observer");
                    }

                    public void recordBlocked() {
                        throw new IllegalStateException("observer");
                    }
                }).build();
        var policy = new LimitPolicy("metrics", 1, 1, 60);
        check(limiter.check(1, policy, 0).allowed(), "observer cannot fail committed permit");
        check(!limiter.check(1, policy, 0).allowed(), "observer cannot fail denial");
    }

    private static void keyCanonicalization() {
        String secret = "test secret";
        check(KeyBuilder.of().attribute("a", "1").attribute("b", "2").buildHash(secret)
                == KeyBuilder.of().attribute("b", "2").attribute("a", "1").buildHash(secret),
                "canonical ordering");
        check(KeyBuilder.of().attribute("a", "1\nb=2").buildHash(secret)
                != KeyBuilder.of().attribute("a", "1").attribute("b", "2").buildHash(secret),
                "delimiter ambiguity");
        check(KeyBuilder.of().policy("abc").attribute("policy", "x").buildHash(secret)
                != KeyBuilder.of().policy("x").buildHash(secret), "namespace isolation");
        check(KeyBuilder.of().ip("2001:db8::1").buildHash(secret)
                == KeyBuilder.of().ip("2001:0db8:0:0:0:0:0:1").buildHash(secret), "IPv6 normalization");
    }

    private static void check(boolean value, String description) {
        if (!value) {
            throw new AssertionError(description);
        }
    }
}

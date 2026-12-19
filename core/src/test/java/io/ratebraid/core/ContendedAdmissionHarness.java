package io.ratebraid.core;

import io.ratebraid.core.adaptive.StaticQuotaPlan;
import io.ratebraid.core.policy.LimitPolicy;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Dependency-free checks for pinned ledger identity, transactions, and admission lanes. */
public final class ContendedAdmissionHarness {

    private static final long SECOND = 1_000_000_000L;

    private ContendedAdmissionHarness() {
    }

    public static void main(String[] args) throws Exception {
        pinnedAndGenericShareDebt();
        spinTuningIsOptional();
        latePinCannotResetDebt();
        pinnedClockAndLease();
        alternativeAtomicity();
        laneIsolation();
        for (int spins : new int[] {0, 32, 64, 256, 1024}) {
            concurrentMixedAdmissions(spins);
        }
        concurrentLanes();
        partitionedWorkerEntitlements();
        System.out.println("PASS: pinned, alternative, lease, mixed concurrency and reserve invariants");
    }

    private static RatebraidLimiter limiter() {
        return RatebraidLimiter.builder().withShardCapacity(64).withSketch(4, 256).build();
    }

    private static void pinnedAndGenericShareDebt() {
        var gate = limiter();
        var p = new LimitPolicy("pin", 1, 2, 60);
        var bound = gate.bindPinned(p, 42);
        require(bound.isPinned(42), "canonical key must be pinned");
        require(!bound.isPinned(41), "only the selected key is pinned");
        require(bound.checkNanos(42, 0) == 0, "bound first permit");
        require(gate.checkNanos(42, p, 0) == 0, "generic second permit");
        require(gate.bind(p).checkNanos(42, 0) > 0, "generic and bound must share the same debt");
        require(gate.bindPinned(p, 41).checkNanos(42, 0) > 0, "second hint cannot replace the pinned key");
        require(gate.checkNanos(41, p, 0) == 0, "different key still supported");
        require(gate.bindPinned(p, 42).checkNanos(42, SECOND) == 0, "pinned refill");
        require(gate.sketchEstimate(42) >= 1, "pinned diagnostics");
    }

    private static void spinTuningIsOptional() {
        var gate = RatebraidLimiter.builder().withPinnedWaitSpins(64).build();
        var p = gate.bindPinned(new LimitPolicy("spin", 1, 1, 60), 42);
        require(p.checkNanos(42, 0) == 0, "spin configuration admits");
        require(p.checkNanos(42, 0) > 0, "spin cannot mint permits");
        expectInvalid(() -> RatebraidLimiter.builder().withPinnedWaitSpins(-1));
        expectInvalid(() -> RatebraidLimiter.builder().withPinnedWaitSpins(1025));
        expectInvalid(() -> RatebraidLimiter.builder().withCompositeWaitSpins(-1));
        expectInvalid(() -> RatebraidLimiter.builder().withCompositeWaitSpins(1025));
    }

    private static void latePinCannotResetDebt() {
        var gate = limiter();
        var p = new LimitPolicy("late", 1, 1, 60);
        require(gate.checkNanos(42, p, 0) == 0, "initial generic permit");
        var bound = gate.bindPinned(p, 42);
        require(!bound.isPinned(42), "active sketch must not be silently migrated");
        require(bound.checkNanos(42, 0) > 0, "late hint cannot reset debt");
    }

    private static void pinnedClockAndLease() {
        var gate = RatebraidLimiter.builder().withEmptyStart(true).withLeasedQuotaShare(0.5).build();
        var p = new LimitPolicy("lease-pin", 4, 4, 60);
        var bound = gate.bindPinned(p, 1);
        long start = Long.MAX_VALUE - SECOND;
        require(bound.checkNanos(1, start) == Long.MAX_VALUE, "no lease");
        gate.installQuotaLease(0.5, 1, Duration.ofSeconds(2), start);
        require(bound.checkNanos(1, start) > 0, "empty start");
        require(bound.checkNanos(1, start + SECOND / 2) == 0, "earned permit");
        require(bound.checkNanos(1, start) > 0, "stale clock cannot refill");
        require(bound.checkNanos(1, start + SECOND) == 0, "wrap");
        require(bound.checkNanos(1, start + 2 * SECOND) == Long.MAX_VALUE, "expired");
        gate.installQuotaLease(0.5, 2, Duration.ofSeconds(2), start + 3 * SECOND);
        require(bound.checkNanos(1, start + 3 * SECOND) > 0, "gap cannot mint refill");
        require(bound.checkNanos(1, start + 7 * SECOND / 2) == 0, "renewed grant refill");
    }

    private static void alternativeAtomicity() {
        var gate = limiter();
        var p = gate.bindPinned(new LimitPolicy("preferred", 1, 1, 60), 1);
        var e = gate.bindPinned(new LimitPolicy("excess", 1, 1, 60), 1);
        var common = gate.bindPinned(new LimitPolicy("common", 1, 1, 60), 1);
        var batch = gate.newBatch();
        batch.add(common, 1);
        batch.addAlternative(p, 1, e, 1);
        require(batch.checkNanos(0) == 0, "prefer primary");
        require(batch.lastChoice() == RatebraidLimiter.AdmissionChoice.PREFERRED, "primary branch diagnostics");
        require(p.checkNanos(1, 0) > 0, "preferred was charged");
        batch.add(common, 1);
        batch.addAlternative(p, 1, e, 1);
        require(batch.checkNanos(0) > 0, "common denial even when excess has capacity");
        require(batch.lastChoice() == RatebraidLimiter.AdmissionChoice.NONE, "no branch on denial");
        require(e.checkNanos(1, 0) == 0, "failed composition cannot charge excess");

        var p2 = gate.bindPinned(new LimitPolicy("preferred2", 1, 1, 60), 1);
        var e2 = gate.bindPinned(new LimitPolicy("excess2", 1, 1, 60), 1);
        require(p2.checkNanos(1, 0) == 0, "exhaust preferred");
        batch.addAlternative(p2, 1, e2, 1);
        require(batch.checkNanos(0) == 0, "fall back to excess");
        require(batch.lastChoice() == RatebraidLimiter.AdmissionChoice.OVERFLOW, "excess branch diagnostics");
        require(e2.checkNanos(1, 0) > 0, "excess charged exactly once");
        batch.addAlternative(p2, 1, e2, 1);
        require(batch.checkNanos(0) > 0, "both exhausted");
        batch.add(p2, 1);
        batch.addAlternative(p2, 1, e2, 1);
        expectInvalid(() -> batch.checkNanos(SECOND));
        require(p2.checkNanos(1, SECOND) == 0, "invalid conflict did not debit");
        require(e2.checkNanos(1, SECOND) == 0, "invalid conflict did not debit excess");
    }

    private static AdmissionLanes.Lane lane(String id, double rate, double burst) {
        return new AdmissionLanes.Lane(new LimitPolicy(id, rate, burst, 60), 1L);
    }

    private static AdmissionLanes lanes(RatebraidLimiter gate) {
        return new AdmissionLanes(gate, lane("root", 12, 12), lane("protected", 4, 4),
                lane("open", 4, 4), lane("excess", 4, 4));
    }

    private static void laneIsolation() {
        var gate = limiter();
        var lanes = lanes(gate);
        var batch = gate.newBatch();
        var other = gate.bind(new LimitPolicy("common-source", 1, 1, 60));
        require(other.checkNanos(7, 0) == 0, "exhaust one source");
        batch.add(other, 7);
        lanes.add(batch, false);
        require(batch.checkNanos(0) > 0, "other mandatory budget denies lane transaction");
        int open = 0;
        for (int i = 0; i < 50; i++) {
            lanes.add(batch, false);
            open += batch.checkNanos(0) == 0 ? 1 : 0;
        }
        require(open == 8, "open can use only open plus excess");
        int eligible = 0;
        for (int i = 0; i < 50; i++) {
            lanes.add(batch, true);
            eligible += batch.checkNanos(0) == 0 ? 1 : 0;
        }
        require(eligible == 4, "protected reserve remains intact");
        expectInvalid(() -> new AdmissionLanes(gate, lane("bad-root", 5, 5),
                lane("bad-protected", 3, 4), lane("bad-open", 3, 4), null));
        expectInvalid(() -> new AdmissionLanes(gate, lane("bad-root", 10, 5),
                lane("bad-protected", 3, 4), lane("bad-open", 3, 4), null));
        expectInvalid(() -> new AdmissionLanes(gate, lane("duplicate", 10, 10),
                lane("duplicate", 2, 2), lane("bad-open", 2, 2), null));
    }

    private static void concurrentMixedAdmissions(int spins) throws Exception {
        var gate = RatebraidLimiter.builder().withPinnedWaitSpins(64).withCompositeWaitSpins(spins)
                .withShardCapacity(64)
                .withSketch(4, 256).build();
        var policy = new LimitPolicy("mixed", 1, 31, 60);
        var shared = gate.bindPinned(policy, 42);
        var secondary = gate.bind(new LimitPolicy("secondary", 1, 31, 60));
        var compositeAccepted = new AtomicInteger();
        var total = new AtomicInteger();
        parallel(8, index -> {
            var batch = gate.newBatch();
            for (int i = 0; i < 2000; i++) {
                long result;
                if (index % 2 == 0) {
                    // Both generic and bound direct paths must serialize with composition.
                    result = index % 4 == 0 ? gate.checkNanos(42, policy, 0) : shared.checkNanos(42, 0);
                } else {
                    if (index % 4 == 1) {
                        batch.add(secondary, 1);
                        batch.add(shared, 42);
                    } else {
                        batch.add(shared, 42);
                        batch.add(secondary, 1);
                    }
                    batch.add(shared, 42);
                    result = batch.checkNanos(0);
                    if (result == 0) {
                        compositeAccepted.incrementAndGet();
                    }
                }
                if (result == 0) {
                    total.incrementAndGet();
                }
            }
        });
        require(total.get() == 31, "one shared aggregate under all entry paths");
        int remaining = 0;
        while (secondary.checkNanos(1, 0) == 0) {
            remaining++;
        }
        require(compositeAccepted.get() + remaining == 31, "never partially debit a denied composition");
    }

    private static void concurrentLanes() throws Exception {
        var gate = limiter();
        var lanes = lanes(gate);
        var eligible = new AtomicInteger();
        var open = new AtomicInteger();
        parallel(8, index -> {
            var batch = gate.newBatch();
            boolean protectedRequest = index % 2 == 0;
            for (int i = 0; i < 1000; i++) {
                lanes.add(batch, protectedRequest);
                if (batch.checkNanos(0) == 0) {
                    (protectedRequest ? eligible : open).incrementAndGet();
                }
            }
        });
        require(eligible.get() >= 4 && open.get() >= 4, "both own reserves remain available");
        require(eligible.get() + open.get() == 12, "shared excess is never double spent");
    }

    private static void partitionedWorkerEntitlements() throws Exception {
        var regional = StaticQuotaPlan.weighted(Map.of("a", 5L, "b", 3L, "c", 2L));
        var workers = regional.partition("a", Map.of("w0", 1L, "w1", 1L, "w2", 1L, "w3", 1L));
        var sum = workers.shares().values().stream().map(BigDecimal::new)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        require(sum.compareTo(new BigDecimal(regional.shareFor("a"))) <= 0, "worker capacity conserved");
        var irregular = regional.partition("b", Map.of("w0", 1L, "w1", 7L, "w2", 17L));
        BigDecimal irregularSum = irregular.shares().values().stream().map(BigDecimal::new)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        require(irregularSum.compareTo(new BigDecimal(regional.shareFor("b"))) <= 0,
                "conservative nested rounding");
        var total = new AtomicInteger();
        parallel(4, index -> {
            var gate = RatebraidLimiter.builder().withStaticQuotaPlan(workers, "w" + index)
                    .withShardCapacity(64).withSketch(4, 256).build();
            var a = gate.bindPinned(new LimitPolicy("worker-root", 40, 40, 60), 1);
            var b = gate.bindPinned(new LimitPolicy("worker-common", 40, 40, 60), 1);
            var batch = gate.newBatch();
            batch.add(a, 1);
            batch.add(b, 1);
            require(batch.checkNanos(0) > 0, "each worker starts empty");
            int count = 0;
            for (int i = 0; i < 20; i++) {
                batch.add(a, 1);
                batch.add(b, 1);
                count += batch.checkNanos(SECOND) == 0 ? 1 : 0;
            }
            require(count == 5, "fixed worker share");
            total.addAndGet(count);
        });
        require(total.get() == 20, "four independent workers cannot exceed parent rate or burst");
    }

    private static void parallel(int threads, java.util.function.IntConsumer operation) throws Exception {
        var pool = Executors.newFixedThreadPool(threads);
        try {
            var start = new CountDownLatch(1);
            var futures = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < threads; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    operation.accept(index);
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
    }

    private static void expectInvalid(Runnable operation) {
        try {
            operation.run();
            throw new AssertionError("expected invalid configuration");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static void require(boolean value, String message) {
        if (!value) {
            throw new AssertionError(message);
        }
    }
}

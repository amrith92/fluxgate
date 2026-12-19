package io.ratebraid.core;

import io.ratebraid.core.policy.LimitPolicy;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ConservationRefinementTest {
    private static final long ONE = FixedPointQuota.ONE;
    private static final long MAX = FixedPointQuota.MAX;
    private static final BigInteger Q = BigInteger.valueOf(ONE);
    private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);

    @Test
    void exactArithmeticAgainstBigInteger() {
        Random random = new Random(37L);
        for (int i = 0; i < 50_000; i++) {
            long a = random.nextLong(MAX + 1);
            long d = 1 + random.nextLong(MAX);
            long b = random.nextLong(d + 1);
            assertEquals(bi(a).multiply(bi(b)).divide(bi(d)).longValueExact(),
                    FixedPointQuota.proportional(a, b, d));
            long elapsed = random.nextLong(Long.MAX_VALUE);
            long rate = random.nextLong(MAX + 1);
            long rem = random.nextLong(ONE);
            long cap = random.nextLong(MAX + 1);
            BigInteger numerator = bi(elapsed).multiply(bi(rate)).add(bi(rem));
            assertEquals(numerator.divide(Q).min(bi(cap)).longValueExact(),
                    FixedPointQuota.earned(elapsed, rate, rem, cap));
            assertEquals(numerator.mod(Q).longValueExact(),
                    FixedPointQuota.remainder(elapsed, rate, rem));
            long missing = 1 + random.nextLong(MAX);
            long positiveRate = 1 + random.nextLong(MAX);
            assertEquals(bi(missing).multiply(Q).add(bi(positiveRate - 1)).divide(bi(positiveRate))
                            .min(LONG_MAX).longValueExact(),
                    FixedPointQuota.retry(missing, positiveRate));
        }
    }

    @Test
    void idleFractionDoesNotLeakIntoNextInterval() {
        var policy = new LimitPolicy("fractional", 0.999999999, 1, 60);
        var gate = RatebraidLimiter.builder().withConservationLedger().build();
        var budget = gate.bindPinned(policy, 1);
        assertEquals(0, budget.checkNanos(1, 0));
        long idle = 2 * ONE + 1;
        assertEquals(0, budget.checkNanos(1, idle));
        // At exact binary rate (rounded down to integer nano-permits/s),
        // ONE+1 ns earns strictly less than one permit.
        assertTrue(budget.checkNanos(1, idle + ONE + 1) > 0);
        assertEquals(0, budget.checkNanos(1, idle + ONE + 3));
    }

    @Test
    void mirroredDebtShadowsActualAdmissionsAcrossCollisionsAndRebases() {
        Random random = new Random(55);
        for (double rate : new double[]{0.999999999, 37.123456789, 1_000_000_000d}) {
            var p = new LimitPolicy("keyed", rate, 3, 60);
            var grant = FixedPointQuota.grant(p, 1, -1);
            var gate = RatebraidLimiter.builder().withConservationLedger()
                    .withShardCapacity(4).withSketch(2, 8).build();
            var direct = gate.bind(p);
            var exact = new HashMap<Long, Shadow>();
            long now = 0;
            long accepted = 0;
            for (int i = 0; i < 60_000; i++) {
                now += i % 1000 == 0 ? 1_000_000_003L : random.nextInt(2_000_000);
                long key = random.nextInt(10) < 7 ? 1 : random.nextInt(300);
                var shadow = exact.computeIfAbsent(key, k -> new Shadow(grant, true));
                shadow.advance(now);
                if (direct.checkNanos(key, now) == 0) {
                    shadow.spend();
                    accepted++;
                }
            }
            assertTrue(accepted > 0);
        }
    }

    @Test
    void partitionElisionMatchesPhysicalParentAndFencesItsIdentity() {
        var root = lane("parent", 100, 20);
        var a = lane("protected", 60, 12);
        var b = lane("open", 20, 4);
        var e = lane("excess", 20, 4);
        var physical = RatebraidLimiter.builder().withConservationLedger().withEmptyStart(true).build();
        var elided = RatebraidLimiter.builder().withConservationLedger().withEmptyStart(true).build();
        var normal = new AdmissionLanes(physical, root, a, b, e);
        var virtual = AdmissionLanes.partitioned(elided, root, a, b, e);
        var p = physical.newBatch();
        var v = elided.newBatch();
        var random = new Random(19);
        long now = 0;
        for (int i = 0; i < 60_000; i++) {
            now += random.nextInt(20_000_000);
            boolean eligible = random.nextBoolean();
            normal.add(p, eligible);
            virtual.add(v, eligible);
            assertEquals(p.checkNanos(now) == 0, v.checkNanos(now) == 0, "parent domination");
            assertEquals(p.lastChoice(), v.lastChoice());
        }
        long last = now;
        assertThrows(IllegalArgumentException.class, () -> elided.bind(root.policy()));
        assertThrows(IllegalArgumentException.class, () -> elided.checkNanos(1, root.policy(), last));
        assertThrows(IllegalArgumentException.class, () -> elided.registerPolicy(root.policy()));
        assertThrows(IllegalArgumentException.class, () -> elided.checkNanos(2, a.policy(), last));
        assertThrows(IllegalArgumentException.class, () -> elided.bindPinned(a.policy(), 2));
        var child = elided.bind(a.policy());
        assertThrows(IllegalArgumentException.class, () -> v.add(child, 2));
        var overflow = elided.bind(e.policy());
        assertThrows(IllegalArgumentException.class, () -> v.addAlternative(child, 1, overflow, 2));
        // A leaked preferred target would conflict with a mandatory target.
        v.add(child, 1);
        assertDoesNotThrow(() -> v.checkNanos(last));
        var existingChild = RatebraidLimiter.builder().withConservationLedger().build();
        existingChild.bind(a.policy());
        assertThrows(IllegalArgumentException.class, () -> AdmissionLanes.partitioned(existingChild, root, a, b, e));
        assertDoesNotThrow(() -> existingChild.bind(root.policy()));
        assertThrows(IllegalStateException.class, () -> AdmissionLanes.partitioned(
                RatebraidLimiter.builder().withConservationEscrow(4).build(), root, a, b, e));
        assertThrows(IllegalStateException.class, () -> AdmissionLanes.partitioned(
                RatebraidLimiter.builder().build(), root, a, b, e));
        assertThrows(IllegalStateException.class, () -> AdmissionLanes.partitioned(
                RatebraidLimiter.builder().withConservationLedger().withLeasedQuotaShare(1).build(), root, a, b, e));
        var prebound = RatebraidLimiter.builder().withConservationLedger().build();
        prebound.bindPinned(root.policy(), 1);
        assertThrows(IllegalArgumentException.class, () -> AdmissionLanes.partitioned(prebound, root, a, b, e));
        assertThrows(IllegalArgumentException.class, () -> AdmissionLanes.partitioned(
                RatebraidLimiter.builder().withConservationLedger().build(), root, lane("oversized", 101, 20), b, e));
    }

    @Test
    void mixedAtomicityAndLeasedGenerationDiscard() {
        var clock = new AtomicLong();
        var gate = RatebraidLimiter.builder().withConservationEscrow(4).withEscrowClock(clock::get)
                .withLeasedQuotaShare(1d).build();
        var aggregate = gate.bindPinned(new LimitPolicy("aggregate", 100, 40, 60), 1);
        var keyed = gate.bind(new LimitPolicy("keyed", 2, 1, 60));
        var batch = gate.newBatch(0);
        assertTrue(aggregate.isEscrowed(1));
        gate.installQuotaLease(1, 1, Duration.ofSeconds(10), 0);
        assertTrue(aggregate.checkNanos(1, 0) > 0); // Observe the lease before a mandatory denial.
        batch.add(aggregate, 1);
        batch.add(keyed, 7);
        assertTrue(batch.checkNanos(0) > 0);
        clock.set(ONE);
        batch.add(aggregate, 1);
        batch.add(keyed, 7);
        assertEquals(0, batch.checkNanos(0));
        // Renew at same time; even a new generation must not issue a burst.
        gate.installQuotaLease(1, 2, Duration.ofSeconds(10), ONE);
        assertTrue(aggregate.checkNanos(1, 0) > 0);
        assertTrue(keyed.checkNanos(7, 0) > 0);
        clock.set(2 * ONE);
        batch.add(aggregate, 1);
        batch.add(keyed, 7);
        batch.add(keyed, 7); // Duplicate target is idempotent.
        assertEquals(0, batch.checkNanos(0));
    }

    @Test
    void concurrentConservationEscrowNeverExceedsSharedEnvelope() throws Exception {
        var clock = new AtomicLong();
        var gate = RatebraidLimiter.builder().withConservationEscrow(4).withEscrowClock(clock::get).build();
        var root = gate.bindPinned(new LimitPolicy("root", 128, 32, 60), 1);
        var child = gate.bindPinned(new LimitPolicy("child", 128, 32, 60), 1);
        var executor = Executors.newFixedThreadPool(4);
        long spent = 0;
        try {
            for (int phase = 0; phase < 100; phase++) {
                clock.addAndGet(250_000_000L);
                var calls = new java.util.ArrayList<java.util.concurrent.Callable<Integer>>();
                for (int worker = 0; worker < 4; worker++) {
                    int w = worker;
                    calls.add(() -> {
                        var batch = gate.newBatch(w);
                        int accepted = 0;
                        for (int j = 0; j < (w == 0 ? 40 : 10); j++) {
                            batch.add(root, 1);
                            batch.add(child, 1);
                            if (batch.checkNanos(0) == 0) {
                                accepted++;
                            }
                        }
                        return accepted;
                    });
                }
                int interval = 0;
                for (var f : executor.invokeAll(calls)) {
                    interval += f.get();
                }
                assertTrue(interval <= 32);
                spent += interval;
            }
        } finally {
            executor.shutdownNow();
        }
        assertTrue(spent > 0);
        assertTrue(gate.escrowStats().rebalances() > 0);
    }

    @Test
    void saturatedPinnedGrantRetainsItsWholeBurst() {
        var gate = RatebraidLimiter.builder().withConservationLedger().build();
        var budget = gate.bindPinned(new LimitPolicy("fraction", 1.5, 3, 60), 1);
        assertEquals(0, budget.checkNanos(1, 0));
        long idle = 3 * ONE + 1; // virtual clock has a sub-nano-permit residue
        for (int i = 0; i < 3; i++) {
            assertEquals(0, budget.checkNanos(1, idle));
        }
        assertTrue(budget.checkNanos(1, idle) > 0);
        assertTrue(budget.checkNanos(1, idle + 666_666_666L) > 0);
        assertEquals(0, budget.checkNanos(1, idle + 666_666_667L));
    }

    @Test
    void leaseShrinkStartsEmptyWithoutChargingTheNewGrantForOldDebt() {
        for (boolean pinned : new boolean[]{true, false}) {
            var gate = RatebraidLimiter.builder().withConservationLedger().withLeasedQuotaShare(1).build();
            var policy = new LimitPolicy("leased", 100, 100, 60);
            var budget = pinned ? gate.bindPinned(policy, 1) : gate.bind(policy);
            gate.installQuotaLease(1, 1, Duration.ofSeconds(30), 0);
            assertTrue(budget.checkNanos(1, 0) > 0);
            for (int i = 0; i < 100; i++) {
                assertEquals(0, budget.checkNanos(1, ONE));
            }
            gate.installQuotaLease(0.125, 2, Duration.ofSeconds(30), ONE);
            assertTrue(budget.checkNanos(1, ONE) > 0);
            assertTrue(budget.checkNanos(1, ONE + 79_999_999) > 0);
            assertEquals(0, budget.checkNanos(1, ONE + 80_000_000));
            assertTrue(budget.checkNanos(1, ONE + 80_000_000) > 0);
        }
    }

    @Test
    void fullOwnerExchangePreservesBalanceAndCannotRunOnARejectedComposition() {
        var clock = new AtomicLong();
        var pool = new LocalPermitEscrow(4, 0, true, true,
                List.of(new LocalPermitEscrow.Budget("a", 40, 40),
                        new LocalPermitEscrow.Budget("blocked", 0, 40)), clock::get);
        var a = pool.compose("a");
        var both = pool.compose("a", "blocked");
        clock.set(ONE);
        for (int i = 0; i < 40; i++) {
            assertTrue(pool.worker(0).tryAcquire(a));
        }
        clock.addAndGet(25_000_000);
        assertTrue(pool.worker(0).tryAcquire(a));
        assertEquals(1, pool.stats().rebalances());
        clock.addAndGet(ONE);
        for (int i = 0; i < 4; i++) {
            assertTrue(pool.worker(1).tryAcquire(a));
        }
        clock.addAndGet(ONE);
        assertTrue(pool.worker(1).tryAcquire(a));
        var before = pool.stats();
        assertTrue(!pool.worker(1).tryAcquire(both));
        assertEquals(before.rebalances(), pool.stats().rebalances());
        assertEquals(before.transferredNanoPermits(), pool.stats().transferredNanoPermits());
        assertTrue(pool.worker(1).tryAcquire(a));
        assertEquals(before.rebalances() + 1, pool.stats().rebalances());
        assertEquals(before.transferredNanoPermits() + 36 * ONE, pool.stats().transferredNanoPermits());
        for (int i = 0; i < 38; i++) {
            assertTrue(pool.worker(1).tryAcquire(a));
        }
        for (int i = 0; i < 4; i++) {
            assertTrue(!pool.worker(i).tryAcquire(a));
        }
    }

    private static BigInteger bi(long x) {
        return BigInteger.valueOf(x);
    }

    private static AdmissionLanes.Lane lane(String id, double rate, double burst) {
        return new AdmissionLanes.Lane(new LimitPolicy(id, rate, burst, 60), 1L);
    }

    /** Rational reference in units of one nano-permit times ONE. No implementation
     *  division, hot cache, clock rebasing, or binary floating point. */
    private static final class Shadow {
        private final BigInteger cap, rate;
        private BigInteger credit;
        private long last;
        Shadow(FixedPointQuota.Grant grant, boolean full) {
            cap = bi(grant.cap()).multiply(Q);
            rate = bi(grant.rate());
            credit = full ? cap : BigInteger.ZERO;
        }
        void advance(long time) {
            credit = credit.add(bi(time - last).multiply(rate)).min(cap);
            last = time;
        }
        void spend() {
            credit = credit.subtract(Q.multiply(Q));
            assertTrue(credit.signum() >= 0, "unsafe admission against exact rational shadow");
        }
    }
}

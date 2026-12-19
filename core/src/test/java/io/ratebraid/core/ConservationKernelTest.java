package io.ratebraid.core;

import io.ratebraid.core.policy.LimitPolicy;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.time.Duration;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ConservationKernelTest {
    private static final long SECOND = 1_000_000_000L;
    private static final BigInteger PERMIT = BigInteger.valueOf(SECOND).pow(2);

    @Test
    void idleKeyRetainsItsEntireBurstAndNoEarlierCredit() {
        var gate = smallGate().build();
        var budget = gate.bind(new LimitPolicy("burst", 0.125, 3, 60));
        assertEquals(0, budget.checkNanos(1, 0));
        long idle = 24 * SECOND + 7; // Clock residue is 7/8 of a nano-permit.
        for (int i = 0; i < 3; i++) {
            assertEquals(0, budget.checkNanos(1, idle));
        }
        assertEquals(8 * SECOND, budget.checkNanos(1, idle));
        assertEquals(1, budget.checkNanos(1, idle + 8 * SECOND - 1));
        assertEquals(0, budget.checkNanos(1, idle + 8 * SECOND));
    }

    @Test
    void fractionalDebtSurvivesHotPromotionCollisionAndEviction() {
        // One hot slot and one sketch cell force both keys to collide.
        var gate = smallGate().build();
        var budget = gate.bind(new LimitPolicy("evict", 0.125, 1, 60));
        for (int i = 0; i < 16; i++) {
            assertEquals(i == 0 ? 0 : 8 * SECOND, budget.checkNanos(1, 0));
        }
        assertTrue(gate.isHot(1));
        long idle = 8 * SECOND + 7;
        assertEquals(0, budget.checkNanos(1, idle));
        for (int i = 0; i < 16; i++) {
            assertEquals(8 * SECOND, budget.checkNanos(2, idle));
        }
        assertTrue(gate.isHot(2));
        assertFalse(gate.isHot(1));
        assertEquals(1, budget.checkNanos(1, idle + 8 * SECOND - 1));
        assertEquals(0, budget.checkNanos(1, idle + 8 * SECOND));
    }

    @Test
    void virtualRebaseKeepsTheFractionOfAnOutstandingHotDebit() {
        var gate = smallGate().build();
        var budget = gate.bind(new LimitPolicy("rebase", 0.125, 1, 60));
        for (int i = 0; i < 8; i++) {
            budget.checkNanos(1, 0);
        }
        long rebase = 8 * FixedPointQuota.MAX;
        assertEquals(0, budget.checkNanos(1, rebase - 1));
        assertTrue(gate.isHot(1));
        assertEquals(8 * SECOND - 1, budget.checkNanos(1, rebase));
        assertEquals(1, budget.checkNanos(1, rebase + 8 * SECOND - 2));
        assertEquals(0, budget.checkNanos(1, rebase + 8 * SECOND - 1));
    }

    @Test
    void equalWholeTimestampsMirrorTheLargerResidue() {
        var gate = smallGate().withShardCapacity(2).build();
        var budget = gate.bind(new LimitPolicy("tie", 0.125, 1, 60));
        for (long key = 1; key <= 2; key++) {
            for (int i = 0; i < 16; i++) {
                budget.checkNanos(key, 0);
            }
        }
        assertTrue(gate.isHot(1));
        assertTrue(gate.isHot(2));
        long idle = 8 * SECOND;
        assertEquals(0, budget.checkNanos(1, idle + 1));
        assertEquals(0, budget.checkNanos(2, idle + 7));
        // A cold third key sees the greater of the two mirrored debts.
        assertEquals(8 * SECOND, budget.checkNanos(3, idle + 7));
        assertEquals(8 * SECOND - 6, budget.checkNanos(1, idle + 7));
    }

    @Test
    void lazyEmptyStartInheritsFractionalProgressFromCommonEpoch() {
        var gate = smallGate().withEmptyStart(true).build();
        var early = gate.bindPinned(new LimitPolicy("early", 0.125, 1, 60), 1);
        var late = gate.bind(new LimitPolicy("late", 0.125, 1, 60));
        assertEquals(8 * SECOND, early.checkNanos(1, 0));
        assertEquals(8 * SECOND - 1, late.checkNanos(2, 1));
        assertEquals(1, late.checkNanos(2, 8 * SECOND - 1));
        assertEquals(0, late.checkNanos(2, 8 * SECOND));
        assertEquals(0, early.checkNanos(1, 8 * SECOND));
    }

    @Test
    void leasedIntegerCeilingAllowsFractionalShrinkAndResetsAcrossExpiry() {
        var gate = smallGate().withLeasedQuotaShare(1).build();
        var budget = gate.bind(new LimitPolicy("leased", 1, 8, 60));
        assertEquals(Long.MAX_VALUE, budget.checkNanos(1, 0));
        gate.installQuotaLease(1, 1, Duration.ofSeconds(10), 0);
        assertEquals(SECOND, budget.checkNanos(1, 0));
        for (int i = 0; i < 8; i++) {
            assertEquals(0, budget.checkNanos(1, 8 * SECOND));
        }
        long start = 8 * SECOND + 1;
        gate.installQuotaLease(0.125, 2, Duration.ofSeconds(18), start);
        assertEquals(8 * SECOND, budget.checkNanos(1, start));
        assertEquals(0, budget.checkNanos(1, start + 8 * SECOND + 7));
        assertEquals(1, budget.checkNanos(1, start + 16 * SECOND + 6));
        assertEquals(0, budget.checkNanos(1, start + 16 * SECOND + 7));
        long expiry = start + 18 * SECOND;
        assertEquals(Long.MAX_VALUE, budget.checkNanos(1, expiry));
        gate.installQuotaLease(1, 3, Duration.ofSeconds(10), expiry);
        assertEquals(SECOND, budget.checkNanos(1, expiry));
        assertEquals(0, budget.checkNanos(1, expiry + SECOND));
    }

    @Test
    void exactDecisionsAndRetryTimesThroughVirtualRebasesAndNanoTimeWrap() {
        var random = new Random(313);
        for (double rate : new double[]{1e-9, 0.125, 1.5, 37.123456789, 999_999_999.5, 1e9}) {
            var policy = new LimitPolicy("shadow", rate, 3, 60);
            var perNano = BigInteger.valueOf(FixedPointQuota.grant(policy, 1, -1).rate());
            for (boolean pinned : new boolean[]{false, true}) {
                var gate = smallGate().build();
                var budget = pinned ? gate.bindPinned(policy, 1) : gate.bind(policy);
                BigInteger cap = PERMIT.multiply(BigInteger.valueOf(3));
                BigInteger credit = cap;
                long now = Long.MAX_VALUE - 100;
                long retry = 0;
                for (int i = 0; i < 5_000; i++) {
                    long step = switch (i % 32) {
                        case 0 -> Long.MAX_VALUE;
                        case 1, 2, 3, 4 -> 0;
                        case 5 -> Math.max(0, retry - 1);
                        case 6 -> 1;
                        default -> random.nextInt(1_000_000);
                    };
                    now += step;
                    credit = credit.add(perNano.multiply(BigInteger.valueOf(step))).min(cap);
                    if (credit.compareTo(PERMIT) >= 0) {
                        credit = credit.subtract(PERMIT);
                        retry = 0;
                    } else {
                        retry = PERMIT.subtract(credit).add(perNano).subtract(BigInteger.ONE)
                                .divide(perNano).longValueExact();
                    }
                    assertEquals(retry, budget.checkNanos(1, now));
                }
            }
        }
    }

    @Test
    void quantizationFailsClosedAndHandlesMaximumConfiguredRateAndBurst() {
        var gate = smallGate().withEmptyStart(true).build();
        var tiny = gate.bind(new LimitPolicy("tiny", Math.nextDown(1e-9), 1, 60));
        assertEquals(Long.MAX_VALUE, tiny.checkNanos(1, 0));
        assertEquals(Long.MAX_VALUE, tiny.checkNanos(1, Long.MAX_VALUE));
        var maximum = gate.bind(new LimitPolicy("max", 1e9, 1e9, 60));
        assertEquals(1, maximum.checkNanos(1, 0));
        assertEquals(0, maximum.checkNanos(1, 1));
        assertEquals(1, maximum.checkNanos(1, 1));
        assertEquals(0, maximum.checkNanos(1, Long.MAX_VALUE));
    }

    private static RatebraidLimiter.Builder smallGate() {
        return RatebraidLimiter.builder().withConservationLedger().withShardCapacity(1).withSketch(1, 1);
    }
}

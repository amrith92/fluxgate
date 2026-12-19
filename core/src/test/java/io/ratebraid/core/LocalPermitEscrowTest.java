package io.ratebraid.core;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static io.ratebraid.core.LocalPermitEscrow.ONE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalPermitEscrowTest {
    @Test
    void siblingCreditMovesOnlyOnCommittedGlobalCompositions() {
        for (boolean enabled : new boolean[]{false, true}) {
            var clock = new AtomicLong();
            var pool = new LocalPermitEscrow(2, 16, true, false, enabled, List.of(
                    new LocalPermitEscrow.Budget("root", 20, 20),
                    new LocalPermitEscrow.Budget("lane", 6, 6),
                    new LocalPermitEscrow.Budget("blocked", 1, 1)), clock::get);
            var local = pool.worker(0);
            clock.set(ONE);
            assertTrue(local.tryAcquire(pool.compose("blocked")));
            for (int i = 0; i < 3; i++) {
                assertTrue(local.tryAcquire(pool.compose("root", "lane")));
            }
            long moved = pool.stats().transferredNanoPermits();
            assertFalse(local.tryAcquire(pool.compose("root", "lane", "blocked")));
            assertEquals(moved, pool.stats().transferredNanoPermits());
            assertEquals(7 * ONE, pool.balances()[0].credit());
            assertEquals(10 * ONE, pool.balances()[3].credit());
            assertTrue(local.tryAcquire(pool.compose("root", "lane", "root")));
            var after = pool.balances();
            assertEquals((enabled ? 10 : 6) * ONE, after[0].credit());
            assertEquals(16 * ONE, after[0].credit() + after[3].credit());
            assertEquals(2 * ONE, after[1].credit() + after[4].credit());
        }
    }

    @Test
    void validation() {
        LocalPermitEscrowHarness.validate();
    }

    @Test
    void reclaimAndAtomicity() {
        LocalPermitEscrowHarness.drainAndReclaim();
        LocalPermitEscrowHarness.failedComposition();
    }

    @Test
    void integerAccounting() {
        LocalPermitEscrowHarness.fractionalBursts();
        LocalPermitEscrowHarness.cachedDenial();
        LocalPermitEscrowHarness.overflowAndClockWrap();
    }

    @Test
    void randomEnvelope() {
        LocalPermitEscrowHarness.randomEnvelope();
    }

    @Test
    void concurrentPhases() throws Exception {
        LocalPermitEscrowHarness.concurrentPhases();
    }
}

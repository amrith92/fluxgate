package io.ratebraid.core;

import io.ratebraid.core.policy.LimitPolicy;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SynchronizationBoundTest {

    @Test
    void stationaryDemandCanRequireGlobalWorkOnEveryOffer() {
        // Splitting a unit burst makes every local cap sub-permit. A full
        // second between requests restores exactly one permit across peers.
        for (int workers : new int[]{2, 4, 8}) {
            var clock = new SynchronizationAudit.Clock();
            var pool = new LocalPermitEscrow(workers, 0, true, true,
                    List.of(new LocalPermitEscrow.Budget("tiny", 1, 1)), clock);
            var plan = pool.compose("tiny");
            var audit = new SynchronizationAudit(workers, 1, false, pool::balances, pool::stats);
            for (int i = 1; i <= 1000; i++) {
                clock.set(i * 1_000_000_000L);
                assertTrue(pool.worker(0).tryAcquire(plan));
                audit.observe(clock, 0, 0, true);
            }
            assertEquals(1000, pool.stats().slowAllowed());
            assertEquals(0, pool.stats().rebalances());
        }
    }

    @Test
    void evenLargeIntegratedBudgetsCanHaveNoSurplusToReclaim() {
        // Exactly one permit is earned globally between successive requests.
        // Every peer keeps a positive rate, so the local credit is always short.
        for (int workers : new int[]{2, 4, 8}) {
            int burst = 8 * workers;
            var clock = new SynchronizationAudit.Clock();
            var gate = RatebraidLimiter.builder().withPolicies(List.of()).withMaxPolicies(1)
                    .withEscrowClock(clock).withConservationEscrow(workers).build();
            var root = gate.bindPinned(new LimitPolicy("root", burst, burst, 60), 1);
            assertTrue(root.isEscrowed(1));
            var batch = gate.newBatch(0);
            var audit = new SynchronizationAudit(workers, 1, true, gate::escrowBalances, gate::escrowStats);
            for (int i = 1; i <= 1000; i++) {
                long now = i * 1_000_000_000L / burst;
                clock.set(now);
                batch.add(root, 1);
                assertEquals(0, batch.checkNanos(now));
                audit.observe(clock, 0, 0, true);
            }
            assertEquals(1000, gate.escrowStats().slowAllowed());
            assertEquals(1, gate.escrowStats().rebalances());
        }
    }
}

package io.ratebraid.core;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static io.ratebraid.core.LocalPermitEscrow.ONE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IncrementalEscrowTest {
    private static LocalPermitEscrow pool(AtomicLong clock) {
        // Fully refill within one epoch so a short prefix suffices.
        return new LocalPermitEscrow(64, 16, true, false, false, false, true,
                List.of(new LocalPermitEscrow.Budget("a", ONE, 2048),
                        new LocalPermitEscrow.Budget("b", 1, 2048)), clock::get);
    }

    @Test
    void abortedLoanAllowsDonorSpendingAndRestoresOnlyTheReservation() {
        var now = new AtomicLong();
        var pool = pool(now);
        now.set(4096);
        var plan = pool.compose("a");
        for (int i = 0; i < 32; i++) {
            assertTrue(pool.worker(63).tryAcquire(plan));
        }
        pool.enterReclaim(63);
        try {
            assertEquals(0, pool.prepareGlobal(0, now.get(), true));
            assertEquals(2, pool.workerVisits());
            // Worker 0 lent 17 of 32. A newer local spend must survive rollback.
            assertTrue(pool.worker(0).tryAcquire(plan));
            assertTrue(pool.prepareGlobal(1, now.get(), true) > 0);
        } finally {
            pool.leaveReclaim();
        }
        var after = pool.balances();
        assertEquals(31 * ONE, after[0].credit());
        assertEquals(32 * ONE, after[0].cap());
        assertEquals(0, after[126].credit());
        assertEquals(2048 * ONE, Arrays.stream(after).filter(x -> x.rate() > ONE)
                .mapToLong(LocalPermitEscrow.Balance::cap).sum());
        assertEquals(0, pool.stats().transferredNanoPermits());
    }

    @Test
    void busyUnselectedWorkerDoesNotBlockReclaimAndSuffixRemainsLazy() throws Exception {
        var now = new AtomicLong();
        var pool = pool(now);
        now.set(4096);
        var plan = pool.compose("a");
        var exec = Executors.newSingleThreadExecutor();
        pool.lockWorker(62);
        try {
            var result = exec.submit(() -> {
                for (int i = 0; i < 33; i++) {
                    assertTrue(pool.worker(63).tryAcquire(plan));
                }
                return pool.workerVisits();
            });
            assertEquals(3L, result.get(5, TimeUnit.SECONDS).longValue());
        } finally {
            pool.unlockWorker(62);
            exec.shutdownNow();
        }
        var after = pool.balances();
        assertEquals(15 * ONE, after[0].credit());
        assertEquals(16 * ONE, after[126].credit());
        for (int i = 1; i < 63; i++) {
            assertEquals(0, after[2 * i].last());
        }
    }

    @Test
    void waitingForSelectedDonorDoesNotBlockAnUnrelatedAdmission() throws Exception {
        var now = new AtomicLong();
        var pool = pool(now);
        now.set(4096);
        var start = new CountDownLatch(1);
        var exec = Executors.newFixedThreadPool(2);
        var plan = pool.compose("a");
        for (int i = 0; i < 32; i++) {
            assertTrue(pool.worker(63).tryAcquire(plan));
        }
        pool.lockWorker(0);
        java.util.concurrent.Future<Long> writer;
        try {
            writer = exec.submit(() -> {
                pool.enterReclaim(63);
                try {
                    start.countDown();
                    return pool.prepareGlobal(0, now.get(), false);
                } finally {
                    pool.leaveReclaim();
                }
            });
            assertTrue(start.await(5, TimeUnit.SECONDS));
            assertTrue(exec.submit(() -> pool.worker(42).tryAcquire(plan)).get(5, TimeUnit.SECONDS));
            assertFalse(writer.isDone());
        } finally {
            pool.unlockWorker(0);
            exec.shutdown();
            assertTrue(exec.awaitTermination(5, TimeUnit.SECONDS));
        }
        assertEquals(0L, writer.get().longValue());
    }
}

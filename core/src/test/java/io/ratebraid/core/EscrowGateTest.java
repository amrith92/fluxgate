package io.ratebraid.core;

import io.ratebraid.core.policy.LimitPolicy;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EscrowGateTest {
    @Test
    void repeatedHandoffsExcludeLocalsAndOtherWriters() throws Exception {
        var gate = new EscrowGate(3);
        for (int i = 0; i < 3; i++) {
            gate.initialize(i);
        }
        var start = new CountDownLatch(1);
        var active = new AtomicInteger();
        var executor = Executors.newFixedThreadPool(8);
        var tasks = new ArrayList<Callable<Void>>();
        for (int i = 0; i < 8; i++) {
            int worker = i % 3;
            boolean writer = i >= 6;
            int mask = writer ? 8 : 1 << worker;
            tasks.add(() -> {
                start.await();
                for (int j = 0; j < 5000; j++) {
                    if (writer) {
                        gate.close();
                    } else {
                        gate.enter(worker);
                    }
                    try {
                        int seen = active.getAndUpdate(bits -> bits | mask);
                        assertEquals(0, writer ? seen : seen & (8 | mask));
                        Thread.onSpinWait();
                        assertEquals(mask, active.getAndUpdate(bits -> bits & ~mask) & mask);
                    } finally {
                        if (writer) {
                            gate.open();
                        } else {
                            gate.leave(worker);
                        }
                    }
                }
                return null;
            });
        }
        try {
            var futures = tasks.stream().map(executor::submit).toList();
            start.countDown();
            for (var result : futures) {
                result.get(15, TimeUnit.SECONDS);
            }
            assertEquals(0, active.get());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void everyGlobalPassOwnsOneMutexEvenAtMaximumPoolSize() {
        for (int workers : new int[]{2, 4, 8, 16, 64}) {
            var clock = new SynchronizationAudit.Clock();
            var pool = new LocalPermitEscrow(workers, 16, true, false, false, true,
                    List.of(new LocalPermitEscrow.Budget("root", 1, 1)), clock);
            clock.inspect(pool::exclusiveCount);
            var plan = pool.compose("root");
            var audit = new SynchronizationAudit(workers, 1, false, true, pool::balances, pool::stats);
            for (int i = 1; i <= 1000; i++) {
                clock.set(i * LocalPermitEscrow.ONE);
                int worker = i % workers;
                assertTrue(pool.worker(worker).tryAcquire(plan));
                audit.observe(clock, worker, 0, true);
            }
            assertEquals(1000, pool.stats().slowAllowed());
        }
    }

    @Test
    void directGrantChangesFencePeerCredit() {
        changes(RatebraidLimiter.builder().withGatedEscrow(4));
        changes(RatebraidLimiter.builder().withIncrementalEscrow(4));
    }

    private void changes(RatebraidLimiter.Builder builder) {
        var clock = new AtomicLong();
        var gate = builder.withLeasedQuotaShare(1)
                .withEscrowClock(clock::get).withEmptyStart(true).build();
        var root = gate.bindPinned(new LimitPolicy("root", 64, 64, 60), 1);
        assertTrue(root.isEscrowed(1));
        gate.installQuotaLease(1, 1, Duration.ofSeconds(4), 0);
        assertTrue(root.checkNanos(1, 0) > 0);
        clock.set(LocalPermitEscrow.ONE);
        for (int i = 0; i < 17; i++) {
            assertEquals(0, root.checkNanos(1, 0));
        }
        assertTrue(gate.escrowStats().slowAllowed() > 0);
        gate.installQuotaLease(0.5, 2, Duration.ofSeconds(2), clock.get());
        assertTrue(root.checkNanos(1, 0) > 0);
        clock.addAndGet(LocalPermitEscrow.ONE);
        for (int i = 0; i < 32; i++) {
            assertEquals(0, root.checkNanos(1, 0));
        }
        assertTrue(root.checkNanos(1, 0) > 0);
        clock.addAndGet(LocalPermitEscrow.ONE);
        assertEquals(Long.MAX_VALUE, root.checkNanos(1, 0));
    }
}

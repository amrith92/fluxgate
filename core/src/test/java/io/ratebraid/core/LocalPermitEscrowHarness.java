package io.ratebraid.core;

import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Dependency-free invariants, also invoked by JUnit. */
public final class LocalPermitEscrowHarness {
    private static final long ONE = 1_000_000_000L;

    private LocalPermitEscrowHarness() {
    }

    public static void main(String[] args) throws Exception {
        validate();
        drainAndReclaim();
        failedComposition();
        fractionalBursts();
        cachedDenial();
        overflowAndClockWrap();
        randomEnvelope();
        concurrentPhases();
        System.out.println("Local escrow invariants passed");
    }

    static void validate() {
        var defs = List.of(budget("a", 1, 1));
        expectInvalid(() -> new LocalPermitEscrow(0, 1, defs));
        expectInvalid(() -> new LocalPermitEscrow(65, 1, defs));
        expectInvalid(() -> new LocalPermitEscrow(1, -1, defs));
        expectInvalid(() -> new LocalPermitEscrow(1, 1, List.of()));
        expectInvalid(() -> new LocalPermitEscrow(1, 1, List.of(defs.get(0), defs.get(0))));
        expectInvalid(() -> new LocalPermitEscrow.Budget("a", ONE + 1, 1));
        expectInvalid(() -> new LocalPermitEscrow.Budget("", 1, 1));
        var escrow = new LocalPermitEscrow(1, 0, defs);
        expectInvalid(() -> escrow.compose());
        expectInvalid(() -> escrow.compose("b"));
        var other = new LocalPermitEscrow(1, 0, defs);
        expectInvalid(() -> escrow.worker(0).tryAcquire(other.compose("a")));
    }

    static void drainAndReclaim() {
        for (int chunk : new int[]{0, 4, 100}) {
            var clock = new AtomicLong();
            var pool = new LocalPermitEscrow(4, chunk, List.of(budget("a", 100, 20)), clock::get);
            var a = pool.compose("a");
            var worker = pool.worker(0);
            require(!worker.tryAcquire(a), "startup must be empty");
            clock.set(200_000_000);
            for (int i = 0; i < 20; i++) {
                require(worker.tryAcquire(a), "idle worker credits should be reclaimable");
            }
            require(!worker.tryAcquire(a), "one full shared burst only");
            for (int i = 1; i < 4; i++) {
                require(!pool.worker(i).tryAcquire(a), "donor cannot spend transferred credits again");
            }
            require(pool.stats().fastAllowed() >= 5, "expected worker-local admissions");
            require(pool.stats().slowAllowed() > 0, "expected peer reclaim");
            require((pool.stats().transferredNanoPermits() > 0) == (chunk > 0), "batched transfer accounting");
            clock.addAndGet(10_000_000);
            require(pool.worker(3).tryAcquire(a), "idle refills remain reclaimable");
            require(!worker.tryAcquire(a), "refill cannot be spent twice");
        }
    }

    static void failedComposition() {
        var clock = new AtomicLong();
        var pool = new LocalPermitEscrow(4, 10,
                List.of(budget("a", 10, 8), budget("b", 1, 1), budget("disabled", 0, 10),
                        budget("zero-burst", 100, 0)), clock::get);
        var a = pool.compose("a", "a");
        var b = pool.compose("b");
        var both = pool.compose("a", "b");
        var worker = pool.worker(0);
        clock.set(ONE);
        require(worker.tryAcquire(b), "fill b");
        var before = pool.stats();
        require(!worker.tryAcquire(both), "b depleted");
        require(!worker.tryAcquire(pool.compose("a", "disabled")), "zero rate");
        require(!worker.tryAcquire(pool.compose("a", "zero-burst")), "zero burst");
        require(pool.stats().transferredNanoPermits() == before.transferredNanoPermits(),
                "no transfers on failed transaction");
        for (int i = 0; i < 8; i++) {
            require(worker.tryAcquire(a), "a must not be charged by failure or duplicate id");
        }
        require(!worker.tryAcquire(a), "a exhausted");
        clock.addAndGet(ONE);
        require(worker.tryAcquire(both), "both refilled");
        require(!worker.tryAcquire(b), "both debited");
        for (int i = 0; i < 7; i++) {
            require(worker.tryAcquire(a), "exact single a debit");
        }
        require(!worker.tryAcquire(a), "no extra a");
        var single = new LocalPermitEscrow(1, 0, List.of(budget("a", 1, 1)), clock::get);
        require(!single.worker(0).tryAcquire(single.compose("a")), "single empty");
        clock.addAndGet(ONE);
        require(single.worker(0).tryAcquire(single.compose("a")), "single refilled");
    }

    static void fractionalBursts() {
        for (int shards : new int[]{3, 7, 64}) {
            var clock = new AtomicLong();
            var pool = new LocalPermitEscrow(shards, 4, List.of(budget("a", 1, 1)), clock::get);
            var a = pool.compose("a");
            var worker = pool.worker(shards - 1);
            for (long i = 1; i < 100; i++) {
                clock.set(i);
                require(!worker.tryAcquire(a), "sub-unit remainder must not mint credit");
            }
            clock.set(ONE - 1);
            require(!worker.tryAcquire(a), "not a full token yet");
            clock.set(ONE + shards);
            require(worker.tryAcquire(a), "fractional shard bursts combine");
            require(!worker.tryAcquire(a), "tiny burst enforced");
        }
    }

    static void cachedDenial() {
        var clock = new AtomicLong();
        var pool = new LocalPermitEscrow(4, 4, List.of(budget("a", 100, 20)), clock::get);
        var a = pool.compose("a");
        require(!pool.worker(0).tryAcquire(a), "empty at startup");
        for (int i = 0; i < 100; i++) {
            require(!pool.worker(i % 4).tryAcquire(a), "provably empty");
        }
        require(pool.stats().cachedDenied() == 100, "negative proofs avoid repeated global locks");
        clock.set(10_000_000);
        require(pool.worker(2).tryAcquire(a), "negative proof must expire by safe refill instant");
        require(!pool.worker(3).tryAcquire(a), "spent refill");
        clock.addAndGet(10_000_000);
        require(pool.worker(1).tryAcquire(a), "another refill despite earlier cached denial");
    }

    static void overflowAndClockWrap() {
        var clock = new AtomicLong(Long.MAX_VALUE - ONE);
        var pool = new LocalPermitEscrow(4, ONE, List.of(budget("a", ONE, 2)), clock::get);
        var composition = pool.compose("a");
        clock.addAndGet(2 * ONE); // System.nanoTime's signed wrap is ordinary elapsed time.
        require(pool.worker(0).tryAcquire(composition), "wrapped clock refill");
        require(pool.worker(0).tryAcquire(composition), "second permit");
        require(!pool.worker(0).tryAcquire(composition), "burst enforced after wrap");
        clock.addAndGet(-1000);
        require(!pool.worker(1).tryAcquire(composition), "backwards time cannot refill");
        clock.addAndGet(1000);
        require(!pool.worker(1).tryAcquire(composition), "return to previous time cannot refill twice");
        clock.addAndGet(Long.MAX_VALUE / 2);
        require(pool.worker(0).tryAcquire(composition), "long elapsed saturates without overflow");
        var huge = new LocalPermitEscrow(64, ONE, List.of(budget("huge", ONE, ONE)), clock::get);
        clock.addAndGet(Long.MAX_VALUE / 2);
        require(huge.worker(0).tryAcquire(huge.compose("huge")), "max burst and rate do not overflow");
    }

    static void randomEnvelope() {
        long offered = 0;
        long accepted = 0;
        for (boolean adaptive : new boolean[]{false, true}) {
            for (int shards : new int[]{1, 3, 8, 64}) {
                for (int chunk : adaptive ? new int[]{0, 8, 16} : new int[]{0, 8}) {
                    var clock = new AtomicLong();
                    var defs = List.of(budget("a", 1000, 60), budget("b", 317, 13), budget("c", 31, 2));
                    var pool = new LocalPermitEscrow(shards, chunk, adaptive, false, false, false,
                            chunk == 16, defs, clock::get);
                    var plans = new LocalPermitEscrow.Composition[]{pool.compose("a"), pool.compose("a", "b"),
                        pool.compose("a", "c"), pool.compose("b", "c"), pool.compose("a", "b", "c")};
                    int[][] charged = {{0}, {0, 1}, {0, 2}, {1, 2}, {0, 1, 2}};
                    var oracle = new Oracle(defs);
                    var random = new Random(39L + shards);
                    for (int i = 0; i < 50_000; i++) {
                        long elapsed = i % 511 == 0 ? 500_000_000L : random.nextInt(4_000_000);
                        long now = clock.addAndGet(elapsed);
                        // Skew 90% traffic to one worker, switch hot worker over time.
                        int worker = random.nextInt(10) < 9 ? i / 8192 % shards : random.nextInt(shards);
                        int plan = random.nextInt(plans.length);
                        oracle.advance(now);
                        offered++;
                        if (pool.worker(worker).tryAcquire(plans[plan])) {
                            oracle.debit(charged[plan]);
                            accepted++;
                        }
                    }
                }
            }
        }
        System.out.printf("Random aggregate oracle: %,d events, %,d admitted, zero overshoot%n", offered, accepted);
    }

    static void concurrentPhases() throws Exception {
        concurrentPhases(false, false, false);
        concurrentPhases(true, false, false);
        concurrentPhases(true, true, false);
        concurrentPhases(true, false, true);
    }

    private static void concurrentPhases(boolean adaptive, boolean gated, boolean incremental) throws Exception {
        var clock = new AtomicLong();
        var defs = List.of(budget("root", 128, 32), budget("a", 64, 16), budget("b", 64, 16));
        var pool = gated || incremental
                ? new LocalPermitEscrow(8, 16, true, false, false, gated, incremental, defs, clock::get)
                : new LocalPermitEscrow(8, 3, adaptive, defs, clock::get);
        var a = pool.compose("root", "a");
        var b = pool.compose("root", "b");
        var oracle = new Oracle(defs);
        var executor = Executors.newFixedThreadPool(8);
        long accepted = 0;
        try {
            for (int phase = 0; phase < 100; phase++) {
                long now = clock.addAndGet(250_000_000);
                oracle.advance(now);
                @SuppressWarnings("unchecked")
                Callable<Integer>[] tasks = new Callable[8];
                for (int w = 0; w < tasks.length; w++) {
                    int worker = w;
                    tasks[w] = () -> {
                        int count = 0;
                        for (int n = 0; n < 40; n++) {
                            if (pool.worker(worker).tryAcquire(worker % 2 == 0 ? a : b)) {
                                count++;
                            }
                        }
                        return count;
                    };
                }
                var results = executor.invokeAll(List.of(tasks), 5, TimeUnit.SECONDS);
                int total = 0;
                for (int w = 0; w < results.size(); w++) {
                    int count = results.get(w).get();
                    for (int n = 0; n < count; n++) {
                        oracle.debit(new int[]{0, 1 + w % 2});
                    }
                    total += count;
                }
                require(total >= (adaptive ? 30 : 32) && total <= 32, "concurrent aggregate burst utilization");
                accepted += total;
            }
        } finally {
            executor.shutdownNow();
        }
        require(pool.stats().fastAllowed() + pool.stats().slowAllowed() == accepted, "concurrent stats");
        require(pool.stats().denied() == 32_000 - accepted, "concurrent denials");
        System.out.printf("Concurrent phased oracle: %,d events, %,d admitted, zero overshoot%n", 32_000, accepted);
    }

    /** Separate single shared token bucket per budget; only actual successes are debited. */
    private static final class Oracle {
        private final List<LocalPermitEscrow.Budget> defs;
        private final long[] credit;
        private long last;

        Oracle(List<LocalPermitEscrow.Budget> defs) {
            this.defs = defs;
            credit = new long[defs.size()];
        }

        void advance(long now) {
            for (int i = 0; i < credit.length; i++) {
                var budget = defs.get(i);
                credit[i] = Math.min(budget.burst() * ONE, credit[i] + (now - last) * budget.permitsPerSecond());
            }
            last = now;
        }

        void debit(int[] selected) {
            for (int b : selected) {
                require(credit[b] >= ONE, "shared token envelope violated: " + defs.get(b).id());
                credit[b] -= ONE;
            }
        }
    }

    private static LocalPermitEscrow.Budget budget(String id, long rate, long burst) {
        return new LocalPermitEscrow.Budget(id, rate, burst);
    }

    private static void expectInvalid(Runnable check) {
        try {
            check.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("invalid configuration accepted");
    }

    static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}

package io.ratebraid.core;

import io.ratebraid.core.policy.CompiledPolicySet;
import io.ratebraid.core.policy.LimitPolicy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Local, dependency-free contention experiment; not a substitute for JMH. */
public final class ConcurrentAdmissionExperiment {

    private ConcurrentAdmissionExperiment() {
    }

    public static void main(String[] args) throws Exception {
        String mode = args.length == 0 ? "unique" : args[0];
        int threads = args.length < 2 ? 4 : Integer.parseInt(args[1]);
        int operations = args.length < 3 ? 200_000 : Integer.parseInt(args[2]);
        var limiter = RatebraidLimiter.builder().withShardCapacity(65_536).build();
        var policy = new LimitPolicy("workload", 1_000_000_000, 1_000_000_000, 60);
        var account = new LimitPolicy("account", 1_000_000_000, 1_000_000_000, 60);
        var pool = Executors.newFixedThreadPool(threads);
        try {
            run(pool, limiter, policy, account, mode, threads, 50_000, false);
            run(pool, limiter, policy, account, mode, threads, operations, true);
        } finally {
            pool.shutdownNow();
        }
    }

    private static void run(java.util.concurrent.ExecutorService pool, RatebraidLimiter limiter,
                            LimitPolicy policy, LimitPolicy account, String mode, int threads,
                            int operations, boolean report) throws Exception {
        var ready = new CountDownLatch(threads);
        var start = new CountDownLatch(1);
        List<Future<Sample>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final int thread = i;
            futures.add(pool.submit(() -> {
                long[] samples = new long[(operations + 1023) / 1024];
                int cursor = 0;
                long admitted = 0;
                long offset = ((long) thread << 40) + (report ? 1L << 32 : 0);
                var bindings = List.of(new CompiledPolicySet.PolicyBinding(policy, List.of(1L)),
                        new CompiledPolicySet.PolicyBinding(account, List.of((long) thread)));
                ready.countDown();
                start.await();
                for (int j = 0; j < operations; j++) {
                    boolean sample = (j & 1023) == 0;
                    long now = System.nanoTime();
                    boolean allowed = switch (mode) {
                        case "hot" -> limiter.check(42, policy, now).allowed();
                        case "unique" -> limiter.check(offset + j, policy, now).allowed();
                        case "composite" -> limiter.checkBindings(bindings, now).allowed();
                        default -> throw new IllegalArgumentException("unknown mode");
                    };
                    if (sample) {
                        samples[cursor++] = System.nanoTime() - now;
                    }
                    admitted += allowed ? 1 : 0;
                }
                return new Sample(admitted, samples);
            }));
        }
        if (!ready.await(30, TimeUnit.SECONDS)) {
            throw new IllegalStateException("workers not ready");
        }
        long begin = System.nanoTime();
        start.countDown();
        long admitted = 0;
        long[] samples = new long[threads * ((operations + 1023) / 1024)];
        int pos = 0;
        for (var future : futures) {
            Sample result = future.get(120, TimeUnit.SECONDS);
            admitted += result.admitted();
            System.arraycopy(result.nanos(), 0, samples, pos, result.nanos().length);
            pos += result.nanos().length;
        }
        long elapsed = System.nanoTime() - begin;
        if (report) {
            Arrays.sort(samples);
            System.out.printf("%s threads=%d n=%d goodput=%.3f%% ops/s=%.0f sampled-p99-ns=%d%n",
                    mode, threads, threads * operations, 100d * admitted / (threads * operations),
                    threads * operations * 1_000_000_000d / elapsed,
                    samples[(int) Math.ceil(samples.length * 0.99) - 1]);
        }
    }

    private record Sample(long admitted, long[] nanos) {
    }
}

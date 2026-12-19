package io.ratebraid.benchmarks;

import io.ratebraid.core.RatebraidLimiter;
import io.ratebraid.core.policy.LimitPolicy;
import org.openjdk.jmh.annotations.AuxCounters;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.ThreadParams;

/** Equal rate/burst and empty startup across scalar, threshold and forced escrow. */
@State(Scope.Benchmark)
public class EscrowBurstBenchmark {

    @Param({"1", "4", "16", "32", "64"})
    public int burst;

    @Param({"scalar", "guarded", "forced"})
    public String mode;

    private RatebraidLimiter gate;
    private RatebraidLimiter.Budget route;
    private RatebraidLimiter.Budget account;

    @Setup(Level.Trial)
    public void setup(BenchmarkParams params) {
        var builder = RatebraidLimiter.builder().withEmptyStart(true);
        int workers = params.getThreads();
        if ("guarded".equals(mode)) {
            builder.withLocalEscrow(workers, 16, true);
        } else if ("forced".equals(mode)) {
            builder.withLocalEscrow(workers, 16, true, 0);
        } else if (!"scalar".equals(mode)) {
            throw new IllegalArgumentException("unknown escrow mode");
        }
        gate = builder.build();
        route = gate.bindPinned(new LimitPolicy("route", 1_000_000_000L, burst, 60), 42L);
        account = gate.bindPinned(new LimitPolicy("account", 1_000_000_000L, burst, 60), 1L);
        boolean expectedEscrow = "forced".equals(mode)
                || ("guarded".equals(mode) && burst >= workers * 8);
        if (route.isEscrowed(42L) != expectedEscrow || account.isEscrowed(1L) != expectedEscrow) {
            throw new IllegalStateException("unexpected admission ledger");
        }
    }

    @State(Scope.Thread)
    public static class Worker {
        private RatebraidLimiter.AdmissionBatch batch;

        @Setup(Level.Trial)
        public void setup(EscrowBurstBenchmark benchmark, ThreadParams params) {
            batch = "scalar".equals(benchmark.mode) ? benchmark.gate.newBatch()
                    : benchmark.gate.newBatch(params.getThreadIndex());
        }
    }

    @AuxCounters(AuxCounters.Type.EVENTS)
    @State(Scope.Thread)
    public static class Admissions {
        public long allowed;
        public long denied;
    }

    @Benchmark
    public boolean twoAggregates(Worker worker, Admissions admissions) {
        worker.batch.add(route, 42L);
        worker.batch.add(account, 1L);
        boolean allowed = worker.batch.checkNanos(System.nanoTime()) == 0L;
        if (allowed) {
            admissions.allowed++;
        } else {
            admissions.denied++;
        }
        return allowed;
    }
}

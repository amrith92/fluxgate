package io.ratebraid.core;

import org.openjdk.jmh.annotations.AuxCounters;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.infra.ThreadParams;

import java.util.List;

/** Every admission needs a global pass. Vary pool size independently of caller count. */
@State(Scope.Benchmark)
public class GlobalReclaimBenchmark {
    @Param({"4", "16", "64"})
    public int workers;

    @Param({"adaptive16", "gated", "incremental"})
    public String engine;

    private LocalPermitEscrow pool;
    private LocalPermitEscrow.Composition plan;

    @Setup
    public void setup() {
        // Each local burst is a fraction of one permit. At this rate both
        // aggregate budgets refill in one nanosecond between global passes.
        var budgets = List.of(new LocalPermitEscrow.Budget("root", 1_000_000_000, 1),
                new LocalPermitEscrow.Budget("lane", 1_000_000_000, 1));
        pool = engine.equals("incremental") ? LocalPermitEscrow.incrementalAdaptive16(workers, budgets)
                : engine.equals("gated") ? LocalPermitEscrow.gatedAdaptive16(workers, budgets)
                : new LocalPermitEscrow(workers, 16, true, budgets);
        plan = pool.compose("root", "lane");
    }

    @AuxCounters(AuxCounters.Type.EVENTS)
    @State(Scope.Thread)
    public static class Client {
        private LocalPermitEscrow.Worker worker;
        public long allowed;
        public long denied;

        @Setup
        public void setup(GlobalReclaimBenchmark benchmark, ThreadParams params) {
            worker = benchmark.pool.worker(params.getThreadIndex() % benchmark.workers);
        }
    }

    @Benchmark
    public boolean reclaim(Client client) {
        if (client.worker.tryAcquire(plan)) {
            client.allowed++;
            return true;
        }
        client.denied++;
        return false;
    }

    @TearDown
    public void verify() {
        var stats = pool.stats();
        if (stats.fastAllowed() != 0 || stats.slowAllowed() == 0 || stats.denied() != 0) {
            throw new IllegalStateException("expected only successful global passes " + stats);
        }
    }
}

package io.ratebraid.core;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Group;
import org.openjdk.jmh.annotations.GroupThreads;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.infra.ThreadParams;

import java.util.List;

/** Measure unrelated local admissions separately from the thread driving peer loans. */
@State(Scope.Group)
public class SelectiveReclaimBenchmark {
    @Param({"8", "16", "64"})
    public int workers;

    @Param({"adaptive16", "incremental"})
    public String engine;

    private LocalPermitEscrow pool;
    private LocalPermitEscrow.Composition hot;
    private LocalPermitEscrow.Composition other;
    private volatile long now;

    @Setup
    public void setup() {
        var budgets = List.of(new LocalPermitEscrow.Budget("hot", 1_000_000_000, 2L * workers),
                new LocalPermitEscrow.Budget("other", 1_000_000_000, 1_000_000_000));
        now = 0;
        pool = new LocalPermitEscrow(workers, 16, true, false, false, false,
                engine.equals("incremental"), budgets, () -> now);
        hot = pool.compose("hot");
        other = pool.compose("other");
        now = LocalPermitEscrow.ONE;
    }

    @State(Scope.Thread)
    public static class Client {
        LocalPermitEscrow.Worker local;
        int remaining;

        @Setup
        public void setup(SelectiveReclaimBenchmark benchmark, ThreadParams params) {
            local = benchmark.pool.worker(3 + params.getSubgroupThreadIndex());
            remaining = 0;
        }
    }

    // Four admissions per tick. Equal two-permit shards force a real loan
    // on the third offer and a subsequent local hit. No sub-permit shortcut.
    @Benchmark
    @Group("overlap")
    @GroupThreads(1)
    public boolean borrower(Client client) {
        if (client.remaining == 0) {
            now += 1_000_000;
            client.remaining = 4;
        }
        client.remaining--;
        return pool.worker(0).tryAcquire(hot);
    }

    @Benchmark
    @Group("overlap")
    @GroupThreads(3)
    public boolean unrelated(Client client) {
        return client.local.tryAcquire(other);
    }

    @TearDown
    public void verify() {
        var stats = pool.stats();
        if (stats.fastAllowed() == 0 || stats.slowAllowed() == 0 || stats.denied() != 0
                || stats.transferredNanoPermits() == 0) {
            throw new IllegalStateException("expected local hits and successful peer loans " + stats);
        }
    }
}

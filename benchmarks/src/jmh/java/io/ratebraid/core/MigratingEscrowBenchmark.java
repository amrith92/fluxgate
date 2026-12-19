package io.ratebraid.core;

import io.ratebraid.core.policy.LimitPolicy;
import org.openjdk.jmh.annotations.AuxCounters;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/**
 * Replay 200/s against the production integrated API with deterministic time.
 * Each driver owns four logical workers. This isolates migration costs from
 * scheduling noise. EscrowAdmissionBenchmark covers actual concurrent access.
 */
@State(Scope.Thread)
public class MigratingEscrowBenchmark {
    @Param({"10", "50", "500", "2000"})
    public int requestsPerOwner;

    private long now;
    private int remaining;
    private int owner;
    private RatebraidLimiter limiter;
    private RatebraidLimiter.Budget root;
    private RatebraidLimiter.Budget lane;
    private final RatebraidLimiter.AdmissionBatch[] batches = new RatebraidLimiter.AdmissionBatch[4];

    @Setup
    public void setup() {
        now = 0;
        owner = 0;
        remaining = requestsPerOwner;
        var builder = RatebraidLimiter.builder().withEscrowClock(() -> now);
        limiter = switch (System.getProperty("ratebraid.benchmark.engine", "legacy")) {
            case "conservation" -> builder.withConservationEscrow(4).build();
            case "incremental" -> builder.withIncrementalEscrow(4).build();
            case "gated" -> builder.withGatedEscrow(4).build();
            case "coalesced" -> builder.withCoalescedEscrow(4).build();
            default -> builder.withLocalEscrow(4, 16, true).build();
        };
        root = limiter.bindPinned(new LimitPolicy("root", 400, 80, 60), 1);
        lane = limiter.bindPinned(new LimitPolicy("lane", 300, 60, 60), 1);
        for (int i = 0; i < batches.length; i++) {
            batches[i] = limiter.newBatch(i);
        }
    }

    @AuxCounters(AuxCounters.Type.EVENTS)
    @State(Scope.Thread)
    public static class Counts {
        public long allowed;
        public long denied;
    }

    @Benchmark
    public boolean rotating(Counts counts) {
        now += 5_000_000L;
        var batch = batches[owner];
        if (--remaining == 0) {
            owner = (owner + 1) % batches.length;
            remaining = requestsPerOwner;
        }
        batch.add(root, 1);
        batch.add(lane, 1);
        if (batch.checkNanos(now) == 0) {
            counts.allowed++;
            return true;
        }
        counts.denied++;
        return false;
    }

    @TearDown
    public void verify() {
        var stats = limiter.escrowStats();
        if (stats.slowAllowed() == 0 || stats.denied() != 0
                || (requestsPerOwner >= 500 && stats.rebalances() == 0)) {
            throw new IllegalStateException("expected successful reclaim and sustained migration: " + stats);
        }
    }
}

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

import java.util.concurrent.ThreadLocalRandom;

/** Sweep only the composite wait policy with the same workload as boundComposite. */
@State(Scope.Benchmark)
public class ContentionTuningBenchmark {

    @Param({"0", "32", "64", "256"})
    public int spins;

    private RatebraidLimiter limiter;
    private RatebraidLimiter.Budget route;
    private RatebraidLimiter.Budget account;

    @Setup(Level.Trial)
    public void setup() {
        limiter = RatebraidLimiter.builder().withShardCapacity(65_536).withCompositeWaitSpins(spins).build();
        route = limiter.bindPinned(new LimitPolicy("route", 10_000_000, 100_000_000, 60), 42L);
        account = limiter.bind(new LimitPolicy("account", 10_000_000, 100_000_000, 60));
    }

    @State(Scope.Thread)
    public static class Worker {
        private RatebraidLimiter.AdmissionBatch batch;
        private long key;

        @Setup(Level.Trial)
        public void setup(ContentionTuningBenchmark benchmark) {
            batch = benchmark.limiter.newBatch();
            key = ThreadLocalRandom.current().nextLong();
        }
    }

    @AuxCounters(AuxCounters.Type.EVENTS)
    @State(Scope.Thread)
    public static class Admissions {
        public long allowed;
        public long denied;
    }

    @Benchmark
    public boolean composite(Worker worker, Admissions admissions) {
        worker.batch.add(route, 42L);
        worker.batch.add(account, ++worker.key);
        boolean allowed = worker.batch.checkNanos(System.nanoTime()) == 0L;
        if (allowed) {
            admissions.allowed++;
        } else {
            admissions.denied++;
        }
        return allowed;
    }
}

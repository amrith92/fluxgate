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

/** Hold total primitive cells constant while changing independent sketch rows. */
@State(Scope.Benchmark)
public class SketchTuningBenchmark {
    @Param({"2", "4", "8"})
    public int depth;

    private RatebraidLimiter.Budget unique;
    private RatebraidLimiter.Budget hot;

    @Setup(Level.Trial)
    public void setup() {
        var gate = RatebraidLimiter.builder().withShardCapacity(65_536).withSketch(depth, 262_144 / depth).build();
        var policy = new LimitPolicy("unique", 10_000_000, 100_000_000, 60);
        unique = gate.bind(policy);
        hot = gate.bind(new LimitPolicy("hot", 10_000_000, 100_000_000, 60));
    }

    @State(Scope.Thread)
    public static class Keys {
        private long key;

        @Setup(Level.Trial)
        public void setup() {
            key = ThreadLocalRandom.current().nextLong();
        }
    }

    @AuxCounters(AuxCounters.Type.EVENTS)
    @State(Scope.Thread)
    public static class Admissions {
        public long allowed;
        public long denied;

        boolean record(boolean admitted) {
            if (admitted) {
                allowed++;
            } else {
                denied++;
            }
            return admitted;
        }
    }

    @Benchmark
    public boolean unique(Keys keys, Admissions admissions) {
        return admissions.record(unique.checkNanos(++keys.key, System.nanoTime()) == 0L);
    }

    @Benchmark
    public boolean hot(Admissions admissions) {
        return admissions.record(hot.checkNanos(42L, System.nanoTime()) == 0L);
    }
}

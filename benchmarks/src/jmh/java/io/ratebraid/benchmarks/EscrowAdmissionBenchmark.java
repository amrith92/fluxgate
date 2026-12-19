package io.ratebraid.benchmarks;

import io.ratebraid.core.LocalPermitEscrow;
import io.ratebraid.core.RatebraidLimiter;
import io.ratebraid.core.policy.LimitPolicy;
import org.openjdk.jmh.annotations.AuxCounters;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.ThreadParams;

import java.util.List;

/** Equivalent two-aggregate compositions; the tiny-burst path forces peer acquisition. */
@State(Scope.Benchmark)
public class EscrowAdmissionBenchmark {
    private static final long RATE = 1_000_000_000L;
    private static final long BURST = 100_000_000L;
    private LocalPermitEscrow escrow;
    private LocalPermitEscrow shared;
    private LocalPermitEscrow forced;
    private LocalPermitEscrow adaptive;
    private LocalPermitEscrow.Composition adaptivePlan;
    private LocalPermitEscrow.Composition escrowPlan;
    private LocalPermitEscrow.Composition sharedPlan;
    private LocalPermitEscrow.Composition forcedPlan;
    private RatebraidLimiter pinned;
    private RatebraidLimiter.Budget pinnedFirst;
    private RatebraidLimiter.Budget pinnedSecond;
    private RatebraidLimiter integrated;
    private RatebraidLimiter.Budget integratedFirst;
    private RatebraidLimiter.Budget integratedSecond;
    private RatebraidLimiter.Budget integratedKeyed;

    private static List<LocalPermitEscrow.Budget> budgets(long rate, long burst) {
        return List.of(new LocalPermitEscrow.Budget("a", rate, burst),
                new LocalPermitEscrow.Budget("b", rate, burst));
    }

    @Setup(Level.Trial)
    public void setup(BenchmarkParams params) {
        int count = params.getThreads();
        escrow = new LocalPermitEscrow(count, 64, budgets(RATE, BURST));
        adaptive = new LocalPermitEscrow(count, 64, true, budgets(RATE, BURST));
        adaptivePlan = adaptive.compose("a", "b");
        shared = new LocalPermitEscrow(1, 0, budgets(RATE, BURST));
        forced = new LocalPermitEscrow(count, 0, budgets(RATE, 1));
        escrowPlan = escrow.compose("a", "b");
        sharedPlan = shared.compose("a", "b");
        forcedPlan = forced.compose("a", "b");
        pinned = RatebraidLimiter.builder().build();
        pinnedFirst = pinned.bindPinned(new LimitPolicy("a", RATE, BURST, 60), 1L);
        pinnedSecond = pinned.bindPinned(new LimitPolicy("b", RATE, BURST, 60), 2L);
        var builder = RatebraidLimiter.builder();
        integrated = switch (System.getProperty("ratebraid.benchmark.engine", "legacy")) {
            case "conservation" -> builder.withConservationEscrow(count).build();
            case "incremental" -> builder.withIncrementalEscrow(count).build();
            case "gated" -> builder.withGatedEscrow(count).build();
            case "coalesced" -> builder.withCoalescedEscrow(count).build();
            case "adaptive16" -> builder.withLocalEscrow(count, 16, true).build();
            default -> builder.withLocalEscrow(count, 64, true).build();
        };
        integratedFirst = integrated.bindPinned(new LimitPolicy("a", RATE, BURST, 60), 1L);
        integratedSecond = integrated.bindPinned(new LimitPolicy("b", RATE, BURST, 60), 2L);
        integratedKeyed = integrated.bind(new LimitPolicy("keyed", RATE, BURST, 60));
    }

    @State(Scope.Thread)
    public static class Worker {
        private LocalPermitEscrow.Worker local;
        private LocalPermitEscrow.Worker forced;
        private LocalPermitEscrow.Worker adaptive;
        private LocalPermitEscrow.Worker fixed;
        private LocalPermitEscrow.Composition fixedPlan;
        private RatebraidLimiter.AdmissionBatch batch;
        private RatebraidLimiter.AdmissionBatch integratedBatch;
        private long key;

        @Setup(Level.Trial)
        public void setup(EscrowAdmissionBenchmark benchmark, BenchmarkParams params, ThreadParams thread) {
            int count = params.getThreads();
            local = benchmark.escrow.worker(thread.getThreadIndex());
            forced = benchmark.forced.worker(thread.getThreadIndex());
            adaptive = benchmark.adaptive.worker(thread.getThreadIndex());
            integratedBatch = benchmark.integrated.newBatch(thread.getThreadIndex());
            key = thread.getThreadIndex();
            var fixedPool = new LocalPermitEscrow(1, 0, budgets(RATE / count, BURST / count));
            fixed = fixedPool.worker(0);
            fixedPlan = fixedPool.compose("a", "b");
            batch = benchmark.pinned.newBatch();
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
    public boolean escrow(Worker worker, Admissions admissions) {
        return admissions.record(worker.local.tryAcquire(escrowPlan));
    }

    @Benchmark
    public boolean fixed(Worker worker, Admissions admissions) {
        return admissions.record(worker.fixed.tryAcquire(worker.fixedPlan));
    }

    @Benchmark
    public boolean shared(Admissions admissions) {
        return admissions.record(shared.worker(0).tryAcquire(sharedPlan));
    }

    @Benchmark
    public boolean forcedReclaim(Worker worker, Admissions admissions) {
        return admissions.record(worker.forced.tryAcquire(forcedPlan));
    }

    @Benchmark
    public boolean adaptive(Worker worker, Admissions admissions) {
        return admissions.record(worker.adaptive.tryAcquire(adaptivePlan));
    }

    @Benchmark
    public boolean integrated(Worker worker, Admissions admissions) {
        worker.integratedBatch.add(integratedFirst, 1L);
        worker.integratedBatch.add(integratedSecond, 2L);
        return admissions.record(worker.integratedBatch.checkNanos(0) == 0L);
    }

    @Benchmark
    public boolean integratedMixed(Worker worker, Admissions admissions) {
        worker.integratedBatch.add(integratedFirst, 1L);
        worker.integratedBatch.add(integratedKeyed, worker.key);
        return admissions.record(worker.integratedBatch.checkNanos(0) == 0L);
    }

    @Benchmark
    public boolean pinned(Worker worker, Admissions admissions) {
        worker.batch.add(pinnedFirst, 1L);
        worker.batch.add(pinnedSecond, 2L);
        return admissions.record(worker.batch.checkNanos(System.nanoTime()) == 0L);
    }
}

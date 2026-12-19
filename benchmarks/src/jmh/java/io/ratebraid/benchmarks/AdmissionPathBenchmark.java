package io.ratebraid.benchmarks;

import io.ratebraid.api.Ratebraid;
import io.ratebraid.core.AdmissionLanes;
import io.ratebraid.core.RatebraidLimiter;
import io.ratebraid.core.adaptive.StaticQuotaPlan;
import io.ratebraid.core.policy.CompiledPolicySet;
import io.ratebraid.core.policy.KeyContext;
import io.ratebraid.core.policy.KeyDimension;
import io.ratebraid.core.policy.LimitPolicy;
import io.ratebraid.core.policy.PolicyContext;
import io.ratebraid.core.policy.PolicyMatchResult;
import io.ratebraid.core.policy.PolicyMatcher;
import org.openjdk.jmh.annotations.AuxCounters;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.ThreadParams;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/** Contended admission paths; the counters distinguish throughput from goodput. */
@State(Scope.Benchmark)
public class AdmissionPathBenchmark {

    private RatebraidLimiter limiter;
    private Ratebraid facade;
    private Ratebraid scopedFacade;
    private RatebraidLimiter.Budget routeBudget;
    private RatebraidLimiter.Budget genericHotBudget;
    private RatebraidLimiter.Budget spinningHotBudget;
    private RatebraidLimiter.Budget accountBudget;
    private RatebraidLimiter.Budget disabledBudget;
    private AdmissionLanes lanes;
    private LimitPolicy route;
    private LimitPolicy account;

    @Setup(Level.Trial)
    public void setup() {
        String engine = System.getProperty("ratebraid.benchmark.engine", "legacy");
        var builder = RatebraidLimiter.builder().withShardCapacity(65_536);
        if (!engine.equals("legacy")) {
            builder.withConservationLedger();
        }
        limiter = builder.build();
        route = new LimitPolicy("route", 10_000_000, 100_000_000, 60);
        account = new LimitPolicy("account", 10_000_000, 100_000_000, 60);
        var perAccount = new LimitPolicy("account", 10_000_000, 100_000_000, 60,
                context -> PolicyMatchResult.matched(
                        KeyContext.of(KeyDimension.attribute("account"), context.attribute("account"))));
        facade = Ratebraid.builder().withPolicies(List.of(route, perAccount))
                .withSecret("benchmark-only-secret").withShardCapacity(65_536).build();
        var scopedAccount = new LimitPolicy("account", 10_000_000, 100_000_000, 60,
                PolicyMatcher.scoped(context -> true, List.of(KeyDimension.attribute("account"))));
        scopedFacade = Ratebraid.builder().withPolicies(List.of(route, scopedAccount))
                .withSecret("benchmark-only-secret").withShardCapacity(65_536).build();
        routeBudget = limiter.bindPinned(route, 42L);
        genericHotBudget = limiter.bind(new LimitPolicy("generic-hot", 10_000_000, 100_000_000, 60));
        spinningHotBudget = RatebraidLimiter.builder().withPinnedWaitSpins(64).build()
                .bindPinned(new LimitPolicy("spin-hot", 10_000_000, 100_000_000, 60), 42L);
        accountBudget = limiter.bind(account);
        disabledBudget = limiter.bind(new LimitPolicy("disabled", 0, 0, 60));
        var parent = lane("lane-root", 10_000_000, 100_000_000);
        var reserved = lane("lane-protected", 6_000_000, 60_000_000);
        var open = lane("lane-open", 2_000_000, 20_000_000);
        var excess = lane("lane-excess", 2_000_000, 20_000_000);
        lanes = engine.equals("elided")
                ? AdmissionLanes.partitioned(limiter, parent, reserved, open, excess)
                : new AdmissionLanes(limiter, parent, reserved, open, excess);
    }

    private static AdmissionLanes.Lane lane(String id, double rate, double burst) {
        return new AdmissionLanes.Lane(new LimitPolicy(id, rate, burst, 60), 1L);
    }

    @State(Scope.Thread)
    public static class KeySequence {
        private long key;

        @Setup(Level.Trial)
        public void setup() {
            key = ThreadLocalRandom.current().nextLong();
        }
    }

    @State(Scope.Thread)
    public static class Worker {
        private RatebraidLimiter.AdmissionBatch batch;
        private CompiledPolicySet.AdmissionSession session;
        private PolicyContext repeated;

        @Setup(Level.Trial)
        public void setup(AdmissionPathBenchmark benchmark) {
            batch = benchmark.limiter.newBatch();
            session = benchmark.scopedFacade.newAdmissionSession();
            repeated = new PolicyContext("192.0.2.1", "/reset-password", Map.of("account", "repeated"));
        }
    }

    /** Explicit fixed worker partitions; separate semantics from a shared work-conserving budget. */
    @State(Scope.Thread)
    public static class PartitionedWorker {
        private RatebraidLimiter.Budget route;
        private RatebraidLimiter.Budget account;
        private RatebraidLimiter.AdmissionBatch batch;
        private long key;

        @Setup(Level.Trial)
        public void setup(BenchmarkParams params, ThreadParams thread) {
            int workers = params.getThreads();
            var weights = new LinkedHashMap<String, Long>();
            for (int i = 0; i < workers; i++) {
                weights.put("w" + i, 1L);
            }
            var plan = StaticQuotaPlan.weighted(Map.of("local", 1L)).partition("local", weights);
            var local = RatebraidLimiter.builder().withStaticQuotaPlan(plan, "w" + thread.getThreadIndex())
                    .withShardCapacity(Math.max(1, 65_536 / workers))
                    .withSketch(4, Math.max(1, 65_536 / workers)).build();
            route = local.bindPinned(new LimitPolicy("worker-route", 10_000_000, 100_000_000, 60), 42L);
            account = local.bind(new LimitPolicy("worker-account", 10_000_000, 100_000_000, 60));
            batch = local.newBatch();
            // Establish an idle, continuously owned grant before the timed trial.
            batch.add(route, 42L);
            batch.add(account, 0L);
            batch.checkNanos(System.nanoTime() - 10_000_000_000L);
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
    public boolean hot(Admissions admissions) {
        return admissions.record(limiter.check(42L, route, System.nanoTime()).allowed());
    }

    @Benchmark
    public boolean unique(KeySequence keys, Admissions admissions) {
        return admissions.record(limiter.check(++keys.key, account, System.nanoTime()).allowed());
    }

    @Benchmark
    public boolean facade(KeySequence keys, Admissions admissions) {
        return admissions.record(facade.check(new Request(Long.toString(++keys.key))).isAllowed());
    }

    @Benchmark
    public boolean boundHot(Admissions admissions) {
        return admissions.record(routeBudget.checkNanos(42L, System.nanoTime()) == 0L);
    }

    @Benchmark
    public boolean boundGenericHot(Admissions admissions) {
        return admissions.record(genericHotBudget.checkNanos(42L, System.nanoTime()) == 0L);
    }

    @Benchmark
    public boolean boundPinnedSpinHot(Admissions admissions) {
        return admissions.record(spinningHotBudget.checkNanos(42L, System.nanoTime()) == 0L);
    }

    @Benchmark
    public boolean boundUnique(KeySequence keys, Admissions admissions) {
        return admissions.record(accountBudget.checkNanos(++keys.key, System.nanoTime()) == 0L);
    }

    @Benchmark
    public boolean boundDenied(Admissions admissions) {
        return admissions.record(disabledBudget.checkNanos(42L, System.nanoTime()) == 0L);
    }

    @Benchmark
    public boolean boundComposite(KeySequence keys, Worker worker, Admissions admissions) {
        worker.batch.add(routeBudget, 42L);
        worker.batch.add(accountBudget, ++keys.key);
        return admissions.record(worker.batch.checkNanos(System.nanoTime()) == 0L);
    }

    @Benchmark
    public boolean boundWorkerComposite(PartitionedWorker worker, Admissions admissions) {
        worker.batch.add(worker.route, 42L);
        worker.batch.add(worker.account, ++worker.key);
        return admissions.record(worker.batch.checkNanos(System.nanoTime()) == 0L);
    }

    @Benchmark
    public boolean boundLanes(KeySequence keys, Worker worker, Admissions admissions) {
        long key = ++keys.key;
        lanes.add(worker.batch, (key & 1L) == 0);
        worker.batch.add(accountBudget, key);
        return admissions.record(worker.batch.checkNanos(System.nanoTime()) == 0L);
    }

    @Benchmark
    public boolean scopedFacade(KeySequence keys, Admissions admissions) {
        return admissions.record(scopedFacade.checkNanos(new Request(Long.toString(++keys.key))) == 0L);
    }

    @Benchmark
    public boolean scopedSessionHot(Worker worker, Admissions admissions) {
        return admissions.record(worker.session.checkNanos(worker.repeated, System.nanoTime()) == 0L);
    }

    @Benchmark
    public boolean scopedSessionUnique(KeySequence keys, Worker worker, Admissions admissions) {
        var context = new PolicyContext("192.0.2.1", "/reset-password", Map.of("account", Long.toString(++keys.key)));
        return admissions.record(worker.session.checkNanos(context, System.nanoTime()) == 0L);
    }

    private record Request(String account) implements Ratebraid.RequestContext {
        @Override
        public String ip() {
            return "192.0.2.1";
        }

        @Override
        public String route() {
            return "/reset-password";
        }

        @Override
        public Map<String, String> attributes() {
            return Map.of("account", account);
        }
    }

    @Benchmark
    public boolean composite(KeySequence keys, Admissions admissions) {
        var bindings = List.of(new CompiledPolicySet.PolicyBinding(route, List.of(42L)),
                new CompiledPolicySet.PolicyBinding(account, List.of(++keys.key)));
        return admissions.record(limiter.checkBindings(bindings, System.nanoTime()).allowed());
    }
}

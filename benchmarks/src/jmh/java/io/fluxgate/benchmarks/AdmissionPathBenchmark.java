package io.fluxgate.benchmarks;

import io.fluxgate.api.FluxGate;
import io.fluxgate.core.FluxGateLimiter;
import io.fluxgate.core.policy.CompiledPolicySet;
import io.fluxgate.core.policy.KeyContext;
import io.fluxgate.core.policy.KeyDimension;
import io.fluxgate.core.policy.LimitPolicy;
import io.fluxgate.core.policy.PolicyContext;
import io.fluxgate.core.policy.PolicyMatchResult;
import io.fluxgate.core.policy.PolicyMatcher;
import org.openjdk.jmh.annotations.AuxCounters;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/** Contended admission paths; the counters distinguish throughput from goodput. */
@State(Scope.Benchmark)
public class AdmissionPathBenchmark {

    private FluxGateLimiter limiter;
    private FluxGate facade;
    private FluxGate scopedFacade;
    private FluxGateLimiter.Budget routeBudget;
    private FluxGateLimiter.Budget accountBudget;
    private FluxGateLimiter.Budget disabledBudget;
    private LimitPolicy route;
    private LimitPolicy account;

    @Setup(Level.Trial)
    public void setup() {
        limiter = FluxGateLimiter.builder().withShardCapacity(65_536).build();
        route = new LimitPolicy("route", 10_000_000, 100_000_000, 60);
        account = new LimitPolicy("account", 10_000_000, 100_000_000, 60);
        var perAccount = new LimitPolicy("account", 10_000_000, 100_000_000, 60,
                context -> PolicyMatchResult.matched(
                        KeyContext.of(KeyDimension.attribute("account"), context.attribute("account"))));
        facade = FluxGate.builder().withPolicies(List.of(route, perAccount))
                .withSecret("benchmark-only-secret").withShardCapacity(65_536).build();
        var scopedAccount = new LimitPolicy("account", 10_000_000, 100_000_000, 60,
                PolicyMatcher.scoped(context -> true, List.of(KeyDimension.attribute("account"))));
        scopedFacade = FluxGate.builder().withPolicies(List.of(route, scopedAccount))
                .withSecret("benchmark-only-secret").withShardCapacity(65_536).build();
        routeBudget = limiter.bind(route);
        accountBudget = limiter.bind(account);
        disabledBudget = limiter.bind(new LimitPolicy("disabled", 0, 0, 60));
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
        private FluxGateLimiter.AdmissionBatch batch;
        private CompiledPolicySet.AdmissionSession session;
        private PolicyContext repeated;

        @Setup(Level.Trial)
        public void setup(AdmissionPathBenchmark benchmark) {
            batch = benchmark.limiter.newBatch();
            session = benchmark.scopedFacade.newAdmissionSession();
            repeated = new PolicyContext("192.0.2.1", "/reset-password", Map.of("account", "repeated"));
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

    private record Request(String account) implements FluxGate.RequestContext {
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

package io.fluxgate.benchmarks;

import io.fluxgate.api.FluxGate;
import io.fluxgate.core.FluxGateLimiter;
import io.fluxgate.core.policy.CompiledPolicySet;
import io.fluxgate.core.policy.KeyContext;
import io.fluxgate.core.policy.KeyDimension;
import io.fluxgate.core.policy.LimitPolicy;
import io.fluxgate.core.policy.PolicyMatchResult;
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
    }

    @State(Scope.Thread)
    public static class KeySequence {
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

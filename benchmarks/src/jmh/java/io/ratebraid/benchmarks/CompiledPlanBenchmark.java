package io.ratebraid.benchmarks;

import io.ratebraid.core.RatebraidLimiter;
import io.ratebraid.core.policy.CompiledPolicySet;
import io.ratebraid.core.policy.KeyHasher;
import io.ratebraid.core.policy.PolicyCompiler;
import io.ratebraid.core.policy.PolicyContext;
import org.openjdk.jmh.annotations.AuxCounters;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.ThreadParams;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Same compiled contexts and accounting. Isolate removal of the parent and the wait policy. */
@State(Scope.Benchmark)
public class CompiledPlanBenchmark {
    @Param({"physical", "blocking", "elided"})
    public String mode;

    private CompiledPolicySet.AdmissionPlan plan;

    @Setup
    public void setup() {
        String yaml = """
                policies:
                  - {id: all, keyBy: [policy], limitPerSecond: 1000000000, burst: 1000000000}
                  - id: lanes
                    limitPerSecond: 1000000000
                    burst: 1000000000
                    partition:
                      attribute: tier
                      shares: {user: 0.5, open: 0.25, partner: 0.25}
                      fallback: open
                """;
        var policies = PolicyCompiler.fromYaml(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
        var hasher = new KeyHasher("benchmark-replay-only");
        var builder = RatebraidLimiter.builder().withConservationLedger().withPolicies(List.of());
        boolean physical = mode.equals("physical");
        if (physical) {
            builder.withPolicySet(policies);
        } else if (mode.equals("blocking")) {
            builder.withPinnedWaitSpins(0);
        }
        var gate = builder.build();
        plan = physical ? policies.admissionPlan(gate, hasher) : policies.optimizedAdmissionPlan(gate, hasher);
        if (!plan.eliminatedPolicyIds().equals(physical ? Set.of() : Set.of("all"))) {
            throw new IllegalStateException("unexpected physical plan");
        }
    }

    @State(Scope.Thread)
    public static class Client {
        private CompiledPolicySet.AdmissionSession session;
        private int cursor;
        private final PolicyContext[] contexts = {
                new PolicyContext(null, "/", Map.of("tier", "user")),
                new PolicyContext(null, "/", Map.of("tier", "partner")),
                new PolicyContext(null, "/", Map.of("tier", "user")),
                new PolicyContext(null, "/", Map.of())};

        @Setup
        public void setup(CompiledPlanBenchmark bench, ThreadParams thread) {
            init(bench, thread.getThreadIndex());
        }

        void init(CompiledPlanBenchmark bench, int worker) {
            session = bench.plan.newSession();
            cursor = worker;
        }

        long check(long now) {
            return session.checkNanos(contexts[cursor++ & 3], now);
        }
    }

    @AuxCounters(AuxCounters.Type.EVENTS)
    @State(Scope.Thread)
    public static class Counts {
        public long allowed;
        public long denied;
    }

    @Benchmark
    public long admit(Client client, Counts counts) {
        long retry = client.check(System.nanoTime());
        if (retry == 0) {
            counts.allowed++;
        } else {
            counts.denied++;
        }
        return retry;
    }
}

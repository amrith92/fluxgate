package io.ratebraid.core;

import io.ratebraid.core.adaptive.StaticQuotaPlan;
import io.ratebraid.core.policy.CompiledPolicySet;
import io.ratebraid.core.policy.KeyBuilder;
import io.ratebraid.core.policy.KeyDimension;
import io.ratebraid.core.policy.KeyHasher;
import io.ratebraid.core.policy.LimitPolicy;
import io.ratebraid.core.policy.PolicyContext;
import io.ratebraid.core.policy.PolicyMatcher;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Tests the actual default-engine opt-in path, including generic debt and grants. */
public final class EscrowIntegrationHarness {
    private static final long SECOND = 1_000_000_000L;

    private EscrowIntegrationHarness() {
    }

    public static void main(String[] args) throws Exception {
        identityAndAtomicity();
        alternatives();
        leasesAndFractionalRegionalShares();
        compiledScope();
        concurrentMixed();
        adaptiveOwnership();
        smallBurstFallback();
        mixedLaneReserves();
        System.out.println("Integrated escrow invariants passed");
    }

    private static RatebraidLimiter.Builder builder(AtomicLong clock) {
        return RatebraidLimiter.builder().withShardCapacity(256).withSketch(4, 4096)
                .withLocalEscrow(4, 16, true, 0).withEscrowClock(clock::get);
    }

    static void identityAndAtomicity() {
        var clock = new AtomicLong();
        var gate = builder(clock).build();
        var policy = new LimitPolicy("aggregate", 4, 4, 60);
        var root = gate.bindPinned(policy, 42);
        var source = gate.bind(new LimitPolicy("source", 1, 1, 60));
        require(root.isPinned(42) && !root.isPinned(43), "one canonical escrow key");
        require(root.checkNanos(42, Long.MAX_VALUE) > 0, "escrow clock cannot be advanced by caller");
        clock.set(SECOND);
        require(source.checkNanos(7, 0) == 0, "exhaust keyed budget");
        var batch = gate.newBatch(2);
        batch.add(root, 42);
        batch.add(source, 7);
        require(batch.checkNanos(0) > 0, "keyed denial cannot debit escrow");
        require(root.checkNanos(42, 0) == 0, "bound root");
        require(gate.checkNanos(42, policy, 0) == 0, "generic API same root");
        require(gate.bind(policy).checkNanos(42, 0) == 0, "ordinary bound API same root");
        batch.add(root, 42);
        batch.add(root, 42);
        require(batch.checkNanos(0) == 0, "duplicate logical target debited once");
        require(root.checkNanos(42, 0) > 0, "one aggregate burst");
        require(root.checkNanos(43, 0) == 0, "different keyed budget remains generic");
        batch.add(root, 42);
        batch.add(source, 8);
        require(batch.checkNanos(0) > 0, "escrow denial cannot debit sketch key");
        require(source.checkNanos(8, 0) == 0, "keyed permit preserved");
        require(gate.isHot(42) && gate.sketchEstimate(42) == 4, "escrow diagnostics");
        require(gate.escrowStats().fastAllowed() + gate.escrowStats().slowAllowed() == 4, "escrow counts");

        var latePolicy = new LimitPolicy("late", 1, 1, 60);
        require(gate.checkNanos(1, latePolicy, 0) == 0, "generic initial permit");
        var late = gate.bindPinned(latePolicy, 1);
        require(!late.isPinned(1) && late.checkNanos(1, 0) > 0, "late pin must not duplicate debt");
        clock.addAndGet(SECOND);
        batch.add(root, 42);
        batch.add(source, 7);
        require(batch.checkNanos(0) == 0, "mixed atomic success");
        require(source.checkNanos(7, 0) > 0, "source spent");
        require(gate.stats().totalRequests() > 0, "existing telemetry preserved");
    }

    static void alternatives() {
        var clock = new AtomicLong();
        var gate = builder(clock).build();
        var root = gate.bindPinned(new LimitPolicy("root", 12, 12, 60), 1);
        var preferred = gate.bindPinned(new LimitPolicy("preferred", 4, 4, 60), 1);
        var spare = gate.bindPinned(new LimitPolicy("spare", 4, 4, 60), 1);
        var open = gate.bindPinned(new LimitPolicy("open", 4, 4, 60), 1);
        var key = gate.bind(new LimitPolicy("key", 100, 100, 60));
        clock.set(SECOND);
        var batch = gate.newBatch(0);
        for (int n = 0; n < 8; n++) {
            batch.add(root, 1);
            batch.add(key, 7);
            batch.addAlternative(preferred, 1, spare, 1);
            require(batch.checkNanos(0) == 0, "atomic branch composition");
            require(batch.lastChoice() == (n < 4 ? RatebraidLimiter.AdmissionChoice.PREFERRED
                    : RatebraidLimiter.AdmissionChoice.OVERFLOW), "global preferred precedence");
        }
        batch.add(root, 1);
        batch.addAlternative(preferred, 1, spare, 1);
        require(batch.checkNanos(0) > 0 && batch.lastChoice() == RatebraidLimiter.AdmissionChoice.NONE,
                "both alternatives exhausted");
        for (int n = 0; n < 4; n++) {
            batch.add(root, 1);
            batch.add(open, 1);
            require(batch.checkNanos(0) == 0, "open reserve separate");
        }
        require(root.checkNanos(1, 0) > 0, "root spent once");

        clock.addAndGet(SECOND);
        var keyedAlternative = gate.bind(new LimitPolicy("keyed-alt", 1, 1, 60));
        batch.addAlternative(keyedAlternative, 3, preferred, 1);
        require(batch.checkNanos(0) == 0 && batch.lastChoice() == RatebraidLimiter.AdmissionChoice.PREFERRED,
                "keyed preferred in mixed alternative");
        batch.addAlternative(keyedAlternative, 3, preferred, 1);
        require(batch.checkNanos(0) == 0 && batch.lastChoice() == RatebraidLimiter.AdmissionChoice.OVERFLOW,
                "escrow overflow in mixed alternative");
        batch.add(preferred, 1);
        batch.addAlternative(preferred, 1, spare, 1);
        try {
            batch.checkNanos(0);
            throw new AssertionError("role conflict accepted");
        } catch (IllegalArgumentException expected) {
            // Validate before any debit.
        }
        int remaining = 0;
        while (preferred.checkNanos(1, 0) == 0) {
            remaining++;
        }
        require(remaining == 3, "no partial debit on invalid role conflict");
    }

    static void leasesAndFractionalRegionalShares() {
        var clock = new AtomicLong();
        var gate = builder(clock).withLeasedQuotaShare(0.5).withEmptyStart(true).build();
        var root = gate.bindPinned(new LimitPolicy("lease-root", 5, 4, 60), 1);
        var key = gate.bind(new LimitPolicy("lease-key", 100, 100, 60));
        require(root.checkNanos(1, 0) == Long.MAX_VALUE, "no lease");
        gate.installQuotaLease(0.5, 1, Duration.ofSeconds(3), clock.get());
        require(root.checkNanos(1, 0) > 0, "new lease starts empty");
        clock.set(400_000_000L);
        var batch = gate.newBatch(1);
        batch.add(root, 1);
        batch.add(key, 1);
        // Lazy keyed budget starts empty under lease; initialize without spending root.
        require(batch.checkNanos(0) > 0, "new keyed lease starts empty");
        clock.addAndGet(100_000_000L);
        batch.add(root, 1);
        batch.add(key, 1);
        require(batch.checkNanos(0) == 0, "fractional leased rate");
        require(root.checkNanos(1, 0) > 0, "fractional balance");
        clock.set(2 * SECOND);
        gate.installQuotaLease(0.25, 2, Duration.ofSeconds(2), clock.get());
        require(root.checkNanos(1, 0) > 0, "grant change discards outstanding credits");
        clock.addAndGet(800_000_000L);
        require(root.checkNanos(1, 0) == 0, "reduced rate refill");
        require(root.checkNanos(1, 0) > 0, "no old grant credit");
        clock.set(4 * SECOND);
        require(root.checkNanos(1, 0) == Long.MAX_VALUE, "expiry");
        clock.addAndGet(SECOND);
        gate.installQuotaLease(0.5, 3, Duration.ofSeconds(2), clock.get());
        require(root.checkNanos(1, 0) > 0, "no gap refill");
        clock.addAndGet(400_000_000L);
        require(root.checkNanos(1, 0) == 0, "renewed grant earns new credit");

        var staticClock = new AtomicLong();
        var plan = StaticQuotaPlan.weighted(Map.of("a", 1L, "b", 1L));
        var regional = builder(staticClock).withStaticQuotaPlan(plan, "a").build();
        var rate = regional.bindPinned(new LimitPolicy("fractional", 2.5, 4, 60), 1);
        staticClock.set(799_999_999L);
        require(rate.checkNanos(1, 0) > 0, "fractional entitlement cannot round up");
        staticClock.set(800_000_004L);
        require(rate.checkNanos(1, 0) == 0, "fractional entitlement earns permit");
        require(rate.checkNanos(1, 0) > 0, "fractional rate bounded");
    }

    static void compiledScope() {
        var clock = new AtomicLong();
        var root = new LimitPolicy("scope-root", 2, 2, 60);
        var keyed = new LimitPolicy("scope-account", 1, 1, 60,
                PolicyMatcher.scoped(ctx -> true, List.of(KeyDimension.attribute("account"))));
        var policies = CompiledPolicySet.of(List.of(root, keyed));
        var gate = builder(clock).withPolicySet(policies).build();
        var hasher = new KeyHasher("scope-test-secret");
        var plan = policies.admissionPlan(gate, hasher);
        long aggregate = KeyBuilder.of().policy(root.id()).buildHash("scope-test-secret");
        require(gate.bind(root).isPinned(aggregate), "compiled plan establishes canonical ownership eagerly");
        var session = plan.newSession(2);
        var context = new PolicyContext("192.0.2.1", "/a", Map.of("account", "one"));
        clock.set(SECOND);
        require(session.checkNanos(context, 0) == 0, "facade plan mixed admission");
        require(session.checkNanos(context, 0) > 0, "per-account bound");
        require(gate.checkNanos(aggregate, root, 0) == 0, "failed keyed transaction preserves aggregate");
        require(gate.checkNanos(aggregate, root, 0) > 0, "all entry points share aggregate");
    }

    static void concurrentMixed() throws Exception {
        concurrentMixed(false, false);
        concurrentMixed(true, false);
        concurrentMixed(false, true);
    }

    private static void concurrentMixed(boolean gated, boolean incremental) throws Exception {
        var clock = new AtomicLong();
        var config = builder(clock);
        var gate = (incremental ? config.withIncrementalEscrow(4) : gated ? config.withGatedEscrow(4) : config).build();
        var root = gate.bindPinned(new LimitPolicy("concurrent-root", 64, 64, 60), 1);
        var key = gate.bind(new LimitPolicy("concurrent-key", 8, 8, 60));
        clock.set(SECOND);
        var executor = Executors.newFixedThreadPool(8);
        try {
            var tasks = new ArrayList<Callable<Integer>>();
            for (int i = 0; i < 8; i++) {
                int worker = i;
                tasks.add(() -> {
                    var batch = gate.newBatch(worker % 4);
                    int accepted = 0;
                    for (int n = 0; n < 64; n++) {
                        batch.add(root, 1);
                        batch.add(key, worker + 10);
                        if (batch.checkNanos(0) == 0) {
                            accepted++;
                        }
                    }
                    return accepted;
                });
            }
            var results = executor.invokeAll(tasks, 5, TimeUnit.SECONDS);
            int total = 0;
            for (var result : results) {
                int count = result.get();
                require(count <= 8, "per-key concurrent bound");
                total += count;
            }
            require(total == 64, "concurrent exact aggregate burst");
            clock.addAndGet(SECOND);
            var hotTasks = new ArrayList<Callable<Integer>>();
            for (int i = 0; i < 8; i++) {
                int worker = i;
                hotTasks.add(() -> {
                    int accepted = 0;
                    var batch = gate.newBatch(worker % 4);
                    for (int n = 0; n < 32; n++) {
                        batch.add(root, 1);
                        batch.add(key, 99);
                        accepted += batch.checkNanos(0) == 0 ? 1 : 0;
                    }
                    return accepted;
                });
            }
            int hotTotal = 0;
            for (var result : executor.invokeAll(hotTasks, 5, TimeUnit.SECONDS)) {
                hotTotal += result.get();
            }
            require(hotTotal == 8, "one keyed budget shared across all escrow workers");
            // Consume remaining aggregate credit through the raw bindings API.
            var rootPolicy = new LimitPolicy("concurrent-root", 64, 64, 60);
            var keyPolicy = new LimitPolicy("concurrent-key", 8, 8, 60);
            require(gate.checkBindings(List.of(new CompiledPolicySet.PolicyBinding(rootPolicy, List.of(1L)),
                    new CompiledPolicySet.PolicyBinding(keyPolicy, List.of(200L))), 0).allowed(),
                    "raw bindings share escrow and keyed ledgers");
            int remaining = 0;
            while (root.checkNanos(1, 0) == 0) {
                remaining++;
            }
            require(remaining == 55, "raw and mixed success share aggregate");
        } finally {
            executor.shutdownNow();
        }
        require(root.checkNanos(1, 0) > 0, "direct path sees concurrent aggregate debt");
    }

    static void adaptiveOwnership() {
        var clock = new AtomicLong();
        var defs = List.of(new LocalPermitEscrow.Budget("a", 400, 80),
                new LocalPermitEscrow.Budget("b", 300, 60));
        var pool = new LocalPermitEscrow(4, 16, true, defs, clock::get);
        var composition = pool.compose("a", "b");
        long accepted = 0;
        long[] balance = new long[2];
        long last = 0;
        for (int n = 0; n < 10_000; n++) {
            long now = clock.addAndGet(4_000_000L);
            int worker = n / 2500 % 4;
            for (int i = 0; i < 2; i++) {
                balance[i] = Math.min(defs.get(i).burst() * SECOND,
                        balance[i] + (now - last) * defs.get(i).permitsPerSecond());
            }
            last = now;
            if (pool.worker(worker).tryAcquire(composition)) {
                for (int i = 0; i < 2; i++) {
                    require(balance[i] >= SECOND, "adaptive migration quota envelope");
                    balance[i] -= SECOND;
                }
                accepted++;
            }
        }
        var stats = pool.stats();
        require(accepted >= 9990, "adaptive migration goodput");
        require(stats.rebalances() > 0, "refill ownership moves");
        require(stats.slowAllowed() * 100 < accepted, "under 1% successful slow path in paced migration");
        System.out.printf("Adaptive paced migration: %,d/%d admitted, %,d slow, %,d rebalances%n",
                accepted, 10_000, stats.slowAllowed(), stats.rebalances());
    }

    static void smallBurstFallback() {
        var clock = new AtomicLong();
        var gate = RatebraidLimiter.builder().withLocalEscrow(4, 16, true)
                .withEscrowClock(clock::get).withEmptyStart(true).build();
        var small = gate.bindPinned(new LimitPolicy("small", 8, 8, 60), 1);
        var large = gate.bindPinned(new LimitPolicy("large", 64, 64, 60), 1);
        require(small.isPinned(1) && !small.isEscrowed(1), "tiny burst remains exact shared scalar");
        require(large.isEscrowed(1), "large aggregate uses escrow");
        var batch = gate.newBatch(0);
        require(small.checkNanos(1, 0) > 0, "small empty start");
        clock.set(SECOND);
        for (int i = 0; i < 8; i++) {
            batch.add(small, 1);
            batch.add(large, 1);
            require(batch.checkNanos(0) == 0, "small pinned and large escrow compose atomically");
        }
        batch.add(small, 1);
        batch.add(large, 1);
        require(batch.checkNanos(0) > 0, "small exact burst exhausted");
        for (int i = 0; i < 56; i++) {
            require(large.checkNanos(1, 0) == 0, "remaining large aggregate credits");
        }
        require(large.checkNanos(1, 0) > 0, "large aggregate envelope");
    }

    static void mixedLaneReserves() {
        mixedLaneReserves(false, false);
        mixedLaneReserves(true, false);
        mixedLaneReserves(false, true);
    }

    private static void mixedLaneReserves(boolean gated, boolean incremental) {
        var clock = new AtomicLong();
        var builder = RatebraidLimiter.builder().withEmptyStart(true).withEscrowClock(clock::get);
        var gate = (incremental ? builder.withIncrementalEscrow(4)
                : gated ? builder.withGatedEscrow(4) : builder.withLocalEscrow(4, 16, true)).build();
        var root = new AdmissionLanes.Lane(new LimitPolicy("lane-root", 64, 64, 60), 1);
        var protectedLane = new AdmissionLanes.Lane(new LimitPolicy("lane-protected", 32, 32, 60), 1);
        var open = new AdmissionLanes.Lane(new LimitPolicy("lane-open", 16, 16, 60), 1);
        var excess = new AdmissionLanes.Lane(new LimitPolicy("lane-excess", 16, 16, 60), 1);
        var lanes = new AdmissionLanes(gate, root, protectedLane, open, excess);
        require(gate.bind(root.policy()).isEscrowed(1), "root escrow");
        require(gate.bind(protectedLane.policy()).isEscrowed(1), "protected escrow");
        require(!gate.bind(open.policy()).isEscrowed(1), "open narrow pooled");
        var batch = gate.newBatch(0);
        lanes.add(batch, false);
        require(batch.checkNanos(0) > 0, "empty lane transaction");
        clock.set(SECOND);
        int admitted = 0;
        for (int i = 0; i < 100; i++) {
            lanes.add(batch, false);
            admitted += batch.checkNanos(0) == 0 ? 1 : 0;
        }
        require(admitted == 32, "open can access only open and excess");
        var other = gate.newBatch(3);
        for (int i = 0; i < 32; i++) {
            lanes.add(other, true);
            require(other.checkNanos(0) == 0, "protected reserve amidst saturation");
        }
        lanes.add(other, true);
        require(other.checkNanos(0) > 0, "protected and aggregate bounded");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}

package io.ratebraid.core;

import io.ratebraid.core.adaptive.StaticQuotaPlan;
import io.ratebraid.core.policy.LimitPolicy;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;

/** Logical-clock, in-process replay with synthetic eligibility signals and an exact per-budget shadow. */
public final class AdmissionLaneExperiment {

    private static final int[] WEIGHTS = {50, 30, 20};
    private static final String[] REGIONS = {"a", "b", "c"};
    private static final StaticQuotaPlan PLAN = StaticQuotaPlan.weighted(Map.of("a", 5L, "b", 3L, "c", 2L));
    private static final int ID_SPACE = 70_000;
    private static final int SECONDS = 60;
    private static final int BINS = SECONDS * 100;
    private static final double EPSILON = 1e-7;

    private AdmissionLaneExperiment() {
    }

    private enum Scenario { EXPECTED, BENIGN_SPIKY, FLOOD, SPIKY_FLOOD, INDISTINGUISHABLE }

    private enum Mode {
        SHARED(0, 0, 0, 0),
        RESERVED(75, 25, 0, 0),
        SHARED_EXCESS(60, 20, 20, 0),
        LEAKAGE_LOW(60, 20, 20, 0.001),
        LEAKAGE_HIGH(60, 20, 20, 0.005);

        final int reserved;
        final int open;
        final int excess;
        final double leakage;

        Mode(int reserved, int open, int excess, double leakage) {
            this.reserved = reserved;
            this.open = open;
            this.excess = excess;
            this.leakage = leakage;
        }
    }

    public static void smoke() {
        run(false, null);
    }

    public static void main(String[] args) throws IOException {
        if (args.length < 1 || args.length > 2 || (args.length == 2 && !"--leakage-sweep".equals(args[1]))) {
            throw new IllegalArgumentException("usage: AdmissionLaneExperiment CSV [--leakage-sweep]");
        }
        Path output = Path.of(args[0]);
        Files.createDirectories(output.toAbsolutePath().getParent());
        try (var report = new PrintWriter(Files.newBufferedWriter(output))) {
            if (args.length == 2 && "--leakage-sweep".equals(args[1])) {
                leakageSweep(report);
                if (report.checkError()) {
                    throw new IOException("admission-lane sweep write failed");
                }
                return;
            }
            report.println("scenario,mode,seed,region,legit,legit_admitted,eligible_legit,eligible_legit_admitted,"
                    + "open_legit,open_legit_admitted,abuse,abuse_admitted,eligible_abuse,eligible_abuse_admitted,"
                    + "protected_permits,open_permits,excess_permits");
            run(true, report);
            if (report.checkError()) {
                throw new IOException("admission-lane report write failed");
            }
        }
    }

    private static void run(boolean full, PrintWriter report) {
        for (int trial = 0; trial < (full ? 3 : 1); trial++) {
            long seed = 93217L + trial * 1009L;
            for (Scenario scenario : Scenario.values()) {
                Result baseline = null;
                for (Mode mode : Mode.values()) {
                    if (mode.leakage > 0 && scenario != Scenario.FLOOD && scenario != Scenario.SPIKY_FLOOD) {
                        continue;
                    }
                    Result aggregate = new Result();
                    for (int region = 0; region < REGIONS.length; region++) {
                        Result result = replay(scenario, mode, seed, region, full);
                        aggregate.add(result);
                        if (report != null) {
                            printResult(report, scenario, mode, seed, REGIONS[region], result);
                        }
                    }
                    if (mode == Mode.SHARED) {
                        baseline = aggregate;
                    }
                    verify(scenario, mode, aggregate, baseline);
                    if (report != null) {
                        printResult(report, scenario, mode, seed, "all", aggregate);
                    }
                    System.out.printf(Locale.ROOT, "%s %s seed=%d legitimate=%d/%d eligible=%d/%d attack=%d/%d%n",
                            scenario, mode, seed, aggregate.legitAdmitted, aggregate.legit,
                            aggregate.eligibleLegitAdmitted, aggregate.eligibleLegit,
                            aggregate.abuseAdmitted, aggregate.abuse);
                }
            }
        }
    }

    private static void printResult(PrintWriter report, Scenario scenario, Mode mode, long seed, String region,
                                    Result r) {
        report.printf(Locale.ROOT, "%s,%s,%d,%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d%n",
                scenario, mode, seed, region, r.legit, r.legitAdmitted, r.eligibleLegit, r.eligibleLegitAdmitted,
                r.legit - r.eligibleLegit, r.legitAdmitted - r.eligibleLegitAdmitted, r.abuse, r.abuseAdmitted,
                r.eligibleAbuse, r.eligibleAbuseAdmitted, r.protectedPermits, r.openPermits, r.excessPermits);
    }

    private static void verify(Scenario scenario, Mode mode, Result result, Result baseline) {
        require(result.legitAdmitted + result.abuseAdmitted <= 12_040, "global aggregate envelope");
        require(result.legit == baseline.legit && result.abuse == baseline.abuse, "same offered trace");
        require(result.protectedPermits + result.openPermits + result.excessPermits
                == result.legitAdmitted + result.abuseAdmitted, "every admitted request charged one lane");
        if (scenario == Scenario.EXPECTED) {
            require(result.legitAdmitted >= result.legit * 0.98, "normal-load goodput");
        }
        if (scenario == Scenario.FLOOD || scenario == Scenario.SPIKY_FLOOD) {
            if (mode == Mode.RESERVED || mode == Mode.SHARED_EXCESS) {
                require(result.eligibleLegitAdmitted >= result.eligibleLegit * 0.98, "eligible reserve goodput");
                require(result.legitAdmitted >= result.legit * 0.90, "overall legitimate goodput");
                require(result.legitAdmitted >= baseline.legitAdmitted * 2, "reserve improves legitimate goodput");
            }
            if (mode.leakage > 0) {
                require(result.eligibleAbuse > 0, "leakage scenario exercised");
            }
        }
        if (scenario == Scenario.INDISTINGUISHABLE) {
            require(result.legitAdmitted >= result.legit * 0.95, "normal-profile legitimate goodput");
            require(result.abuseAdmitted >= result.abuse * 0.95, "indistinguishable labels are not detected");
        }
    }

    private static void leakageSweep(PrintWriter report) {
        report.println("seed,region,configured_leakage,legit,legit_admitted,eligible_legit,"
                + "eligible_legit_admitted,abuse,abuse_admitted,eligible_abuse,eligible_abuse_admitted");
        for (int trial = 0; trial < 3; trial++) {
            long seed = 93217L + trial * 1009L;
            for (double leakage : new double[] {0d, 0.00025d, 0.0005d, 0.001d, 0.0025d, 0.005d, 0.01d}) {
                Result total = new Result();
                for (int region = 0; region < REGIONS.length; region++) {
                    Result result = replay(Scenario.FLOOD, Mode.SHARED_EXCESS, seed, region, true, leakage);
                    total.add(result);
                    printLeakage(report, seed, REGIONS[region], leakage, result);
                }
                require(total.legit == 7200 && total.abuse == 2_400_000, "same offered trace in leakage sweep");
                require(total.legitAdmitted + total.abuseAdmitted <= 12_040, "sweep aggregate envelope");
                require(total.legitAdmitted + total.abuseAdmitted
                        == total.protectedPermits + total.openPermits + total.excessPermits, "sweep lane accounting");
                printLeakage(report, seed, "all", leakage, total);
            }
        }
    }

    private static void printLeakage(PrintWriter report, long seed, String region, double leakage, Result r) {
        report.printf(Locale.ROOT, "%d,%s,%.6f,%d,%d,%d,%d,%d,%d,%d,%d%n",
                seed, region, leakage, r.legit, r.legitAdmitted, r.eligibleLegit, r.eligibleLegitAdmitted,
                r.abuse, r.abuseAdmitted, r.eligibleAbuse, r.eligibleAbuseAdmitted);
    }

    private static Result replay(Scenario scenario, Mode mode, long seed, int region, boolean full) {
        return replay(scenario, mode, seed, region, full, mode.leakage);
    }

    private static Result replay(Scenario scenario, Mode mode, long seed, int region, boolean full, double leakage) {
        long regionSeed = seed + 100_003L * region;
        var benignShape = scenario == Scenario.BENIGN_SPIKY
                ? TrafficShapeExperiment.Shape.SPIKY : TrafficShapeExperiment.Shape.EXPECTED;
        int[] ordinary = TrafficShapeExperiment.counts(benignShape,
                120 * WEIGHTS[region] * SECONDS / 100, regionSeed + 1);
        boolean flooding = scenario == Scenario.FLOOD || scenario == Scenario.SPIKY_FLOOD;
        var floodShape = scenario == Scenario.SPIKY_FLOOD
                ? TrafficShapeExperiment.Shape.SPIKY : TrafficShapeExperiment.Shape.EXPECTED;
        int flood = flooding ? (full ? 2_400_000 : 180_000) * (region == 0 ? 80 : region == 1 ? 15 : 5) / 100 : 0;
        int[] extra = TrafficShapeExperiment.counts(floodShape, flood, regionSeed + 2);

        var engine = new RegionEngine(mode, region);
        var order = new SplittableRandom(regionSeed + 3);
        int ordinaryOrdinal = 0;
        int floodOrdinal = 0;
        for (int bin = 0; bin < BINS; bin++) {
            int a = ordinary[bin];
            int f = extra[bin];
            long now = (bin + 1L) * 10_000_000L;
            while (a + f > 0) {
                if (order.nextInt(a + f) < a) {
                    a--;
                    int ordinal = ordinaryOrdinal++;
                    int source = 1 + ordinal % 256;
                    // Indistinguishable control changes the labels, not observed metadata or eligibility.
                    boolean abuse = scenario == Scenario.INDISTINGUISHABLE && (ordinal & 1) == 0;
                    engine.process(abuse, signal(regionSeed, source) < 0.95, source, 1 + ordinal % 1024, now);
                } else {
                    f--;
                    int ordinal = floodOrdinal++;
                    int source = 1000 + ordinal % 65_536;
                    engine.process(true, signal(regionSeed, source) < leakage,
                            source, 2000 + ordinal % 65_536, now);
                }
            }
            if (bin % 100 == 0) {
                engine.gate.ingestClusterQps((ordinary[bin] + extra[bin]) * 100 + 1d, now);
                require(engine.gate.quotaShare(now) == engine.share, "demand cannot change allocation");
            }
        }
        require(engine.result.legitAdmitted + engine.result.abuseAdmitted <= Math.ceil(12_040 * engine.share),
                "regional aggregate envelope");
        return engine.result;
    }

    private static double signal(long seed, int source) {
        // Synthetic stable signal with a configurable confusion rate, not a production classifier.
        return (PrimitiveHotCache.mix((seed + 71) ^ source) >>> 11) * 0x1.0p-53;
    }

    private static AdmissionLanes.Lane lane(String name, double rate, double burst) {
        return new AdmissionLanes.Lane(new LimitPolicy(name, rate, burst, 60), 1L);
    }

    private static final class RegionEngine {
        private final RatebraidLimiter gate;
        private final RatebraidLimiter.AdmissionBatch batch;
        private final AdmissionLanes lanes;
        private final RatebraidLimiter.Budget root;
        private final RatebraidLimiter.Budget sourceBudget;
        private final RatebraidLimiter.Budget accountBudget;
        private final ExactBucket aggregate;
        private final ExactBucket sources;
        private final ExactBucket accounts;
        private final ExactBucket reserved;
        private final ExactBucket open;
        private final ExactBucket excess;
        private final Result result = new Result();
        private final double share;

        RegionEngine(Mode mode, int region) {
            share = PLAN.shareFor(REGIONS[region]);
            gate = RatebraidLimiter.builder().withStaticQuotaPlan(PLAN, REGIONS[region])
                    .withSketch(4, 65_536).withShardCapacity(4096).build();
            var parent = lane("anonymous", 200, 40);
            root = gate.bindPinned(parent.policy(), parent.canonicalKeyHash());
            sourceBudget = gate.bind(new LimitPolicy("source", 40, 16, 60));
            accountBudget = gate.bind(new LimitPolicy("account", 20, 10, 60));
            batch = gate.newBatch();
            aggregate = bucket(200, 40, 1);
            sources = bucket(40, 16, ID_SPACE);
            accounts = bucket(20, 10, ID_SPACE);
            if (mode == Mode.SHARED) {
                lanes = null;
                reserved = open = excess = null;
            } else {
                var r = lane("protected", 2 * mode.reserved, 40 * mode.reserved / 100);
                var o = lane("open", 2 * mode.open, 40 * mode.open / 100);
                var e = mode.excess == 0 ? null : lane("excess", 2 * mode.excess, 40 * mode.excess / 100);
                lanes = new AdmissionLanes(gate, parent, r, o, e);
                reserved = bucket(r.policy().limitPerSecond(), r.policy().burstTokens(), 1);
                open = bucket(o.policy().limitPerSecond(), o.policy().burstTokens(), 1);
                excess = e == null ? null : bucket(e.policy().limitPerSecond(), e.policy().burstTokens(), 1);
            }
            // Establish the same empty epoch for both lanes without issuing a permit.
            admit(false, 0, 0, 0);
            admit(true, 0, 0, 0);
        }

        private ExactBucket bucket(double rate, double burst, int keys) {
            return new ExactBucket(rate * share, Math.floor(burst * share), keys);
        }

        private boolean admit(boolean eligible, int source, int account, long now) {
            if (lanes == null) {
                batch.add(root, 1);
            } else {
                lanes.add(batch, eligible);
            }
            batch.add(sourceBudget, PrimitiveHotCache.mix(source));
            batch.add(accountBudget, PrimitiveHotCache.mix(account));
            return batch.checkNanos(now) == 0L;
        }

        void process(boolean abuse, boolean eligible, int source, int account, long now) {
            boolean allowed = admit(eligible, source, account, now);
            // Follow the actual chosen branch. No rejected request consumes shadow permits.
            boolean a = aggregate.prepare(0, now);
            boolean s = sources.prepare(source, now);
            boolean t = accounts.prepare(account, now);
            ExactBucket branch = null;
            if (lanes != null) {
                branch = batch.lastChoice() == RatebraidLimiter.AdmissionChoice.OVERFLOW
                        ? excess : eligible ? reserved : open;
                require(branch != null, "invalid branch selection");
                boolean b = branch.prepare(0, now);
                require(!allowed || b, "admitted outside exact lane envelope");
            }
            require(!allowed || a && s && t, "admitted outside exact mandatory envelope");
            if (allowed) {
                aggregate.commit(0);
                sources.commit(source);
                accounts.commit(account);
                if (branch != null) {
                    branch.commit(0);
                }
                if (branch != null && branch == excess) {
                    result.excessPermits++;
                } else if (branch != null && eligible) {
                    result.protectedPermits++;
                } else {
                    result.openPermits++;
                }
            }
            result.record(abuse, eligible, allowed);
        }
    }

    private static final class ExactBucket {
        private final double rate;
        private final double burst;
        private final double[] tokens;
        private final long[] last;

        ExactBucket(double rate, double burst, int keys) {
            this.rate = rate;
            this.burst = burst;
            tokens = new double[keys];
            last = new long[keys];
        }

        boolean prepare(int key, long now) {
            tokens[key] = Math.min(burst, tokens[key] + (now - last[key]) / 1_000_000_000d * rate);
            last[key] = now;
            return tokens[key] >= 1d - EPSILON;
        }

        void commit(int key) {
            tokens[key] = Math.max(0d, tokens[key] - 1d);
        }
    }

    private static final class Result {
        long legit;
        long legitAdmitted;
        long eligibleLegit;
        long eligibleLegitAdmitted;
        long abuse;
        long abuseAdmitted;
        long eligibleAbuse;
        long eligibleAbuseAdmitted;
        long protectedPermits;
        long openPermits;
        long excessPermits;

        void record(boolean isAbuse, boolean eligible, boolean allowed) {
            if (isAbuse) {
                abuse++;
                abuseAdmitted += allowed ? 1 : 0;
                eligibleAbuse += eligible ? 1 : 0;
                eligibleAbuseAdmitted += eligible && allowed ? 1 : 0;
            } else {
                legit++;
                legitAdmitted += allowed ? 1 : 0;
                eligibleLegit += eligible ? 1 : 0;
                eligibleLegitAdmitted += eligible && allowed ? 1 : 0;
            }
        }

        void add(Result r) {
            legit += r.legit;
            legitAdmitted += r.legitAdmitted;
            eligibleLegit += r.eligibleLegit;
            eligibleLegitAdmitted += r.eligibleLegitAdmitted;
            abuse += r.abuse;
            abuseAdmitted += r.abuseAdmitted;
            eligibleAbuse += r.eligibleAbuse;
            eligibleAbuseAdmitted += r.eligibleAbuseAdmitted;
            protectedPermits += r.protectedPermits;
            openPermits += r.openPermits;
            excessPermits += r.excessPermits;
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}

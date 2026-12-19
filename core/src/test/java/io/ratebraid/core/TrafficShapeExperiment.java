package io.ratebraid.core;

import io.ratebraid.core.adaptive.StaticQuotaPlan;
import io.ratebraid.core.policy.CompiledPolicySet;
import io.ratebraid.core.policy.KeyDimension;
import io.ratebraid.core.policy.KeyHasher;
import io.ratebraid.core.policy.LimitPolicy;
import io.ratebraid.core.policy.PolicyContext;
import io.ratebraid.core.policy.PolicyMatcher;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-process logical-clock replay. No network, target URL, application payload,
 * real identity or request generator outside this JVM is involved.
 */
public final class TrafficShapeExperiment {

    private static final long SECOND = 1_000_000_000L;
    private static final int BINS_PER_SECOND = 100;
    private static final int SECONDS = 60;
    private static final int BINS = SECONDS * BINS_PER_SECOND;
    private static final int ID_SPACE = 70_000;
    private static final int SAMPLE_CAPACITY = 4096;
    private static final double EPSILON = 1e-7;
    private static final String[] REGION_NAMES = {"a", "b", "c"};
    private static final int[] WEIGHTS = {50, 30, 20};
    private static final String[] LABELS = {"verified_legitimate", "anonymous_legitimate",
        "attack_anonymous", "attack_verified"};
    private static final StaticQuotaPlan PLAN = StaticQuotaPlan.weighted(Map.of("a", 5L, "b", 3L, "c", 2L));

    // Independent global rate/burst budgets. Class aggregates sum to 1000/s
    // and 200 burst tokens before conservative per-member rounding.
    private static final double[] RATES = {800, 50, 20, 200, 40, 20};
    private static final double[] BURSTS = {160, 10, 10, 40, 16, 10};
    private static final String[] CLASS_NAMES = {"verified", "anonymous"};
    private static final List<LimitPolicy> POLICIES = policies();

    private TrafficShapeExperiment() {
    }

    enum Shape {
        EXPECTED, SPIKY, WEIBULL, LOG_NORMAL, STUDENT_T
    }

    enum Scenario {
        EXPECTED(Shape.EXPECTED),
        SPIKY(Shape.SPIKY),
        WEIBULL(Shape.WEIBULL),
        LOG_NORMAL(Shape.LOG_NORMAL),
        STUDENT_T(Shape.STUDENT_T),
        DOS_HIGH(Shape.EXPECTED),
        DOS_EXPECTED(Shape.EXPECTED),
        DOS_IN_PROFILE(Shape.EXPECTED),
        DDOS_HIGH(Shape.EXPECTED),
        DDOS_HIGH_SPIKY(Shape.EXPECTED),
        DDOS_EXPECTED(Shape.EXPECTED),
        DDOS_EXPECTED_VERIFIED(Shape.EXPECTED);

        private final Shape benignShape;

        Scenario(Shape benignShape) {
            this.benignShape = benignShape;
        }
    }

    enum Mode {
        BOUND_CORE(false, false), COMPILED_SCOPES(true, false),
        ADAPTIVE_ESCROW_BOUND(false, true), ADAPTIVE_ESCROW_COMPILED(true, true);

        final boolean compiled;
        final boolean escrow;

        Mode(boolean compiled, boolean escrow) {
            this.compiled = compiled;
            this.escrow = escrow;
        }
    }

    /** Small deterministic regression on both entry paths; full suite is a Gradle JavaExec. */
    public static void smoke() {
        runSuite(false, null);
    }

    public static void main(String[] args) throws IOException {
        boolean full = args.length > 0 && "--full".equals(args[0]);
        if (!full || args.length < 2) {
            runSuite(full, null);
            return;
        }
        Path output = Path.of(args[1]);
        Files.createDirectories(output.toAbsolutePath().getParent());
        try (PrintWriter report = new PrintWriter(Files.newBufferedWriter(output))) {
            report.println("scenario,seed,mode,region,traffic,share,offered,admitted,ideal_admitted,"
                    + "policy_denied,conservative_denied,unsafe_admitted,mean_rps,peak_10ms_rps,"
                    + "p99_10ms_rps,latency_samples,p50_ns,p95_ns,p99_ns");
            runSuite(true, report);
            if (report.checkError()) {
                throw new IOException("traffic-shape report write failed");
            }
        }
    }

    private static void runSuite(boolean full, PrintWriter report) {
        verifyShapes();
        int seeds = full ? 3 : 1;
        for (Mode mode : Mode.values()) {
            // Run three trace seeds in the lower-level engine, and the same first
            // trace through the compiled HMAC/predicate/composition path.
            int repetitions = mode == Mode.BOUND_CORE ? seeds : 1;
            for (int trial = 0; trial < repetitions; trial++) {
                long seed = 93217L + trial * 1009L;
                Result baseline = null;
                for (Scenario scenario : Scenario.values()) {
                    Result result = replay(scenario, seed, mode, full, report);
                    if (scenario == Scenario.EXPECTED) {
                        baseline = result;
                    }
                    result.print(scenario, seed, mode);
                    verify(scenario, result, baseline);
                }
            }
        }
    }

    private static List<LimitPolicy> policies() {
        LimitPolicy[] policies = new LimitPolicy[RATES.length];
        for (int i = 0; i < policies.length; i++) {
            String classification = CLASS_NAMES[i / 3];
            KeyDimension dimension = switch (i % 3) {
                case 0 -> KeyDimension.policy();
                case 1 -> KeyDimension.attribute("source");
                default -> KeyDimension.attribute("account");
            };
            policies[i] = new LimitPolicy(classification + "-" + i % 3, RATES[i], BURSTS[i], 60,
                    PolicyMatcher.scoped(c -> classification.equals(c.attribute("class")), List.of(dimension)));
        }
        return List.of(policies);
    }

    private static void verifyShapes() {
        int total = 60_000;
        int[] expected = counts(Shape.EXPECTED, total, 42L);
        int expectedPeak = Arrays.stream(expected).max().orElseThrow();
        for (Shape shape : Shape.values()) {
            int[] bins = counts(shape, total, 42L);
            require(Arrays.stream(bins).sum() == total, "shape event count");
            require(Arrays.stream(bins).min().orElseThrow() >= 0, "negative intensity");
            require(Arrays.equals(bins, counts(shape, total, 42L)), "non-reproducible trace");
            if (shape != Shape.EXPECTED) {
                require(Arrays.stream(bins).max().orElseThrow() > expectedPeak, "shape lacks a burst");
            }
        }
    }

    /** Nonnegative bin intensity weights, normalized to exactly the requested event count. */
    static int[] counts(Shape shape, int total, long seed) {
        SplittableRandom random = new SplittableRandom(seed);
        double[] weights = new double[BINS];
        double sum = 0;
        for (int i = 0; i < BINS; i++) {
            double weight = switch (shape) {
                case EXPECTED -> Math.max(0.1, 1 + 0.2 * normal(random));
                case SPIKY -> i % 300 < 10 ? 8.0 : 0.4;
                case WEIBULL -> Math.pow(-Math.log1p(-random.nextDouble()), 1 / 0.65);
                case LOG_NORMAL -> Math.exp(1.3 * normal(random) - 1.3 * 1.3 / 2);
                case STUDENT_T -> {
                    double x = normal(random);
                    double y = normal(random);
                    double z = normal(random);
                    double chiSquare = x * x + y * y + z * z;
                    // Fold the signed t(3) variable to a nonnegative intensity.
                    yield 0.1 + Math.abs(normal(random) / Math.sqrt(Math.max(chiSquare, 1e-15) / 3));
                }
            };
            weights[i] = weight;
            sum += weight;
        }
        int[] counts = new int[BINS];
        double cumulative = 0;
        int assigned = 0;
        for (int i = 0; i < BINS; i++) {
            cumulative += weights[i];
            int due = i == BINS - 1 ? total : Math.min(total, (int) Math.floor(total * cumulative / sum));
            counts[i] = due - assigned;
            assigned = due;
        }
        return counts;
    }

    private static double normal(SplittableRandom random) {
        double radius = Math.sqrt(-2 * Math.log(Math.max(random.nextDouble(), Double.MIN_NORMAL)));
        return radius * Math.cos(2 * Math.PI * random.nextDouble());
    }

    private static int floodTotal(Scenario scenario, int region, boolean full) {
        return switch (scenario) {
            case DOS_HIGH -> region == 0 ? (full ? 600_000 : 120_000) : 0;
            case DDOS_HIGH, DDOS_HIGH_SPIKY -> (full ? 2_400_000 : 180_000)
                    * (region == 0 ? 80 : region == 1 ? 15 : 5) / 100;
            default -> 0;
        };
    }

    private static Result replay(Scenario scenario, long seed, Mode mode, boolean full, PrintWriter report) {
        Region[] regions = new Region[REGION_NAMES.length];
        for (int i = 0; i < regions.length; i++) {
            regions[i] = new Region(i, scenario, seed, mode, full);
        }
        for (int bin = 0; bin < BINS; bin++) {
            // One timestamp for all events within a 10 ms bin deliberately tests
            // microbursts. Interleave labels without preferential order.
            long now = (bin + 1L) * (SECOND / BINS_PER_SECOND);
            for (Region region : regions) {
                region.runBin(bin, now);
                if (bin % BINS_PER_SECOND == 0) {
                    region.observeDemand(bin, now);
                }
            }
        }
        Result result = new Result();
        for (Region region : regions) {
            region.collect(result, report, scenario, seed, mode);
        }
        return result;
    }

    private static final class Region {
        private final int region;
        private final Scenario scenario;
        private final int[] verified;
        private final int[] anonymous;
        private final int[] flood;
        private final SplittableRandom order;
        private final Stats[] stats = new Stats[LABELS.length];
        private final double share;
        private final RatebraidLimiter engine;
        private final RatebraidLimiter.Budget[] budgets;
        private final RatebraidLimiter.AdmissionBatch[] batches;
        private final CompiledPolicySet.AdmissionSession[] sessions;
        private final AtomicLong clock = new AtomicLong();
        private final boolean escrow;
        private final Oracle shadow;
        private final Oracle ideal;
        private int verifiedOrdinal;
        private int anonymousOrdinal;
        private int floodOrdinal;
        private long observableTrace;

        Region(int region, Scenario scenario, long seed, Mode mode, boolean full) {
            this.region = region;
            this.scenario = scenario;
            escrow = mode.escrow;
            share = PLAN.shareFor(REGION_NAMES[region]);
            long regionSeed = seed + 100_003L * region;
            // Keep benign input identical in attack and EXPECTED control traces.
            verified = counts(scenario.benignShape, 800 * WEIGHTS[region] * SECONDS * 7 / 1000, regionSeed);
            anonymous = counts(scenario.benignShape, 200 * WEIGHTS[region] * SECONDS * 6 / 1000, regionSeed + 1);
            Shape floodShape = scenario == Scenario.DDOS_HIGH_SPIKY ? Shape.SPIKY : Shape.EXPECTED;
            flood = counts(floodShape, floodTotal(scenario, region, full), regionSeed + 2);
            order = new SplittableRandom(regionSeed + 3);
            for (int i = 0; i < stats.length; i++) {
                stats[i] = new Stats(regionSeed + 4 + i);
            }
            var builder = RatebraidLimiter.builder().withPolicies(POLICIES)
                    .withStaticQuotaPlan(PLAN, REGION_NAMES[region]).withShardCapacity(4096).withSketch(4, 65_536);
            boolean coalesced = Boolean.getBoolean("ratebraid.coalescedReplay");
            boolean conservation = Boolean.getBoolean("ratebraid.conservationReplay");
            if (conservation || Boolean.getBoolean("ratebraid.fixedReplay")) {
                builder.withConservationLedger();
            }
            if (escrow) {
                if (Boolean.getBoolean("ratebraid.incrementalReplay")) {
                    builder.withIncrementalEscrow(4);
                } else if (Boolean.getBoolean("ratebraid.gatedReplay")) {
                    builder.withGatedEscrow(4);
                } else if (coalesced) {
                    builder.withCoalescedEscrow(4);
                } else if (conservation) {
                    builder.withConservationEscrow(4);
                } else {
                    builder.withLocalEscrow(4, 16, true);
                }
                builder.withEscrowClock(clock::get);
            }
            engine = builder.build();
            int workers = escrow ? 4 : 1;
            if (!mode.compiled) {
                budgets = new RatebraidLimiter.Budget[POLICIES.size()];
                for (int i = 0; i < budgets.length; i++) {
                    budgets[i] = i % 3 == 0 ? engine.bindPinned(POLICIES.get(i), 1L) : engine.bind(POLICIES.get(i));
                }
                batches = new RatebraidLimiter.AdmissionBatch[workers];
                for (int w = 0; w < workers; w++) {
                    batches[w] = escrow ? engine.newBatch(w) : engine.newBatch();
                }
                sessions = null;
            } else {
                budgets = null;
                batches = null;
                sessions = new CompiledPolicySet.AdmissionSession[workers];
                var plan = CompiledPolicySet.of(POLICIES).admissionPlan(engine, new KeyHasher("synthetic-test"));
                for (int w = 0; w < workers; w++) {
                    sessions[w] = escrow ? plan.newSession(w) : plan.newSession();
                }
            }
            // Establish a common zero-permit epoch without granting anything.
            admit(0, 0, 0, 0);
            admit(1, 0, 0, 0);
            shadow = new Oracle(share);
            ideal = new Oracle(share);
        }

        void runBin(int bin, long now) {
            clock.set(now);
            int v = verified[bin];
            int a = anonymous[bin];
            int f = flood[bin];
            while (v + a + f > 0) {
                int next = order.nextInt(v + a + f);
                if (next < v) {
                    v--;
                    int ordinal = verifiedOrdinal++;
                    int label = scenario == Scenario.DDOS_EXPECTED_VERIFIED && (ordinal & 1) == 0 ? 3 : 0;
                    process(0, label, ordinarySource(ordinal), ordinaryAccount(ordinal), bin, now);
                } else if (next < v + a) {
                    a--;
                    int ordinal = anonymousOrdinal++;
                    boolean dos = region == 0 && (scenario == Scenario.DOS_EXPECTED && (ordinal & 1) == 0
                            || scenario == Scenario.DOS_IN_PROFILE && ordinal % 20 == 0);
                    boolean ddos = scenario == Scenario.DDOS_EXPECTED && (ordinal & 1) == 0;
                    // At exactly the expected regional offered load, only the
                    // single-source case changes an observable input. Distributed
                    // expected-volume labels are never supplied to the limiter.
                    process(1, dos || ddos ? 2 : 1, dos ? 40_000 : ordinarySource(ordinal),
                            ordinaryAccount(ordinal), bin, now);
                } else {
                    f--;
                    int ordinal = floodOrdinal++;
                    int source = scenario == Scenario.DOS_HIGH ? 40_000 : 1000 + ordinal % 65_536;
                    int account = 2000 + ordinal % 65_536;
                    process(1, 2, source, account, bin, now);
                }
            }
        }

        private static int ordinarySource(int ordinal) {
            return 1 + ordinal % 256;
        }

        private static int ordinaryAccount(int ordinal) {
            return 1 + ordinal % 1024;
        }

        private boolean admit(int trafficClass, int source, int account, long now) {
            int worker = 0;
            if (escrow) {
                // Observable tuple only: 95% worker skew, migrating every five seconds.
                long hash = PrimitiveHotCache.mix(((long) source << 32) ^ account);
                worker = Math.floorMod(hash, 100L) < 95 ? (int) (now / (5 * SECOND) % 4)
                        : (int) (hash & 3);
            }
            if (sessions != null) {
                // Inputs are synthetic metadata; class is trusted by the policy.
                var context = new PolicyContext(null, "/synthetic", Map.of("class", CLASS_NAMES[trafficClass],
                        "source", Integer.toString(source), "account", Integer.toString(account)));
                return sessions[worker].checkNanos(context, now) == 0;
            }
            int offset = trafficClass * 3;
            var batch = batches[worker];
            batch.add(budgets[offset], 1L);
            batch.add(budgets[offset + 1], PrimitiveHotCache.mix(source));
            batch.add(budgets[offset + 2], PrimitiveHotCache.mix(account));
            return batch.checkNanos(now) == 0;
        }

        private void process(int trafficClass, int label, int source, int account, int bin, long now) {
            // Hash only observable inputs, not ground-truth labels, to validate
            // the indistinguishable distributed controls against EXPECTED.
            observableTrace = PrimitiveHotCache.mix(observableTrace ^ now);
            observableTrace = PrimitiveHotCache.mix(observableTrace ^ ((long) trafficClass << 48)
                    ^ ((long) source << 24) ^ account);
            Stats stat = stats[label];
            boolean sample = (stat.offered & 15) == 0;
            long start = sample ? System.nanoTime() : 0;
            boolean accepted = admit(trafficClass, source, account, now);
            if (sample) {
                stat.sample(System.nanoTime() - start);
            }
            boolean wouldAllow = shadow.prepare(trafficClass, source, account, now);
            boolean idealAllows = ideal.prepare(trafficClass, source, account, now);
            if (idealAllows) {
                ideal.commit(trafficClass, source, account);
            }
            if (accepted && wouldAllow) {
                shadow.commit(trafficClass, source, account);
            }
            stat.record(bin, accepted, wouldAllow, idealAllows);
            if (accepted && !wouldAllow) {
                throw new AssertionError("admitted outside exact atomic envelope: " + scenario + " region="
                        + REGION_NAMES[region] + " class=" + trafficClass + " bin=" + bin);
            }
        }

        void observeDemand(int bin, long now) {
            // Offered-load telemetry must not modify the fixed deployment share.
            double hint = (verified[bin] + anonymous[bin] + flood[bin]) * BINS_PER_SECOND + 1d;
            engine.ingestClusterQps(hint, now);
            require(engine.quotaShare(now) == share, "offered demand changed allocation");
        }

        void collect(Result result, PrintWriter report, Scenario scenario, long seed, Mode mode) {
            long total = 0;
            result.observableTraces[region] = observableTrace;
            for (int i = 0; i < stats.length; i++) {
                Stats stat = stats[i];
                total += stat.admitted;
                result.add(region, i, stat);
                if (report != null && stat.offered > 0) {
                    stat.write(report, scenario, seed, mode, REGION_NAMES[region], LABELS[i], share);
                }
            }
            require(total <= Math.ceil(1000 * share * SECONDS + 200 * share), "regional horizon envelope");
        }
    }

    /** Exact token buckets for an isolated class aggregate, source, and account. */
    private static final class Oracle {
        private final ExactBucket[] buckets = new ExactBucket[RATES.length];

        Oracle(double share) {
            for (int i = 0; i < buckets.length; i++) {
                buckets[i] = new ExactBucket(i % 3 == 0 ? 1 : ID_SPACE,
                        RATES[i] * share, Math.floor(Math.floor(BURSTS[i]) * share));
            }
        }

        boolean prepare(int trafficClass, int source, int account, long now) {
            int offset = trafficClass * 3;
            // Refresh all buckets, even if one lacks a permit; no debit until commit.
            boolean aggregate = buckets[offset].refresh(0, now);
            boolean sourceAllows = buckets[offset + 1].refresh(source, now);
            boolean accountAllows = buckets[offset + 2].refresh(account, now);
            return aggregate && sourceAllows && accountAllows;
        }

        void commit(int trafficClass, int source, int account) {
            int offset = trafficClass * 3;
            buckets[offset].debit(0);
            buckets[offset + 1].debit(source);
            buckets[offset + 2].debit(account);
        }
    }

    private static final class ExactBucket {
        private final double[] tokens;
        private final long[] last;
        private final double rate;
        private final double burst;

        ExactBucket(int keys, double rate, double burst) {
            tokens = new double[keys];
            last = new long[keys];
            this.rate = rate;
            this.burst = burst;
        }

        boolean refresh(int key, long now) {
            tokens[key] = Math.min(burst, tokens[key] + (now - last[key]) / 1_000_000_000d * rate);
            last[key] = now;
            return tokens[key] >= 1d - EPSILON;
        }

        void debit(int key) {
            tokens[key] = Math.max(0d, tokens[key] - 1d);
        }
    }

    private static final class Stats {
        private final int[] bins = new int[BINS];
        private final long[] latency = new long[SAMPLE_CAPACITY];
        private final SplittableRandom random;
        private long offered;
        private long admitted;
        private long ideal;
        private long policyDenied;
        private long conservativeDenied;
        private long unsafe;
        private long samples;

        Stats(long seed) {
            random = new SplittableRandom(seed);
        }

        void sample(long nanos) {
            long index = samples++;
            if (index < latency.length) {
                latency[(int) index] = nanos;
            } else {
                long replacement = random.nextLong(samples);
                if (replacement < latency.length) {
                    latency[(int) replacement] = nanos;
                }
            }
        }

        void record(int bin, boolean accepted, boolean shadowAllows, boolean idealAllows) {
            bins[bin]++;
            offered++;
            if (accepted) {
                admitted++;
                if (!shadowAllows) {
                    unsafe++;
                }
            } else if (shadowAllows) {
                conservativeDenied++;
            } else {
                policyDenied++;
            }
            if (idealAllows) {
                ideal++;
            }
        }

        void write(PrintWriter report, Scenario scenario, long seed, Mode mode, String region,
                   String label, double share) {
            int retained = (int) Math.min(samples, latency.length);
            Arrays.sort(latency, 0, retained);
            int[] sorted = bins.clone();
            Arrays.sort(sorted);
            report.printf(Locale.ROOT, "%s,%d,%s,%s,%s,%.9f,%d,%d,%d,%d,%d,%d,%.3f,%d,%d,%d,%d,%d,%d%n",
                    scenario, seed, mode, region, label, share, offered, admitted, ideal, policyDenied,
                    conservativeDenied, unsafe, (double) offered / SECONDS, sorted[BINS - 1] * BINS_PER_SECOND,
                    sorted[(int) Math.ceil(BINS * 0.99) - 1] * BINS_PER_SECOND, retained,
                    percentile(retained, 0.50), percentile(retained, 0.95), percentile(retained, 0.99));
        }

        private long percentile(int size, double quantile) {
            return size == 0 ? 0 : latency[(int) Math.ceil(quantile * size) - 1];
        }
    }

    private static final class Result {
        private final long[] offered = new long[LABELS.length];
        private final long[] admitted = new long[LABELS.length];
        private final long[] ideal = new long[LABELS.length];
        private final long[] falseDenied = new long[LABELS.length];
        private final long[][] regionOffered = new long[REGION_NAMES.length][LABELS.length];
        private final long[][] regionAdmitted = new long[REGION_NAMES.length][LABELS.length];
        private final int[][] combinedBins = new int[REGION_NAMES.length][BINS];
        private final long[] observableTraces = new long[REGION_NAMES.length];

        void add(int region, int label, Stats stat) {
            offered[label] += stat.offered;
            admitted[label] += stat.admitted;
            ideal[label] += stat.ideal;
            falseDenied[label] += stat.conservativeDenied;
            regionOffered[region][label] = stat.offered;
            regionAdmitted[region][label] = stat.admitted;
            for (int bin = 0; bin < BINS; bin++) {
                combinedBins[region][bin] += stat.bins[bin];
            }
            require(stat.unsafe == 0, "unsafe admission");
            require(stat.offered == stat.admitted + stat.policyDenied + stat.conservativeDenied,
                    "accounting mismatch");
        }

        void print(Scenario scenario, long seed, Mode mode) {
            System.out.printf(Locale.ROOT, "%s seed=%d mode=%s verified=%d/%d (ideal=%d) "
                            + "anonymous=%d/%d (ideal=%d) attack=%d/%d (ideal=%d) conservative=%d%n",
                    scenario, seed, mode, admitted[0], offered[0], ideal[0], admitted[1], offered[1], ideal[1],
                    admitted[2] + admitted[3], offered[2] + offered[3], ideal[2] + ideal[3],
                    Arrays.stream(falseDenied).sum());
        }
    }

    private static void verify(Scenario scenario, Result result, Result baseline) {
        long offered = Arrays.stream(result.offered).sum();
        long admitted = Arrays.stream(result.admitted).sum();
        require(admitted <= 60_200, "global horizon envelope");
        // A conservative boundary rejection can repeat within a simultaneous
        // burst. Count each occurrence, but gate on net reference goodput;
        // multiple labels competing for the same permit can exchange admissions.
        long ideal = Arrays.stream(result.ideal).sum();
        require(admitted >= ideal * 0.99, "more than 1% net reference goodput loss");
        require(result.admitted[0] + result.admitted[3] >= (result.ideal[0] + result.ideal[3]) * 0.99,
                "verified class net reference goodput loss");
        require(result.admitted[1] + result.admitted[2] >= (result.ideal[1] + result.ideal[2]) * 0.99,
                "anonymous class net reference goodput loss");
        if (scenario == Scenario.EXPECTED) {
            require(result.admitted[0] >= result.offered[0] * 0.99, "normal verified goodput");
        }
        if (scenario == Scenario.DOS_HIGH || scenario == Scenario.DDOS_HIGH
                || scenario == Scenario.DDOS_HIGH_SPIKY) {
            require(result.offered[2] > 10 * result.admitted[2], "significant load not contained");
            for (int region = 0; region < REGION_NAMES.length; region++) {
                require(result.regionOffered[region][0] == baseline.regionOffered[region][0],
                        "verified control trace differs");
                require(result.regionAdmitted[region][0] >= baseline.regionAdmitted[region][0] * 0.995,
                        "anonymous flood degraded verified reserve");
            }
        }
        if (scenario == Scenario.DOS_EXPECTED || scenario == Scenario.DOS_IN_PROFILE
                || scenario == Scenario.DDOS_EXPECTED || scenario == Scenario.DDOS_EXPECTED_VERIFIED) {
            require(offered == Arrays.stream(baseline.offered).sum(), "normal-looking total volume changed");
            require(Arrays.deepEquals(result.combinedBins, baseline.combinedBins),
                    "normal-looking per-region 10ms offered trace changed");
            require(result.offered[2] + result.offered[3] > 0, "no attack labels");
            if (scenario == Scenario.DDOS_EXPECTED || scenario == Scenario.DDOS_EXPECTED_VERIFIED) {
                require(Arrays.equals(result.observableTraces, baseline.observableTraces),
                        "indistinguishable observable trace changed");
            }
            if (scenario == Scenario.DOS_EXPECTED) {
                require(result.admitted[2] < 0.85 * result.offered[2], "single-source budget not exercised");
            } else {
                // This is a negative control: indistinguishable, in-quota work
                // must not be claimed as detected merely because it was labeled attack.
                require(result.admitted[2] + result.admitted[3] >= 0.95 * (result.offered[2] + result.offered[3]),
                        "in-profile negative control unexpectedly throttled");
            }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}

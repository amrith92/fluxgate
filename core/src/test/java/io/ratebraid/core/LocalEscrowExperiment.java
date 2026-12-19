package io.ratebraid.core;

import io.ratebraid.core.policy.LimitPolicy;

import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/** Synthetic in-process traffic; no external target. Compare identical offered events. */
public final class LocalEscrowExperiment {
    private final int workers;
    private final int periodMs;
    private static final int INCREMENTAL = 5016;
    private static final int GATED = 4016;
    private static final int COALESCED = 3016;
    private static final boolean HOLDOUT = Boolean.getBoolean("ratebraid.holdout");
    private static final long[] EXTRA_SEEDS = {701, 1301, 1901, 2501, 3101, 3701, 4301, 4901, 5501, 6101};
    private static final int DURATION_MS = 20_000;
    private static final int[] RECLAIM = {0, 4, 16, 1000, 1016};
    private static final List<LocalPermitEscrow.Budget> BUDGETS = List.of(
            new LocalPermitEscrow.Budget("root", 400, 80),
            new LocalPermitEscrow.Budget("protected", 300, 60),
            new LocalPermitEscrow.Budget("open", 100, 20));

    private LocalEscrowExperiment(int workers, int periodMs) {
        this.workers = workers;
        this.periodMs = periodMs;
    }

    private enum Shape { BALANCED, SKEWED, MIGRATING, SPIKY, OPEN_FLOOD, INDISTINGUISHABLE }

    private record Event(long nanos, int worker, boolean legit, boolean eligible) {
    }

    private List<Event> trace(Shape shape, long seed) {
        var random = new Random(seed);
        var events = new ArrayList<Event>();
        var tick = new ArrayList<Event>();
        for (int ms = 0; ms < DURATION_MS; ms++) {
            long now = ms * 1_000_000L;
            boolean spike = shape == Shape.SPIKY && ms % 2000 < 200;
            int hot = shape == Shape.MIGRATING ? ms / periodMs % workers : 0;
            // 200/s eligible + 50/s open legitimate; spiky periods add 300/s legitimate.
            if (random.nextDouble() < (spike ? 0.5 : 0.2)) {
                tick.add(new Event(now, worker(shape, random, hot), true, true));
            }
            if (random.nextDouble() < 0.05) {
                tick.add(new Event(now, worker(shape, random, hot), true, false));
            }
            int attack = shape == Shape.OPEN_FLOOD ? 6 : 0;
            if (shape == Shape.INDISTINGUISHABLE && random.nextDouble() < 0.05) {
                attack = 1; // expected-volume attack sharing the open lane.
            }
            for (int i = 0; i < attack; i++) {
                tick.add(new Event(now, worker(shape, random, hot), false, false));
            }
            Collections.shuffle(tick, random);
            events.addAll(tick);
            tick.clear();
        }
        return events;
    }

    private int worker(Shape shape, Random random, int hot) {
        if (shape != Shape.BALANCED && random.nextInt(100) < 95) {
            return hot;
        }
        return random.nextInt(workers);
    }

    // Same event stream and independent shadow for standalone and integrated escrow.
    private interface Driver {
        boolean acquire(Event event);

        List<LocalPermitEscrow.Stats> stats();

        SynchronizationAudit audit();
    }

    private Driver standalone(SynchronizationAudit.Clock clock, int mode, boolean audit) {
        // Negative modes are shared/fixed; >= 1000 selects adaptive ownership; 2000 conservation.
        LocalPermitEscrow[] pools = new LocalPermitEscrow[mode == -2 ? workers : 1];
        var localDefs = BUDGETS.stream().map(b -> new LocalPermitEscrow.Budget(
                b.id(), b.permitsPerSecond() / workers, b.burst() / workers)).toList();
        for (int i = 0; i < pools.length; i++) {
            pools[i] = new LocalPermitEscrow(mode < 0 ? 1 : workers, Math.max(mode % 1000, 0),
                    mode >= 1000, mode == 2000, mode == COALESCED, mode == GATED, mode == INCREMENTAL,
                    mode == -2 ? localDefs : BUDGETS, clock);
        }
        if (audit) {
            clock.inspect(pools[0]::exclusiveCount);
        }
        var eligible = new LocalPermitEscrow.Composition[pools.length];
        var open = new LocalPermitEscrow.Composition[pools.length];
        for (int i = 0; i < pools.length; i++) {
            eligible[i] = pools[i].compose("root", "protected");
            open[i] = pools[i].compose("root", "open");
        }
        return new Driver() {
            public boolean acquire(Event event) {
                int index = mode == -2 ? event.worker() : 0;
                var plan = event.eligible() ? eligible[index] : open[index];
                return pools[index].worker(mode < 0 ? 0 : event.worker()).tryAcquire(plan);
            }

            public List<LocalPermitEscrow.Stats> stats() {
                return java.util.Arrays.stream(pools).map(LocalPermitEscrow::stats).toList();
            }

            public SynchronizationAudit audit() {
                return audit ? new SynchronizationAudit(workers, BUDGETS.size(), mode == 2000,
                        mode == GATED || mode == INCREMENTAL,
                        pools[0]::balances, pools[0]::stats, pools[0]::workerVisits) : null;
            }
        };
    }

    private Driver integrated(SynchronizationAudit.Clock clock, int mode) {
        var builder = RatebraidLimiter.builder().withEmptyStart(true).withEscrowClock(clock)
                .withMaxPolicies(BUDGETS.size()).withPolicies(List.of());
        var gate = switch (mode) {
            case 2000 -> builder.withConservationEscrow(workers).build();
            case INCREMENTAL -> builder.withIncrementalEscrow(workers).build();
            case GATED -> builder.withGatedEscrow(workers).build();
            case COALESCED -> builder.withCoalescedEscrow(workers).build();
            default -> builder.withLocalEscrow(workers, 16, true).build();
        };
        var budgets = new RatebraidLimiter.Budget[BUDGETS.size()];
        for (int i = 0; i < budgets.length; i++) {
            var b = BUDGETS.get(i);
            budgets[i] = gate.bindPinned(new LimitPolicy(b.id(), b.permitsPerSecond(), b.burst(), 60), 1);
            if (!budgets[i].isEscrowed(1)) {
                LocalPermitEscrowHarness.require(budgets[i].checkNanos(1, 0) > 0, "scalar warmup granted credit");
            }
        }
        clock.inspect(gate::escrowExclusiveCount);
        var batches = new RatebraidLimiter.AdmissionBatch[workers];
        for (int i = 0; i < workers; i++) {
            batches[i] = gate.newBatch(i);
        }
        return new Driver() {
            public boolean acquire(Event event) {
                var batch = batches[event.worker()];
                batch.add(budgets[0], 1);
                batch.add(budgets[event.eligible() ? 1 : 2], 1);
                return batch.checkNanos(event.nanos()) == 0;
            }

            public List<LocalPermitEscrow.Stats> stats() {
                return List.of(gate.escrowStats());
            }

            public SynchronizationAudit audit() {
                return new SynchronizationAudit(workers, BUDGETS.size(), mode == 2000,
                        mode == GATED || mode == INCREMENTAL,
                        gate::escrowBalances, gate::escrowStats, gate::escrowWorkerVisits);
            }
        };
    }

    private void replay(PrintWriter out, Shape shape, long seed, List<Event> trace, int mode,
                        boolean audit, boolean integrated) {
        var clock = new SynchronizationAudit.Clock();
        Driver driver = integrated ? integrated(clock, mode) : standalone(clock, mode, audit);
        // Exact shared shadow, independent of split/reclaim. Debit only actual successful requests.
        long[] credit = new long[3];
        long last = 0;
        long legit = 0;
        long legitAdmitted = 0;
        long protectedOffered = 0;
        long protectedAdmitted = 0;
        long openOffered = 0;
        long openAdmitted = 0;
        long abuse = 0;
        long abuseAdmitted = 0;
        var work = driver.audit();
        for (Event event : trace) {
            clock.set(event.nanos());
            for (int b = 0; b < credit.length; b++) {
                var budget = BUDGETS.get(b);
                credit[b] = Math.min(budget.burst() * LocalPermitEscrow.ONE,
                        credit[b] + (event.nanos() - last) * budget.permitsPerSecond());
            }
            last = event.nanos();
            boolean allowed = driver.acquire(event);
            if (work != null) {
                work.observe(clock, event.worker(), event.eligible() ? 1 : 2, allowed);
            }
            if (allowed) {
                int b = event.eligible() ? 1 : 2;
                LocalPermitEscrowHarness.require(credit[0] >= LocalPermitEscrow.ONE
                        && credit[b] >= LocalPermitEscrow.ONE, "traffic replay exceeded shared envelope");
                credit[0] -= LocalPermitEscrow.ONE;
                credit[b] -= LocalPermitEscrow.ONE;
            }
            if (event.legit()) {
                legit++;
                legitAdmitted += allowed ? 1 : 0;
                if (event.eligible()) {
                    protectedOffered++;
                    protectedAdmitted += allowed ? 1 : 0;
                } else {
                    openOffered++;
                    openAdmitted += allowed ? 1 : 0;
                }
            } else {
                abuse++;
                abuseAdmitted += allowed ? 1 : 0;
            }
        }
        long fast = 0;
        long slow = 0;
        long denied = 0;
        long cachedDenied = 0;
        long transferred = 0;
        long rebalances = 0;
        for (var stats : driver.stats()) {
            fast += stats.fastAllowed();
            slow += stats.slowAllowed();
            denied += stats.denied();
            cachedDenied += stats.cachedDenied();
            transferred += stats.transferredNanoPermits();
            rebalances += stats.rebalances();
        }
        LocalPermitEscrowHarness.require(fast + slow == legitAdmitted + abuseAdmitted, "admission counters");
        LocalPermitEscrowHarness.require(fast + slow + denied == trace.size(), "offered counters");
        String label = mode == -1 ? "shared" : mode == -2 ? "fixed"
                : mode == INCREMENTAL ? "incremental"
                : mode == GATED ? "gated"
                : mode == COALESCED ? "coalesced"
                : mode == 2000 ? "conservation" : mode >= 1000 ? "adaptive-" + mode % 1000 : "escrow-" + mode;
        out.printf("%s,%d,%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d%s%n",
                shape, seed, label, legit, legitAdmitted, protectedOffered, protectedAdmitted,
                openOffered, openAdmitted, abuse, abuseAdmitted, fast, slow, denied, cachedDenied,
                transferred, rebalances, work == null ? "" : work.columns());
    }

    public static void main(String[] args) throws Exception {
        String columns = "shape,seed,mode,legit,legit_admitted,protected,protected_admitted,"
                + "open,open_admitted,abuse,abuse_admitted,fast,slow,denied,cached_denied,"
                + "transferred_nano_permits,rebalances";
        if (args.length == 2) {
            migrationMatrix(args[1], columns, false);
            migrationMatrix(Path.of(args[1]).resolveSibling("migration-integrated.csv").toString(), columns, true);
        }
        new LocalEscrowExperiment(4, 2500).standardReplay(args[0], columns);
    }

    private static void migrationMatrix(String path, String columns, boolean integrated) throws Exception {
        try (var out = new PrintWriter(path)) {
            out.println("workers,period_ms," + columns + SynchronizationAudit.HEADER);
            int[] periods = HOLDOUT ? new int[]{25, 100, 500, 1000, 5000} : new int[]{50, 250, 2500, 10000};
            long[] seeds = HOLDOUT ? EXTRA_SEEDS : new long[]{104729, 130363, 155921, 180749, 205019};
            int[] modes = HOLDOUT ? new int[]{1016, COALESCED, GATED, INCREMENTAL}
                    : new int[]{1016, 2000, COALESCED, GATED, INCREMENTAL};
            for (int n : new int[]{2, 4, 8}) {
                for (int period : periods) {
                    var experiment = new LocalEscrowExperiment(n, period);
                    for (long seed : seeds) {
                        var trace = experiment.trace(Shape.MIGRATING, seed);
                        for (int mode : modes) {
                            out.printf("%d,%d,", n, period);
                            experiment.replay(out, Shape.MIGRATING, seed, trace, mode, true, integrated);
                        }
                    }
                }
            }
            LocalPermitEscrowHarness.require(!out.checkError(), "migration report write failed");
        }
    }

    private void standardReplay(String path, String columns) throws Exception {
        try (var out = new PrintWriter(path)) {
            out.println(columns);
            long offered = 0;
            long[] seeds = HOLDOUT ? EXTRA_SEEDS : new long[]{93217, 17971, 41729};
            for (Shape shape : Shape.values()) {
                for (long seed : seeds) {
                    var trace = trace(shape, seed);
                    replay(out, shape, seed, trace, -1, false, false);
                    replay(out, shape, seed, trace, -2, false, false);
                    for (int chunk : RECLAIM) {
                        replay(out, shape, seed, trace, chunk, false, false);
                    }
                    replay(out, shape, seed, trace, 2000, false, false);
                    replay(out, shape, seed, trace, COALESCED, false, false);
                    replay(out, shape, seed, trace, GATED, false, false);
                    replay(out, shape, seed, trace, INCREMENTAL, false, false);
                    offered += trace.size() * (6 + RECLAIM.length);
                }
            }
            LocalPermitEscrowHarness.require(!out.checkError(), "escrow report write failed");
            System.out.printf("Local escrow replay: %,d events, %d trials, zero unsafe admissions%n", offered,
                    Shape.values().length * seeds.length * (6 + RECLAIM.length));
        }
    }
}

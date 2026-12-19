package io.ratebraid.core;

import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

/** Synthetic in-process traffic; no external target. Compare identical offered events. */
public final class LocalEscrowExperiment {
    private static final int WORKERS = 4;
    private static final int DURATION_MS = 20_000;
    private static final int[] RECLAIM = {0, 4, 16, 1000, 1016};
    private static final List<LocalPermitEscrow.Budget> BUDGETS = List.of(
            new LocalPermitEscrow.Budget("root", 400, 80),
            new LocalPermitEscrow.Budget("protected", 300, 60),
            new LocalPermitEscrow.Budget("open", 100, 20));

    private LocalEscrowExperiment() {
    }

    private enum Shape { BALANCED, SKEWED, MIGRATING, SPIKY, OPEN_FLOOD, INDISTINGUISHABLE }

    private record Event(long nanos, int worker, boolean legit, boolean eligible) {
    }

    private static List<Event> trace(Shape shape, long seed) {
        var random = new Random(seed);
        var events = new ArrayList<Event>();
        var tick = new ArrayList<Event>();
        for (int ms = 0; ms < DURATION_MS; ms++) {
            long now = ms * 1_000_000L;
            boolean spike = shape == Shape.SPIKY && ms % 2000 < 200;
            int hot = shape == Shape.MIGRATING ? ms / 2500 % WORKERS : 0;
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

    private static int worker(Shape shape, Random random, int hot) {
        if (shape != Shape.BALANCED && random.nextInt(100) < 95) {
            return hot;
        }
        return random.nextInt(WORKERS);
    }

    private static void replay(PrintWriter out, Shape shape, long seed, List<Event> trace, int mode) {
        // Negative modes are shared/fixed; >= 1000 selects adaptive ownership; 2000 conservation.
        var clock = new AtomicLong();
        LocalPermitEscrow[] pools = new LocalPermitEscrow[mode == -2 ? WORKERS : 1];
        var localDefs = BUDGETS.stream().map(b -> new LocalPermitEscrow.Budget(
                b.id(), b.permitsPerSecond() / WORKERS, b.burst() / WORKERS)).toList();
        for (int i = 0; i < pools.length; i++) {
            pools[i] = new LocalPermitEscrow(mode < 0 ? 1 : WORKERS, Math.max(mode % 1000, 0),
                    mode >= 1000, mode == 2000, mode == -2 ? localDefs : BUDGETS, clock::get);
        }
        var eligible = new LocalPermitEscrow.Composition[pools.length];
        var open = new LocalPermitEscrow.Composition[pools.length];
        for (int i = 0; i < pools.length; i++) {
            eligible[i] = pools[i].compose("root", "protected");
            open[i] = pools[i].compose("root", "open");
        }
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
        for (Event event : trace) {
            clock.set(event.nanos());
            for (int b = 0; b < credit.length; b++) {
                var budget = BUDGETS.get(b);
                credit[b] = Math.min(budget.burst() * LocalPermitEscrow.ONE,
                        credit[b] + (event.nanos() - last) * budget.permitsPerSecond());
            }
            last = event.nanos();
            int poolIndex = mode == -2 ? event.worker() : 0;
            var plan = event.eligible() ? eligible[poolIndex] : open[poolIndex];
            boolean allowed = pools[poolIndex].worker(mode < 0 ? 0 : event.worker()).tryAcquire(plan);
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
        for (var pool : pools) {
            var stats = pool.stats();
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
                : mode == 2000 ? "conservation" : mode >= 1000 ? "adaptive-" + mode % 1000 : "escrow-" + mode;
        out.printf("%s,%d,%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d%n",
                shape, seed, label, legit, legitAdmitted, protectedOffered, protectedAdmitted,
                openOffered, openAdmitted, abuse, abuseAdmitted, fast, slow, denied, cachedDenied,
                transferred, rebalances);
    }

    public static void main(String[] args) throws Exception {
        try (var out = new PrintWriter(args[0])) {
            out.println("shape,seed,mode,legit,legit_admitted,protected,protected_admitted,"
                    + "open,open_admitted,abuse,abuse_admitted,fast,slow,denied,cached_denied,"
                    + "transferred_nano_permits,rebalances");
            long offered = 0;
            for (Shape shape : Shape.values()) {
                for (long seed : new long[]{93217, 17971, 41729}) {
                    var trace = trace(shape, seed);
                    replay(out, shape, seed, trace, -1);
                    replay(out, shape, seed, trace, -2);
                    for (int chunk : RECLAIM) {
                        replay(out, shape, seed, trace, chunk);
                    }
                    replay(out, shape, seed, trace, 2000);
                    offered += trace.size() * (3 + RECLAIM.length);
                }
            }
            System.out.printf("Local escrow replay: %,d events, %d trials, zero unsafe admissions%n", offered,
                    Shape.values().length * 3 * (3 + RECLAIM.length));
        }
    }
}

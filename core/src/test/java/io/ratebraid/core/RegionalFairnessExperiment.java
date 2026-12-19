package io.ratebraid.core;

import io.ratebraid.core.adaptive.StaticQuotaPlan;
import io.ratebraid.core.policy.CompiledPolicySet;
import io.ratebraid.core.policy.LimitPolicy;

import java.util.List;
import java.util.Map;

/** Fixed logical offered-rate overload experiment with no network/allocator dependencies. */
public final class RegionalFairnessExperiment {

    private static final long SECOND = 1_000_000_000L;
    private static final int DURATION_SECONDS = 60;
    private static final int TICKS_PER_SECOND = 1_000;
    private static final int POLICY_BURST = 100;

    private RegionalFairnessExperiment() {
    }

    public static void main(String[] args) {
        // Each region is one fixed member; classes are independent aggregate budgets.
        var plan = StaticQuotaPlan.weighted(Map.of("attacked", 5L, "region-b", 3L, "region-c", 2L));
        run(plan, "attacked", 50, 1_000_000);
        run(plan, "region-b", 30, 1_800);
        run(plan, "region-c", 20, 1_200);
    }

    private static void run(StaticQuotaPlan plan, String region, int percent, int attackAttempts) {
        var engine = RatebraidLimiter.builder().withStaticQuotaPlan(plan, region).withSketch(4, 65_536).build();
        var verified = new LimitPolicy("reset/class/verified", 800, POLICY_BURST * 0.8, 60);
        var anonymous = new LimitPolicy("reset/class/unverified", 200, POLICY_BURST * 0.2, 60);
        // Global burst must allocate at least one integer token to each member.
        var account = new LimitPolicy("verified-account", 10, 10, 60);
        var verifiedAggregate = new CompiledPolicySet.PolicyBinding(verified, List.of(1L));
        var anonymousAggregate = new CompiledPolicySet.PolicyBinding(anonymous, List.of(1L));
        engine.checkBindings(List.of(verifiedAggregate), 0);
        engine.checkBindings(List.of(anonymousAggregate), 0);
        // 50% of each region's configured verified capacity; new accounts each time.
        int verifiedAttempts = 4 * percent * DURATION_SECONDS;
        int ticks = TICKS_PER_SECOND * DURATION_SECONDS;
        long admittedVerified = 0;
        long admittedAnonymous = 0;
        int issuedAnonymous = 0;
        int issuedVerified = 0;
        for (int tick = 1; tick <= ticks; tick++) {
            long now = tick * (SECOND / TICKS_PER_SECOND);
            int anonDue = (int) ((long) attackAttempts * tick / ticks);
            while (issuedAnonymous < anonDue) {
                // The aggregate key is independent of the attacker's rotating identity.
                if (engine.checkBindings(List.of(anonymousAggregate), now).allowed()) {
                    admittedAnonymous++;
                }
                issuedAnonymous++;
            }
            int verifiedDue = (int) ((long) verifiedAttempts * tick / ticks);
            while (issuedVerified < verifiedDue) {
                var identity = new CompiledPolicySet.PolicyBinding(account, List.of((long) issuedVerified));
                if (engine.checkBindings(List.of(verifiedAggregate, identity), now).allowed()) {
                    admittedVerified++;
                }
                issuedVerified++;
            }
        }
        double regionalShare = plan.shareFor(region);
        long anonEnvelope = (long) Math.ceil(200 * regionalShare * DURATION_SECONDS)
                + (long) Math.floor(POLICY_BURST * 0.2 * regionalShare);
        if (admittedAnonymous > anonEnvelope || admittedVerified > verifiedAttempts) {
            throw new AssertionError("invalid admission envelope");
        }
        if (admittedVerified < verifiedAttempts * 0.98) {
            throw new AssertionError("verified goodput below 98% (including empty-start warmup)");
        }
        System.out.printf("%s anon=%d/%d verified=%d/%d verified-goodput=%.3f%% %n",
                region, admittedAnonymous, issuedAnonymous, admittedVerified, issuedVerified,
                100d * admittedVerified / issuedVerified);
    }
}

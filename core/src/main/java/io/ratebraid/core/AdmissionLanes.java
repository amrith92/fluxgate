package io.ratebraid.core;

import io.ratebraid.core.policy.LimitPolicy;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Local capacity isolation under a common aggregate. A trusted application chooses
 * the eligibility lane; Ratebraid never infers eligibility from offered traffic.
 * Each request charges its own reserved lane (or shared excess), the aggregate,
 * and any other mandatory budgets added by the caller, in one transaction.
 */
public final class AdmissionLanes {

    /** An already resolved policy and domain-separated canonical aggregate key. */
    public record Lane(LimitPolicy policy, long canonicalKeyHash) {
        public Lane {
            Objects.requireNonNull(policy, "policy");
            if (policy.limitPerSecond() <= 0d || policy.burstTokens() < 1d) {
                throw new IllegalArgumentException("lane rate and burst must be positive");
            }
        }
    }

    private record Bound(RatebraidLimiter.Budget budget, long key) {
        void add(RatebraidLimiter.AdmissionBatch batch) {
            batch.add(budget, key);
        }
    }

    private final Bound aggregate;
    private final Bound protectedLane;
    private final Bound open;
    private final Bound excess;

    /**
     * Fixed, non-borrowable reserves, with optional shared excess. All identities
     * must be different policy IDs. Static or leased regional shares apply to
     * every budget through the same limiter. No runtime allocator is required.
     */
    public AdmissionLanes(RatebraidLimiter limiter, Lane aggregate, Lane protectedLane, Lane open, Lane excess) {
        this(limiter, aggregate, protectedLane, open, excess, false);
    }

    /**
     * Statically closed partition. The parent is a virtual
     * capacity envelope: its ID must be new and cannot be bound independently.
     * Requires the integer ledger and a static regional entitlement, without escrow.
     * Children must be new policy IDs and may only spend their canonical key.
     * The declared child scopes must cover all traffic intended for this parent.
     */
    public static AdmissionLanes partitioned(RatebraidLimiter limiter, Lane aggregate,
                                            Lane protectedLane, Lane open, Lane excess) {
        return new AdmissionLanes(limiter, aggregate, protectedLane, open, excess, true);
    }

    private AdmissionLanes(RatebraidLimiter limiter, Lane aggregate, Lane protectedLane,
                           Lane open, Lane excess, boolean eliminateParent) {
        Objects.requireNonNull(limiter, "limiter");
        Objects.requireNonNull(aggregate, "aggregate");
        Objects.requireNonNull(protectedLane, "protectedLane");
        Objects.requireNonNull(open, "open");
        var children = excess == null ? List.of(protectedLane, open) : List.of(protectedLane, open, excess);
        if (eliminateParent) {
            limiter.reserveVirtualParents(Map.of(aggregate.policy(), children));
        } else {
            validateEnvelope(aggregate.policy(), children);
        }
        Bound physicalParent = eliminateParent ? null : bind(limiter, aggregate);
        this.protectedLane = bind(limiter, protectedLane);
        this.open = bind(limiter, open);
        this.excess = excess == null ? null : bind(limiter, excess);
        if (eliminateParent) {
            this.aggregate = null;
        } else {
            this.aggregate = physicalParent;
        }
    }

    static void validateEnvelope(LimitPolicy parent, List<Lane> children) {
        var ids = new HashSet<String>();
        ids.add(parent.id());
        BigDecimal rate = BigDecimal.ZERO;
        double burst = 0;
        for (Lane lane : children) {
            if (!ids.add(lane.policy().id())) {
                throw new IllegalArgumentException("each lane needs a distinct policy ID");
            }
            rate = rate.add(new BigDecimal(lane.policy().limitPerSecond()));
            burst += Math.floor(lane.policy().burstTokens());
        }
        if (rate.compareTo(new BigDecimal(parent.limitPerSecond())) > 0
                || burst > Math.floor(parent.burstTokens())) {
            throw new IllegalArgumentException("child lanes exceed the aggregate rate or burst");
        }
    }

    private static Bound bind(RatebraidLimiter limiter, Lane lane) {
        return new Bound(limiter.bindPinned(lane.policy(), lane.canonicalKeyHash()), lane.canonicalKeyHash());
    }

    /**
     * Add to a caller-owned reusable batch, together with all applicable source,
     * account, service and other independent budgets. Eligibility must come from
     * trusted application context, never directly from a request header.
     */
    public void add(RatebraidLimiter.AdmissionBatch batch, boolean eligible) {
        Bound preferred = eligible ? protectedLane : open;
        if (excess == null) {
            preferred.add(batch);
        } else {
            batch.addAlternative(preferred.budget(), preferred.key(), excess.budget(), excess.key());
        }
        if (aggregate != null) {
            aggregate.add(batch);
        }
    }
}

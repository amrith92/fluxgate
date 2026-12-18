package io.fluxgate.core.adaptive;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * An immutable deployment-time allocation plan. No discovery, gossip,
 * communication or background service is required.
 *
 * All JVMs must use the same plan and a unique, stable member ID. Membership
 * changes and overlapping instances are an operator responsibility.
 */
public final class StaticQuotaPlan {

    private final Map<String, Double> shares;

    private StaticQuotaPlan(Map<String, Double> shares) {
        this.shares = Map.copyOf(shares);
    }

    /** Integer weights are normalized conservatively; rounding cannot mint capacity. */
    public static StaticQuotaPlan weighted(Map<String, Long> weights) {
        if (weights == null || weights.isEmpty()) {
            throw new IllegalArgumentException("at least one member is required");
        }
        BigDecimal total = BigDecimal.ZERO;
        for (var entry : weights.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank()
                    || entry.getValue() == null || entry.getValue() <= 0) {
                throw new IllegalArgumentException("member IDs and positive weights are required");
            }
            total = total.add(BigDecimal.valueOf(entry.getValue()));
        }
        Map<String, Double> result = new LinkedHashMap<>();
        for (var entry : new TreeMap<>(weights).entrySet()) {
            BigDecimal fraction = BigDecimal.valueOf(entry.getValue()).divide(total, 24, RoundingMode.DOWN);
            double share = fraction.doubleValue();
            if (new BigDecimal(share).compareTo(fraction) > 0) {
                share = Math.nextDown(share);
            }
            result.put(entry.getKey(), share);
        }
        return new StaticQuotaPlan(result);
    }

    public double shareFor(String memberId) {
        Double share = shares.get(memberId);
        if (share == null) {
            throw new IllegalArgumentException("unknown quota plan member: " + memberId);
        }
        return share;
    }

    public Map<String, Double> shares() {
        return shares;
    }
}

package io.ratebraid.core;

import io.ratebraid.core.policy.LimitPolicy;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Exact integer nano-permit arithmetic. All configured rates/caps are <= MAX. */
final class FixedPointQuota {
    static final long ONE = 1_000_000_000L;
    static final long MAX = ONE * ONE;

    record Grant(long rate, long cap, long generation) {
    }

    static Grant grant(LimitPolicy policy, double share, long generation) {
        BigDecimal fraction = new BigDecimal(share);
        long rate = new BigDecimal(policy.limitPerSecond()).multiply(fraction).movePointRight(9)
                .setScale(0, RoundingMode.DOWN).longValueExact();
        long burst = BigDecimal.valueOf(Math.max(1L, (long) Math.floor(policy.burstTokens())))
                .multiply(fraction).setScale(0, RoundingMode.DOWN).longValueExact();
        return new Grant(rate, burst * ONE, generation);
    }

    /** floor((elapsed * rate + remainder) / ONE), capped before overflow. */
    static long earned(long elapsed, long rate, long remainder, long cap) {
        long whole = rate / ONE;
        long fraction = rate % ONE;
        if (whole != 0 && elapsed > cap / whole) {
            return cap;
        }
        long add = elapsed * whole;
        if (add >= cap) {
            return cap;
        }
        // elapsed/ONE * fraction <= Long.MAX_VALUE; add after capping.
        long residual = (elapsed % ONE) * fraction + remainder;
        long extra = (elapsed / ONE) * fraction + residual / ONE;
        return add + Math.min(cap - add, extra);
    }

    static long remainder(long elapsed, long rate, long previous) {
        return ((elapsed % ONE) * (rate % ONE) + previous) % ONE;
    }

    /** floor(a*b/d), for 0 <= b <= d <= MAX, 0 <= a <= MAX.
     *  Quotient decomposition and binary division avoid 128-bit overflow. */
    static long proportional(long a, long b, long d) {
        long integral = (a / d) * b;
        long residual = a % d;
        if (residual == 0 || b == 0) {
            return integral;
        }
        if (residual <= Long.MAX_VALUE / b) {
            return integral + residual * b / d;
        }
        long quotient = 0, remainder = 0;
        for (int bit = 63 - Long.numberOfLeadingZeros(b); bit >= 0; bit--) {
            long sum = 2 * remainder + (((b >>> bit) & 1L) != 0 ? residual : 0);
            quotient = 2 * quotient + sum / d;
            remainder = sum % d;
        }
        return integral + quotient;
    }

    static long retry(long missing, long rate) {
        if (missing <= 0) {
            return 0;
        }
        if (rate == 0) {
            return Long.MAX_VALUE;
        }
        if (missing <= ONE) {
            return retryPermit(missing, 0, rate);
        }
        long whole = missing / rate;
        if (whole > Long.MAX_VALUE / ONE) {
            return Long.MAX_VALUE;
        }
        long fraction = missing % rate;
        long tail = fraction == 0 ? 0 : ONE - proportional(ONE, rate - fraction, rate);
        long base = whole * ONE;
        return base > Long.MAX_VALUE - tail ? Long.MAX_VALUE : Math.max(1L, base + tail);
    }

    /**
     * One additional permit can exceed an intact grant by at most ONE
     * nano-permits. The exact deficit, including the signed difference
     * between residues, therefore fits in a long even at the slowest rate.
     * Requires a positive rate and a normalized debt no greater than cap.
     */
    static long retryPermit(long missing, long residueDelta, long rate) {
        if (missing < 0 || (missing == 0 && residueDelta <= 0)) {
            return 0;
        }
        return 1 + (missing * ONE + residueDelta - 1) / rate;
    }

    private FixedPointQuota() {
    }
}

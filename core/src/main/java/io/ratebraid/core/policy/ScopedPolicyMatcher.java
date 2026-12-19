package io.ratebraid.core.policy;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/** Boolean predicate plus independent budget dimensions, compiled once. */
final class ScopedPolicyMatcher implements PolicyMatcher {

    private final Predicate<PolicyContext> predicate;
    private final List<KeyDimension> dimensions;
    private final BudgetElimination.Coverage coverage;

    ScopedPolicyMatcher(Predicate<PolicyContext> predicate, List<KeyDimension> dimensions) {
        this(predicate, dimensions, null);
    }

    ScopedPolicyMatcher(Predicate<PolicyContext> predicate, List<KeyDimension> dimensions,
                        BudgetElimination.Coverage coverage) {
        this.coverage = coverage;
        this.predicate = Objects.requireNonNull(predicate);
        this.dimensions = List.copyOf(dimensions);
        if (dimensions.isEmpty() || dimensions.size() > 16
                || new LinkedHashSet<>(dimensions).size() != dimensions.size()
                || dimensions.stream().anyMatch(d -> d.type() == KeyDimensionType.MISSING)) {
            throw new IllegalArgumentException("invalid independent dimensions");
        }
    }

    @Override
    public boolean matches(PolicyContext context) {
        return predicate.test(context);
    }

    BudgetElimination.Coverage coverage() {
        return coverage;
    }

    List<KeyDimension> dimensions() {
        return dimensions;
    }

    @Override
    public PolicyMatchResult evaluate(PolicyContext context) {
        if (!matches(context)) {
            return PolicyMatchResult.notMatched();
        }
        if (dimensions.size() == 1 && dimensions.get(0).type() == KeyDimensionType.POLICY) {
            return PolicyMatchResult.policyOnly();
        }
        List<KeyContext> keys = new ArrayList<>();
        for (KeyDimension dimension : dimensions) {
            if (dimension.type() == KeyDimensionType.POLICY) {
                keys.add(KeyContext.empty());
                continue;
            }
            if (dimension.type() == KeyDimensionType.ROUTE_GROUP && !context.routeGroups().isEmpty()) {
                for (String group : new LinkedHashSet<>(context.routeGroups())) {
                    keys.add(KeyContext.of(dimension, group));
                }
                continue;
            }
            String value = value(context, dimension);
            keys.add(value == null || value.isEmpty()
                    ? KeyContext.of(KeyDimension.missing(dimension), "missing")
                    : KeyContext.of(dimension, value));
        }
        return PolicyMatchResult.matched(keys);
    }

    static String value(PolicyContext context, KeyDimension dimension) {
        return switch (dimension.type()) {
            case IP -> context.ip();
            case ROUTE -> context.route();
            case GEO -> context.geo();
            case ATTRIBUTE -> context.attribute(dimension.name());
            case HEADER -> context.header(dimension.name());
            default -> null;
        };
    }
}

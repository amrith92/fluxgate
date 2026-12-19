package io.ratebraid.core.policy;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

public final class PolicyCompiler {

    private static final int MAX_DEPTH = 32;
    private static final int MAX_SIZE = 1_000_000;

    private PolicyCompiler() {
        throw new IllegalStateException("Cannot instantitate " + PolicyCompiler.class);
    }

    public static CompiledPolicySet fromYaml(Path path) {
        try (InputStream in = Files.newInputStream(path)) {
            return fromYaml(in);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to read policies from " + path, e);
        }
    }

    public static CompiledPolicySet fromYaml(InputStream in) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(10);
        options.setNestingDepthLimit(MAX_DEPTH);
        options.setCodePointLimit(MAX_SIZE);
        Yaml yaml = new Yaml(new SafeConstructor(options));
        Object root = yaml.load(in);
        if (!(root instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("configuration must contain a policies list");
        }
        Object policiesNode = map.get("policies");
        if (!(policiesNode instanceof Iterable<?> iterable)) {
            throw new IllegalArgumentException("configuration must contain a policies list");
        }
        List<LimitPolicy> policies = new ArrayList<>();
        MatchSources sources = new MatchSources();
        for (Object element : iterable) {
            if (!(element instanceof Map<?, ?> policyMap)) {
                throw new IllegalArgumentException("each policy must be a map");
            }
            policies.addAll(parsePolicies(policyMap, sources));
        }
        return new CompiledPolicySet(policies);
    }

    public static CompiledPolicySet defaults() {
        return new CompiledPolicySet(List.of(new LimitPolicy("default", 1d, 1d, 60)));
    }

    /**
     * Reserve independent capacity for a bounded set of mutually exclusive traffic classes.
     * Classification uses only application-supplied trusted attributes.
     */
    static List<LimitPolicy> parsePolicies(Map<?, ?> policyMap) {
        return parsePolicies(policyMap, new MatchSources());
    }

    private static List<LimitPolicy> parsePolicies(Map<?, ?> policyMap, MatchSources sources) {
        boolean partitioned = policyMap.containsKey("partition");
        Object selector = null;
        if (List.of("policy").equals(policyMap.get("keyBy"))
                || partitioned && !policyMap.containsKey("keyBy")) {
            // Per-document opaque tokens. No raw YAML is retained in a compiled plan.
            selector = sources.selector(policyMap.get("match"));
        }
        if (!partitioned) {
            var coverage = selector == null ? null : new BudgetElimination.Coverage(selector, 1);
            return List.of(parsePolicy(policyMap, coverage));
        }
        Object partitionNode = policyMap.get("partition");
        if (!(partitionNode instanceof Map<?, ?> partition)
                || !partition.keySet().equals(Set.of("attribute", "shares", "fallback"))) {
            throw new IllegalArgumentException("partition requires attribute, shares and fallback");
        }
        if (!(partition.get("attribute") instanceof String attribute) || attribute.isBlank()
                || !(partition.get("fallback") instanceof String fallback)
                || !(partition.get("shares") instanceof Map<?, ?> shareNodes)
                || shareNodes.isEmpty() || shareNodes.size() > 16) {
            throw new IllegalArgumentException("invalid traffic class partition");
        }
        Map<String, BigDecimal> shares = new TreeMap<>();
        BigDecimal sum = BigDecimal.ZERO;
        for (var entry : shareNodes.entrySet()) {
            if (!(entry.getKey() instanceof String name) || !name.matches("[A-Za-z0-9_.-]{1,64}")) {
                throw new IllegalArgumentException("invalid traffic class name");
            }
            BigDecimal share;
            try {
                share = new BigDecimal(String.valueOf(entry.getValue()));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("invalid traffic class share", e);
            }
            if (share.signum() < 0 || share.compareTo(BigDecimal.ONE) > 0) {
                throw new IllegalArgumentException("traffic class share must be in [0, 1]");
            }
            shares.put(name, share);
            sum = sum.add(share);
        }
        if (sum.compareTo(BigDecimal.ONE) > 0 || !shares.containsKey(fallback)) {
            throw new IllegalArgumentException("partition is overallocated or fallback is undefined");
        }
        Map<Object, Object> baseMap = new HashMap<>(policyMap);
        baseMap.remove("partition");
        baseMap.putIfAbsent("keyBy", List.of("policy"));
        if (!(baseMap.get("keyBy") instanceof List<?> scopes) || !scopes.contains("policy")) {
            throw new IllegalArgumentException("partition requires an aggregate policy budget");
        }
        LimitPolicy base = parsePolicy(baseMap);
        BigDecimal totalBurst = BigDecimal.valueOf(Math.max(1d, Math.floor(base.burstTokens())));
        List<LimitPolicy> result = new ArrayList<>();
        var coverage = selector == null ? null : new BudgetElimination.Coverage(selector, shares.size());
        for (var entry : shares.entrySet()) {
            String name = entry.getKey();
            BigDecimal share = entry.getValue();
            double burst = totalBurst.multiply(share).setScale(0, RoundingMode.DOWN).doubleValue();
            BigDecimal exactRate = BigDecimal.valueOf(base.limitPerSecond()).multiply(share);
            double rate = exactRate.doubleValue();
            if (new BigDecimal(rate).compareTo(exactRate) > 0) {
                rate = Math.nextDown(rate);
            }
            // Positive rates with effective burst below one must remain disabled.
            double allocatedRate = burst < 1d ? 0d : rate;
            java.util.function.Predicate<PolicyContext> selectedClass = context -> {
                String observed = context.attribute(attribute);
                String selected = observed != null && shares.containsKey(observed) ? observed : fallback;
                return name.equals(selected);
            };
            ScopedPolicyMatcher scoped = (ScopedPolicyMatcher) base.matcher();
            PolicyMatcher classMatcher = new ScopedPolicyMatcher(
                    context -> selectedClass.test(context) && scoped.matches(context), scoped.dimensions(), coverage);
            result.add(new LimitPolicy(base.id() + "/class/" + name, allocatedRate,
                    burst, base.windowSeconds(), classMatcher));
        }
        return List.copyOf(result);
    }

    // Compare typed, ordered predicate trees, including nested maps whose values
    // may be converted to strings by a matcher. Never compare YAML by toString().
    private static final class MatchSources {
        private record Mapping(List<Object> entries) {
        }

        private final Map<Object, Object> selectors = new HashMap<>();
        private int remaining = MAX_SIZE;

        Object selector(Object node) {
            return selectors.computeIfAbsent(orderedSource(node, 0), unused -> new Object());
        }

        private Object orderedSource(Object node, int depth) {
            // Apply the document bounds to expanded aliases too. A recursive
            // reference fails here before predicate compilation or hashing.
            if (depth > MAX_DEPTH || --remaining < 0) {
                throw new IllegalArgumentException("expanded match exceeds configuration bounds");
            }
            if (node instanceof Map<?, ?> map) {
                List<Object> entries = new ArrayList<>();
                map.forEach((name, value) -> {
                    entries.add(orderedSource(name, depth + 1));
                    entries.add(orderedSource(value, depth + 1));
                });
                return new Mapping(entries);
            }
            if (node instanceof Iterable<?> iterable) {
                List<Object> entries = new ArrayList<>();
                for (var item : iterable) {
                    entries.add(orderedSource(item, depth + 1));
                }
                return node instanceof List<?> ? entries : new Object();
            }
            if (node == null || node instanceof String || node instanceof Number || node instanceof Boolean) {
                return node;
            }
            return new Object(); // unfamiliar YAML types never establish equivalence
        }
    }

    static LimitPolicy parsePolicy(Map<?, ?> policyMap) {
        return parsePolicy(policyMap, null);
    }

    private static LimitPolicy parsePolicy(Map<?, ?> policyMap, BudgetElimination.Coverage coverage) {
        Object idNode = policyMap.get("id");
        if (idNode == null) {
            throw new IllegalArgumentException("policy ID is required");
        }
        for (Object key : policyMap.keySet()) {
            if (!Set.of("id", "limitPerSecond", "burst", "windowSeconds", "match", "keyBy").contains(key)) {
                throw new IllegalArgumentException("unknown policy field: " + key);
            }
        }
        String id = idNode.toString();
        double limit = toDouble(policyMap.get("limitPerSecond"), 100d);
        double burst = toDouble(policyMap.get("burst"), limit);
        long window = toLong(policyMap.get("windowSeconds"), 60L);
        PolicyMatcher matcher = policyMap.containsKey("keyBy")
                ? explicitKeyMatcher(parsePredicate(policyMap.get("match")), policyMap.get("keyBy"), coverage)
                : parseMatcher(policyMap.get("match"));
        return new LimitPolicy(id, limit, burst, window, matcher);
    }

    /**
     * Boolean-only matcher compilation for explicit scopes: never materialize
     * Cartesian products of the branches of all/any.
     */
    private static java.util.function.Predicate<PolicyContext> parsePredicate(Object node) {
        if (node == null) {
            return context -> true;
        }
        if (node instanceof Iterable<?> iterable) {
            List<java.util.function.Predicate<PolicyContext>> children = new ArrayList<>();
            for (Object element : iterable) {
                children.add(parsePredicate(element));
            }
            return allPredicates(children);
        }
        if (!(node instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("unsupported predicate");
        }
        List<java.util.function.Predicate<PolicyContext>> children = new ArrayList<>();
        for (var entry : map.entrySet()) {
            String key = entry.getKey().toString();
            Object value = entry.getValue();
            switch (key) {
                case "all" -> children.add(parsePredicate(value));
                case "not" -> children.add(parsePredicate(value).negate());
                case "any" -> {
                    List<java.util.function.Predicate<PolicyContext>> any = new ArrayList<>();
                    if (value instanceof Iterable<?> iterable) {
                        for (Object item : iterable) {
                            any.add(parsePredicate(item));
                        }
                    } else {
                        any.add(parsePredicate(value));
                    }
                    children.add(anyPredicate(any));
                }
                default -> {
                    PolicyMatcher leaf = parseMatcher(Map.of(key, value));
                    children.add(leaf::matches);
                }
            }
        }
        return allPredicates(children);
    }

    private static java.util.function.Predicate<PolicyContext> allPredicates(
            List<java.util.function.Predicate<PolicyContext>> children) {
        List<java.util.function.Predicate<PolicyContext>> compiled = List.copyOf(children);
        return context -> {
            for (int i = 0; i < compiled.size(); i++) {
                if (!compiled.get(i).test(context)) {
                    return false;
                }
            }
            return true;
        };
    }

    private static java.util.function.Predicate<PolicyContext> anyPredicate(
            List<java.util.function.Predicate<PolicyContext>> children) {
        List<java.util.function.Predicate<PolicyContext>> compiled = List.copyOf(children);
        return context -> {
            for (int i = 0; i < compiled.size(); i++) {
                if (compiled.get(i).test(context)) {
                    return true;
                }
            }
            return false;
        };
    }

    /**
     * Each dimension is an independent budget, not a composite key.
     * Missing identities share a policy-scoped fallback budget for that dimension.
     */
    private static PolicyMatcher explicitKeyMatcher(java.util.function.Predicate<PolicyContext> matcher,
                                                    Object node, BudgetElimination.Coverage coverage) {
        if (!(node instanceof List<?> list) || list.isEmpty() || list.size() > 16) {
            throw new IllegalArgumentException("keyBy must be a list of 1 to 16 dimensions");
        }
        List<KeyDimension> dimensions = new ArrayList<>();
        for (Object item : list) {
            String name = item.toString();
            KeyDimension dimension = switch (name) {
                case "policy" -> KeyDimension.policy();
                case "ip" -> KeyDimension.ip();
                case "route" -> KeyDimension.route();
                case "geo" -> KeyDimension.geo();
                case "routeGroup" -> KeyDimension.routeGroup();
                default -> {
                    if (name.startsWith("attribute:") && name.length() > 10) {
                        yield KeyDimension.attribute(name.substring(10));
                    }
                    if (name.startsWith("header:") && name.length() > 7) {
                        yield KeyDimension.header(name.substring(7));
                    }
                    throw new IllegalArgumentException("unknown keyBy dimension: " + name);
                }
            };
            if (dimensions.contains(dimension)) {
                throw new IllegalArgumentException("duplicate keyBy dimension");
            }
            dimensions.add(dimension);
        }
        return new ScopedPolicyMatcher(matcher, dimensions, coverage);
    }

    static PolicyMatcher parseMatcher(Object node) {
        if (node == null) {
            return PolicyMatcher.always();
        }
        if (node instanceof Map<?, ?> map) {
            List<PolicyMatcher> matchers = new ArrayList<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = entry.getKey().toString();
                Object value = entry.getValue();
                switch (key) {
                    case "all" -> matchers.add(allMatcher(value));
                    case "any" -> matchers.add(anyMatcher(value));
                    case "not" -> matchers.add(notMatcher(value));
                    case "ip" -> matchers.add(ipMatcher(value));
                    case "route" -> matchers.add(routeMatcher(value));
                    case "attributes" -> matchers.add(attributesMatcher(value));
                    case "attribute" -> matchers.add(singleAttributeMatcher(value));
                    case "headers" -> matchers.add(headersMatcher(value));
                    case "header" -> matchers.add(singleHeaderMatcher(value));
                    case "geo" -> matchers.add(geoMatcher(value));
                    case "routeGroups", "routeGroup" -> matchers.add(routeGroupsMatcher(value));
                    default -> throw new IllegalArgumentException("Unknown matcher key: " + key);
                }
            }
            return aggregate(matchers);
        }
        if (node instanceof Iterable<?> iterable) {
            List<PolicyMatcher> matchers = new ArrayList<>();
            for (Object element : iterable) {
                matchers.add(parseMatcher(element));
            }
            return aggregate(matchers);
        }
        throw new IllegalArgumentException("Unsupported matcher node: " + node);
    }

    static PolicyMatcher aggregate(List<PolicyMatcher> matchers) {
        if (matchers.isEmpty()) {
            return PolicyMatcher.always();
        }
        if (matchers.size() == 1) {
            return matchers.get(0);
        }
        return new PolicyMatcher() {
            @Override
            public boolean matches(PolicyContext context) {
                for (int i = 0; i < matchers.size(); i++) {
                    if (!matchers.get(i).matches(context)) {
                        return false;
                    }
                }
                return true;
            }

            @Override
            public PolicyMatchResult evaluate(PolicyContext context) {
                List<PolicyMatchResult> results = new ArrayList<>(matchers.size());
                for (PolicyMatcher matcher : matchers) {
                    results.add(matcher.evaluate(context));
                }
                return PolicyMatchResult.aggregateAll(results);
            }
        };
    }

    static PolicyMatcher allMatcher(Object node) {
        List<PolicyMatcher> matchers = new ArrayList<>();
        if (node instanceof Iterable<?> iterable) {
            for (Object element : iterable) {
                matchers.add(parseMatcher(element));
            }
        } else {
            matchers.add(parseMatcher(node));
        }
        return aggregate(matchers);
    }

    static PolicyMatcher anyMatcher(Object node) {
        List<PolicyMatcher> matchers = new ArrayList<>();
        if (node instanceof Iterable<?> iterable) {
            for (Object element : iterable) {
                matchers.add(parseMatcher(element));
            }
        } else {
            matchers.add(parseMatcher(node));
        }
        return context -> {
            List<PolicyMatchResult> results = new ArrayList<>(matchers.size());
            for (PolicyMatcher matcher : matchers) {
                results.add(matcher.evaluate(context));
            }
            return PolicyMatchResult.union(results);
        };
    }

    static PolicyMatcher notMatcher(Object node) {
        PolicyMatcher matcher = parseMatcher(node);
        return context -> matcher.evaluate(context).matched()
                ? PolicyMatchResult.notMatched()
                : PolicyMatchResult.matched(KeyContext.empty());
    }

    static PolicyMatcher ipMatcher(Object node) {
        PatriciaTrie trie = new PatriciaTrie();
        if (node instanceof Iterable<?> iterable) {
            for (Object element : iterable) {
                trie.insert(element.toString());
            }
        } else {
            trie.insert(node.toString());
        }
        trie.freeze();
        return new PolicyMatcher() {
            @Override
            public boolean matches(PolicyContext context) {
                String value = context.ip();
                return value != null && trie.matches(value);
            }

            @Override
            public PolicyMatchResult evaluate(PolicyContext context) {
                return matches(context)
                        ? PolicyMatchResult.matched(KeyContext.of(KeyDimension.ip(), context.ip()))
                        : PolicyMatchResult.notMatched();
            }
        };
    }

    static PolicyMatcher routeMatcher(Object node) {
        RouteTrie trie = new RouteTrie();
        if (node instanceof Iterable<?> iterable) {
            for (Object element : iterable) {
                trie.insert(element.toString());
            }
        } else {
            trie.insert(node.toString());
        }
        return new PolicyMatcher() {
            @Override
            public boolean matches(PolicyContext context) {
                String value = context.route();
                return value != null && trie.matches(value);
            }

            @Override
            public PolicyMatchResult evaluate(PolicyContext context) {
                return matches(context)
                        ? PolicyMatchResult.matched(KeyContext.of(KeyDimension.route(), context.route()))
                        : PolicyMatchResult.notMatched();
            }
        };
    }

    static PolicyMatcher attributesMatcher(Object node) {
        if (!(node instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("attributes matcher expects map");
        }
        List<PolicyMatcher> matchers = new ArrayList<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String attribute = entry.getKey().toString();
            matchers.add(attributeMatcher(attribute, entry.getValue()));
        }
        return aggregate(matchers);
    }

    static PolicyMatcher singleAttributeMatcher(Object node) {
        if (!(node instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("attribute matcher expects map");
        }
        Object nameNode = map.get("name");
        if (nameNode == null) {
            throw new IllegalArgumentException("attribute matcher requires name");
        }
        String attribute = nameNode.toString();
        Map<String, Object> config = new HashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = entry.getKey().toString();
            if (!"name".equals(key)) {
                config.put(key, entry.getValue());
            }
        }
        if (config.isEmpty() && !map.containsKey("equals")) {
            throw new IllegalArgumentException("attribute matcher requires value");
        }
        Object valueConfig = config.isEmpty() ? map.get("equals") : config;
        return attributeMatcher(attribute, valueConfig);
    }

    static PolicyMatcher attributeMatcher(String name, Object config) {
        return valueMatcher(KeyDimension.attribute(name), context -> context.attribute(name), config);
    }

    static PolicyMatcher headersMatcher(Object node) {
        if (!(node instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("headers matcher expects map");
        }
        List<PolicyMatcher> matchers = new ArrayList<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String header = entry.getKey().toString();
            matchers.add(headerMatcher(header, entry.getValue()));
        }
        return aggregate(matchers);
    }

    static PolicyMatcher singleHeaderMatcher(Object node) {
        if (!(node instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("header matcher expects map");
        }
        Object nameNode = map.get("name");
        if (nameNode == null) {
            throw new IllegalArgumentException("header matcher requires name");
        }
        String header = nameNode.toString();
        Map<String, Object> config = new HashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = entry.getKey().toString();
            if (!"name".equals(key)) {
                config.put(key, entry.getValue());
            }
        }
        if (config.isEmpty() && !map.containsKey("equals")) {
            throw new IllegalArgumentException("header matcher requires value");
        }
        Object valueConfig = config.isEmpty() ? map.get("equals") : config;
        return headerMatcher(header, valueConfig);
    }

    static PolicyMatcher headerMatcher(String name, Object config) {
        KeyDimension dimension = KeyDimension.header(name);
        return valueMatcher(dimension, context -> context.header(dimension.name()), config);
    }

    static PolicyMatcher geoMatcher(Object node) {
        return valueMatcher(KeyDimension.geo(), PolicyContext::geo, node);
    }

    private static PolicyMatcher valueMatcher(KeyDimension dimension,
                                              java.util.function.Function<PolicyContext, String> extract,
                                              Object config) {
        if (config == null) {
            throw new IllegalArgumentException("matcher configuration is required");
        }
        java.util.function.Predicate<String> accepts;
        if (config instanceof Map<?, ?> map) {
            if (!Set.of("equals", "anyOf", "noneOf").containsAll(map.keySet())) {
                throw new IllegalArgumentException("unknown matcher predicate");
            }
            Object equals = map.get("equals");
            List<String> equalsValues = equals != null ? List.of(equals.toString()) : List.of();
            List<String> anyValues = collectStrings(map.get("anyOf"));
            List<String> noneValues = collectStrings(map.get("noneOf"));
            if (equalsValues.isEmpty() && anyValues.isEmpty() && noneValues.isEmpty()) {
                throw new IllegalArgumentException("matcher requires equals/anyOf/noneOf");
            }
            accepts = value -> value != null
                    && (equalsValues.isEmpty() || equalsValues.contains(value))
                    && (anyValues.isEmpty() || anyValues.contains(value))
                    && (noneValues.isEmpty() || !noneValues.contains(value));
        } else if (config instanceof Iterable<?> iterable) {
            List<String> values = collectStrings(iterable);
            accepts = value -> value != null && values.contains(value);
        } else {
            String expected = config.toString();
            accepts = expected::equals;
        }
        return new PolicyMatcher() {
            @Override
            public boolean matches(PolicyContext context) {
                return accepts.test(extract.apply(context));
            }

            @Override
            public PolicyMatchResult evaluate(PolicyContext context) {
                String value = extract.apply(context);
                return accepts.test(value) ? PolicyMatchResult.matched(KeyContext.of(dimension, value))
                        : PolicyMatchResult.notMatched();
            }
        };
    }

    static PolicyMatcher routeGroupsMatcher(Object node) {
        if (node == null) {
            throw new IllegalArgumentException("matcher configuration is required");
        }
        if (node instanceof Map<?, ?> map) {
            if (!Set.of("equals", "anyOf", "noneOf").containsAll(map.keySet())) {
                throw new IllegalArgumentException("unknown matcher predicate");
            }
            String equals = map.get("equals") != null ? map.get("equals").toString() : null;
            List<String> anyValues = collectStrings(map.get("anyOf"));
            List<String> noneValues = collectStrings(map.get("noneOf"));
            if (equals == null && anyValues.isEmpty() && noneValues.isEmpty()) {
                throw new IllegalArgumentException("routeGroups matcher requires equals/anyOf/noneOf");
            }
            return context -> evaluateRouteGroups(context, equals, anyValues, noneValues);
        }
        if (node instanceof Iterable<?> iterable) {
            List<String> anyValues = collectStrings(iterable);
            return context -> evaluateRouteGroups(context, null, anyValues, List.of());
        }
        if (node != null) {
            return context -> evaluateRouteGroups(context, node.toString(), List.of(), List.of());
        }
        throw new IllegalArgumentException("routeGroups matcher requires configuration");
    }

    private static PolicyMatchResult evaluateRouteGroups(PolicyContext context,
                                                         String equalsValue,
                                                         List<String> anyValues,
                                                         List<String> noneValues) {
        List<String> groups = context.routeGroups();
        if (groups == null || groups.isEmpty()) {
            return PolicyMatchResult.notMatched();
        }
        LinkedHashSet<String> matched = new LinkedHashSet<>(groups);
        if (!noneValues.isEmpty()) {
            for (String value : noneValues) {
                if (matched.contains(value)) {
                    return PolicyMatchResult.notMatched();
                }
            }
        }
        if (equalsValue != null) {
            if (!matched.contains(equalsValue)) {
                return PolicyMatchResult.notMatched();
            }
            matched.clear();
            matched.add(equalsValue);
        }
        if (!anyValues.isEmpty()) {
            LinkedHashSet<String> intersection = new LinkedHashSet<>();
            for (String value : anyValues) {
                if (matched.contains(value)) {
                    intersection.add(value);
                }
            }
            if (intersection.isEmpty()) {
                return PolicyMatchResult.notMatched();
            }
            matched = intersection;
        }
        if (matched.isEmpty()) {
            return PolicyMatchResult.notMatched();
        }
        List<KeyContext> contexts = matched.stream()
                .map(value -> KeyContext.of(KeyDimension.routeGroup(), value))
                .toList();
        return PolicyMatchResult.matched(contexts);
    }

    static List<String> collectStrings(Object node) {
        if (node == null) {
            return List.of();
        }
        if (node instanceof Iterable<?> iterable) {
            List<String> values = new ArrayList<>();
            for (Object element : iterable) {
                values.add(element.toString());
            }
            return values;
        }
        return List.of(node.toString());
    }

    private static double toDouble(Object value, double defaultValue) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value != null) {
            return Double.parseDouble(value.toString());
        }
        return defaultValue;
    }

    private static long toLong(Object value, long defaultValue) {
        if (value instanceof Number number) {
            return new java.math.BigDecimal(number.toString()).longValueExact();
        }
        if (value != null) {
            return Long.parseLong(value.toString());
        }
        return defaultValue;
    }
}

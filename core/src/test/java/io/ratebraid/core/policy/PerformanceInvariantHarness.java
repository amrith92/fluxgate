package io.ratebraid.core.policy;

import io.ratebraid.core.RatebraidLimiter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** Tests both optimized key derivation and the reference binding path without external dependencies. */
public final class PerformanceInvariantHarness {

    private static final String SECRET = "test-secret";

    private PerformanceInvariantHarness() {
    }

    public static void main(String[] args) {
        scopeEquivalence();
        routeEquivalence();
        admissionEquivalence();
        batchOwnerAndRollback();
        System.out.println("PASS: optimized canonical HMAC, route matching, admission and reusable batch invariants");
    }

    private static void scopeEquivalence() {
        var dimensions = List.of(KeyDimension.policy(), KeyDimension.ip(), KeyDimension.route(), KeyDimension.geo(),
                KeyDimension.attribute("account"), KeyDimension.header("X-Tenant"), KeyDimension.routeGroup());
        var keyHasher = new KeyHasher(SECRET);
        var session = new ScopeHash.Session(keyHasher);
        var matcher = PolicyMatcher.scoped(c -> true, dimensions);
        var plan = new ArrayList<ScopeHash>();
        for (var dimension : dimensions) {
            plan.add(new ScopeHash("scope", dimension, keyHasher));
        }
        // Strings include supplementary code points, malformed UTF-16, whitespace,
        // oversized inputs and namespace-looking values.
        for (String value : List.of("", "a", "é", "বাংলা", "😀", "\ud800", "\udc00", "x".repeat(513),
                "東京".repeat(200), "policy:scope", "a\u0000b", "foo/bar")) {
            var context = new PolicyContext("2001:db8::1", "/reset//", Map.of("account", value),
                    Map.of("x-tenant", value), value, List.of(value, "second", value));
            List<Long> expected = PolicyKeyBuilder.buildKeys("scope", matcher.evaluate(context), SECRET);
            List<Long> actual = new ArrayList<>();
            for (var hash : plan) {
                if (hash.dimension().type() == KeyDimensionType.ROUTE_GROUP) {
                    for (String group : context.routeGroups()) {
                        long key = hash.key(group, session);
                        if (!actual.contains(key)) {
                            actual.add(key);
                        }
                    }
                } else {
                    actual.add(hash.key(context, session));
                }
            }
            check(expected.equals(actual), "scope hash differs for value length " + value.length());
        }
        var absent = new PolicyContext(null, null, Map.of());
        var expected = PolicyKeyBuilder.buildKeys("scope", matcher.evaluate(absent), SECRET);
        check(expected.equals(plan.stream().map(hash -> hash.key(absent, session)).toList()), "missing scope hash");
    }

    private static void routeEquivalence() {
        String[] patterns = {"/", "/a", "/a/**", "/**/b", "/a/*/b", "/a/**/b/**", "/*", "/**", "/a//b"};
        Random random = new Random(92834);
        for (String pattern : patterns) {
            RouteTrie trie = new RouteTrie();
            trie.insert(pattern);
            for (int i = 0; i < 10_000; i++) {
                StringBuilder path = new StringBuilder();
                int segments = random.nextInt(8);
                for (int j = 0; j < segments; j++) {
                    path.append('/').append(List.of("a", "b", "c", "").get(random.nextInt(4)));
                }
                String route = path.toString();
                check(trie.matches(route) == reference(pattern, route), "route glob differs " + pattern + " " + route);
            }
        }
    }

    private static boolean reference(String pattern, String route) {
        String p = RouteTrie.normalize(pattern);
        String r = RouteTrie.normalize(route);
        String[] a = p.isEmpty() ? new String[0] : p.split("/", -1);
        String[] b = r.isEmpty() ? new String[0] : r.split("/", -1);
        boolean[][] accepted = new boolean[a.length + 1][b.length + 1];
        accepted[0][0] = true;
        for (int i = 1; i <= a.length; i++) {
            for (int j = 0; j <= b.length; j++) {
                if (a[i - 1].equals("**")) {
                    accepted[i][j] = accepted[i - 1][j] || j > 0 && accepted[i][j - 1];
                } else if (j > 0 && (a[i - 1].equals("*") || a[i - 1].equals(b[j - 1]))) {
                    accepted[i][j] = accepted[i - 1][j - 1];
                }
            }
        }
        return accepted[a.length][b.length];
    }

    private static void admissionEquivalence() {
        var aggregated = new LimitPolicy("route", 10, 10, 60, PolicyMatcher.scoped(
                c -> c.route().equals("/reset"), List.of(KeyDimension.policy())));
        var independent = new LimitPolicy("account", 2, 2, 60, PolicyMatcher.scoped(
                c -> true, List.of(KeyDimension.attribute("account"), KeyDimension.ip())));
        var legacy = new LimitPolicy("legacy", 100, 100, 60, c ->
                PolicyMatchResult.matched(KeyContext.of(KeyDimension.header("x-tenant"), c.header("x-tenant"))));
        var policies = CompiledPolicySet.of(List.of(aggregated, independent, legacy));
        var reference = RatebraidLimiter.builder().withPolicySet(policies).withSketch(4, 65_536).build();
        var optimized = RatebraidLimiter.builder().withPolicySet(policies).withSketch(4, 65_536).build();
        var session = policies.admissionPlan(optimized, new KeyHasher(SECRET)).newSession();
        for (int i = 0; i < 5_000; i++) {
            var context = new PolicyContext("192.0.2." + (i % 8 + 1), "/reset",
                    Map.of("account", "a" + i % 7), Map.of("x-tenant", "T"), null, List.of());
            long now = i * 100_000_000L;
            long referenceRetry = reference.checkBindings(policies.bindings(context, SECRET), now).retryAfterNanos();
            check(referenceRetry == session.checkNanos(context, now), "compiled admission differs from reference");
        }
    }

    private static void batchOwnerAndRollback() {
        var policy = new LimitPolicy("a", 1, 1, 60);
        var left = RatebraidLimiter.builder().withSketch(2, 4096).build();
        var right = RatebraidLimiter.builder().withSketch(2, 4096).build();
        var budget = left.bind(policy);
        var batch = left.newBatch();
        try {
            batch.add(right.bind(policy), 42L);
            throw new AssertionError("different limiter accepted");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        batch.add(budget, 1);
        batch.add(budget, 1);
        check(batch.checkNanos(0) == 0, "duplicate target must be permitted once");
        batch.add(budget, 2);
        batch.add(budget, 1);
        check(batch.checkNanos(0) > 0, "one exhausted target rejects all");
        check(budget.checkNanos(2, 0) == 0, "rejected batch must not charge other target");
        check(batch.checkNanos(0) == 0, "batch must clear after request");
        check(budget.checkNanos(1, 0) > 0, "original target still exhausted");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}

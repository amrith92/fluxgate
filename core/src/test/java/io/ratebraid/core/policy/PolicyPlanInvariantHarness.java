package io.ratebraid.core.policy;

import io.ratebraid.core.RatebraidLimiter;

import java.util.List;
import java.util.Map;

public final class PolicyPlanInvariantHarness {

    private PolicyPlanInvariantHarness() {
    }

    public static void main(String[] args) {
        var policy = PolicyCompiler.parsePolicy(Map.of(
                "id", "scope", "limitPerSecond", 10, "burst", 10,
                "match", Map.of("all", List.of(Map.of("route", "/reset/**"),
                        Map.of("routeGroups", List.of("a", "b", "c")))),
                "keyBy", List.of("policy", "ip", "attribute:account", "routeGroup")));
        var context = new PolicyContext("2001:db8::1", "/reset/123", Map.of("account", "a"),
                Map.of(), null, List.of("a", "b", "c"));
        var result = policy.matcher().evaluate(context);
        var keys = PolicyKeyBuilder.buildKeys(policy.id(), result, "secret");
        check(keys.size() == 6, "three independent dimensions and three groups, not Cartesian products");
        check(keys.contains(KeyBuilder.of().policy("scope").buildHash("secret")), "global budget");
        var missing = new PolicyContext("2001:db8::1", "/reset/123", Map.of(),
                Map.of(), null, List.of("a", "b", "c"));
        var missingKeys = PolicyKeyBuilder.buildKeys(policy.id(), policy.matcher().evaluate(missing), "secret");
        check(missingKeys.size() == 6, "missing identity has scoped budget");
        check(!missingKeys.equals(keys), "missing identity differs from present identity");
        var route = new RouteTrie();
        route.insert("/a/**/b");
        check(route.matches("/a/b") && route.matches("/a/x/y/b") && !route.matches("/a/x"), "glob suffix");
        var ip = new PatriciaTrie();
        ip.insert("2001:db8::/32");
        ip.freeze();
        check(ip.matches("2001:db8:1::5") && !ip.matches("example.com"), "numeric IPv6, no DNS");
        reservedClassIsolation();
        System.out.println("PASS: policy planning and reserved traffic class assertions");
    }

    static void reservedClassIsolation() {
        var policies = PolicyCompiler.parsePolicies(Map.of("id", "reset", "limitPerSecond", 100,
                "burst", 100, "match", Map.of("route", "/reset/**"),
                "partition", Map.of("attribute", "trustedClass",
                        "shares", Map.of("verified", "0.80", "unverified", "0.20"),
                        "fallback", "unverified")));
        var set = CompiledPolicySet.of(policies);
        var limiter = RatebraidLimiter.builder().withPolicySet(set).withSketch(2, 256).build();
        var attacker = new PolicyContext("192.0.2.1", "/reset/1", Map.of("trustedClass", "fake"));
        var verified = new PolicyContext("192.0.2.2", "/reset/2", Map.of("trustedClass", "verified"));
        var absent = new PolicyContext("192.0.2.3", "/reset/3", Map.of());
        var unknown = set.bindings(attacker, "test");
        var trusted = set.bindings(verified, "test");
        check(unknown.size() == 1 && trusted.size() == 1, "traffic classes mutually exclusive");
        check(unknown.equals(set.bindings(absent, "test")), "missing and unknown share the fallback");
        check(set.bindings(new PolicyContext("192.0.2.1", "/health", Map.of()), "test").isEmpty(),
                "partition respects route predicate");
        int attackAdmitted = 0;
        for (int i = 0; i < 100_000; i++) {
            attackAdmitted += limiter.checkBindings(unknown, 0).allowed() ? 1 : 0;
        }
        int trustedAdmitted = 0;
        for (int i = 0; i < 100; i++) {
            trustedAdmitted += limiter.checkBindings(trusted, 0).allowed() ? 1 : 0;
        }
        check(attackAdmitted == 20 && trustedAdmitted == 80, "attacker cannot monopolize verified reserve");
        check(attackAdmitted + trustedAdmitted == 100, "reserved budgets conserve aggregate burst");
        try {
            PolicyCompiler.parsePolicies(Map.of("id", "bad", "partition",
                    Map.of("attribute", "class", "shares", Map.of("a", 0.8, "b", 0.3), "fallback", "a")));
            throw new AssertionError("overallocated partition accepted");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static void check(boolean value, String message) {
        if (!value) {
            throw new AssertionError(message);
        }
    }
}

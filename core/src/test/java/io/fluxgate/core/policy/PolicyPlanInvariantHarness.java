package io.fluxgate.core.policy;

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
        System.out.println("PASS: 6 policy planning assertions");
    }

    private static void check(boolean value, String message) {
        if (!value) {
            throw new AssertionError(message);
        }
    }
}

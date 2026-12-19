package io.ratebraid.core.policy;

import io.ratebraid.core.RatebraidLimiter;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CompositionalPolicyTest {

    @Test
    void independentScopesDoNotCreateCartesianKeys() {
        CompiledPolicySet set = compile("""
                policies:
                  - id: shared
                    limitPerSecond: 1
                    burst: 1
                    match:
                      all:
                        - route: /reset/**
                        - any:
                            - routeGroups: [a, b, c]
                            - geo: IN
                    keyBy: [policy, ip, 'attribute:account', routeGroup]
                """);
        var ctx = new PolicyContext("192.0.2.1", "/reset/123", Map.of("account", "A"),
                Map.of(), "IN", List.of("a", "b", "c"));
        var keys = set.bindings(ctx, "secret").get(0).keys();
        var hasher = new KeyHasher("secret");
        assertEquals(set.bindings(ctx, "secret"), set.bindingsWithHasher(ctx, hasher));
        assertTrue(java.util.stream.IntStream.range(0, 100).parallel().allMatch(i ->
                set.bindingsWithHasher(ctx, hasher).equals(set.bindings(ctx, "secret"))));
        assertThrows(IllegalArgumentException.class, () -> new KeyHasher(""));
        assertThrows(IllegalArgumentException.class, () -> new KeyHasher(null));
        assertEquals(6, keys.size());
        assertTrue(keys.contains(KeyBuilder.of().policy("shared").buildHash("secret")));
        assertTrue(keys.contains(KeyBuilder.of().policy("shared").ip("192.0.2.1").buildHash("secret")));
        assertTrue(keys.contains(KeyBuilder.of().policy("shared").attribute("account", "A").buildHash("secret")));
    }

    @Test
    void rotatingIdentitiesCannotBypassRouteBudgetAndDeniedRequestsDoNotChargeOtherQuotas() {
        CompiledPolicySet set = compile("""
                policies:
                  - id: route
                    limitPerSecond: 1
                    burst: 1
                    match: {route: '/reset/**'}
                    keyBy: [policy]
                  - id: account
                    limitPerSecond: 1
                    burst: 1
                    match: {route: '/reset/**'}
                    keyBy: ['attribute:account']
                """);
        var limiter = RatebraidLimiter.builder().withPolicySet(set).withSketch(4, 4096).build();
        var first = new PolicyContext("192.0.2.1", "/reset/a", Map.of("account", "a"));
        var second = new PolicyContext("192.0.2.2", "/reset/b", Map.of("account", "b"));
        assertTrue(limiter.checkBindings(set.bindings(first, "secret"), 0).allowed());
        assertFalse(limiter.checkBindings(set.bindings(second, "secret"), 0).allowed());
        assertTrue(limiter.checkBindings(set.bindings(second, "secret"), 1_000_000_000L).allowed());
    }

    @Test
    void malformedConfigFailsClosedAndHeadersAreCaseInsensitive() {
        assertThrows(IllegalArgumentException.class, () -> compile("wrong: []"));
        assertThrows(IllegalArgumentException.class, () -> compile("policies: [7]"));
        assertThrows(IllegalArgumentException.class,
                () -> compile("policies: [{id: x}, {id: x}]"));
        assertThrows(IllegalArgumentException.class,
                () -> compile("policies: [{id: x, limitPerSecond: .nan}]"));
        assertThrows(IllegalArgumentException.class,
                () -> compile("policies: [{id: x, limitPerSecon: 1}]"));
        var headers = compile("""
                policies:
                  - id: header
                    match: {header: {name: X-Account, equals: alpha}}
                    keyBy: ['header:x-account']
                """);
        var context = new PolicyContext("192.0.2.1", "/", Map.of(), Map.of("X-ACCOUNT", "alpha"));
        assertEquals(1, headers.bindings(context, "secret").size());
    }

    @Test
    void ipv6AndInteriorRouteWildcard() {
        assertEquals("0.0.0.0", PatriciaTrie.canonical("0.0.0.0"));
        assertEquals("255.255.255.255", PatriciaTrie.canonical("255.255.255.255"));
        for (String invalid : List.of("01.2.3.4", "1.2.3", "1.2.3.4.", "1.2.3.4.5",
                "1.2.3.256", "1.2.3.-1", "1..3.4", "2001:db8::g", "2001:db8::1%eth0")) {
            assertNull(PatriciaTrie.canonical(invalid));
        }
        PatriciaTrie trie = new PatriciaTrie();
        trie.insert("2001:db8::/32");
        trie.freeze();
        assertTrue(trie.matches("2001:db8:1::5"));
        assertFalse(trie.matches("example.com"));
        assertFalse(trie.matches("2001:db9::5"));
        RouteTrie routes = new RouteTrie();
        routes.insert("/a/**/b");
        assertTrue(routes.matches("/a/b"));
        assertTrue(routes.matches("/a/x/y/b"));
        assertFalse(routes.matches("/a/x"));
    }

    @Test
    void partitionedReservationsAreEnforcedByConfiguration() {
        PolicyPlanInvariantHarness.reservedClassIsolation();
        var policies = compile("""
                policies:
                  - id: reset
                    limitPerSecond: 100
                    burst: 100
                    match: {route: '/reset/**'}
                    partition:
                      attribute: trustedClass
                      shares: {verified: 0.8, unverified: 0.2}
                      fallback: unverified
                """);
        assertEquals(2, policies.policies().size());
        assertEquals("reset/class/unverified", policies.policies().get(0).id());
        assertEquals(20d, policies.policies().get(0).burstTokens());
        var missing = new PolicyContext("192.0.2.1", "/reset/a", Map.of());
        assertEquals(1, policies.bindings(missing, "secret").size());
    }

    @Test
    void partitionRejectsInvalidSharesAndScopes() {
        assertThrows(IllegalArgumentException.class, () -> compile("""
                policies:
                  - id: p
                    keyBy: [ip]
                    partition:
                      attribute: class
                      shares: {a: 1}
                      fallback: a
                """));
        assertThrows(IllegalArgumentException.class, () -> compile("""
                policies:
                  - id: p
                    partition:
                      attribute: class
                      shares: {a: 1}
                      fallback: unknown
                """));
        assertThrows(IllegalArgumentException.class, () -> compile("""
                policies:
                  - id: p
                    partition:
                      attribute: class
                      shares: {a: .nan}
                      fallback: a
                """));
    }

    private static CompiledPolicySet compile(String yaml) {
        return PolicyCompiler.fromYaml(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    }
}

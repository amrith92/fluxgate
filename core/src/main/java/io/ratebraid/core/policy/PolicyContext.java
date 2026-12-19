package io.ratebraid.core.policy;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Immutable view over request attributes that policy matchers inspect. Policies operate
 * on normalized IP and route strings together with arbitrary attribute name/value pairs.
 */
public record PolicyContext(String ip,
                            String route,
                            Map<String, String> attributes,
                            Map<String, String> headers,
                            String geo,
                            List<String> routeGroups) {

    public PolicyContext {
        if ((route != null && route.length() > 8192) || (attributes != null && attributes.size() > 256)
                || (headers != null && headers.size() > 256) || (routeGroups != null && routeGroups.size() > 128)) {
            throw new IllegalArgumentException("request context exceeds supported bounds");
        }
        ip = PatriciaTrie.canonical(ip);
        if (route != null && (!route.startsWith("/") || route.length() > 1 && route.endsWith("/"))) {
            route = "/" + RouteTrie.normalize(route);
        }
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
        if (headers == null || headers.isEmpty()) {
            headers = Map.of();
        } else {
            Map<String, String> normalizedHeaders = new HashMap<>();
            headers.forEach((name, value) -> {
                String previous = normalizedHeaders.putIfAbsent(name.toLowerCase(Locale.ROOT), value);
                if (previous != null && !previous.equals(value)) {
                    throw new IllegalArgumentException("duplicate conflicting header");
                }
            });
            headers = Map.copyOf(normalizedHeaders);
        }
        routeGroups = routeGroups == null ? List.of() : List.copyOf(routeGroups);
    }

    public PolicyContext(String ip, String route, Map<String, String> attributes) {
        this(ip, route, attributes, Map.of(), null, List.of());
    }

    public PolicyContext(String ip,
                         String route,
                         Map<String, String> attributes,
                         Map<String, String> headers) {
        this(ip, route, attributes, headers, null, List.of());
    }

    public PolicyContext(String ip,
                         String route,
                         Map<String, String> attributes,
                         Map<String, String> headers,
                         String geo) {
        this(ip, route, attributes, headers, geo, List.of());
    }

    public String attribute(String name) {
        return attributes.get(name);
    }

    public String header(String name) {
        return headers.get(name.toLowerCase(Locale.ROOT));
    }

    public List<String> routeGroups() {
        return routeGroups;
    }
}

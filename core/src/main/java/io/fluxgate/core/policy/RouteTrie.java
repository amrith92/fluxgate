package io.fluxgate.core.policy;

import java.util.ArrayList;
import java.util.List;

/** Segment-level wildcard matcher. '*' consumes one segment; '**' consumes zero or more. */
final class RouteTrie {

    private static final int MAX_SEGMENTS = 256;
    private final List<String[]> patterns = new ArrayList<>();

    void insert(String pattern) {
        String[] segments = segments(pattern);
        if (segments.length > MAX_SEGMENTS) {
            throw new IllegalArgumentException("route pattern too long");
        }
        patterns.add(segments);
    }

    boolean matches(String route) {
        if (route == null) {
            return false;
        }
        String[] path = segments(route);
        if (path.length > MAX_SEGMENTS) {
            throw new IllegalArgumentException("route has too many segments");
        }
        for (String[] pattern : patterns) {
            if (matches(pattern, path)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matches(String[] pattern, String[] path) {
        // Greedy segment glob matching with backtracking only to the latest '**'.
        int p = 0;
        int s = 0;
        int star = -1;
        int consumed = -1;
        while (s < path.length) {
            if (p < pattern.length && pattern[p].equals("**")) {
                star = p++;
                consumed = s;
            } else if (p < pattern.length && (pattern[p].equals("*") || pattern[p].equals(path[s]))) {
                p++;
                s++;
            } else if (star >= 0) {
                p = star + 1;
                s = ++consumed;
            } else {
                return false;
            }
        }
        while (p < pattern.length && pattern[p].equals("**")) {
            p++;
        }
        return p == pattern.length;
    }

    static String normalize(String route) {
        if (route == null || route.isEmpty() || route.equals("/")) {
            return "";
        }
        String normalized = route.startsWith("/") ? route.substring(1) : route;
        return normalized.endsWith("/") ? normalized.substring(0, normalized.length() - 1) : normalized;
    }

    private static String[] segments(String route) {
        String normalized = normalize(route);
        return normalized.isEmpty() ? new String[0] : normalized.split("/", -1);
    }
}

package io.ratebraid.core.policy;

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
        int start = route.startsWith("/") ? 1 : 0;
        int end = route.endsWith("/") ? route.length() - 1 : route.length();
        if (start >= end) {
            start = end + 1;
        }
        int segmentCount = start <= end ? 1 : 0;
        for (int i = start; i < end; i++) {
            if (route.charAt(i) == '/' && ++segmentCount > MAX_SEGMENTS) {
                throw new IllegalArgumentException("route has too many segments");
            }
        }
        for (int i = 0; i < patterns.size(); i++) {
            if (matches(patterns.get(i), route, start, end)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matches(String[] pattern, String path, int start, int end) {
        int p = 0;
        int cursor = start;
        int star = -1;
        int consumed = -1;
        while (cursor <= end) {
            int stop = segmentEnd(path, cursor, end);
            if (p < pattern.length && pattern[p].equals("**")) {
                star = p++;
                consumed = cursor;
            } else if (p < pattern.length && (pattern[p].equals("*")
                    || pattern[p].length() == stop - cursor
                    && path.regionMatches(cursor, pattern[p], 0, stop - cursor))) {
                p++;
                cursor = stop + 1;
            } else if (star >= 0 && consumed <= end) {
                p = star + 1;
                consumed = segmentEnd(path, consumed, end) + 1;
                cursor = consumed;
            } else {
                return false;
            }
        }
        while (p < pattern.length && pattern[p].equals("**")) {
            p++;
        }
        return p == pattern.length;
    }

    private static int segmentEnd(String path, int cursor, int end) {
        int slash = path.indexOf('/', cursor);
        return slash < 0 || slash > end ? end : slash;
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

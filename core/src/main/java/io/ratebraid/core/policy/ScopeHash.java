package io.ratebraid.core.policy;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import javax.crypto.Mac;

/** Pre-encoded invariant parts of the version-one canonical HMAC format. */
final class ScopeHash {

    private static final int BUFFER_SIZE = 512;
    private final byte[] prefix;
    private final byte[] suffix;
    private final KeyDimension dimension;
    private final long missing;
    private final long aggregate;

    ScopeHash(String policyId, KeyDimension dimension, KeyHasher hasher) {
        this.dimension = dimension;
        aggregate = KeyBuilder.of().policy(policyId).buildHash(hasher.newSession());
        if (dimension.type() == KeyDimensionType.POLICY) {
            prefix = suffix = new byte[0];
            missing = aggregate;
            return;
        }
        String name = fieldName(dimension);
        byte[] policy = pair("policy:", policyId);
        byte[] field = field(name);
        if (name.compareTo("policy:") < 0) {
            prefix = join(new byte[]{1}, field);
            suffix = policy;
        } else {
            prefix = join(new byte[]{1}, join(policy, field));
            suffix = new byte[0];
        }
        missing = KeyBuilder.of().policy(policyId).missing(KeyDimension.missing(dimension).name())
                .buildHash(hasher.newSession());
    }

    KeyDimension dimension() {
        return dimension;
    }

    long key(PolicyContext context, Session session) {
        if (dimension.type() == KeyDimensionType.POLICY) {
            return aggregate;
        }
        String value = ScopedPolicyMatcher.value(context, dimension);
        if (value == null || value.isEmpty()) {
            return missing;
        }
        if (dimension.type() == KeyDimensionType.ROUTE && value.length() > 1 && value.endsWith("/")) {
            // A PolicyContext is normalized once; KeyBuilder historically normalizes again.
            value = "/" + RouteTrie.normalize(value);
        }
        return key(value, session);
    }

    long key(String value, Session session) {
        return session.hash(prefix, value, suffix);
    }

    static String fieldName(KeyDimension dimension) {
        return switch (dimension.type()) {
            case IP -> "ip:";
            case ROUTE -> "route:";
            case GEO -> "geo:";
            case ATTRIBUTE -> "attribute:" + Objects.requireNonNull(dimension.name());
            case HEADER -> "header:" + Objects.requireNonNull(dimension.name());
            case ROUTE_GROUP -> "routeGroup:";
            case MISSING -> "missing:" + Objects.requireNonNull(dimension.name());
            default -> throw new IllegalArgumentException("invalid dynamic dimension");
        };
    }

    private static byte[] field(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(Integer.BYTES + bytes.length).putInt(bytes.length).put(bytes).array();
    }

    static byte[] pair(String name, String value) {
        return join(field(name), field(value));
    }

    private static byte[] join(byte[] left, byte[] right) {
        byte[] result = Arrays.copyOf(left, left.length + right.length);
        System.arraycopy(right, 0, result, left.length, right.length);
        return result;
    }

    /** Exclusive request/worker-owned MAC and short-lived UTF-8 scratch. */
    static final class Session {
        private final Mac mac;
        private final byte[] buffer = new byte[BUFFER_SIZE];

        Session(KeyHasher hasher) {
            mac = hasher.newSession();
        }

        Mac mac() {
            return mac;
        }

        long hash(byte[] before, String value, byte[] after) {
            mac.update(before);
            append(value);
            mac.update(after);
            return finish();
        }

        long hashDynamic(byte[] policyPair, String name, String value) {
            mac.update((byte) 1);
            boolean before = name.compareTo("policy:") < 0;
            if (!before) {
                mac.update(policyPair);
            }
            append(name);
            append(value);
            if (before) {
                mac.update(policyPair);
            }
            return finish();
        }

        private void append(String value) {
            int length = encode(value);
            if (length < 0) {
                // Extremely large values use the same canonical JDK encoding without
                // retaining a correspondingly large array in a reusable session.
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                updateLength(bytes.length);
                mac.update(bytes);
            } else {
                updateLength(length);
                mac.update(buffer, 0, length);
                Arrays.fill(buffer, 0, length, (byte) 0);
            }
        }

        private long finish() {
            byte[] digest = mac.doFinal();
            long result = 0;
            for (int i = 0; i < Long.BYTES; i++) {
                result = (result << 8) | (digest[i] & 0xffL);
            }
            return result;
        }

        private void updateLength(int length) {
            mac.update((byte) (length >>> 24));
            mac.update((byte) (length >>> 16));
            mac.update((byte) (length >>> 8));
            mac.update((byte) length);
        }

        // Match String.getBytes(UTF_8), including '?' for malformed surrogate pairs.
        private int encode(String value) {
            int pos = 0;
            for (int i = 0; i < value.length(); i++) {
                if (pos > buffer.length - 4) {
                    Arrays.fill(buffer, 0, pos, (byte) 0);
                    return -1;
                }
                char ch = value.charAt(i);
                if (ch < 0x80) {
                    buffer[pos++] = (byte) ch;
                } else if (ch < 0x800) {
                    buffer[pos++] = (byte) (0xc0 | ch >>> 6);
                    buffer[pos++] = (byte) (0x80 | ch & 0x3f);
                } else if (Character.isHighSurrogate(ch) && i + 1 < value.length()
                        && Character.isLowSurrogate(value.charAt(i + 1))) {
                    int code = Character.toCodePoint(ch, value.charAt(++i));
                    buffer[pos++] = (byte) (0xf0 | code >>> 18);
                    buffer[pos++] = (byte) (0x80 | code >>> 12 & 0x3f);
                    buffer[pos++] = (byte) (0x80 | code >>> 6 & 0x3f);
                    buffer[pos++] = (byte) (0x80 | code & 0x3f);
                } else if (Character.isSurrogate(ch)) {
                    buffer[pos++] = '?';
                } else {
                    buffer[pos++] = (byte) (0xe0 | ch >>> 12);
                    buffer[pos++] = (byte) (0x80 | ch >>> 6 & 0x3f);
                    buffer[pos++] = (byte) (0x80 | ch & 0x3f);
                }
            }
            return pos;
        }

        void reset() {
            mac.reset();
            Arrays.fill(buffer, (byte) 0);
        }
    }
}

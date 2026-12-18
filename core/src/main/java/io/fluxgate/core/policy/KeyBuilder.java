package io.fluxgate.core.policy;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Canonical, domain-separated, length-prefixed HMAC-SHA256 key derivation. */
public final class KeyBuilder {

    private final Map<String, String> attributes = new TreeMap<>();

    private KeyBuilder() {
    }

    public static KeyBuilder of() {
        return new KeyBuilder();
    }

    private KeyBuilder value(String namespace, String name, String value) {
        if (value != null) {
            attributes.put(namespace + ":" + Objects.requireNonNull(name), value);
        }
        return this;
    }

    public KeyBuilder attribute(String name, String value) {
        return value("attribute", name, value);
    }

    public KeyBuilder attributes(Map<String, String> values) {
        if (values != null) {
            values.forEach(this::attribute);
        }
        return this;
    }

    public KeyBuilder ip(String ip) {
        return value("ip", "", PatriciaTrie.canonical(ip));
    }

    public KeyBuilder route(String route) {
        return value("route", "", route == null ? null : "/" + RouteTrie.normalize(route));
    }

    public KeyBuilder header(String name, String value) {
        return value("header", name.toLowerCase(Locale.ROOT), value);
    }

    public KeyBuilder geo(String geo) {
        return value("geo", "", geo);
    }

    public KeyBuilder routeGroup(String group) {
        return value("routeGroup", "", group);
    }

    public KeyBuilder policy(String policyId) {
        return value("policy", "", policyId);
    }

    KeyBuilder missing(String name) {
        return value("missing", name, "");
    }

    public long buildHash(String secret) {
        if (secret == null || secret.isEmpty()) {
            throw new IllegalArgumentException("secret must not be empty");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((byte) 1);
            attributes.forEach((name, value) -> {
                append(mac, name);
                append(mac, value);
            });
            return ByteBuffer.wrap(mac.doFinal()).getLong();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("Unable to hash key", e);
        }
    }

    private static void append(Mac mac, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        mac.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        mac.update(bytes);
    }
}

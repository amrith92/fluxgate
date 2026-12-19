package io.ratebraid.core.policy;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Reusable HMAC factory bound to one service secret. Each request receives an
 * independent MAC; no shared mutable digest and no long-lived thread-local key.
 */
public final class KeyHasher {

    private static final String ALGORITHM = "HmacSHA256";
    private final SecretKeySpec key;
    private final Mac prototype;

    public KeyHasher(String secret) {
        if (secret == null || secret.isEmpty()) {
            throw new IllegalArgumentException("secret must not be empty");
        }
        key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), ALGORITHM);
        try {
            prototype = Mac.getInstance(ALGORITHM);
            prototype.init(key);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to initialize key hasher", e);
        }
    }

    Mac newSession() {
        try {
            // A provider may not promise concurrent clone safety. The prototype
            // is never updated and the short lock covers cloning only.
            synchronized (prototype) {
                return (Mac) prototype.clone();
            }
        } catch (CloneNotSupportedException e) {
            try {
                Mac mac = Mac.getInstance(ALGORITHM, prototype.getProvider());
                mac.init(key);
                return mac;
            } catch (GeneralSecurityException failure) {
                throw new IllegalStateException("Unable to initialize request hasher", failure);
            }
        }
    }
}

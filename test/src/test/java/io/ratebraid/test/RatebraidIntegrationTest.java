package io.ratebraid.test;

import io.ratebraid.api.Ratebraid;
import io.ratebraid.api.RateLimitResult;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

final class RatebraidIntegrationTest {

    @Test
    void simpleAllowAndBlock() {
        // Arrange
        Ratebraid limiter = Ratebraid.builder().build();
        Ratebraid.RequestContext ctx = new Ratebraid.RequestContext() {
            @Override
            public String ip() {
                return "127.0.0.1";
            }

            @Override
            public String route() {
                return "/";
            }
        };

        // Act
        RateLimitResult first = limiter.check(ctx);
        RateLimitResult second = limiter.check(ctx);

        // Assert
        assertThat(first.isAllowed()).isTrue();
        assertThat(second.isAllowed()).isFalse();
    }
}

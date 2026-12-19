package io.ratebraid.core.observability;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RatebraidStatsTest {

    @Test
    void onAllowedIncrementsTotalOnly() {
        // Arrange
        RatebraidStats stats = new RatebraidStats();

        // Act
        stats.onAllowed();

        // Assert
        assertThat(stats.totalRequests()).isEqualTo(1);
        assertThat(stats.blockedRequests()).isZero();
    }

    @Test
    void onBlockedIncrementsTotalAndBlocked() {
        // Arrange
        RatebraidStats stats = new RatebraidStats();

        // Act
        stats.onBlocked();

        // Assert
        assertThat(stats.totalRequests()).isEqualTo(1);
        assertThat(stats.blockedRequests()).isEqualTo(1);
    }
}

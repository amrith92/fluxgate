package io.ratebraid.core.policy;

import org.junit.jupiter.api.Test;

class PerformanceInvariantTest {

    @Test
    void optimizedPathsPreserveCanonicalAdmission() {
        PerformanceInvariantHarness.main(new String[0]);
    }
}

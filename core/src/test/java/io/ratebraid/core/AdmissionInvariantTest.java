package io.ratebraid.core;

import org.junit.jupiter.api.Test;

class AdmissionInvariantTest {

    @Test
    void regionalFairnessUnderFixedOfferedLoad() {
        RegionalFairnessExperiment.main(new String[0]);
    }

    @Test
    void admissionInvariants() throws Exception {
        AdmissionInvariantHarness.main(new String[0]);
    }
}

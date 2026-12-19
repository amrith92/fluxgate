package io.ratebraid.core;

import org.junit.jupiter.api.Test;

class ContendedAdmissionTest {

    @Test
    void pinnedAndLaneTransactionsPreserveAdmissionInvariants() throws Exception {
        ContendedAdmissionHarness.main(new String[0]);
    }

    @Test
    void anonymousGoodputWithLocalReserves() {
        AdmissionLaneExperiment.smoke();
    }
}

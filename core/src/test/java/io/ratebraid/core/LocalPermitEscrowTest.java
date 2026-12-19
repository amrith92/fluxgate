package io.ratebraid.core;

import org.junit.jupiter.api.Test;

class LocalPermitEscrowTest {
    @Test
    void validation() {
        LocalPermitEscrowHarness.validate();
    }

    @Test
    void reclaimAndAtomicity() {
        LocalPermitEscrowHarness.drainAndReclaim();
        LocalPermitEscrowHarness.failedComposition();
    }

    @Test
    void integerAccounting() {
        LocalPermitEscrowHarness.fractionalBursts();
        LocalPermitEscrowHarness.cachedDenial();
        LocalPermitEscrowHarness.overflowAndClockWrap();
    }

    @Test
    void randomEnvelope() {
        LocalPermitEscrowHarness.randomEnvelope();
    }

    @Test
    void concurrentPhases() throws Exception {
        LocalPermitEscrowHarness.concurrentPhases();
    }
}

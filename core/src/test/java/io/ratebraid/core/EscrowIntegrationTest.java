package io.ratebraid.core;

import org.junit.jupiter.api.Test;

class EscrowIntegrationTest {
    @Test
    void identityAndAtomicity() {
        EscrowIntegrationHarness.identityAndAtomicity();
    }

    @Test
    void preferredAlternatives() {
        EscrowIntegrationHarness.alternatives();
    }

    @Test
    void leaseAndRegionalFractionalRates() {
        EscrowIntegrationHarness.leasesAndFractionalRegionalShares();
    }

    @Test
    void compiledScopeAndGenericPath() {
        EscrowIntegrationHarness.compiledScope();
    }

    @Test
    void concurrentMixedTransactions() throws Exception {
        EscrowIntegrationHarness.concurrentMixed();
    }

    @Test
    void smallBurstFallback() {
        EscrowIntegrationHarness.smallBurstFallback();
    }

    @Test
    void mixedLaneReserves() {
        EscrowIntegrationHarness.mixedLaneReserves();
    }

    @Test
    void adaptiveOwnership() {
        EscrowIntegrationHarness.adaptiveOwnership();
    }
}

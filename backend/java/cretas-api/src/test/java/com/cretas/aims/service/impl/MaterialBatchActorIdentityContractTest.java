package com.cretas.aims.service.impl;

/** Executes the inbound source controls, including typed-identity collision cases, in the contract gate. */
class MaterialBatchActorIdentityContractTest extends MaterialBatchServiceImplInboundSourceGuardTest {
    @org.junit.jupiter.api.Test
    void typedActorCollisionContract() {
        legacyImportRejectsCollidingPlatformAndOtherFactoryActors();
    }
}

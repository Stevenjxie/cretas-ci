package com.cretas.aims.service.factory.impl;

import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import static org.assertj.core.api.Assertions.assertThat;

class StocktakeSixDecimalDriftContractTest {
    @Test
    void detectsMicroUnitDifferenceEvenWhenSnapshotEndsInZeros() {
        assertThat(FactoryStocktakeServiceImpl.rawInventoryDrifted(
                new BigDecimal("10.000001"), new BigDecimal("10.000000"))).isTrue();
        assertThat(FactoryStocktakeServiceImpl.rawInventoryDrifted(
                new BigDecimal("10.000000"), new BigDecimal("10.000000"))).isFalse();
    }
}

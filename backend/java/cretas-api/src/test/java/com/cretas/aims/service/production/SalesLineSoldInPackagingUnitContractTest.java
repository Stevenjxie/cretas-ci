package com.cretas.aims.service.production;

import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.service.unit.TestUnitContractFactory;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B461: the auto-plan for a sales line shows its remaining quantity in order units. Whether the line is
 * sold in its packaging snapshot's unit is decided here, through the unit contract, never by comparing
 * unit strings. The order line may carry the English alias ({@code case}) while the snapshot stores the
 * Chinese code ({@code 箱}); a raw string comparison called them different and showed base units
 * (18 kg) under the order unit label instead of 3 cases.
 */
class SalesLineSoldInPackagingUnitContractTest {

    private static final String FACTORY_ID = "F006";

    private final SalesOrderPlanQuantityNormalizer normalizer =
            new SalesOrderPlanQuantityNormalizer(TestUnitContractFactory.contract());

    @Test
    void aliasOfThePackagingUnitIsTheSameUnit() {
        assertThat(normalizer.isSoldInPackagingUnit(FACTORY_ID, line("case", "箱", "kg", "6"))).isTrue();
        assertThat(normalizer.isSoldInPackagingUnit(FACTORY_ID, line("箱", "case", "kg", "6"))).isTrue();
    }

    @Test
    void identicalWritingIsTheSameUnit() {
        assertThat(normalizer.isSoldInPackagingUnit(FACTORY_ID, line("case", "case", "kg", "6"))).isTrue();
    }

    @Test
    void aLineSoldInTheBaseUnitIsNotPackaged() {
        assertThat(normalizer.isSoldInPackagingUnit(FACTORY_ID, line("kg", "箱", "kg", "6"))).isFalse();
    }

    @Test
    void anIncompleteSnapshotIsNotPackaged() {
        assertThat(normalizer.isSoldInPackagingUnit(FACTORY_ID, line("case", "箱", null, "6"))).isFalse();
        assertThat(normalizer.isSoldInPackagingUnit(FACTORY_ID, line("case", "箱", "kg", null))).isFalse();
        assertThat(normalizer.isSoldInPackagingUnit(FACTORY_ID, line("case", "箱", "kg", "0"))).isFalse();
        assertThat(normalizer.isSoldInPackagingUnit(FACTORY_ID, line(null, "箱", "kg", "6"))).isFalse();
        assertThat(normalizer.isSoldInPackagingUnit(FACTORY_ID, null)).isFalse();
    }

    private static SalesOrderItem line(String unit, String packagingUnit, String baseUnit, String factor) {
        SalesOrderItem item = new SalesOrderItem();
        item.setQuantity(new BigDecimal("4"));
        item.setUnit(unit);
        item.setPackagingUnit(packagingUnit);
        item.setPackagingBaseUnit(baseUnit);
        item.setPackagingFactor(factor == null ? null : new BigDecimal(factor));
        return item;
    }
}

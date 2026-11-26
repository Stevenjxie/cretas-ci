package com.cretas.aims.support;

import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.product.ProductPackagingSpec;
import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

public final class FinishedGoodsPackagingFixture {
    private FinishedGoodsPackagingFixture() {
    }

    public static ProductPackagingSpec carton(String factory, String sku, String unit) {
        ProductPackagingSpec spec = new ProductPackagingSpec();
        spec.setFactoryId(factory);
        spec.setProductTypeId(sku);
        spec.setName("标准箱");
        spec.setPackageUnit("case");
        spec.setBaseUnit(unit);
        spec.setConversionFactor(new BigDecimal("5"));
        spec.setDefaultSpec(true);
        return spec;
    }

    public static void assertSnapshot(FinishedGoodsBatch batch, ProductPackagingSpec spec) {
        assertThat(batch.getPackagingSpecId()).as("frozen specification ID").isEqualTo(spec.getId());
        assertThat(batch.getPackagingSpecName()).isEqualTo(spec.getName());
        assertThat(batch.getPackagingUnit()).isEqualTo(spec.getPackageUnit());
        assertThat(batch.getPackagingBaseUnit()).isEqualTo(spec.getBaseUnit());
        assertThat(batch.getPackagingFactor()).isEqualByComparingTo(spec.getConversionFactor());
    }

    public static void assertNoSnapshot(FinishedGoodsBatch batch) {
        assertThat(batch.getPackagingSpecId()).isNull();
        assertThat(batch.getPackagingSpecName()).isNull();
        assertThat(batch.getPackagingUnit()).isNull();
        assertThat(batch.getPackagingBaseUnit()).isNull();
        assertThat(batch.getPackagingFactor()).isNull();
    }
}

package com.cretas.aims.service.inventory;

import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.product.ProductPackagingSpec;
import com.cretas.aims.repository.product.ProductPackagingSpecRepository;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;

import java.math.BigDecimal;
import java.util.List;

public final class FinishedGoodsPackagingSnapshot {
    private FinishedGoodsPackagingSnapshot() {
    }

    /** Freeze the unique, active, compatible default carton specification when creating a batch. */
    public static void freeze(FinishedGoodsBatch batch, ProductPackagingSpecRepository specifications) {
        if (specifications == null) {
            return;
        }
        List<ProductPackagingSpec> activeCaseSpecs = specifications
                .findByFactoryIdAndProductTypeIdAndActiveTrueOrderBySortOrderAscCreatedAtAsc(
                        batch.getFactoryId(), batch.getProductTypeId()).stream()
                .filter(spec -> isCartonUnit(spec.getPackageUnit()))
                .toList();
        if (activeCaseSpecs.size() != 1) {
            return;
        }
        activeCaseSpecs.stream()
                .filter(spec -> Boolean.TRUE.equals(spec.getDefaultSpec()))
                .filter(spec -> FgQuantityUnitConverter.hasPackagingSpec(
                        spec.getPackageUnit(), spec.getBaseUnit(), spec.getConversionFactor()))
                .filter(spec -> !isCartonUnit(batch.getUnit())
                        && FgQuantityUnitConverter.convert(BigDecimal.ONE, batch.getUnit(), spec.getBaseUnit(), null) != null)
                .findFirst()
                .ifPresent(spec -> {
                    batch.setPackagingSpecId(spec.getId());
                    batch.setPackagingSpecName(spec.getName());
                    batch.setPackagingUnit(spec.getPackageUnit());
                    batch.setPackagingBaseUnit(spec.getBaseUnit());
                    batch.setPackagingFactor(spec.getConversionFactor());
                });
    }

    public static void copyFrom(FinishedGoodsBatch source, FinishedGoodsBatch target) {
        target.setPackagingSpecId(source.getPackagingSpecId());
        target.setPackagingSpecName(source.getPackagingSpecName());
        target.setPackagingUnit(source.getPackagingUnit());
        target.setPackagingBaseUnit(source.getPackagingBaseUnit());
        target.setPackagingFactor(source.getPackagingFactor());
    }

    public static boolean matches(FinishedGoodsBatch first, FinishedGoodsBatch other) {
        return Snapshot.from(first).equals(Snapshot.from(other));
    }

    /** Compare all five persisted values together, ignoring numeric scale in the factor. */
    private record Snapshot(String specId, String name, String packageUnit, String baseUnit, BigDecimal factor) {
        private static Snapshot from(FinishedGoodsBatch batch) {
            BigDecimal factor = batch.getPackagingFactor();
            return new Snapshot(batch.getPackagingSpecId(), batch.getPackagingSpecName(),
                    batch.getPackagingUnit(), batch.getPackagingBaseUnit(),
                    factor == null ? null : factor.stripTrailingZeros());
        }
    }

    private static boolean isCartonUnit(String unit) {
        return "箱".equals(UnitContractServiceImpl.crossLanguageCode(unit));
    }
}

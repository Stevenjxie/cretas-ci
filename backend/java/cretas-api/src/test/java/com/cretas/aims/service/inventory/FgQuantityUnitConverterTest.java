package com.cretas.aims.service.inventory;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 🔴 C1 (2026-07-05): FgQuantityUnitConverter — 成品(FG)批次跨单位换算。
 *
 * <p>F006 现场确认: 同一产品的成品批次可能分别记录为 kg (小结填了 productWeight) 与 盒 (未填,
 * 沿用计数单位)。本测试锁定换算方向 + 诚实 null 边界。
 */
@DisplayName("FgQuantityUnitConverter — FG 批次跨单位换算")
class FgQuantityUnitConverterTest {

    @Test
    @DisplayName("箱规快照: 2箱(24盒/箱)换算为48盒")
    void convertsOuterPackageToBaseUnit() {
        BigDecimal result = FgQuantityUnitConverter.convertWithPackaging(
                new BigDecimal("2"), "箱", "盒", null,
                "箱", "盒", new BigDecimal("24"),
                null, null, null);

        assertEquals(0, new BigDecimal("48").compareTo(result));
    }

    @Test
    @DisplayName("不同箱规: 2箱(24盒/箱)等于4箱(12盒/箱)")
    void convertsBetweenTwoPackagingSpecs() {
        BigDecimal result = FgQuantityUnitConverter.convertWithPackaging(
                new BigDecimal("2"), "箱", "箱", null,
                "箱", "盒", new BigDecimal("24"),
                "箱", "盒", new BigDecimal("12"));

        assertEquals(0, new BigDecimal("4.0000").compareTo(result));
    }

    @Test
    @DisplayName("同单位(字符串相等) → 原样返回, 不换算")
    void sameUnit_returnsAsIs() {
        BigDecimal qty = new BigDecimal("4454.5");
        assertEquals(0, qty.compareTo(FgQuantityUnitConverter.convert(qty, "盒", "盒", null)));
        assertEquals(0, new BigDecimal("0.45").compareTo(
                FgQuantityUnitConverter.convert(new BigDecimal("0.45"), "kg", "kg", null)));
    }

    @Test
    @DisplayName("计数单位(盒) → kg: qty × gramsPerUnit / 1000")
    void countToKg() {
        // 1 盒 = 120g → 10 盒 = 1.2kg
        BigDecimal result = FgQuantityUnitConverter.convert(new BigDecimal("10"), "盒", "kg", new BigDecimal("120"));
        assertEquals(0, new BigDecimal("1.2000").compareTo(result));
    }

    @Test
    @DisplayName("袋装 SKU 也是计数单位: 10袋×200g=2kg")
    void bagCountToKg() {
        BigDecimal result = FgQuantityUnitConverter.convert(
                new BigDecimal("10"), "袋", "kg", new BigDecimal("200"));
        assertEquals(0, new BigDecimal("2.0000").compareTo(result));
    }

    @Test
    @DisplayName("kg → 计数单位(盒): qty × 1000 / gramsPerUnit")
    void kgToCount() {
        // gramsPerUnit=120g/盒 → 0.45kg = 450g / 120g = 3.75 盒
        BigDecimal result = FgQuantityUnitConverter.convert(new BigDecimal("0.45"), "kg", "盒", new BigDecimal("120"));
        assertEquals(0, new BigDecimal("3.75").compareTo(result));
    }

    @Test
    @DisplayName("🔴 现场复现: 0.45kg 批次 + 4454.5盒 批次同产品 → 各自换算到统一单位后才可加总")
    void liveConfirmedMixedUnitScenario() {
        // 每盒 15g (F006 real product 例) — 4454.5 盒 = 66.8175 kg
        BigDecimal gramsPerUnit = new BigDecimal("15");
        BigDecimal boxBatchInKg = FgQuantityUnitConverter.convert(new BigDecimal("4454.5"), "盒", "kg", gramsPerUnit);
        BigDecimal kgBatch = new BigDecimal("0.45");
        BigDecimal totalKg = boxBatchInKg.add(kgBatch);
        assertEquals(0, new BigDecimal("66.8175").compareTo(boxBatchInKg));
        assertEquals(0, new BigDecimal("67.2675").compareTo(totalKg));
    }

    @Test
    @DisplayName("换算需要但 gramsPerUnit 缺失 → 诚实 null, 不臆造")
    void missingGramsPerUnit_returnsNull() {
        assertNull(FgQuantityUnitConverter.convert(new BigDecimal("10"), "盒", "kg", null));
        assertNull(FgQuantityUnitConverter.convert(new BigDecimal("10"), "kg", "盒", BigDecimal.ZERO));
        assertNull(FgQuantityUnitConverter.convert(new BigDecimal("10"), "kg", "盒", new BigDecimal("-5")));
    }

    @Test
    @DisplayName("双方都是计数单位但字符串不同(盒 vs 个) → 换算系数未知, 诚实 null")
    void bothCountDifferentStrings_returnsNull() {
        assertNull(FgQuantityUnitConverter.convert(new BigDecimal("10"), "盒", "个", new BigDecimal("120")));
    }

    @Test
    @DisplayName("不支持的非科学单位 → 换算系数未知, 诚实 null")
    void bothNonCountDifferentStrings_returnsNull() {
        assertNull(FgQuantityUnitConverter.convert(new BigDecimal("10"), "kg", "stone", new BigDecimal("120")));
    }

    @Test
    @DisplayName("科学质量单位→包装单位: 500g/盒 时 500g 应为 1 盒")
    void gramsToBoxUsesMassFactorAndPackagingWeight() {
        assertEquals(0, new BigDecimal("1.00").compareTo(
                FgQuantityUnitConverter.convert(new BigDecimal("500"), "g", "box", new BigDecimal("500"))));
    }

    @Test
    @DisplayName("包装单位→科学质量单位: 500g/盒 时 1盒 应为 500g")
    void boxToGramsUsesMassFactorAndPackagingWeight() {
        assertEquals(0, new BigDecimal("500.000").compareTo(
                FgQuantityUnitConverter.convert(new BigDecimal("1"), "box", "g", new BigDecimal("500"))));
    }

    @Test
    @DisplayName("科学质量别名按内置因子换算: 公斤→克")
    void chineseMassAliasUsesBuiltInFactor() {
        assertEquals(0, new BigDecimal("1000").compareTo(
                FgQuantityUnitConverter.convert(new BigDecimal("1"), "公斤", "克", null)));
    }

    @Test
    @DisplayName("同一科学量纲的体积单位按内置因子换算")
    void volumeUnitsUseBuiltInFactor() {
        assertEquals(0, new BigDecimal("1000").compareTo(
                FgQuantityUnitConverter.convert(new BigDecimal("1"), "升", "毫升", null)));
    }

    @Test
    @DisplayName("体积与包装单位禁止借用 gramsPerUnit 换算")
    void volumeToPackagingFailsClosed() {
        assertNull(FgQuantityUnitConverter.convert(
                new BigDecimal("1"), "l", "box", new BigDecimal("500")));
    }

    @Test
    @DisplayName("外层箱/case 无包装快照时不得借用每盒克重")
    void caseToMassRequiresPackagingSnapshot() {
        assertNull(FgQuantityUnitConverter.convert(new BigDecimal("1"), "case", "g", new BigDecimal("500")));
        assertNull(FgQuantityUnitConverter.convert(new BigDecimal("5000"), "g", "case", new BigDecimal("500")));
    }

    @Test
    @DisplayName("case 包装快照展开为 10 盒后按每盒克重换算")
    void caseSnapshotExpandsBeforeMassConversion() {
        assertEquals(0, new BigDecimal("5000").compareTo(FgQuantityUnitConverter.convertWithPackaging(
                new BigDecimal("1"), "case", "g", new BigDecimal("500"),
                "箱", "盒", new BigDecimal("10"),
                null, null, null)));
    }

    @Test
    @DisplayName("box/盒 快照别名可展开，其他计数单位仍不合并")
    void boxSnapshotAliasExpandsButDistinctCountsDoNot() {
        assertEquals(0, new BigDecimal("1").compareTo(FgQuantityUnitConverter.convertWithPackaging(
                new BigDecimal("5000"), "g", "box", new BigDecimal("500"),
                null, null, null,
                "盒", "个", new BigDecimal("10"))));
        assertNull(FgQuantityUnitConverter.convertWithPackaging(
                new BigDecimal("1"), "件", "个", new BigDecimal("500"),
                null, null, null, null, null, null));
    }

    @Test
    @DisplayName("期初基本单位快照: 16盒可换算为2箱且不会在盒→盒时重复乘箱规")
    void baseUnitOpeningSnapshotConvertsOnlyWhenTargetIsPackageUnit() {
        assertEquals(0, new BigDecimal("2").compareTo(FgQuantityUnitConverter.convertWithPackaging(
                new BigDecimal("16"), "盒", "箱", null,
                "箱", "盒", new BigDecimal("8"),
                "箱", "盒", new BigDecimal("8"))));
        assertEquals(0, new BigDecimal("16").compareTo(FgQuantityUnitConverter.convertWithPackaging(
                new BigDecimal("16"), "盒", "盒", null,
                "箱", "盒", new BigDecimal("8"),
                "箱", "盒", new BigDecimal("8"))));
    }

    @Test
    @DisplayName("qty 为 null → 返回 null")
    void nullQty_returnsNull() {
        assertNull(FgQuantityUnitConverter.convert(null, "盒", "kg", new BigDecimal("120")));
    }

    @Test
    @DisplayName("单位为 null 且不相等 → 诚实 null (不可判断是否需换算)")
    void nullUnit_notEqual_returnsNull() {
        assertNull(FgQuantityUnitConverter.convert(new BigDecimal("10"), null, "kg", new BigDecimal("120")));
        assertNull(FgQuantityUnitConverter.convert(new BigDecimal("10"), "kg", null, new BigDecimal("120")));
    }

    @Test
    @DisplayName("单位都为 null → 未知，不能当作相同单位")
    void bothNullUnit_returnsNull() {
        BigDecimal qty = new BigDecimal("10");
        assertNull(FgQuantityUnitConverter.convert(qty, null, null, null));
    }
}

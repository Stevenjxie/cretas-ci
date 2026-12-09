package com.cretas.aims.service.inventory;

import java.math.BigDecimal;

/**
 * 盒⇄kg 投料折算 — 逐道录入把「计数单位(盒/个/件/只)」的成品(FG)/半成品(SFI)库存来源, 折算为 kg 口径的
 * 投料/扣减/成本核算。折算依据 {@link com.cretas.aims.entity.ProductType#getGramsPerUnit()}
 * (每盒/份标准克重, "1 份/盒 = X 克"; 与 报工末道 份/盒→kg + 成品入库换算 同源)。
 *
 * <p>客户 (张权) 澄清: 盒↔kg 折算是<b>确定性</b>的 (每盒克重 BOM/SKU 固定), 故盒装成品可作 kg 道投料来源。
 *
 * <p>🔴 <b>诚实 null (禁止降级)</b>: 计数单位来源<b>缺</b> gramsPerUnit → 无法折算 → 返 {@code null}
 * (调用方 loud-fail / 成本判未知), <b>绝不臆造 1盒=1kg 或猜克重</b>。
 *
 * <p>换算口径与 {@link com.cretas.aims.service.restock.RestockUnitConverter#kgToBox} 一致
 * (盒 = kg × 1000 / gramsPerUnit, scale=2 HALF_UP), 但此工具额外承担「计数单位判定 + kg 直投透传」。
 */
public final class FeedUnitConverter {

    private FeedUnitConverter() {}

    /**
     * 计数单位判定 — 与前端 {@code utils/feedUnitConversion.ts#isCountUnit} 同口径。
     * 计数单位库存 (气调成品常按盒计) 与本道 kg 投料口径不同, 需经 gramsPerUnit 折算。
     *
     * <p>🔴 <b>先问权威表的量纲</b> ({@code COUNT} / {@code PACKAGE} 即计数单位), 再退回原来的
     * 中文子串判定。原实现<b>只匹配中文字符</b>, 于是 {@code bag / box / pack / pcs / bottle / can}
     * 这些<b>英文码一律判为 false → 被当成质量单位走 kg 数学</b> —— 客户 2026-07-31 那个 SKU 的
     * 单位存的正是 {@code bag}。这类错<b>不报错</b>, 只是算出来的数不对, 比 409 拦截更难发现。</p>
     *
     * <p>两段式是<b>刻意</b>的, 不是保险起见:</p>
     * <ul>
     *   <li>权威表按 code/别名<b>精确</b>查, 认得 24 组系统单位的中英两种写法;</li>
     *   <li>中文子串那段是<b>模糊</b>匹配, 认得「盒(500g)」「大盒」这类复合标签 —— 权威表查不到。
     *       此匹配方法只用于分类；实际换算还要求精确识别单位，不以模糊匹配作为换算依据。</li>
     * </ul>
     *
     * <p>⚠️ 因此本次<b>新增</b>被判为计数单位的有: 全部英文码, 以及中文的 箱/框/筐/桶/卷/片/项。
     * 它们此前被当成质量单位直接按 kg 透传; 之后要求 gramsPerUnit, 缺了会走上面的「诚实 null」
     * 而<b>不再</b>静默按 kg 算。那正是期望行为 —— 但确实会让一部分原来"悄悄算完"的数据开始报错。</p>
     */
    public static boolean isCountUnit(String unit) {
        if (unit == null) {
            return false;
        }
        return com.cretas.aims.service.unit.impl.UnitContractServiceImpl.isBuiltInCountingUnit(unit)
                || unit.contains("盒") || unit.contains("袋") || unit.contains("包")
                || unit.contains("个") || unit.contains("件") || unit.contains("只")
                || unit.contains("份") || unit.contains("瓶") || unit.contains("罐");
    }

    /**
     * 把 kg 投料量折算为来源库存的<b>原生单位</b>数量 (供扣减 + 成本核算, 两者用同一折算 → 口径一致)。
     *
     * <ul>
     *   <li><b>计数单位来源</b> (盒/个/件/只): 盒数 = {@code feedKg × 1000 / gramsPerUnit} (scale=2, HALF_UP);
     *       gramsPerUnit 缺失/非正 → 返 {@code null} (诚实 null, 禁止臆造)。</li>
     *   <li><b>质量单位</b>: 通过统一入口换算；未知单位及缺包装快照的外箱返回 null。</li>
     * </ul>
     *
     * @param feedKg        本道投料量 (kg)
     * @param sourceUnit    来源库存原生单位 (FG/SFI 的 unit 字段)
     * @param gramsPerUnit  来源产品的每盒标准克重 (ProductType.gramsPerUnit; 计数单位来源必需)
     * @return 折算后的原生单位数量 (kg 源 = feedKg 原值; 盒源 = 盒数); 计数单位缺克重 → {@code null}
     */
    public static BigDecimal feedKgToSourceUnit(BigDecimal feedKg, String sourceUnit, BigDecimal gramsPerUnit) {
        if (feedKg == null) {
            return null;
        }
        if (com.cretas.aims.service.unit.impl.UnitContractServiceImpl.describeBuiltIn(sourceUnit).isEmpty()) {
            return null;
        }
        if ("箱".equals(com.cretas.aims.service.unit.impl.UnitContractServiceImpl.describeBuiltIn(sourceUnit).get().code())) {
            // An outer case requires its packaging snapshot; per-unit mass is not a case factor.
            return null;
        }
        if (!isCountUnit(sourceUnit)) {
            return com.cretas.aims.service.unit.UnitConversionGateway.convertWithRecordedGrams(
                    feedKg, "kg", sourceUnit, gramsPerUnit);
        }
        if (gramsPerUnit == null || gramsPerUnit.compareTo(BigDecimal.ZERO) <= 0) {
            return null; // 🔴 诚实 null: 计数单位来源缺每盒克重 → 无法折算 (禁止降级)
        }
        return com.cretas.aims.service.unit.UnitConversionGateway.kilogramsToRecordedUnits(feedKg, gramsPerUnit);
    }
}

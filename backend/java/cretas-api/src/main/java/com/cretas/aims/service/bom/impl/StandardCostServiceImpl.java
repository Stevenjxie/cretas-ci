package com.cretas.aims.service.bom.impl;

import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.bom.BomRecipe;
import com.cretas.aims.entity.bom.OverheadCostConfig;
import com.cretas.aims.entity.rd.QuotationTask;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.bom.OverheadCostConfigRepository;
import com.cretas.aims.repository.rd.QuotationTaskRepository;
import com.cretas.aims.service.bom.BomRecipeService;
import com.cretas.aims.service.bom.StandardCostService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

/**
 * 六扇门 D1: 同口径标准成本解析实现.
 *
 * <p>组装 = BOM 料标准 ({@link BomRecipe#getTotalMaterialCost()}) + 研发预估标准人工
 * ({@link QuotationTask#getLaborPerKg()} 元/kg → 折算到每单位成品)。
 *
 * <p>详见 {@link StandardCostService} 接口文档的口径定义与诚实-null 规则。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StandardCostServiceImpl implements StandardCostService {

    /** 单位成本计算 scale, 与 CostRollupUtil.COST_SCALE 对齐. */
    private static final int COST_SCALE = 4;
    private static final BigDecimal GRAMS_PER_KG = new BigDecimal("1000");

    /**
     * 修2: 标准人工解析结果, 区分三种"为何 null"的语义:
     * <ul>
     *   <li>{@code value != null} — 成功算出标准人工单位成本</li>
     *   <li>{@code value == null, skipReason contains "单位"} — 产品 outputUnit 非 g/kg,
     *       无法折算到 kg; 超支报警对此产品永久禁用 → caliberHint 必须说明单位</li>
     *   <li>{@code value == null, skipReason 其他} — 正常缺配置 (无研发任务/laborPerKg 空等)</li>
     * </ul>
     */
    private record LaborResult(BigDecimal value, String skipReason) {
        static LaborResult of(BigDecimal value) { return new LaborResult(value, null); }
        static LaborResult skip(String reason) { return new LaborResult(null, reason); }
    }

    /** B520: 月度固定制费的分摊方式与计价单位 (演示与现行配置均为 FIXED + 元/月). */
    private static final String FIXED_ALLOCATION = "FIXED";
    private static final String MONTHLY_PRICE_UNIT = "元/月";
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    /** 标准制费解析结果: 只有 ALLOCATED 时 value 非 null. */
    private record OverheadResult(BigDecimal value, OverheadStatus status, String hint) {
    }

    private final BomRecipeService bomRecipeService;
    private final QuotationTaskRepository quotationTaskRepository;
    private final OverheadCostConfigRepository overheadCostConfigRepository;
    private final ProductionBatchRepository productionBatchRepository;
    private final ProductTypeRepository productTypeRepository;

    /** 两参入口取「上一个已结束月」用的时钟 (Asia/Shanghai); 测试可替换. */
    private Clock clock = Clock.system(BUSINESS_ZONE);

    /**
     * 可选注入: 统一单位换算 (R13 / #7 drift sweep, 2026-06-22).
     *
     * <p>消除本类原 {@link #toKilograms} 本地硬编码 g/kg switch 的 drift —
     * 委托 {@link com.cretas.aims.service.UnitConversionService#toKg} 让斤/吨/mg
     * 也能折算到 kg (与 BOM 成本点 R13 同源)。
     *
     * <p>{@code @Autowired(required = false)} + null fallback: 单测旧构造器
     * (2-arg @RequiredArgsConstructor) 不传时退化为本地 g/kg switch (旧行为不崩),
     * 与 {@code BomServiceImpl} R13 一致。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.UnitConversionService unitConversionService;

    @Override
    @Transactional(readOnly = true)
    public StandardUnitCost resolveStandardUnitCost(String factoryId, String productTypeId) {
        // 调用方没有期间入参 → Asia/Shanghai 上一个已结束的自然月: 整月制费 ÷ 整月完工, 月内稳定。
        // (当前月的分母只是月初至今, 单位制费天天变且偏高。) 所用月份与口径写在返回值里。
        YearMonth lastClosedMonth = YearMonth.now(clock.withZone(BUSINESS_ZONE)).minusMonths(1);
        return resolve(factoryId, productTypeId, lastClosedMonth, OverheadMonthBasis.LAST_CLOSED_MONTH);
    }

    @Override
    @Transactional(readOnly = true)
    public StandardUnitCost resolveStandardUnitCost(String factoryId, String productTypeId, YearMonth overheadMonth) {
        if (overheadMonth == null) {
            throw new IllegalArgumentException("overheadMonth 不能为空");
        }
        return resolve(factoryId, productTypeId, overheadMonth, OverheadMonthBasis.REQUESTED);
    }

    private StandardUnitCost resolve(String factoryId, String productTypeId, YearMonth overheadMonth,
                                     OverheadMonthBasis monthBasis) {
        if (factoryId == null || productTypeId == null) {
            return StandardUnitCost.builder()
                    .laborIncluded(false)
                    .overheadMonth(overheadMonth.toString())
                    .overheadMonthBasis(monthBasis)
                    .caliberHint("缺少工厂或产品标识，无法解析标准成本")
                    .build();
        }

        // ── 1. 料标准成本 (BomRecipe.totalMaterialCost, 配方料 only) ──────────
        // 修1: 查询异常直接向上抛 — 不吞成 null 当"无 BOM 配置"处理。
        //   "无 BOM" = Optional.empty() (正常业务态, 诚实跳过)。
        //   "查询失败" = 抛异常 (临时故障, 不能伪装成"缺配置"导致静默漏报超支报警)。
        BigDecimal materialUnitCost = null;
        BomRecipe recipe = null;
        Optional<BomRecipe> recipeOpt = bomRecipeService.getCurrentRecipe(factoryId, productTypeId);
        if (recipeOpt.isPresent()) {
            recipe = recipeOpt.get();
            BigDecimal mat = recipe.getTotalMaterialCost();
            // 诚实: null (含未定价料) 或 <=0 (空配方) 视为料标准不可用, 不当 0
            if (mat != null && mat.compareTo(BigDecimal.ZERO) > 0) {
                materialUnitCost = mat;
            }
        }

        // ── 2. 标准人工 (研发预估 laborPerKg → 折算到每单位成品) ──────────────
        // 修1+修2: 异常向上抛 (不吞成 null); LaborResult 区分"无配置"/"单位不支持"两种跳过语义
        LaborResult laborResult = resolveStandardLaborUnitCost(factoryId, productTypeId, recipe);
        BigDecimal laborUnitCost = laborResult.value();

        // ── 3. 标准制费 (B520): 该月固定制费合计 ÷ 该月同单位完工成品数量; 无完工 → null, 不当 0 ──
        OverheadResult overhead = resolveStandardOverheadUnitCost(
                factoryId, productTypeId, recipe, overheadMonth, monthBasis);
        BigDecimal overheadUnitCost = overhead.value();

        // ── 4. 同口径总标准成本 = 料 + 标准人工. 料或人工任一缺 → null ──
        //   ⛔ 制费不加进来 (B520 评审 H1): 实际成本 (批次单位成本 / WIP 滚算) 不含按配置分摊的制费,
        //   标准含制费会让超支报警、三价对比超支标记、订单成本拆分偏差全部变弱。制费单列, 另出含制费合计。
        boolean materialReady = materialUnitCost != null;
        boolean laborReady = laborUnitCost != null;
        BigDecimal totalUnitCost = null;
        boolean laborIncluded = false;
        String caliberHint;

        if (materialReady && laborReady) {
            BigDecimal sum = materialUnitCost.add(laborUnitCost);
            totalUnitCost = sum.setScale(COST_SCALE, RoundingMode.HALF_UP);
            laborIncluded = true;
            caliberHint = "标准成本含人工 (料 + 研发预估人工)，与含人工的实际成本同口径可比";
        } else {
            // 口径不全 → totalUnitCost 留 null, 不与含人工实际比 (避免假阳性超支报警)
            StringBuilder hint = new StringBuilder("标准成本口径不全，未与实际成本对比: ");
            if (!materialReady) {
                hint.append("BOM 料标准成本不可用 (无 ACTIVE BOM 或料未定价); ");
            }
            if (!laborReady) {
                // 修2: 区分"单位无法折算"(产品决策)与"正常缺配置", 两者 caliberHint 不同
                if (laborResult.skipReason() != null) {
                    hint.append(laborResult.skipReason()).append("; ");
                } else {
                    hint.append("缺研发预估人工 (请在研发报价任务填写 人工成本 元/kg); ");
                }
            }
            caliberHint = hint.toString().trim();
        }
        // 含制费合计: 仅展示, 不参与任何对比
        BigDecimal totalUnitCostWithOverhead = (totalUnitCost != null && overheadUnitCost != null)
                ? totalUnitCost.add(overheadUnitCost).setScale(COST_SCALE, RoundingMode.HALF_UP)
                : null;

        return StandardUnitCost.builder()
                .materialUnitCost(materialUnitCost)
                .laborUnitCost(laborUnitCost)
                .overheadUnitCost(overheadUnitCost)
                .overheadStatus(overhead.status())
                .overheadMonth(overheadMonth.toString())
                .overheadMonthBasis(monthBasis)
                // 制费说明单独一个字段 (不含金额), 不并进 caliberHint: 出口层对无价格权限者可整段隐藏
                .overheadHint(overhead.hint())
                .totalUnitCost(totalUnitCost)
                .totalUnitCostWithOverhead(totalUnitCostWithOverhead)
                .laborIncluded(laborIncluded)
                .caliberHint(caliberHint)
                .build();
    }

    /**
     * 标准制费单位成本 (B520, Steve 2026-12-11).
     *
     * <p>= 该月工厂启用的 FIXED 月度制费配置合计 ÷ 该月工厂完工成品实际产量 (只数与本产品同单位的完工)。
     * <ul>
     *   <li>分子: {@code isActive=true} 且未删除、{@code allocationMethod=FIXED}、计价单位为空或「元/月」的配置,
     *       每条金额 = 单价 × 分摊比例 (与 {@link OverheadCostConfig#calculateCost()} 同式, 现行配置比例均为 1)。
     *       配置没有生效期, 任何月份都用当前启用的配置。</li>
     *   <li>非 FIXED (PER_UNIT / PER_BATCH / 费率) 或计价单位不是按月的配置: 没有已拍板的公式, 不计入, 在说明里写明条数。</li>
     *   <li>分母: {@link ProductionBatchRepository#sumCompletedFinishedGoodsOutputByUnit} 里与产品
     *       {@link ProductType#getUnit()} 同单位的行之和 (判同规则复用 {@link ProductionBatch#sameUnitCode})。</li>
     *   <li>分母为空或不为正 → {@link OverheadStatus#NO_COMPLETIONS}, value = null (绝不返回 0)。</li>
     *   <li>结果只单列展示, 不进 totalUnitCost (超支对比口径仍是料 + 人工)。</li>
     * </ul>
     * 查询异常向上抛 (与料/人工一致, 不把故障伪装成「未配置」)。
     */
    private OverheadResult resolveStandardOverheadUnitCost(String factoryId, String productTypeId,
                                                           BomRecipe recipe, YearMonth month,
                                                           OverheadMonthBasis monthBasis) {
        // 所用月份的说法: 默认月明说「上月」并带出具体月份; 调用方指定的月份直接写月份
        String monthLabel = monthBasis == OverheadMonthBasis.LAST_CLOSED_MONTH
                ? "上月（" + month + "，未指定期间时取上一个已结束月）"
                : month.toString();
        // 副产品: 共担人工/制费留在主产品与联产品上 (见 resolveStandardLaborUnitCost 的会计政策说明), 不重复分摊
        if (recipe != null && recipe.getOutputRole() == BomRecipe.OutputRole.BY_PRODUCT) {
            return new OverheadResult(null, OverheadStatus.NOT_APPLICABLE, null);
        }

        List<OverheadCostConfig> active = overheadCostConfigRepository
                .findByFactoryIdAndIsActiveTrueAndDeletedAtIsNullOrderBySortOrderAsc(factoryId);
        BigDecimal monthlyTotal = BigDecimal.ZERO;
        int applied = 0;
        int unapplied = 0;
        for (OverheadCostConfig config : active) {
            // 仓储已按工厂过滤; 这里再核一次, 别的工厂/停用/已删的配置即使被错误返回也不进分子
            if (!factoryId.equals(config.getFactoryId()) || !Boolean.TRUE.equals(config.getIsActive())
                    || config.getDeletedAt() != null) {
                continue;
            }
            if (!isMonthlyFixed(config) || config.getUnitPrice() == null) {
                unapplied++;
                continue;
            }
            BigDecimal rate = config.getAllocationRate() == null ? BigDecimal.ONE : config.getAllocationRate();
            monthlyTotal = monthlyTotal.add(config.getUnitPrice().multiply(rate));
            applied++;
        }
        String unappliedNote = unapplied > 0
                ? "；另有 " + unapplied + " 项非固定月度制费配置未计入 (暂无分摊公式)"
                : "";
        if (applied == 0 || monthlyTotal.compareTo(BigDecimal.ZERO) <= 0) {
            return new OverheadResult(null, OverheadStatus.NOT_CONFIGURED,
                    unapplied > 0 ? "未配置固定月度制费" + unappliedNote : null);
        }

        Optional<ProductType> productType = productTypeRepository.findByIdAndFactoryId(productTypeId, factoryId);
        String productUnit = productType.map(ProductType::getUnit).orElse(null);
        if (productUnit == null || productUnit.isBlank()) {
            return new OverheadResult(null, OverheadStatus.PRODUCT_UNIT_MISSING,
                    "产品没有计量单位，制费无法分摊" + unappliedNote);
        }

        BigDecimal completedQuantity = BigDecimal.ZERO;
        List<Object[]> rows = productionBatchRepository.sumCompletedFinishedGoodsOutputByUnit(
                factoryId, month.atDay(1).atStartOfDay(), month.plusMonths(1).atDay(1).atStartOfDay());
        for (Object[] row : rows) {
            if (row == null || row.length < 2 || row[0] == null || row[1] == null) {
                continue;
            }
            // 只数与产品同单位的完工; 不同单位不可相加, 也不折算
            if (ProductionBatch.sameUnitCode(productUnit, row[0].toString())) {
                completedQuantity = completedQuantity.add(new BigDecimal(row[1].toString()));
            }
        }
        if (completedQuantity.compareTo(BigDecimal.ZERO) <= 0) {
            return new OverheadResult(null, OverheadStatus.NO_COMPLETIONS,
                    monthLabel + "无完工，制费无法分摊" + unappliedNote);
        }

        BigDecimal unitCost = monthlyTotal.divide(completedQuantity, COST_SCALE, RoundingMode.HALF_UP);
        return new OverheadResult(unitCost, OverheadStatus.ALLOCATED,
                "制费单列，不参与超支对比：按" + monthLabel + "固定制费合计 ÷ 该月完工成品数量 ("
                        + productUnit.trim() + ") 分摊" + unappliedNote);
    }

    /** FIXED 且计价单位为空或「元/月」才算月度固定制费; 其它一律不套公式. */
    private static boolean isMonthlyFixed(OverheadCostConfig config) {
        if (config.getAllocationMethod() == null
                || !FIXED_ALLOCATION.equals(config.getAllocationMethod().trim())) {
            return false;
        }
        String priceUnit = config.getPriceUnit();
        return priceUnit == null || priceUnit.isBlank() || MONTHLY_PRICE_UNIT.equals(priceUnit.trim());
    }

    /**
     * 标准人工单位成本 = 研发预估 {@code laborPerKg} (元/kg成品) × 单位成品 kg.
     *
     * <p>单位成品 kg = {@code BomRecipe.outputQuantityPerUnit} 按 {@code outputUnit} 折算到 kg:
     * <ul>
     *   <li>outputUnit = "g"  → kg = outputQuantityPerUnit / 1000</li>
     *   <li>outputUnit = "kg" → kg = outputQuantityPerUnit</li>
     *   <li>其他单位 (个/件/盒/...) → 无法折算到 kg → LaborResult.skip 含"单位"说明</li>
     * </ul>
     *
     * <p><b>修1</b>: 不再 catch 查询异常 — 临时 DB 故障必须向上抛, 不能被当"正常缺配置"处理。
     * "正常缺配置" = Optional.empty() (无研发任务) 或 laborPerKg null/<=0 (任务存在但未填)。
     *
     * <p><b>修2</b>: 当 outputUnit 不可折算时返回 {@code LaborResult.skip} 含单位说明,
     * 而非"缺研发预估人工" — 让 caliberHint 可见"此产品单位 X 无法折算到 kg → 超支报警禁用"。
     * net-content 折算 (盒×净重/克重) 标为待 Steve 决策: BomRecipe 有 gramsPerUnit 字段时可顺手支持;
     * 当前 gramsPerUnit 尚未普遍填写, 不擅自造, 只做可见化。
     */
    private LaborResult resolveStandardLaborUnitCost(String factoryId, String productTypeId, BomRecipe recipe) {
        /*
         * BY_PRODUCT inventory value is its configured NRV. Shared labor and overhead remain
         * with MAIN/CO_PRODUCT outputs after the by-product credit; adding quotation labor
         * again here would double count it. Zero is therefore an explicit accounting policy,
         * not a fallback for missing data.
         */
        if (recipe != null && recipe.getOutputRole() == BomRecipe.OutputRole.BY_PRODUCT) {
            return LaborResult.of(BigDecimal.ZERO.setScale(COST_SCALE, RoundingMode.HALF_UP));
        }
        // 修1: 研发报价任务查询异常直接向上抛 (不 catch 吞成 null)
        Optional<QuotationTask> taskOpt = quotationTaskRepository
                .findFirstByFactoryIdAndProductTypeIdOrderByCreatedAtDesc(factoryId, productTypeId);
        if (taskOpt.isEmpty()) {
            log.debug("[D1-StdCost] 产品 {} 无研发报价任务 → 无标准人工", productTypeId);
            return LaborResult.skip(null);
        }
        BigDecimal laborPerKg = taskOpt.get().getLaborPerKg();
        if (laborPerKg == null || laborPerKg.compareTo(BigDecimal.ZERO) <= 0) {
            log.debug("[D1-StdCost] 产品 {} 研发报价任务无 laborPerKg → 无标准人工", productTypeId);
            return LaborResult.skip(null);
        }

        // 单位成品 kg (BOM 的 outputQuantityPerUnit + outputUnit)
        if (recipe == null) {
            log.debug("[D1-StdCost] 产品 {} 无 BOM, 无法折算单位成品 kg → 无标准人工", productTypeId);
            return LaborResult.skip(null);
        }
        BigDecimal outputQtyPerUnit = recipe.getOutputQuantityPerUnit();
        if (outputQtyPerUnit == null || outputQtyPerUnit.compareTo(BigDecimal.ZERO) <= 0) {
            log.debug("[D1-StdCost] 产品 {} BOM outputQuantityPerUnit={} 非正 → 无标准人工",
                    productTypeId, outputQtyPerUnit);
            return LaborResult.skip(null);
        }
        BigDecimal unitKg = toKilograms(outputQtyPerUnit, recipe.getOutputUnit());
        if (unitKg == null
                && recipe.getNetContentQuantity() != null
                && recipe.getNetContentQuantity().compareTo(BigDecimal.ZERO) > 0) {
            BigDecimal netContentKg = toKilograms(
                    recipe.getNetContentQuantity(),
                    recipe.getNetContentUnit());
            if (netContentKg != null) {
                unitKg = outputQtyPerUnit.multiply(netContentKg);
            }
        }
        if (unitKg == null) {
            // 修2: 单位无法折算 → warn 级别 (可见) + 明确说明"超支报警对本品禁用"
            String outputUnit = recipe.getOutputUnit();
            log.warn("[D1-StdCost] 产品 {} BOM outputUnit={} 无法折算到 kg → 标准人工缺失, 超支报警对本品禁用。" +
                            "请为包装单位配置可换算为重量的净含量。",
                    productTypeId, outputUnit);
            return LaborResult.skip(
                    "产品单位 \"" + outputUnit + "\" 无法折算到 kg, 标准人工缺失 → 超支报警对本品禁用" +
                    "；请配置可换算为重量的净含量");
        }

        // 标准人工单位成本 = laborPerKg × unitKg
        BigDecimal allocation = recipe.getCostAllocationRatio() == null
                ? BigDecimal.ONE
                : recipe.getCostAllocationRatio().divide(new BigDecimal("100"), 8, RoundingMode.HALF_UP);
        return LaborResult.of(laborPerKg.multiply(unitKg).multiply(allocation)
                .setScale(COST_SCALE, RoundingMode.HALF_UP));
    }

    /**
     * 把 BOM 单位成品产量折算到 kg.
     *
     * <p>#7 drift sweep (2026-06-22): 优先委托 {@link com.cretas.aims.service.UnitConversionService#toKg}
     * (统一权威表, 多认斤/吨/mg 等重量单位); UnitConversionService 缺失 (旧 2-arg
     * 构造器单测) 时回退本地 g/kg switch (旧行为不变, 不崩)。
     *
     * <p>g/kg/克/千克/公斤 现有换算结果与旧 switch 完全一致 (1g=0.001kg / kg 透传);
     * 仅新增 斤(0.5kg)/吨(1000kg)/mg(0.000001kg) 的折算能力。
     *
     * @return kg 值; 单位非重量 (个/件/ml/...) 时返 null (无法折算)
     */
    private BigDecimal toKilograms(BigDecimal outputQtyPerUnit, String outputUnit) {
        // 优先委托统一换算服务 (消除 drift, 多认斤/吨/mg).
        if (unitConversionService != null) {
            return unitConversionService.toKg(outputQtyPerUnit, outputUnit);
        }
        // Fallback: UnitConversionService 未注入 (旧单测) → 本地 g/kg switch (旧行为).
        String unit = outputUnit == null ? "" : outputUnit.trim().toLowerCase();
        switch (unit) {
            case "g":
            case "克":
                return outputQtyPerUnit.divide(GRAMS_PER_KG, 8, RoundingMode.HALF_UP);
            case "kg":
            case "千克":
            case "公斤":
                return outputQtyPerUnit;
            default:
                return null;
        }
    }
}

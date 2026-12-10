package com.cretas.aims.service.production;

import com.cretas.aims.dto.report.PlanCostVarianceDTO;
import com.cretas.aims.dto.yield.OrderCostBreakdownDTO;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.MaterialConsumption;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.entity.bom.BomRecipeItem;
import com.cretas.aims.entity.lineage.BatchLineageEdge;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.InventoryOwnership;
import com.cretas.aims.entity.processentry.ProcessSheetRow;
import com.cretas.aims.entity.production.PlanStandardCostLine;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.ProcessSheetRowRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;
import com.cretas.aims.repository.SemiFinishedInventoryTransactionRepository;
import com.cretas.aims.repository.bom.BomRecipeItemRepository;
import com.cretas.aims.repository.lineage.BatchLineageEdgeRepository;
import com.cretas.aims.service.lineage.LineageEdgeRecorder;
import com.cretas.aims.service.wip.SemiFeedSnapshots;
import com.cretas.aims.service.wip.WipInventoryService;
import com.cretas.aims.repository.production.PlanStandardCostLineRepository;
import com.cretas.aims.service.UnitConversionService;
import com.cretas.aims.service.bom.PlanBomItems;
import com.cretas.aims.service.yield.OrderCostBreakdownService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 计划成本差异 (食品 DAG 缺口 09): 把开计划时的标准成本快照、计划实际领用、产出与人工凑到一起,
 * 交给 {@link PlanCostVarianceCalculator} 算价格差 / 用量差 / 替代料差 / 人工差。
 *
 * <p>实际侧口径: 本计划各批次的领用记录 (按领用批次的实际单价计价), 不含本计划自己产出的在制品再投入
 * (那是内部转移, 上游的钱已经算过), 客供料不计我方成本、不参与比较。成品 kg 与实际人工取
 * {@link OrderCostBreakdownService#computeByPlan} (与成本核算同一个内核)。结单转入半成品库的那部分
 * 按成本核算的同一比例从实际侧扣掉 (净额, 见 {@link SemiTransferShare}; 回投的回料同比例扣), 划转额未知时差异标不完整。</p>
 *
 * <p>回料 (缺口 09 补齐, 2026-11-09): 回料投料不写领用记录, 而是报工行 {@code upstreamSources} 里
 * {@code semiFinished=true} 指向回料池 ({@code is_rework}) 的那几条 —— 与成本核算
 * {@code OrderCostBreakdownService#accumulateStockFeedCost} 读同一份数据。
 * 报工或结算已扣的记录使用原始扣减量及单价；待扣记录仍使用当前库存资料。
 * 来源批次取回料池先进先出归属 (#1395, {@code REWORK_POOL_FIFO}) 写下的追溯边, 与追溯页同一份。</p>
 */
@Slf4j
@Service
public class PlanCostVarianceService {

    static final String REWORK_NONE_NOTE = "本计划没有回投回料";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final PlanStandardCostLineRepository lineRepository;
    private final ProductionPlanRepository planRepository;
    private final ProductionBatchRepository batchRepository;
    private final MaterialConsumptionRepository consumptionRepository;
    private final MaterialBatchRepository materialBatchRepository;
    private final RawMaterialTypeRepository rawMaterialTypeRepository;
    private final OrderCostBreakdownService orderCostBreakdownService;
    private final UnitConversionService unitConversionService;

    @Autowired(required = false)
    private ProcessSheetRowRepository processSheetRowRepository;
    @Autowired(required = false)
    private ProductTypeRepository productTypeRepository;
    /** 单位同一性问单位契约 (⛔ 不比字符串, BareUnitEqualityRatchet)。 */
    @Autowired(required = false)
    private com.cretas.aims.service.unit.UnitContractService unitContractService;
    /** 回料: 回料池、折算与单价 (与成本核算同源)、追溯边、锁定配方。required=false: 纯单测可不给, 给不齐时回料如实标无法比较。 */
    @Autowired(required = false)
    private SemiFinishedInventoryRepository sfiRepository;
    @Autowired(required = false)
    private SemiFinishedInventoryTransactionRepository semiFeedLedger;
    @Autowired(required = false)
    private WipInventoryService wipInventoryService;
    @Autowired(required = false)
    private BatchLineageEdgeRepository lineageEdgeRepository;
    @Autowired(required = false)
    private BomRecipeItemRepository bomRecipeItemRepository;

    public PlanCostVarianceService(PlanStandardCostLineRepository lineRepository,
                                   ProductionPlanRepository planRepository,
                                   ProductionBatchRepository batchRepository,
                                   MaterialConsumptionRepository consumptionRepository,
                                   MaterialBatchRepository materialBatchRepository,
                                   RawMaterialTypeRepository rawMaterialTypeRepository,
                                   OrderCostBreakdownService orderCostBreakdownService,
                                   UnitConversionService unitConversionService) {
        this.lineRepository = lineRepository;
        this.planRepository = planRepository;
        this.batchRepository = batchRepository;
        this.consumptionRepository = consumptionRepository;
        this.materialBatchRepository = materialBatchRepository;
        this.rawMaterialTypeRepository = rawMaterialTypeRepository;
        this.orderCostBreakdownService = orderCostBreakdownService;
        this.unitConversionService = unitConversionService;
    }

    @Transactional(readOnly = true)
    public PlanCostVarianceDTO computeForPlan(String factoryId, String planId, boolean maskPrice) {
        ProductionPlan plan = planRepository.findByIdAndFactoryId(planId, factoryId)
                .orElseThrow(() -> new BusinessException(404, "生产计划不存在: " + planId));
        return compute(factoryId, plan, maskPrice);
    }

    PlanCostVarianceDTO compute(String factoryId, ProductionPlan plan, boolean maskPrice) {
        PlanCostVarianceDTO.PlanCostVarianceDTOBuilder dto = PlanCostVarianceDTO.builder()
                .planId(plan.getId())
                .planNumber(plan.getPlanNumber())
                .productTypeId(plan.getProductTypeId())
                .productName(productName(factoryId, plan.getProductTypeId()))
                .planStatus(plan.getStatus() == null ? null : plan.getStatus().name())
                .pinnedBomRecipeIds(new ArrayList<>(PlanBomItems.pinnedRecipeIds(plan)))
                .priceMasked(maskPrice)
                .allocationMethods(allocationMethods(factoryId, plan.getId()));

        List<PlanStandardCostLine> lines = lineRepository.findByFactoryIdAndPlanIdOrderByIdAsc(factoryId, plan.getId());
        List<ProductionBatch> batches = batchRepository.findByFactoryIdAndProductionPlanId(factoryId, plan.getId())
                .stream().filter(b -> b.getStatus() != ProductionBatchStatus.CANCELLED).toList();
        ReworkSide rework = reworkUsage(factoryId, plan.getId(), batches);
        if (lines.isEmpty()) {
            // 没有快照: 差异算不出, 但回投了多少、按什么价、从哪来照样列出 (回料行一律无法比较 / 内部转移)
            List<PlanCostVarianceDTO.Line> reworkLines = PlanCostVarianceCalculator.reworkLines(rework.usages(),
                    "这张计划没有标准成本快照, 标准回料定不下来, 回料差无法比较");
            if (maskPrice) {
                reworkLines.forEach(PlanCostVarianceService::mask);
            }
            attachSourcesNotes(reworkLines, rework.sourcesNotes());
            String status = rework.usages().isEmpty() ? PlanCostVarianceDTO.REWORK_NONE
                    : rework.usages().stream().allMatch(PlanCostVarianceCalculator.ReworkUsage::internal)
                            ? PlanCostVarianceDTO.REWORK_INTERNAL_ONLY : PlanCostVarianceDTO.REWORK_INCOMPARABLE;
            return dto.comparable(false)
                    .comparabilityReason("这张计划没有标准成本快照 (开于快照功能上线前, 或没有锁定配方), 无法比较")
                    .reworkStatus(status)
                    .reworkPriceMasked(maskPrice && !rework.usages().isEmpty())
                    .reworkQuantityText(reworkQuantityText(rework.usages()))
                    .reworkOutputQuantityText(reworkOutputQuantityText(rework.usages()))
                    .recoveredMaterialNote(noSnapshotReworkNote(rework.usages(), status))
                    .customerSuppliedItemCount(rework.customerSupplied())
                    .lines(reworkLines)
                    .build();
        }
        dto.snapshotCapturedAt(lines.getFirst().getCapturedAt());

        ActualSide actual = actualUsage(factoryId, plan.getId(), batches);
        String reworkStandardUnknown = reworkStandardUnknownReason(factoryId, plan);
        if (rework.usages().isEmpty() && !RECIPE_DECLARES_REWORK_REASON.equals(reworkStandardUnknown)) {
            reworkStandardUnknown = null; // 没回投、配方也没要求回料: 没有回料这一项, 读不到配方的原因不适用
        }
        OrderCostBreakdownDTO breakdown = batches.isEmpty() ? null
                : orderCostBreakdownService.computeByPlan(factoryId, plan.getId(), false);
        BigDecimal outputKg = breakdown == null ? null : breakdown.getConvertedOutputKg();
        BigDecimal outputQty = outputQuantityInPlanUnit(factoryId, plan, breakdown);
        if (outputKg == null && outputQty != null) {
            outputKg = unitConversionService.toKg(outputQty, plan.getPlannedUnit());
        }
        dto.outputQuantity(outputQty).outputUnit(plan.getPlannedUnit()).outputKg(outputKg);
        if ((batches.isEmpty() && rework.usages().isEmpty())
                || (actual.byMaterial().isEmpty() && rework.usages().isEmpty()
                        && (outputQty == null || outputQty.signum() <= 0))) {
            return dto.comparable(false)
                    .comparabilityReason("还没有实际领用和产出, 暂无可比较的实际成本")
                    .customerSuppliedItemCount(actual.customerSupplied() + rework.customerSupplied())
                    .reworkStatus(PlanCostVarianceDTO.REWORK_NONE)
                    .recoveredMaterialNote(REWORK_NONE_NOTE)
                    .build();
        }

        // R5 (2026-11-09): 实际侧按净额 —— 结单转进半成品库的那部分成本随货走了, 不能留在成品的实际里
        //   跟按成品产量算的标准比 (投 100、成品 60、半成品 40 时会多出约 40 的假超支)。
        //   扣多少只看成本核算 (computeByPlan) 的划转额与净成本, ⛔ 不在这里另算一份; 划转额未知 ⇒ 不完整, ⛔ 不当 0。
        SemiTransferShare transfer = SemiTransferShare.of(breakdown);
        dto.semiTransferredCost(maskPrice ? null : transfer.credit());
        if (transfer.unknownReason() != null) {
            return dto.comparable(false)
                    .comparabilityReason(transfer.unknownReason())
                    .customerSuppliedItemCount(actual.customerSupplied() + rework.customerSupplied())
                    .build();
        }
        Map<String, PlanCostVarianceCalculator.ActualUsage> netActual = transfer.net(actual.byMaterial());
        BigDecimal netLabor = transfer.net(breakdown == null ? null : breakdown.getLaborCost());

        PlanCostVarianceCalculator.Result result = PlanCostVarianceCalculator.compute(new PlanCostVarianceCalculator.Inputs(
                lines, netActual, outputKg, outputQty, netLabor,
                PlanBomItems.isMultiOutput(plan), this::convert, transfer.netRework(rework.usages()), reworkStandardUnknown));

        List<PlanCostVarianceDTO.Line> outLines = result.lines();
        attachSourcesNotes(outLines, rework.sourcesNotes());
        if (maskPrice) {
            outLines.forEach(PlanCostVarianceService::mask);
        }
        boolean hideReworkMoney = maskPrice && !rework.usages().isEmpty();
        String primaryCause = primaryIncomparableCause(outLines);
        String causeSuffix = primaryCause == null ? " (见各项原因)" : "; 主因: " + primaryCause;
        String reason = !result.comparable()
                ? "没有任何一项能完整比较" + causeSuffix
                : result.incomparableCount() > 0
                        ? result.incomparableCount() + " 项无法比较, 未计入合计" + causeSuffix
                        : null;
        return dto.comparable(result.comparable())
                .comparabilityReason(reason)
                .standardCost(result.comparable() ? result.standardCost() : null)
                .actualCost(result.comparable() ? result.actualCost() : null)
                .totalVariance(result.totalVariance() == null ? null : result.totalVariance().setScale(2, RoundingMode.HALF_UP))
                .varianceRate(result.varianceRate())
                .priceVariance(result.comparable() ? result.priceVariance() : null)
                .usageVariance(result.comparable() ? result.usageVariance() : null)
                .substituteVariance(result.comparable() ? result.substituteVariance() : null)
                .laborVariance(result.comparable() ? result.laborVariance() : null)
                // 脱敏: 回料差 ÷ 回投量 = 池价, 计划级回料金额一并隐藏 (reworkPriceMasked 告诉前端是隐藏不是算不出)
                .reworkVariance(result.comparable() && !hideReworkMoney ? result.reworkVariance() : null)
                .reworkPriceMasked(hideReworkMoney)
                .reworkStatus(result.reworkStatus())
                .reworkQuantityText(reworkQuantityText(rework.usages()))
                .reworkOutputQuantityText(reworkOutputQuantityText(rework.usages()))
                .recoveredMaterialNote(hideReworkMoney ? stripMoney(reworkNote(result, rework.usages()))
                        : reworkNote(result, rework.usages()))
                .comparableItemCount(result.comparableCount())
                .incomparableItemCount(result.incomparableCount())
                .customerSuppliedItemCount(actual.customerSupplied() + rework.customerSupplied())
                .lines(outLines)
                .build();
    }

    /** 回料口径说明: 回投了多少、转出了多少、按什么价、怎么计入 (给人看的话, 报表与导出同一句)。 */
    static String reworkNote(PlanCostVarianceCalculator.Result result, List<PlanCostVarianceCalculator.ReworkUsage> usages) {
        String status = result.reworkStatus();
        if (PlanCostVarianceDTO.REWORK_NONE.equals(status)) {
            return REWORK_NONE_NOTE;
        }
        if (usages == null || usages.isEmpty()) {
            return "本计划没有回投回料, 但标准回料定不下来, 回料差无法比较 (见回料行原因)";
        }
        String what = reworkWhatText(usages);
        if (PlanCostVarianceDTO.REWORK_INTERNAL_ONLY.equals(status)) {
            return what + ", 都是本计划自产自用: 原料已计入本计划领用, 内部转移不另计";
        }
        StringBuilder note = new StringBuilder(what)
                .append(", 按").append(PlanCostVarianceCalculator.REWORK_PRICE_SOURCE).append("计价");
        if (PlanCostVarianceDTO.REWORK_INCOMPARABLE.equals(status)) {
            note.append("; 回料差无法比较, 未计入合计 (见回料行原因)");
            if (result.reworkVariance() != null) {
                note.append("; 可比部分回料差 ").append(signed(result.reworkVariance())).append(" 已计入合计");
            }
            return note.toString();
        }
        return note.append("; 配方不含回料, 标准回料用量为 0, 回料差 ").append(signed(result.reworkVariance()))
                .append(" 已计入合计 (回投为正, 产出转出为负)").toString();
    }

    /** 没有标准成本快照时的回料说明。 */
    static String noSnapshotReworkNote(List<PlanCostVarianceCalculator.ReworkUsage> usages, String status) {
        if (usages == null || usages.isEmpty()) {
            return REWORK_NONE_NOTE;
        }
        String what = reworkWhatText(usages);
        if (PlanCostVarianceDTO.REWORK_INTERNAL_ONLY.equals(status)) {
            return what + ", 都是本计划自产自用: 内部转移不另计";
        }
        return what + ", 按" + PlanCostVarianceCalculator.REWORK_PRICE_SOURCE + "计价; 这张计划没有标准成本快照, 回料差无法比较";
    }

    /** 「回投 2.5 kg 回料 / 产出回料转出 3 kg」。 */
    private static String reworkWhatText(List<PlanCostVarianceCalculator.ReworkUsage> usages) {
        List<String> parts = new ArrayList<>();
        String in = reworkQuantityText(usages);
        String out = reworkOutputQuantityText(usages);
        if (in != null) parts.add("回投 " + in + " 回料");
        if (out != null) parts.add("产出回料转出 " + out);
        return String.join(", ", parts);
    }

    /** 脱敏时把说明里的金额换成「(金额已隐藏)」。 */
    static String stripMoney(String note) {
        return note == null ? null : note.replaceAll("[+−]?¥[0-9.,]+", "(金额已隐藏)");
    }

    private static String signed(BigDecimal v) {
        return (v.signum() > 0 ? "+¥" : v.signum() < 0 ? "−¥" : "¥") + v.abs().setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    /** 回投量 (只算回投, 不含产出转出) 按单位分列; 有折算不了的写明, ⛔ 不当 0 加。 */
    static String reworkQuantityText(List<PlanCostVarianceCalculator.ReworkUsage> usages) {
        return quantityText(usages == null ? List.of() : usages.stream().filter(u -> !u.output()).toList());
    }

    /** 产出转出量按单位分列。 */
    static String reworkOutputQuantityText(List<PlanCostVarianceCalculator.ReworkUsage> usages) {
        return quantityText(usages == null ? List.of() : usages.stream().filter(PlanCostVarianceCalculator.ReworkUsage::output).toList());
    }

    private static String quantityText(List<PlanCostVarianceCalculator.ReworkUsage> usages) {
        if (usages.isEmpty()) {
            return null;
        }
        Map<String, BigDecimal> byUnit = new LinkedHashMap<>();
        boolean unknown = false;
        for (PlanCostVarianceCalculator.ReworkUsage u : usages) {
            if (u.quantity() == null) {
                unknown = true;
                continue;
            }
            byUnit.merge(u.unit() == null ? "" : u.unit(), u.quantity(), BigDecimal::add);
        }
        List<String> parts = new ArrayList<>();
        byUnit.forEach((unit, q) -> parts.add(q.setScale(4, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
                + (unit.isEmpty() ? "" : " " + unit)));
        if (unknown) {
            parts.add("另有部分折算不了");
        }
        return String.join(" + ", parts);
    }

    /**
     * @param sourcesNotes 回料池号 → 来源合计与回投量对不上时的说明 (撤回重报留下的旧追溯边); 只做展示提示
     */
    record ReworkSide(List<PlanCostVarianceCalculator.ReworkUsage> usages, int customerSupplied,
                      Map<String, String> sourcesNotes) {
        ReworkSide(List<PlanCostVarianceCalculator.ReworkUsage> usages, int customerSupplied) {
            this(usages, customerSupplied, Map.of());
        }
    }

    private static final class MutableRework {
        final String poolNo;
        final SemiFinishedInventory pool;
        BigDecimal quantity = BigDecimal.ZERO;
        BigDecimal totalCost = BigDecimal.ZERO;
        BigDecimal feedKg = BigDecimal.ZERO;
        /** 有批次的回投行的 kg (纯库存行没有批次, 不写追溯边, 不拿来比来源合计)。 */
        BigDecimal tracedFeedKg = BigDecimal.ZERO;
        final Set<Long> feedingBatchIds = new HashSet<>();
        final List<String> reasons = new ArrayList<>();

        MutableRework(String poolNo, SemiFinishedInventory pool) {
            this.poolNo = poolNo;
            this.pool = pool;
        }
    }

    private SemiFinishedInventory reworkPool(String factoryId, String poolNo) {
        SemiFinishedInventory pool = sfiRepository
                .findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(factoryId, poolNo).orElse(null);
        return pool != null && Boolean.TRUE.equals(pool.getIsRework()) ? pool : null;
    }

    /**
     * 本计划的回料: 回投 (消耗方) + 产出转出 (产出方), 按回料池汇总。
     *
     * <p>回投: 本计划<b>全部</b>未删、非草稿报工行 (含中间道 CLERK_WIP 批次的行与纯库存 SAVED_SFI 行) 的
     * {@code upstreamSources} 里 {@code semiFinished=true} 且来源是回料池 ({@code is_rework}) 的投料;
     * 普通半成品与成品投料不在本项。折算/单价与成本核算同源 (见类注释)。客供回料不计我方成本。</p>
     *
     * <p>产出转出: 本计划自己的回料池入账行 (SAVED_SFI) 的产出量, 减去本计划自己又回投的量 (内部转移), 剩下的
     * 按回料池单位成本转出 (负数) —— 否则同一期间里产出方 (原料全额) 与消耗方 (回投按池价) 会把同一份回料算两次。</p>
     */
    ReworkSide reworkUsage(String factoryId, String planId, List<ProductionBatch> formalBatches) {
        if (processSheetRowRepository == null || sfiRepository == null) {
            return new ReworkSide(List.of(), 0);
        }
        // 与小结 InterimSettleServiceImpl 过账同一判据: 草稿不算; 没物化 (batchId 空) 又不是纯半成品行 (SAVED_SFI) 的
        // 旧式 DRAFT 行, 回料从没从池里扣过, 也不算
        List<ProcessSheetRow> rows = processSheetRowRepository.findByFactoryIdAndPlanId(factoryId, planId).stream()
                .filter(r -> !SettlementStockFeedDetail.isDraft(r))
                .filter(r -> (r.getBatchId() != null || ProcessSheetRow.STATUS_SAVED_SFI.equals(r.getRowStatus()))
                        && r.getBatchNumber() != null)
                .toList();
        Map<String, MutableRework> pools = new LinkedHashMap<>();
        Set<String> customerSupplied = new HashSet<>();
        Map<String, BigDecimal> producedByPool = new LinkedHashMap<>();
        Map<String, List<String>> producedReasons = new LinkedHashMap<>();
        Map<String, SemiFinishedInventory> producedPools = new LinkedHashMap<>();
        for (ProcessSheetRow row : rows) {
            JsonNode payload = payload(row);
            // 产出方: 本计划写进回料池的入账行
            if (ProcessSheetRow.STATUS_SAVED_SFI.equals(row.getRowStatus()) && row.getBatchNumber() != null) {
                String poolNo = row.getBatchNumber().trim();
                SemiFinishedInventory pool = reworkPool(factoryId, poolNo);
                if (pool != null && pool.getOwnership() != InventoryOwnership.CUSTOMER_OWNED) {
                    producedPools.putIfAbsent(poolNo, pool);
                    BigDecimal rawOut = decimal(payload, "outputQuantity");
                    // 与入池 ProcessSheetServiceImpl#postSfiOutput 同一读法: unit, 缺省 kg (⛔ 不先读 outputUnit, 入池不看它)
                    String rowUnit = payload.hasNonNull("unit") ? payload.get("unit").asText() : "kg";
                    BigDecimal out = rawOut == null ? null : convert(rawOut, rowUnit, pool.getUnit());
                    if (out == null) {
                        producedReasons.computeIfAbsent(poolNo, k -> new ArrayList<>())
                                .add(rawOut == null ? "有一笔回料入账报工读不出产出量, 转出量算不出"
                                        : "有一笔回料入账单位 " + rowUnit + " 折算不到回料池单位 " + pool.getUnit() + ", 转出量算不出");
                        producedByPool.put(poolNo, null);
                    } else if (!producedByPool.containsKey(poolNo) || producedByPool.get(poolNo) != null) {
                        producedByPool.merge(poolNo, out, BigDecimal::add);
                    }
                }
            }
            // 消耗方: 回投
            JsonNode ups = payload.path("upstreamSources");
            if (!ups.isArray()) {
                continue;
            }
            Set<String> countedSubmitBatches = new HashSet<>();
            for (JsonNode ref : ups) {
                if (!ref.path("semiFinished").asBoolean(false)) {
                    continue;
                }
                String rawNo = ref.path("sourceBatchNumber").asText(null);
                BigDecimal feedKg = decimal(ref, "feedQuantityKg");
                if (rawNo == null || rawNo.isBlank() || feedKg == null || feedKg.signum() <= 0) {
                    continue;
                }
                String poolNo = rawNo.trim();
                SemiFinishedInventory pool = reworkPool(factoryId, poolNo);
                if (pool == null) {
                    continue; // 不是回料池 (普通半成品投料不在本项)
                }
                if (pool.getOwnership() == InventoryOwnership.CUSTOMER_OWNED) {
                    customerSupplied.add(poolNo);
                    continue; // 客供回料不计我方成本 (owner 2026-09-04 口径 a)
                }
                MutableRework agg = pools.computeIfAbsent(poolNo, k -> new MutableRework(k, pool));
                agg.feedKg = agg.feedKg.add(feedKg);
                if (row.getBatchId() != null) {
                    agg.feedingBatchIds.add(row.getBatchId());
                    agg.tracedFeedKg = agg.tracedFeedKg.add(feedKg);
                }
                boolean submitted = ref.path("stockConsumedAtSubmit").asBoolean(false);
                JsonNode manualLedgerRefs = ref.path(SemiFeedSnapshots.MANUAL_LEDGER_REFS);
                if (!submitted && row.getInterimSettledAt() != null && manualLedgerRefs.isArray()) {
                    SemiFeedSnapshots.ManualCost manual = SemiFeedSnapshots.manualCost(factoryId,
                            MAPPER.convertValue(manualLedgerRefs, new TypeReference<List<String>>() {}), semiFeedLedger);
                    if (agg.quantity != null) {
                        agg.quantity = agg.quantity.add(manual.quantity());
                    }
                    if (agg.totalCost != null) {
                        agg.totalCost = manual.amount() == null ? null : agg.totalCost.add(manual.amount());
                    }
                    continue;
                }
                boolean posted = submitted || row.getInterimSettledAt() != null;
                JsonNode deduction = ref.path("semiFeedDeduction");
                BigDecimal inPoolUnit;
                BigDecimal unitCost;
                if (posted || !deduction.isMissingNode() && !deduction.isNull()) {
                    inPoolUnit = decimal(deduction, "quantity");
                    if (inPoolUnit == null || inPoolUnit.signum() <= 0) {
                        throw com.cretas.aims.service.wip.SemiFeedSnapshots.missing();
                    }
                    if (submitted && !countedSubmitBatches.add(poolNo)) {
                        continue;
                    }
                    unitCost = decimal(deduction, "unitCost");
                } else {
                    inPoolUnit = wipInventoryService == null ? null
                            : wipInventoryService.resolveSemiFeedQtyInSourceUnit(factoryId, poolNo, feedKg);
                    unitCost = wipInventoryService == null ? null : wipInventoryService.getSemiUnitCost(factoryId, poolNo);
                }
                if (inPoolUnit == null) {
                    agg.reasons.add("有一笔回投 " + feedKg.stripTrailingZeros().toPlainString()
                            + " kg 折算不到回料池单位 " + pool.getUnit() + " (计数单位缺每件克重)");
                    agg.quantity = null;
                } else if (agg.quantity != null) {
                    agg.quantity = agg.quantity.add(inPoolUnit);
                }
                if (agg.totalCost != null) {
                    agg.totalCost = unitCost == null || inPoolUnit == null ? null
                            : agg.totalCost.add(inPoolUnit.multiply(unitCost));
                }
            }
        }

        Map<String, List<PlanCostVarianceDTO.ReworkSource>> sources = reworkSources(factoryId, pools);
        Map<String, String> sourcesNotes = new LinkedHashMap<>();
        List<PlanCostVarianceCalculator.ReworkUsage> out = new ArrayList<>();
        for (MutableRework agg : pools.values()) {
            Set<String> producingPlans = producingPlans(factoryId, agg.poolNo);
            boolean internal = producingPlans.size() == 1 && producingPlans.contains(planId);
            if (producingPlans.isEmpty()) {
                agg.reasons.add("找不到这个回料池的入账报工, 判断不了是不是本计划自产, 无法比较");
            } else if (producingPlans.contains(planId) && producingPlans.size() > 1) {
                agg.reasons.add("回料池里既有本计划又有别的计划产出的回料, 拆不开内部转移和外来回料, 无法比较");
            }
            BigDecimal unitCost = agg.totalCost != null && agg.quantity != null && agg.quantity.signum() > 0
                    ? agg.totalCost.divide(agg.quantity, java.math.MathContext.DECIMAL128) : null;
            String name = productName(factoryId, agg.pool.getProductTypeId());
            List<PlanCostVarianceDTO.ReworkSource> poolSources = sources.getOrDefault(agg.poolNo, List.of());
            String mismatch = agg.feedingBatchIds.isEmpty() ? null : sourcesMismatch(poolSources, agg.tracedFeedKg);
            if (mismatch != null) {
                sourcesNotes.put(agg.poolNo, mismatch);
            }
            // 内部转移按「池子是谁产的」判, 先于折算原因 (折算不了也还是内部转移, 不算无法比较)
            out.add(new PlanCostVarianceCalculator.ReworkUsage(agg.poolNo,
                    (name == null ? agg.poolNo : name) + " (回料)", agg.quantity, agg.pool.getUnit(), unitCost,
                    internal, poolSources, internal ? new ArrayList<>() : agg.reasons, false));
        }
        for (Map.Entry<String, SemiFinishedInventory> e : producedPools.entrySet()) {
            String poolNo = e.getKey();
            SemiFinishedInventory pool = e.getValue();
            List<String> reasons = new ArrayList<>(producedReasons.getOrDefault(poolNo, List.of()));
            Set<String> producingPlans = producingPlans(factoryId, poolNo);
            if (producingPlans.size() > 1) {
                reasons.add("回料池里既有本计划又有别的计划产出的回料, 本计划转出量拆不开, 无法比较");
            }
            BigDecimal produced = producedByPool.get(poolNo);
            MutableRework self = pools.get(poolNo);
            BigDecimal selfConsumed = self == null ? BigDecimal.ZERO : self.quantity;
            if (self != null && selfConsumed == null) {
                reasons.add("本计划自产又回投的量折算不了, 转出量算不出");
            }
            BigDecimal transferred = produced == null || selfConsumed == null ? null : produced.subtract(selfConsumed);
            if (transferred != null && transferred.signum() <= 0) {
                continue; // 产出的回料全被本计划自己回投了: 全是内部转移, 没有转出
            }
            BigDecimal unitCost = wipInventoryService == null ? null
                    : wipInventoryService.getSemiUnitCost(factoryId, poolNo);
            String name = productName(factoryId, pool.getProductTypeId());
            out.add(new PlanCostVarianceCalculator.ReworkUsage(poolNo,
                    (name == null ? poolNo : name) + " (回料产出转出)", transferred, pool.getUnit(), unitCost,
                    false, List.of(), reasons, true));
        }
        return new ReworkSide(out, customerSupplied.size(), sourcesNotes);
    }

    /** 来源边合计 (kg) 与回投 kg 对不上 ⇒ 有撤回重报留下的旧边 (追溯边只增不删), 来源只作参考。 */
    private static String sourcesMismatch(List<PlanCostVarianceDTO.ReworkSource> sources, BigDecimal feedKg) {
        if (sources.isEmpty()) {
            return "这份回料没有归属到产出批次的追溯边 (先进先出归属不了), 来源未知";
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (PlanCostVarianceDTO.ReworkSource s : sources) {
            if (s.getQuantity() == null || s.getUnit() == null || !"kg".equalsIgnoreCase(s.getUnit().trim())) {
                return null; // 单位不是 kg: 不比
            }
            sum = sum.add(s.getQuantity());
        }
        if (sum.subtract(feedKg).abs().compareTo(new BigDecimal("0.01")) <= 0) {
            return null;
        }
        return "来源批次合计 " + sum.stripTrailingZeros().toPlainString() + " kg 与回投 "
                + feedKg.stripTrailingZeros().toPlainString() + " kg 对不上 (可能有撤回重报的报工), 来源仅供参考";
    }

    /** 回料池的入账报工 (SAVED_SFI) 来自哪几张计划 —— 与先进先出归属读同一批入账行。 */
    private Set<String> producingPlans(String factoryId, String poolNo) {
        Set<String> plans = new HashSet<>();
        processSheetRowRepository.findByFactoryIdAndBatchNumberAndRowStatus(factoryId, poolNo, ProcessSheetRow.STATUS_SAVED_SFI)
                .forEach(r -> {
                    if (r.getPlanId() != null && !ProcessSheetRow.SUBMISSION_DRAFT.equals(r.getSubmissionStatus())) {
                        plans.add(r.getPlanId());
                    }
                });
        return plans;
    }

    /**
     * 回料来源批次: 读回料池先进先出归属写下的追溯边 ({@code WIP_CONSUME}, meta.rework=true,
     * sourceResolvedBy=REWORK_POOL_FIFO), 按回料池、产出批次汇总。只看本计划<b>现存</b>报工行投这个池子的那些目标批次
     * (撤回的行已软删, 它的批次不再算); 归属不了的那段本来就没有边, 这里也不补。
     */
    private Map<String, List<PlanCostVarianceDTO.ReworkSource>> reworkSources(String factoryId,
                                                                             Map<String, MutableRework> pools) {
        Map<String, List<PlanCostVarianceDTO.ReworkSource>> out = new LinkedHashMap<>();
        Set<Long> targets = new HashSet<>();
        pools.values().forEach(p -> targets.addAll(p.feedingBatchIds));
        if (lineageEdgeRepository == null || targets.isEmpty()) {
            return out;
        }
        Map<String, PlanCostVarianceDTO.ReworkSource> byKey = new LinkedHashMap<>();
        for (BatchLineageEdge edge : lineageEdgeRepository.findByFactoryIdAndTargetIdIn(factoryId,
                targets.stream().map(String::valueOf).toList())) {
            if (!LineageEdgeRecorder.EDGE_WIP_CONSUME.equals(edge.getEdgeType())
                    || !LineageEdgeRecorder.NODE_PRODUCTION_BATCH.equals(edge.getTargetType())
                    || edge.getMeta() == null || !Boolean.TRUE.equals(edge.getMeta().get("rework"))) {
                continue;
            }
            Object pool = edge.getMeta().get("sourceWipNo");
            Long producerId = parseLong(edge.getSourceId());
            Long targetId = parseLong(edge.getTargetId());
            if (pool == null || producerId == null || targetId == null) {
                continue;
            }
            String poolNo = pool.toString().trim();
            MutableRework agg = pools.get(poolNo);
            if (agg == null || !agg.feedingBatchIds.contains(targetId)) {
                continue; // 这个池子在这个批次上已经没有现存的回投行
            }
            PlanCostVarianceDTO.ReworkSource src = byKey.computeIfAbsent(poolNo + "|" + producerId, k -> {
                ProductionBatch producer = batchRepository.findByIdAndFactoryId(producerId, factoryId).orElse(null);
                String producerPlanId = producer == null ? null : producer.getProductionPlanId();
                String producerPlanNumber = producerPlanId == null ? null
                        : planRepository.findByIdAndFactoryId(producerPlanId, factoryId)
                                .map(ProductionPlan::getPlanNumber).orElse(null);
                PlanCostVarianceDTO.ReworkSource s = PlanCostVarianceDTO.ReworkSource.builder()
                        .producerBatchNumber(producer == null ? String.valueOf(producerId) : producer.getBatchNumber())
                        .producerPlanId(producerPlanId)
                        .producerPlanNumber(producerPlanNumber)
                        .quantity(BigDecimal.ZERO)
                        .unit(edge.getUnit())
                        .build();
                out.computeIfAbsent(poolNo, p -> new ArrayList<>()).add(s);
                return s;
            });
            if (edge.getQuantityUsed() != null) {
                src.setQuantity(src.getQuantity().add(edge.getQuantityUsed()));
            }
        }
        return out;
    }

    private static JsonNode payload(ProcessSheetRow row) {
        if (row.getRowPayload() == null || row.getRowPayload().isBlank()) {
            return MAPPER.createObjectNode();
        }
        try {
            JsonNode node = MAPPER.readTree(row.getRowPayload());
            return node == null ? MAPPER.createObjectNode() : node;
        } catch (Exception e) {
            log.warn("[cost-variance] 报工行 {} payload 解析不了, 回料读不到: {}", row.getId(), e.getMessage());
            return MAPPER.createObjectNode();
        }
    }

    /** 来源提示挂到对应回料行上 (只做展示)。 */
    private static void attachSourcesNotes(List<PlanCostVarianceDTO.Line> lines, Map<String, String> notes) {
        for (PlanCostVarianceDTO.Line line : lines) {
            if ("REWORK".equals(line.getLineType()) && line.getReworkPoolNo() != null
                    && !PlanCostVarianceDTO.STATUS_INTERNAL.equals(line.getStatus())) {
                line.setReworkSourcesNote(notes.get(line.getReworkPoolNo()));
            }
        }
    }

    static final String RECIPE_DECLARES_REWORK_REASON =
            "锁定配方登记了回料用量, 但开计划时的快照没有回料标准价, 回料差无法比较";

    /** 主料算不出标准投入时, 调料行的原因是它派生出来的, 记到主料的根因上。 */
    static final String DERIVED_FROM_PRIMARY = PlanCostVarianceCalculator.DERIVED_FROM_PRIMARY_REASON;

    /**
     * 「无法比较」的主因 (LSM-COSTBI 第 11 项): 以前只说「见各项原因」, 用户得逐行翻。
     * 统计未完整比较的行 (INCOMPARABLE / PARTIAL) 上的原因, 出现最多的就是主因;
     * 调料的「算不出主料标准投入」是主料原因派生的, 计到主料根因 (如「锁定的配方没有出成率」) 上。
     * 返回「原因 (涉及 N 项)」, 没有可说的原因时返回 null。
     */
    static String primaryIncomparableCause(List<PlanCostVarianceDTO.Line> lines) {
        if (lines == null || lines.isEmpty()) return null;
        Map<String, Integer> counts = new LinkedHashMap<>();
        String rootOfDerived = null;
        int derived = 0;
        for (PlanCostVarianceDTO.Line line : lines) {
            if (line == null || line.getReasons() == null) continue;
            String status = line.getStatus();
            if (!PlanCostVarianceDTO.STATUS_INCOMPARABLE.equals(status)
                    && !PlanCostVarianceDTO.STATUS_PARTIAL.equals(status)) continue;
            java.util.Set<String> seen = new java.util.LinkedHashSet<>(line.getReasons());
            for (String r : seen) {
                if (r == null || r.isBlank()) continue;
                if (DERIVED_FROM_PRIMARY.equals(r)) {
                    derived++;
                    continue;
                }
                counts.merge(r, 1, Integer::sum);
            }
        }
        if (derived > 0) {
            rootOfDerived = counts.keySet().stream()
                    .filter(r -> r.contains("出成率") || r.contains("标准投入") || r.contains("实际产量"))
                    .findFirst().orElse(null);
            if (rootOfDerived != null) counts.merge(rootOfDerived, derived, Integer::sum);
            else counts.merge(DERIVED_FROM_PRIMARY, derived, Integer::sum);
        }
        return counts.entrySet().stream()
                .max(java.util.Map.Entry.comparingByValue())
                .map(e -> e.getKey() + " (涉及 " + e.getValue() + " 项)")
                .orElse(null);
    }

    /**
     * 标准回料: 锁定配方 (不可变版本) 不含回料行 → null (标准回料用量就是 0, 配方说的);
     * 含回料行或读不到配方 → 原因 (⛔ 不当 0)。
     */
    private String reworkStandardUnknownReason(String factoryId, ProductionPlan plan) {
        if (bomRecipeItemRepository == null) {
            return "读不到锁定配方, 标准回料用量定不下来, 回料差无法比较";
        }
        List<BomRecipeItem> items = PlanBomItems.pinnedOnly(factoryId, plan, bomRecipeItemRepository);
        if (items.isEmpty()) {
            return "计划没有锁定配方明细, 标准回料用量定不下来, 回料差无法比较";
        }
        return items.stream().anyMatch(BomRecipeItem::isSemiFinishedRow) ? RECIPE_DECLARES_REWORK_REASON : null;
    }



    private static void mask(PlanCostVarianceDTO.Line line) {
        line.setSnapshotUnitPrice(null);
        line.setActualUnitPrice(null);
        line.setStandardAmount(null);
        line.setActualAmount(null);
        // 回料行标准为 0 时回料差就等于金额, 再配上照常显示的数量就能反推回料池单价 ⇒ 一并隐藏
        line.setReworkVariance(null);
    }

    record ActualSide(Map<String, PlanCostVarianceCalculator.ActualUsage> byMaterial, int customerSupplied) {
    }

    /**
     * 结单转入半成品库的成本在实际侧怎么扣 (R5)。
     *
     * <p>划转额与净成本都取自成本核算 {@link OrderCostBreakdownService#computeByPlan} —— 成品入库单价和毛利用的是
     * 同一个净成本。留给成品的比例 = 净成本 ÷ (净成本 + 划转额), 各项实际用量、金额和实际人工同比例扣
     * (单价不变, 所以价格差/用量差/替代料差的恒等式照旧成立)。这样成本差异的实际成本、成品入库单价 × 入库量、
     * 毛利里扣的成本是同一个数。
     *
     * @param credit        划转额; null = 没有划转
     * @param netFactor     留给成品的比例; 没有划转时为 1
     * @param unknownReason 非 null = 划转额或净成本未知, 整张差异如实标不完整
     */
    record SemiTransferShare(BigDecimal credit, BigDecimal netFactor, String unknownReason) {
        static final String TRANSFER_UNKNOWN_ITEM = "SETTLEMENT_SEMI_TRANSFER_COST";
        private static final SemiTransferShare NONE = new SemiTransferShare(null, BigDecimal.ONE, null);

        static SemiTransferShare of(OrderCostBreakdownDTO breakdown) {
            if (breakdown == null) {
                return NONE;
            }
            BigDecimal credit = breakdown.getSemiTransferredCost();
            if (breakdown.getMissingCostItems() != null
                    && breakdown.getMissingCostItems().contains(TRANSFER_UNKNOWN_ITEM)) {
                return new SemiTransferShare(credit, null,
                        "结单转入半成品库的那部分成本未知, 成品的实际成本分不出来, 差异不完整");
            }
            if (credit == null || credit.signum() == 0) {
                return NONE;
            }
            BigDecimal net = breakdown.getTotalCost();
            if (!breakdown.isCostComplete() || net == null || net.signum() < 0) {
                return new SemiTransferShare(credit, null,
                        "计划成本归集不完整, 结单转入半成品库的那部分无法按比例从实际里扣出, 差异不完整");
            }
            BigDecimal gross = net.add(credit);
            return new SemiTransferShare(credit, net.divide(gross, 12, RoundingMode.HALF_UP), null);
        }

        Map<String, PlanCostVarianceCalculator.ActualUsage> net(
                Map<String, PlanCostVarianceCalculator.ActualUsage> gross) {
            if (netFactor.compareTo(BigDecimal.ONE) == 0) {
                return gross;
            }
            Map<String, PlanCostVarianceCalculator.ActualUsage> out = new LinkedHashMap<>();
            gross.forEach((id, u) -> out.put(id, new PlanCostVarianceCalculator.ActualUsage(
                    u.materialTypeId(), u.materialName(), net(u.quantity()), u.unit(), net(u.amount()), u.unitMixed())));
            return out;
        }

        BigDecimal net(BigDecimal grossValue) {
            return grossValue == null || netFactor.compareTo(BigDecimal.ONE) == 0
                    ? grossValue : grossValue.multiply(netFactor);
        }

        /**
         * 回投的回料与领用同理按比例扣 (它的成本也在成本核算的总成本里, 划转额里有它的一份); 单价不变只扣量。
         * 回料产出转出 ({@code output}) 是产出侧, 不扣。
         */
        List<PlanCostVarianceCalculator.ReworkUsage> netRework(List<PlanCostVarianceCalculator.ReworkUsage> gross) {
            if (gross == null || netFactor.compareTo(BigDecimal.ONE) == 0) {
                return gross;
            }
            return gross.stream().map(u -> u.output() ? u : new PlanCostVarianceCalculator.ReworkUsage(
                    u.poolNo(), u.name(), net(u.quantity()), u.unit(), u.unitCost(), u.internal(), u.sources(),
                    u.reasons(), u.output())).toList();
        }
    }

    /**
     * 本计划的实际领用, 按物料汇总 (单位折到第一笔的单位; 折不过去标 unitMixed)。
     *
     * <p>与成本内核 {@code OrderCostBreakdownService#traceCost} 同一种走法: 从本计划各批次的领用出发,
     * 领的若是<b>本厂产出的在制品</b> ({@code source_doc_type=PRODUCTION_BATCH}), 就沿它的来源批次往上追到原料叶子,
     * 按「本次领用量 ÷ 那批在制品入库量」折算 —— 否则逐道报工的计划只看得到最后一道领的在制品, 看不到真正用的原料。
     * 来源批次本身也是本计划的批次时不再往上追 (它自己的领用已经直接算过, 防双计)。</p>
     */
    ActualSide actualUsage(String factoryId, String planId, List<ProductionBatch> batches) {
        Set<Long> planBatchIds = new HashSet<>();
        batches.forEach(b -> planBatchIds.add(b.getId()));
        Map<String, MutableUsage> agg = new LinkedHashMap<>();
        Set<String> customerSupplied = new HashSet<>();
        for (ProductionBatch batch : batches) {
            for (MaterialConsumption c : consumptionRepository.findByProductionBatchIdAndFactoryId(batch.getId(), factoryId)) {
                collect(factoryId, c, BigDecimal.ONE, planBatchIds, new HashSet<>(), 0, agg, customerSupplied);
            }
        }
        Map<String, PlanCostVarianceCalculator.ActualUsage> out = new LinkedHashMap<>();
        agg.values().forEach(u -> out.put(u.materialTypeId, new PlanCostVarianceCalculator.ActualUsage(
                u.materialTypeId, materialName(factoryId, u.materialTypeId), u.quantity, u.unit, u.amount, u.unitMixed)));
        return new ActualSide(out, customerSupplied.size());
    }

    private static final int MAX_DEPTH = 10;

    private void collect(String factoryId, MaterialConsumption c, BigDecimal factor, Set<Long> planBatchIds,
                         Set<Long> path, int depth, Map<String, MutableUsage> agg, Set<String> customerSupplied) {
        if (c.getQuantity() == null || c.getQuantity().signum() == 0) {
            return;
        }
        MaterialBatch mb = c.getBatchId() == null ? null
                : materialBatchRepository.findByIdAndFactoryId(c.getBatchId(), factoryId).orElse(null);
        if (mb != null && "BYPRODUCT".equalsIgnoreCase(mb.getSourceDocType())) {
            return; // 副产再投入: 内部转移
        }
        if (mb != null && "PRODUCTION_BATCH".equalsIgnoreCase(mb.getSourceDocType())) {
            Long upstream = parseLong(mb.getSourceDocId());
            if (upstream == null || planBatchIds.contains(upstream)) {
                return; // 本计划自己的上一道: 那一道的领用已直接计入
            }
            if (depth < MAX_DEPTH && path.add(upstream)) {
                List<MaterialConsumption> ups = consumptionRepository.findByProductionBatchIdAndFactoryId(upstream, factoryId);
                if (!ups.isEmpty()) {
                    BigDecimal receipt = mb.getReceiptQuantity();
                    BigDecimal share = receipt != null && receipt.signum() > 0
                            ? c.getQuantity().divide(receipt, 12, RoundingMode.HALF_UP) : BigDecimal.ONE;
                    for (MaterialConsumption u : ups) {
                        collect(factoryId, u, factor.multiply(share), planBatchIds, path, depth + 1, agg, customerSupplied);
                    }
                    path.remove(upstream);
                    return;
                }
                path.remove(upstream);
            }
        }
        if (mb != null && mb.getOwnership() == InventoryOwnership.CUSTOMER_OWNED) {
            customerSupplied.add(mb.getBatchNumber());
            return; // 客供料不计我方成本 (owner 2026-09-04 口径 a), 不参与比较
        }
        String materialTypeId = c.getMaterialTypeId() != null ? c.getMaterialTypeId()
                : mb == null ? null : mb.getMaterialTypeId();
        if (materialTypeId == null) {
            return;
        }
        String unit = mb != null && mb.getQuantityUnit() != null ? mb.getQuantityUnit() : materialUnit(factoryId, materialTypeId);
        // 有没有价看领用的那个批次 (与成本内核 actualPriceKnown 同一判据): 批次没单价时领用记录上的 0 不是真价
        boolean priceKnown = mb == null ? c.getUnitPrice() != null : mb.getUnitPrice() != null;
        BigDecimal price = !priceKnown ? null : c.getUnitPrice() != null ? c.getUnitPrice() : mb.getUnitPrice();
        BigDecimal quantity = c.getQuantity().multiply(factor);
        MutableUsage usage = agg.computeIfAbsent(materialTypeId, id -> new MutableUsage(id, unit));
        BigDecimal qty = usage.unit == null ? null : convert(quantity, unit, usage.unit);
        if (qty == null) {
            usage.unitMixed = true;
        } else {
            usage.quantity = usage.quantity.add(qty);
        }
        if (price == null || usage.amount == null) {
            usage.amount = null;
        } else {
            usage.amount = usage.amount.add(quantity.multiply(price));
        }
    }

    private static Long parseLong(String value) {
        try {
            return value == null ? null : Long.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static final class MutableUsage {
        final String materialTypeId;
        final String unit;
        BigDecimal quantity = BigDecimal.ZERO;
        BigDecimal amount = BigDecimal.ZERO;
        boolean unitMixed;

        MutableUsage(String materialTypeId, String unit) {
            this.materialTypeId = materialTypeId;
            this.unit = unit;
        }
    }

    /** 产量 (计划单位): 计划实际产量优先, 否则成本核算的产出量 (单位与计划单位一致时)。 */
    private BigDecimal outputQuantityInPlanUnit(String factoryId, ProductionPlan plan, OrderCostBreakdownDTO breakdown) {
        if (plan.getActualQuantity() != null && plan.getActualQuantity().signum() > 0) {
            return plan.getActualQuantity();
        }
        if (breakdown != null && breakdown.getOutputQuantity() != null && breakdown.getOutputQuantity().signum() > 0
                && sameUnit(factoryId, breakdown.getOutputUnit(), plan.getPlannedUnit())) {
            return breakdown.getOutputQuantity();
        }
        return null;
    }

    BigDecimal convert(BigDecimal quantity, String from, String to) {
        if (quantity == null || from == null || to == null) {
            return null;
        }
        BigDecimal converted = unitConversionService.convert(quantity, from, to);
        if (converted == null && sameUnit(null, from, to)) {
            return quantity; // 同一单位的不同写法 (盒 / box): 契约说同一个, 原量照用
        }
        return converted;
    }

    private boolean sameUnit(String factoryId, String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        return unitContractService != null && unitContractService.areEquivalent(factoryId, left, right);
    }

    private String materialUnit(String factoryId, String materialTypeId) {
        return rawMaterialTypeRepository.findByIdAndFactoryId(materialTypeId, factoryId)
                .map(RawMaterialType::getUnit).orElse(null);
    }

    private String materialName(String factoryId, String materialTypeId) {
        return rawMaterialTypeRepository.findByIdAndFactoryId(materialTypeId, factoryId)
                .map(RawMaterialType::getName).orElse(materialTypeId);
    }

    /**
     * 产品显示名。多产出计划的 productTypeId 指向内部锚点 (名字 {@code __RAW_WORKFLOW_OWNER__<原料id>},
     * 不是产品), ⛔ 不能把 getName() 原样给人看 (F006 演示 L4/L5, 2026-11-10 统一验收抓到):
     * 与排程页同一份规则 (ScheduleProductNames) —— 显示对应原料的名字, 查不到就去掉前缀。
     */
    public String productName(String factoryId, String productTypeId) {
        if (productTypeId == null || productTypeRepository == null) {
            return null;
        }
        return productTypeRepository.findByIdAndFactoryId(productTypeId, factoryId)
                .map(p -> com.cretas.aims.service.scheduling.daily.ScheduleProductNames
                        .displayName(rawMaterialTypeRepository, factoryId, p))
                .orElse(null);
    }

    /** 分摊明细里无法解析名字的产出行的如实显示 (⛔ 不显示内部 id, ⛔ 不编名字)。 */
    static final String UNKNOWN_MATERIAL_NAME = "未知物料（档案里查不到该编号）";

    private static boolean isInternalId(String s) {
        return s == null || s.isBlank() || s.startsWith("RMT_") || s.startsWith("__RAW_");
    }

    /**
     * 多产出分摊明细一行的显示名。产出的 productTypeId 可能是产品档案行, 也可能直接是原料/流程占位 (RMT_…),
     * 后者在产品档案里查不到, 原先 productName=null 让前端把内部 id 当名字显示 (F006 4 个计划, 2026-11-13 验收)。
     * 先查产品, 再查原料档案, 都没有如实标「未知物料」。
     */
    String outputDisplayName(String factoryId, String productTypeId) {
        if (productTypeId == null || productTypeId.isBlank()) {
            return UNKNOWN_MATERIAL_NAME;
        }
        String name = productName(factoryId, productTypeId);
        if (!isInternalId(name)) {
            return name;
        }
        String raw = rawMaterialTypeRepository.findByIdAndFactoryId(productTypeId, factoryId)
                .map(RawMaterialType::getName).orElse(null);
        return isInternalId(raw) ? UNKNOWN_MATERIAL_NAME : raw;
    }

    /** 缺口 10: 报表注明每道多产出工序用的是哪种分法 (取报工落库的分摊凭证)。 */
    List<PlanCostVarianceDTO.AllocationMethod> allocationMethods(String factoryId, String planId) {
        if (processSheetRowRepository == null) {
            return List.of();
        }
        Map<String, PlanCostVarianceDTO.AllocationMethod> groups = new LinkedHashMap<>();
        List<ProcessSheetRow> rows = new ArrayList<>(processSheetRowRepository.findByFactoryIdAndPlanId(factoryId, planId));
        rows.sort(Comparator.comparing(ProcessSheetRow::getProcessOrder, Comparator.nullsLast(Comparator.naturalOrder())));
        for (ProcessSheetRow row : rows) {
            if (!ProcessSheetRow.SUBMISSION_SUBMITTED.equals(row.getSubmissionStatus()) || row.getRowPayload() == null) {
                continue;
            }
            JsonNode p;
            try {
                p = MAPPER.readTree(row.getRowPayload());
            } catch (Exception e) {
                continue;
            }
            if (p == null || !p.path("multiOutputMember").asBoolean(false) || !p.hasNonNull("costAllocationBasis")) {
                continue;
            }
            String base = p.path("multiOutputBaseRowId").asText(row.getClientRowId());
            String basis = p.path("costAllocationBasis").asText();
            PlanCostVarianceDTO.AllocationMethod group = groups.computeIfAbsent(
                    row.getProcessCode() + "|" + row.getProcessOrder() + "|" + base,
                    key -> PlanCostVarianceDTO.AllocationMethod.builder()
                            .processCode(row.getProcessCode())
                            .processOrder(row.getProcessOrder())
                            .basis(basis)
                            .build());
            BigDecimal fixed = decimal(p, "workflowFixedCostShare");
            group.getOutputs().add(PlanCostVarianceDTO.AllocationOutput.builder()
                    .productTypeId(p.path("productTypeId").asText(null))
                    .productName(outputDisplayName(factoryId, p.path("productTypeId").asText(null)))
                    .batchNumber(row.getBatchNumber())
                    .costAllocationRatio(decimal(p, "costAllocationRatio"))
                    .workflowFixedCostShare(fixed)
                    .allocatedCost(decimal(p, "allocatedCost"))
                    .build());
        }
        groups.values().forEach(g -> g.setBasisLabel(basisLabel(g)));
        return new ArrayList<>(groups.values());
    }

    static String basisLabel(PlanCostVarianceDTO.AllocationMethod group) {
        String basis = group.getBasis() == null ? "" : group.getBasis();
        boolean overridden = basis.startsWith("EXPLICIT_RATIO")
                && group.getOutputs().stream().anyMatch(o -> o.getWorkflowFixedCostShare() != null);
        String label = basis.startsWith("FIXED_RATIO") ? "固定比例 (工艺版本)"
                : overridden ? "报工时改了工艺固定比例 (手填)"
                : basis.startsWith("EXPLICIT_RATIO") ? "报工时手填比例"
                : basis.startsWith("MASS") ? "按重量"
                : basis.startsWith("QUANTITY") ? "按数量 (同单位)"
                : basis;
        return basis.contains("BYPRODUCT_NRV") ? label + ", 副产先按可变现净值扣除" : label;
    }

    private static BigDecimal decimal(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        try {
            return new BigDecimal(value.asText());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}

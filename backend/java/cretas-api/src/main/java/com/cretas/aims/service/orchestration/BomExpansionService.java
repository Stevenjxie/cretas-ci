package com.cretas.aims.service.orchestration;

import com.cretas.aims.dto.orchestration.MaterialAllocation;
import com.cretas.aims.dto.orchestration.MaterialCheckResult;
import com.cretas.aims.dto.orchestration.MaterialRequirement;
import com.cretas.aims.dto.orchestration.MaterialShortfall;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.bom.BomRecipeItem;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.uom.MaterialUomConverter;
import com.cretas.aims.util.InventoryExpiry;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * BOM展开服务
 *
 * <p>负责根据生产计划中的产品类型和生产数量，展开所需原辅料清单（BOM展开），
 * 并校验当前库存是否满足需求，同时按FEFO策略输出批次分配方案。</p>
 *
 * <p>所有生产展开只读取当前 ACTIVE/current 的 BomRecipeItem；缺配方时明确阻断。</p>
 *
 * @author Cretas Team
 * @since 2026-02-19
 */
@Service
@RequiredArgsConstructor
public class BomExpansionService {

    private static final Logger log = LoggerFactory.getLogger(BomExpansionService.class);
    private static final BigDecimal HUNDRED = new BigDecimal("100");

    private final MaterialBatchRepository materialBatchRepository;
    private final ProductionPlanRepository productionPlanRepository;
    private final WarehouseResolver warehouseResolver;

    /**
     * T143: 物料单位换算器 (箱↔kg). 字段注入 (required=false) 不破坏 @RequiredArgsConstructor
     * 与既有单测 (@InjectMocks). 未注入时仅保持同单位比较。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private MaterialUomConverter materialUomConverter;

    /** T143: 读库存单位 (RawMaterialType.unit). 字段注入 required=false. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RawMaterialTypeRepository rawMaterialTypeRepository;

    /** 当前 ACTIVE/current 配方明细仓库；生产展开的唯一 BOM 真值。 */
    private final com.cretas.aims.repository.bom.BomRecipeItemRepository bomRecipeItemRepository;

    /**
     * BOM展开：根据产品类型和生产数量，计算所有需要的原辅料（含损耗）。
     *
     * <p>仅使用当前 ACTIVE/current BomRecipe 配方明细，不再回退旧 BOM/RPF。</p>
     *
     * @param factoryId         工厂ID
     * @param productTypeId     产品类型ID
     * @param productionQuantity 计划生产数量
     * @return 原辅料需求清单（含损耗率换算后的总需求量）
     */
    @Transactional(readOnly = true)
    public List<MaterialRequirement> expandBOM(String factoryId,
                                               String productTypeId,
                                               BigDecimal productionQuantity) {
        List<BomRecipeItem> recipeItems =
                bomRecipeItemRepository.findCurrentByProduct(factoryId, productTypeId);
        if (recipeItems.isEmpty()) {
            throw new BusinessException(409, "产品尚无已激活的新版 BOM 配方: " + productTypeId)
                    .withCode("BOM_ACTIVE_RECIPE_REQUIRED")
                    .withHint("请先创建至少一条配方明细并激活 BOM，再进入生产或领料")
                    .withSeverity("BLOCKING");
        }
        log.info("[BOM-EXPANSION] using bom_recipe_items for factoryId={}, productTypeId={}, items={}",
                factoryId, productTypeId, recipeItems.size());
        return expandFromRecipeItems(recipeItems, productionQuantity);
    }

    /**
     * 断点3 修复: 从 BomRecipeItem (新配方表) 构建 MaterialRequirement 清单.
     *
     * <p>用 {@code actualQuantity} (已按出成率折算的每单位产品原料量; null 时
     * {@code calculateActualQuantity()} 实时折算, 同 entity 公式) × productionQuantity 算需求.
     * 与 PurchaseServiceImpl recipe 路径完全同源, 不双源重复计料.
     *
     * <p>{@code sourceUnit = recipeItem.getUnit()} 激活 D3 g↔kg 单位换算 (同新版配方路径).
     */
    private List<MaterialRequirement> expandFromRecipeItems(List<BomRecipeItem> recipeItems,
                                                            BigDecimal productionQuantity) {
        List<MaterialRequirement> requirements = new ArrayList<>();
        for (BomRecipeItem ri : recipeItems) {
            if (ri.getMaterialTypeId() == null) {
                continue;
            }
            // 副产行是**产出声明**不是投入 —— 展开成领料需求等于让人去领一个本该由生产产出的东西。
            // 与 recomputeFamilyCosts 的排除同一条判据 (BomRecipeItem.isByproductCategory)。
            if (BomRecipeItem.isByproductCategory(ri.getMaterialCategory())) {
                continue;
            }
            BigDecimal actualPerUnit = ri.getActualQuantity();
            if (actualPerUnit == null) {
                actualPerUnit = ri.calculateActualQuantity();
            }
            BigDecimal required = (actualPerUnit != null && productionQuantity != null)
                    ? actualPerUnit.multiply(productionQuantity).setScale(6, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO;

            MaterialRequirement req = new MaterialRequirement();
            req.setMaterialTypeId(ri.getMaterialTypeId());
            // 优先 live RawMaterialType.name, recipe 快照名作 fallback (同新版配方路径)
            req.setMaterialTypeName(resolveLiveMaterialName(ri.getMaterialTypeId(), ri.getMaterialName()));
            req.setRequiredQuantity(required);
            // 出成率 → 损耗率展示 (100 - yieldRate), 不参与库存校验算术 (同新版配方路径)
            req.setWastageRate(deriveWastageFromYield(ri.getYieldRate()));
            // D3 激活点: sourceUnit 触发 ProductionWorkflowOrchestrator g↔kg 换算
            req.setSourceUnit(ri.getUnit());
            requirements.add(req);
        }
        return requirements;
    }

    /**
     * 从 BomRecipeItem 的出成率 (yieldRate, 0-100%) 推导损耗率 (wastageRate, 0-100%)。
     * 100 - yieldRate = wastageRate (近似)，仅供展示用，不参与库存检查算术。
     */
    /**
     * T159-B Change4: 优先从 RawMaterialType 主数据读取原料真实名称, BOM 快照作 fallback.
     */
    private String resolveLiveMaterialName(String materialTypeId, String snapshotName) {
        if (rawMaterialTypeRepository != null && materialTypeId != null) {
            try {
                RawMaterialType mt = rawMaterialTypeRepository.findById(materialTypeId).orElse(null);
                if (mt != null && mt.getName() != null && !mt.getName().isBlank()) {
                    return mt.getName();
                }
            } catch (Exception e) {
                log.debug("[T159] 读取原料名失败 {} ({})", materialTypeId, e.getMessage());
            }
        }
        if (snapshotName != null && !snapshotName.isBlank()) {
            return snapshotName;
        }
        return materialTypeId != null ? materialTypeId : "?";
    }

    private BigDecimal deriveWastageFromYield(BigDecimal yieldRate) {
        if (yieldRate == null) return null;
        return HUNDRED.subtract(yieldRate).max(BigDecimal.ZERO);
    }

    /**
     * 检查原辅料库存是否满足BOM需求 —— <b>扣料口径</b>: 只看车间仓 + 物流仓。
     *
     * <p>对每种原辅料，按FEFO策略（先到期先出）检查可用库存。
     * 库存充足时，生成批次分配方案；不足时，记录短缺信息。</p>
     *
     * <p>⛔ 批次完工自动扣料 ({@code BatchConsumptionServiceImpl.autoConsumeForBatch}) 直接按这里返回的批次分配扣减,
     * 所以范围不能放宽: 放宽后完工会从原料仓直接扣, 没有领料单 / 调拨记录。只读的「够不够」判断
     * (缺料、插单影响、就绪复检、AI 展开) 用 {@link #checkPickableAvailability}。
     *
     * @param factoryId    工厂ID
     * @param requirements BOM展开后的原辅料需求清单
     * @return 检查结果，含"是否全部满足"标志、短缺列表、批次分配方案
     */
    @Transactional(readOnly = true)
    public MaterialCheckResult checkMaterialAvailability(String factoryId,
                                                         List<MaterialRequirement> requirements) {
        return requireConfigured(check(factoryId, requirements, List.of(
                warehouseResolver.resolveWorkshopId(factoryId), warehouseResolver.resolveLogisticsId(factoryId))));
    }

    /**
     * 同 {@link #checkMaterialAvailability}, 但按<b>生产能领到料的全部仓</b>算可用量
     * ({@link WarehouseResolver#productionPickingWarehouseIds}) —— 只读判断用。采购默认收进原料仓的工厂,
     * 只数车间仓 + 物流仓会让到货永远不抵缺口 (2026-10-29 验收 D-S3S4-01)。
     * ⛔ 返回的批次分配只能用来展示, 不能拿去扣料。
     */
    @Transactional(readOnly = true)
    public MaterialCheckResult checkPickableAvailability(String factoryId,
                                                         List<MaterialRequirement> requirements) {
        return requireConfigured(reportPickableAvailability(factoryId, requirements));
    }

    @Transactional(readOnly = true)
    public MaterialCheckResult reportPickableAvailability(String factoryId,
                                                          List<MaterialRequirement> requirements) {
        return check(factoryId, requirements, warehouseResolver.productionPickingWarehouseIds(factoryId));
    }

    private MaterialCheckResult requireConfigured(MaterialCheckResult result) {
        if (!result.getUnconfiguredMaterials().isEmpty()) {
            throw new BusinessException(409, result.getUnconfiguredMaterials().get(0).reason())
                    .withCode("MATERIAL_UOM_UNCONFIGURED")
                    .withHint(ErrorMessages.text("supply_chain.material_uom.hint"))
                    .withSeverity("BLOCKING");
        }
        return result;
    }

    private MaterialCheckResult check(String factoryId, List<MaterialRequirement> requirements,
                                      List<String> warehouseIds) {
        boolean allSatisfied = true;
        List<MaterialShortfall> shortfalls = new ArrayList<>();
        List<MaterialAllocation> allocations = new ArrayList<>();
        List<MaterialCheckResult.UnconfiguredMaterial> unconfigured = new ArrayList<>();

        // D1: warehouse strategy per PR #310 §5 — 按调用方给的仓顺序 (车间仓在前, 先用车间余料), 逐仓 FEFO.
        LocalDate expiryToday = InventoryExpiry.today();

        materialRows:
        for (MaterialRequirement req : requirements) {
            List<MaterialBatch> batches = new ArrayList<>();
            for (String warehouseId : warehouseIds) {
                batches.addAll(materialBatchRepository
                        .findAvailableBatchesFEFOByWarehouse(factoryId, req.getMaterialTypeId(), warehouseId));
            }
            // 过期批 (到期日 < 东八区今天) 不算可用: 状态还是 AVAILABLE 的过期批在每日 02:05
            // 置 EXPIRED 之前会被查询返回, 且按 FEFO 排在最前 —— 预留 / 插单核对会先吃它。
            // 口径与投料拦截同一个 (InventoryExpiry)。
            batches.removeIf(b -> InventoryExpiry.isExpired(b.getExpireDate(), expiryToday));
            batches.removeIf(b -> b.getCurrentQuantity().signum() <= 0);

            String bomUnit = req.getSourceUnit();
            String comparisonUnit = batches.isEmpty() ? bomUnit : batches.get(0).getQuantityUnit();
            if (batches.stream().anyMatch(b -> !java.util.Objects.equals(
                    b.getQuantityUnit(), batches.get(0).getQuantityUnit()))) {
                comparisonUnit = bomUnit;
            }
            BigDecimal requiredInStockUnit = comparable(req, req.getRequiredQuantity(), bomUnit, comparisonUnit);
            if (requiredInStockUnit == null) {
                unconfigured.add(unconfigured(req, bomUnit, comparisonUnit));
                continue;
            }
            var comparableStock = new LinkedHashMap<MaterialBatch, BigDecimal>();
            BigDecimal totalAvailable = BigDecimal.ZERO;
            for (MaterialBatch batch : batches) {
                BigDecimal available = comparable(req, batch.getCurrentQuantity(),
                        batch.getQuantityUnit(), comparisonUnit);
                if (available == null) {
                    unconfigured.add(unconfigured(req, batch.getQuantityUnit(), comparisonUnit));
                    continue materialRows;
                }
                comparableStock.put(batch, available);
                totalAvailable = totalAvailable.add(available);
            }
            if (totalAvailable.compareTo(requiredInStockUnit) < 0) {
                // 库存不足，记录短缺 (用换算后的库存单位口径)
                allSatisfied = false;

                MaterialShortfall sf = new MaterialShortfall();
                sf.setMaterialTypeId(req.getMaterialTypeId());
                sf.setMaterialTypeName(req.getMaterialTypeName());
                sf.setRequiredQuantity(requiredInStockUnit);
                sf.setAvailableQuantity(totalAvailable);
                sf.setShortfallQuantity(requiredInStockUnit.subtract(totalAvailable));
                sf.setQuantityUnit(comparisonUnit);
                shortfalls.add(sf);
            } else {
                // 库存充足，按FEFO逐批次分配 (库存单位口径)
                BigDecimal remaining = requiredInStockUnit;
                List<MaterialAllocation> rowAllocations = new ArrayList<>();
                for (var stock : comparableStock.entrySet()) {
                    if (remaining.compareTo(BigDecimal.ZERO) <= 0) {
                        break;
                    }

                    MaterialBatch batch = stock.getKey();
                    if (stock.getValue().signum() <= 0) continue;
                    BigDecimal alloc = remaining.min(stock.getValue());
                    BigDecimal nativeAlloc = alloc.compareTo(stock.getValue()) == 0
                            ? batch.getCurrentQuantity()
                            : comparable(req, alloc, comparisonUnit, batch.getQuantityUnit());
                    if (nativeAlloc == null) {
                        unconfigured.add(unconfigured(req, comparisonUnit, batch.getQuantityUnit()));
                        continue materialRows;
                    }

                    MaterialAllocation allocation = new MaterialAllocation();
                    allocation.setMaterialTypeId(req.getMaterialTypeId());
                    allocation.setMaterialBatchId(batch.getId());
                    allocation.setBatchNumber(batch.getBatchNumber());
                    allocation.setAllocatedQuantity(nativeAlloc.min(batch.getCurrentQuantity()));
                    rowAllocations.add(allocation);

                    remaining = remaining.subtract(alloc);
                }
                allocations.addAll(rowAllocations);
            }
        }

        MaterialCheckResult result = new MaterialCheckResult();
        result.setAllSatisfied(allSatisfied && unconfigured.isEmpty());
        result.setShortfalls(shortfalls);
        result.setAllocations(allocations);
        result.setUnconfiguredMaterials(unconfigured);

        log.info("原辅料检查: factoryId={}, 全部满足={}, 短缺种类={}, 分配批次数={}",
                factoryId, allSatisfied, shortfalls.size(), allocations.size());
        return result;
    }

    private BigDecimal comparable(MaterialRequirement requirement, BigDecimal quantity, String from, String to) {
        if (from == null || from.isBlank() || to == null || to.isBlank()) return null;
        if (from.trim().equalsIgnoreCase(to.trim())) return quantity;
        if (materialUomConverter == null) return null;
        var result = materialUomConverter.toComparableQuantity(
                requirement.getMaterialTypeId(), quantity, from, to);
        return result != null && !result.isUnconvertible() && !result.isAbacaSkip()
                ? result.getQuantity() : null;
    }

    private MaterialCheckResult.UnconfiguredMaterial unconfigured(MaterialRequirement req, String from, String to) {
        String name = req.getMaterialTypeName();
        if (name == null || name.isBlank() || name.equals(req.getMaterialTypeId()) || "?".equals(name)) {
            name = ErrorMessages.text("supply_chain.material.unnamed");
        }
        return new MaterialCheckResult.UnconfiguredMaterial(name,
                ErrorMessages.text("supply_chain.material_uom.reason",
                        "material", name, "from", unitLabel(from), "to", unitLabel(to)));
    }

    private String unitLabel(String unit) {
        return unit == null || unit.isBlank() ? ErrorMessages.text("supply_chain.unit.missing") : unit;
    }

    /**
     * 针对待排产的生产计划，重新检查其原辅料库存是否已到位。
     *
     * <p>通常在新原料入库（MaterialReceivedEvent）后触发，用于唤醒等待中的生产计划。</p>
     *
     * @param plan 待检查的生产计划
     * @return true 表示原辅料已全部到位，可以开始排产；false 表示仍有短缺
     */
    @Transactional(readOnly = true)
    public boolean recheckAvailability(ProductionPlan plan) {
        // doomed-tx 修复 Layer 2 (2026-06-12): recheckAvailability 是"就绪软探针"(收货后唤醒等待计划),
        // 不是写路径校验. expandBOM 对单位不可换算的 BOM 行 (如吸塑盒2014-3.5 BOM单位 g vs 库存 件)
        // 抛 BusinessException(409) —— 在软探针语境下应视为"该计划尚不就绪"(return false), 而非抛异常
        // (抛会 mark 事务 rollback-only, 即便上层 catch 也 doom). 写路径 (ProductionPlanServiceImpl /
        // FactoryMaterialRequisitionServiceImpl) 仍保留抛异常语义 (不能用坏 BOM 开工, 正确).
        try {
            List<MaterialRequirement> requirements = expandBOM(
                    plan.getFactoryId(),
                    plan.getProductTypeId(),
                    plan.getPlannedQuantity()
            );
            MaterialCheckResult result = checkPickableAvailability(plan.getFactoryId(), requirements);
            log.info("生产计划复检: planId={}, allSatisfied={}", plan.getId(), result.isAllSatisfied());
            return result.isAllSatisfied();
        } catch (BusinessException e) {
            // 单位不可换算 / BOM 配置问题 → 软探针判定"尚不就绪", 不抛 (避免 doom 事务).
            log.warn("生产计划复检遇 BOM/单位问题, 视为尚不就绪: planId={}, reason={}",
                    plan.getId(), e.getMessage());
            return false;
        }
    }
}

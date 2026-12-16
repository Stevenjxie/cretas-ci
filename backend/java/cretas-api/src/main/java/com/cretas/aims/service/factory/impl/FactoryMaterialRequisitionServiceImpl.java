package com.cretas.aims.service.factory.impl;

import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.MaterialConsumption;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.bom.BomRecipeItem;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.enums.MaterialSupplyMode;
import com.cretas.aims.entity.factory.FactoryMaterialRequisition;
import com.cretas.aims.entity.factory.FactoryMaterialRequisition.Status;
import com.cretas.aims.entity.factory.FactoryMaterialRequisitionItem;
import com.cretas.aims.entity.factory.FactoryMaterialRequisitionItem.MaterialCategory;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.factory.FactoryWarehouse.WarehouseType;
import com.cretas.aims.entity.production.ProductionMaterialReturn;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.bom.BomRecipeItemRepository;
import com.cretas.aims.repository.factory.FactoryMaterialRequisitionItemRepository;
import com.cretas.aims.repository.factory.FactoryMaterialRequisitionRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.repository.production.ProductionMaterialReturnRepository;
import com.cretas.aims.service.bom.PlanBomItems;
import com.cretas.aims.service.factory.FactoryMaterialRequisitionService;
import com.cretas.aims.service.processentry.ProductionInventoryOwnershipGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 工厂物料需求单 Service 实现 (P0-5, W2-3).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FactoryMaterialRequisitionServiceImpl implements FactoryMaterialRequisitionService {

    /** 关领料单时写的退料流水来源: 料退回原料仓, 不是生产消耗 (取消计划的判据据此排除它)。
     *  与 writeMaterialReturnTrace 里的字面量同值, 那里保留字面量是给凭证来源闸扫描的。 */
    public static final String SOURCE_MATERIAL_RETURN = "MATERIAL_RETURN";

    private final FactoryMaterialRequisitionRepository repository;
    private final FactoryMaterialRequisitionItemRepository itemRepository;
    private final ProductionPlanRepository productionPlanRepository;
    private final BomRecipeItemRepository bomRecipeItemRepository;

    /** 读计划钉住的工艺修订, 把 INPUT 端口的主料份额抄到领料明细。非 final + required=false: 不进 @RequiredArgsConstructor, 兼容既有构造器单测。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.ProductProcessWorkflowRevisionRepository workflowRevisionRepository;

    /** 份额收敛票: 计划已转批次且实例已物化 ⇒ 份额读编译列 (与报工同源), 见 resolveInputShares。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.workflow.WorkflowClerkSheetService workflowClerkSheetService;

    /**
     * 主原料份额的<b>唯一</b>解析入口 (2026-09-05 抽出)。领料与缺料预警共用同一份，
     * ⛔ 不各自实现 —— 那段两级解析有两个数据源且时序条件是隐含的，是最容易漂的一种。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.workflow.PlanInputShareResolver planInputShareResolver;
    private final FactoryWarehouseRepository warehouseRepository;
    private final MaterialBatchRepository materialBatchRepository;

    /** 排查 C6: 关单前判断计划还能不能结单。字段注入不改构造器; 要用时没注入直接报错。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.ProductionSettlementRepository productionSettlementRepository;

    /**
     * 交接单 11-11 二.1: 数量恢复把「已用完 / 已耗尽」翻回能用之前, 问一次这批是不是判过不合格
     * ({@code MaterialQcRejectionGuard#statusWhenRestored})。field-inject 不改既有构造器; 走到恢复分支却没注入时
     * 闸直接报错, ⛔ 不当「没判过」恢复成可用。prod Spring 恒注入。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.quality.QcReleaseRecordRepository qcReleaseRecordRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.foodsafety.ProcessTimeLimitEventRepository processTimeLimitEventRepository;
    private final MaterialConsumptionRepository materialConsumptionRepository;
    private final ProductionMaterialReturnRepository productionMaterialReturnRepository;

    /**
     * T143: 物料单位换算器 (箱↔kg). required=false 兼容单测. 物料需求单的需求量应以
     * 库存单位 (箱) 记录, 与仓库实际领料口径一致, 而不是 BOM 配方单位 (g).
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.uom.MaterialUomConverter materialUomConverter;

    /** 调料表 —— 与 BOM 行不是同一张表, 见 {@code appendSeasoningItems}。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.bom.BomSeasoningItemRepository bomSeasoningItemRepository;

    /**
     * 详情给辅料配比时判工艺保密 (见 {@link #getDetailForPicking})。required=false 只为兼容既有构造器单测;
     * 缺失时<b>不给配比</b> (fail-closed), 不是放行。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.processsecret.ProcessSecretAccessService processSecretAccessService;

    /** 计划钉住的配方 → 产品 (多产出计划的成品要一起判保密, 同 ProcessSecretGuardInterceptor)。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.bom.BomRecipeRepository bomRecipeRepository;

    /** T144: 读库存单位 (回退用 RawMaterialType.unit). required=false. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.RawMaterialTypeRepository rawMaterialTypeRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.ProductTypeRepository productTypeRepository;

    /** Canvas V2: DB-driven validation rules */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.engine.ValidationRuleEvaluator validationRuleEvaluator;

    /**
     * ② Part A: 采购落点仓解析器. 领料需求单的来源仓应取「采购实际落点」(而不是硬编码物流仓),
     * 让采购进原料仓的工厂 (e.g. LIUSHANMEN, PURCHASE_INBOUND_DEFAULT=原料仓) 领料能拣到已入库原料.
     * required=false 兼容单测 (缺失时防御回退到老 LOGISTICS 仓查找, 行为与现状一致).
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.factory.WarehouseResolver warehouseResolver;

    private void runConfiguredValidation(String factoryId, String operation, java.util.Map<String, Object> context) {
        if (validationRuleEvaluator == null) return;
        try {
            validationRuleEvaluator.validate(factoryId, "material_requisition", operation, context);
        } catch (com.cretas.aims.exception.BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Canvas validation non-blocking error: {}", e.getMessage());
        }
    }

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    /**
     * T144: 读取物料的实际库存单位 = AVAILABLE 批次的 {@code MaterialBatch.quantityUnit} (称重口径 kg),
     * <b>不是</b> {@code RawMaterialType.unit} (箱). 物料需求单需求量与仓库实际称重领料口径一致.
     *
     * <p>无可用批次时回退 RawMaterialType.unit. 各批次单位混用时记 warning 取最常见.
     */
    private String resolveMaterialStockUnit(String factoryId, String materialTypeId) {
        if (materialTypeId == null) {
            return null;
        }
        if (materialBatchRepository != null) {
            try {
                java.util.List<String> units = materialBatchRepository
                        .findStockUnitsByMaterialType(factoryId, materialTypeId);
                if (units != null && !units.isEmpty()) {
                    if (units.size() > 1) {
                        log.warn("物料 {} 可用批次单位混用 {}, 取最常见 {}", materialTypeId, units, units.get(0));
                    }
                    return units.get(0);
                }
            } catch (Exception e) {
                log.debug("读取批次库存单位失败: {} ({})", materialTypeId, e.getMessage());
            }
        }
        // 无可用批次: 回退 RawMaterialType.unit
        if (rawMaterialTypeRepository == null) {
            return null;
        }
        try {
            return rawMaterialTypeRepository.findById(materialTypeId)
                    .map(com.cretas.aims.entity.RawMaterialType::getUnit)
                    .orElse(null);
        } catch (Exception e) {
            log.debug("读取物料库存单位失败: {} ({})", materialTypeId, e.getMessage());
            return null;
        }
    }

    /**
     * T159-B Change4: 优先从 RawMaterialType 主数据读取原料真实名称, BOM 快照作 fallback.
     */
    private String resolveLiveMaterialName(String materialTypeId, String snapshotName) {
        if (rawMaterialTypeRepository != null && materialTypeId != null) {
            try {
                var mt = rawMaterialTypeRepository.findById(materialTypeId).orElse(null);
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

    /**
     * BOM 解析不出来时该说什么。
     *
     * <p>⚠️ 多产出计划**不能**沿用旧文案 —— 它的 {@code productTypeId} 是入口原料的锚点,
     * 旧文案「请前往 BOM成本管理 配置产品 BOM」会把人送去给一个**原料**配 BOM,
     * 那是一件做不到的事 (本仓 2026-08-03 因为同一形状的提示收到过客户投诉:
     * 「没有途径可以配置配方用量」).
     */
    private BusinessException planBomUnresolvedError(ProductionPlan plan) {
        if (PlanBomItems.isMultiOutput(plan)) {
            return new BusinessException(404,
                    "这张计划一次产出多个成品, 它钉住的配方版本现在取不到, 无法生成领料单")
                    .withCode("PLAN_PINNED_BOM_UNRESOLVED")
                    .withHint("请在「生产管理 → BOM成本管理」把这组产出的配方重新激活后再新建计划; "
                            + "这张计划挂在入口原料上, 给原料单独配 BOM 解决不了")
                    .withHintTarget("productionPlanId")
                    .withSeverity("warning");
        }
        return new BusinessException(404, "产品 BOM 未配置, 无法生成领料单: productTypeId=" + plan.getProductTypeId())
                .withHint("请前往「生产管理 → BOM成本管理」配置产品 BOM");
    }

    @Override
    @Transactional
    public FactoryMaterialRequisition generateFromPlan(String factoryId, String productionPlanId, Long requestedBy,
                                                        BigDecimal plannedRawInputKg) {
        runConfiguredValidation(factoryId, "CREATE", java.util.Map.of(
            "status", "PENDING",
            "planId", productionPlanId != null ? productionPlanId : ""));
        ProductionPlan plan = productionPlanRepository.findByIdAndFactoryId(productionPlanId, factoryId)
                .orElseThrow(() -> new BusinessException(404, "生产计划不存在: " + productionPlanId)
                        .withHint("请刷新生产计划列表后重新选择").withHintTarget("productionPlanId"));

        // 按 BOM 展开
        //
        // 🔴 2026-08-18 判据五坎2: 原来这里直接 findCurrentByProduct(factoryId, plan.getProductTypeId()).
        //    多产出工作流(一份原料出多个成品)没有单一成品可挂归属, 归属落在**入口原料**上
        //    (__RAW_WORKFLOW_OWNER__ 锚点), 而 BOM 挂在成品上 ⇒ 那句查询对这类计划**按构造恒空**,
        //    于是报工说"去领料"、领料说"去给这个原料配 BOM", 两条错误各自指向对方.
        //    PlanBomItems 先试产品 current BOM(今天开得出单的路径行为逐字不变), 空了再用计划
        //    自己钉住的 selected_bom_recipe_ids_by_product.
        List<BomRecipeItem> bomItems = PlanBomItems.resolve(factoryId, plan, bomRecipeItemRepository);
        if (bomItems.isEmpty()) {
            throw planBomUnresolvedError(plan);
        }

        FactoryMaterialRequisition mr = new FactoryMaterialRequisition();
        mr.setFactoryId(factoryId);
        mr.setRequisitionNo(generateRequisitionNo(factoryId));
        mr.setProductionPlanId(productionPlanId);
        mr.setProductionPlanNumber(plan.getPlanNumber());
        if (productTypeRepository != null) {
            productTypeRepository.findByIdAndFactoryId(plan.getProductTypeId(), factoryId)
                    .ifPresent(product -> mr.setProductName(product.getName()));
        }
        mr.setStatus(Status.PENDING);
        mr.setRequiredDate(plan.getExpectedCompletionDate());
        mr.setRequestedBy(requestedBy);

        // ② Part A / P1-4: 领料来源仓 = 采购实际落点仓 (resolvePurchaseInboundWh: PURCHASE_INBOUND_DEFAULT
        // 配置 → 否则回退 WH-LOG). 目标仓 = 车间/生产仓. 为 B1 InternalTransfer 流水 + 下游 FEFO 自动分配
        // (autoAllocatePickedBatchesIfMissing 按 sourceWarehouseId 挑批次) 提供 warehouse 上下文.
        // 采购进原料仓的工厂 (e.g. LIUSHANMEN) → source=原料仓, 连上其采购; 未配置工厂 (F006) → WH-LOG = 现状.
        mr.setSourceWarehouseId(resolveRequisitionSourceWarehouseId(factoryId));
        List<FactoryWarehouse> workshopList = warehouseRepository
                .findByFactoryIdAndTypeAndDeletedAtIsNullOrderByCodeAsc(factoryId, WarehouseType.WORKSHOP);
        if (!workshopList.isEmpty()) {
            mr.setTargetWarehouseId(workshopList.get(0).getId());
        }

        BigDecimal plannedQty = plan.getPlannedQuantity() != null ? plan.getPlannedQuantity() : BigDecimal.ZERO;
        // 主原料份额: 计划钉住的工艺修订 → INPUT 端口 inputShareRatio → 经 bom_recipe_items.workflow_input_port_id
        // 抄到明细行。读不到(老修订/没配)就是 null = 按实际领用, ⛔ 不拦单。
        java.util.Map<String, BigDecimal> inputShares = resolveInputShares(factoryId, plan);
        for (BomRecipeItem bom : bomItems) {
            // 🔴 2026-08-29: 回料(半成品)行**不进原料领料单**。
            //
            // 这张单据从头到尾是原料仓形状的: material_type_id 是 NOT NULL、挑批次走
            // MaterialBatch 的 FEFO、调拨走 原料仓→车间仓。回料不在原料仓, 它在
            // semi_finished_inventory —— 把它塞进来只有两种结局: 要么 NOT NULL 违约 500,
            // 要么在原料仓里凭空要一个不存在的物料, 让仓管去找一个找不到的东西。
            //
            // ⛔ 这里是**跳过**不是「当它不存在」: 打 WARN 把行身份留痕, 因为
            //    「这批要用多少回料」这条信息现在只落在 BOM 上, 出库单据是另一条链路,
            //    本次没有建。见 PR 说明「没验到 / 未做」一节。
            if (BomRecipeItem.isSemiFinishedRow(bom)) {
                log.warn("领料单跳过回料行 (原料仓无此物料, 半成品出库是另一条链路): plan={} bomItemId={} semiFinishedRefCode={}",
                        productionPlanId, bom.getId(), bom.getSemiFinishedRefCode());
                continue;
            }
            FactoryMaterialRequisitionItem item = new FactoryMaterialRequisitionItem();
            item.setRequisition(mr);
            item.setMaterialTypeId(bom.getMaterialTypeId());
            item.setMaterialName(bom.getMaterialName());
            // P0-14/N5: 从 BOM 透传物料分类; 半成品 BOM 行优先按引用字段识别 (不依赖 materialCategory 字符串)
            MaterialCategory category = MaterialCategory.RAW;
            boolean isSemiFinished = (bom.getSemiFinishedRefCode() != null
                    && !bom.getSemiFinishedRefCode().trim().isEmpty())
                    || (bom.getSubProductTypeId() != null
                    && !bom.getSubProductTypeId().trim().isEmpty());
            if (isSemiFinished) {
                category = MaterialCategory.SEMI_FINISHED;
            } else if (bom.getMaterialCategory() != null) {
                try {
                    category = MaterialCategory.valueOf(bom.getMaterialCategory());
                } catch (IllegalArgumentException ex) {
                    log.warn("未知的 BOM materialCategory={}, 降级为 RAW", bom.getMaterialCategory());
                }
            }
            item.setMaterialCategory(category);
            item.setBomRecipeItemId(bom.getId());
            // 自备料快照 (缺陷 47): 主循环也要写 —— 冰水等物料并不保证只出现在调料表
            // (appendSeasoningItems), 也可能被建成普通 RAW/AUXILIARY 行。两处不写会漂 (形态 D)。
            item.setSelfSupplied(isSelfSupplied(factoryId, bom.getMaterialTypeId()));
            // 主料份额 (a): 自备料行不参与推算 —— 它没有领用量, 既不被推也不当基准 (organizer 2026-09-02)。
            if (category == MaterialCategory.RAW && bom.getWorkflowInputPortId() != null
                    && !Boolean.TRUE.equals(item.getSelfSupplied())) {
                item.setInputShareRatio(inputShares.get(bom.getWorkflowInputPortId()));
            }
            // required_qty = planned_quantity * actual_quantity (按出成率调整), 单位 = BOM unit (e.g. g)
            //
            // BOM 行允许只登记"配方资格"而不填参考用量 (standardQuantity=null). 对**原料/辅料**这不是
            // 漏配, 是产品口径: BOM 编辑器对 RAW/AUXILIARY 强制 standardQuantity=null 并明说"原料与辅料
            // 在 BOM 中维护配方资格; 本批计划投入和实际消耗由生产计划与正式报工记录"
            // (web-admin/src/views/production/bom/index.vue), 界面上根本没有这个输入框.
            //
            // #2004 曾把这类行改成 409「请前往 BOM成本管理 填写标准用量」—— 它把 NPE 变成了清晰的报错,
            // 但指向的操作在产品上不存在, 于是客户 2026-08-03 在表格第 45 行回了「没有途径可以配置配方
            // 用量」. prod 实测: 08-03 之后新建的 BOM 原料行 16/16 全是 null, 该厂当天配的 5 个产品
            // 一张领料单都生成不出来.
            //
            // 现在改为**留空而不是拦单**. 安全性来源不是这个数字:
            //   - requiredQty 全仓只有 3 个消费点, 全是参考/展示 (打印单、列表「需求」列、确认领料预填),
            //     没有一个是权威;
            //   - 真正挑批次 (FEFO)、扣库存、做调拨的是 issuedQty = pickedQty, 即仓管确认领料时手填的数.
            // 防短料的闸因此下移到 transferToFactory —— 留空的行必须录了实际领用数量才准调拨,
            // 那才是"料没搬"真正会发生的地方.
            BigDecimal perUnit = bom.calculateActualQuantity();
            if (perUnit == null) {
                // 单位取库存单位 (仓管称重的口径); 拿不到再回退 BOM 单位.
                String pendingUnit = resolveMaterialStockUnit(factoryId, bom.getMaterialTypeId());
                item.setRequiredQty(null);
                item.setUnit(pendingUnit != null ? pendingUnit : bom.getUnit());
                mr.getItems().add(item);
                continue;
            }
            BigDecimal requiredBom = plannedQty.multiply(perUnit);
            String bomUnit = bom.getUnit();

            // T144: 把需求量换算到称重批次单位 (kg), 与仓库实际称重领料口径一致.
            String stockUnit = resolveMaterialStockUnit(factoryId, bom.getMaterialTypeId());
            BigDecimal requiredQty = requiredBom;
            String requiredUnit = bomUnit;
            if (materialUomConverter != null && bomUnit != null && stockUnit != null
                    && !bomUnit.trim().equalsIgnoreCase(stockUnit.trim())) {
                com.cretas.aims.service.uom.MaterialUomConverter.ConversionResult conv =
                        materialUomConverter.toComparableQuantity(
                                bom.getMaterialTypeId(), requiredBom, bomUnit, stockUnit);
                if (conv.isConverted()) {
                    requiredQty = conv.getQuantity();
                    requiredUnit = stockUnit;
                } else if (conv.isAbacaSkip()) {
                    // 抄码料: 无确定箱重, 需求量保留 BOM 单位 (领料时按实际称重).
                    log.info("T143 抄码料 {} 物料需求单保留源单位 {}", bom.getMaterialName(), bomUnit);
                } else {
                    // T144 安全网: BOM 单位与库存批次单位维度不可换算 (e.g. 个 vs kg) → 真实配置错误.
                    // T159-B Change4: prefer live RawMaterialType.name over BOM snapshot.
                    String matName = resolveLiveMaterialName(bom.getMaterialTypeId(), bom.getMaterialName());
                    throw new BusinessException(409,
                            String.format("原料「%s」BOM单位(%s)与库存单位(%s)无法换算，请核对单位配置",
                                    matName, bomUnit, stockUnit))
                            .withCode("MATERIAL_UOM_UNCONFIGURED")
                            .withHint("请核对该原料 BOM 配方单位与入库称重单位是否同一计量维度")
                            .withHintTarget(bom.getMaterialTypeId())
                            .withSeverity("BLOCKING");
                }
            }
            item.setRequiredQty(requiredQty);
            item.setUnit(requiredUnit);
            mr.getItems().add(item);
        }

        String seasoningItemsStatus = appendSeasoningItems(factoryId, bomItems, mr, plannedRawInputKg);

        FactoryMaterialRequisition saved = repository.save(mr);
        // @Transient: 写在 save 的返回值上 (merge 时返回的不是 mr 本身)。
        saved.setSeasoningItemsStatus(seasoningItemsStatus);
        log.info("✅ 生成物料需求单: {} factory={} plan={} items={} seasoningItems={}",
                saved.getRequisitionNo(), factoryId, productionPlanId, saved.getItems().size(), seasoningItemsStatus);
        return saved;
    }

    /**
     * 把配方里的<b>调料</b>也列进领料单。
     *
     * <h3>🔴 为什么要有这一段（2026-08-18 prod 实测）</h3>
     * 调料不在 {@code bom_recipe_items} 里，它们有自己的表 {@code bom_seasoning_items}
     * （按「每 kg 投入多少克」登记）。而本方法原来<b>只展开 BOM 行</b> ⇒ 调料从来不出现在领料单上。
     *
     * <p>但报工那一侧 {@code ProcessSheetServiceImpl#buildAutomaticBomRequirements} <b>会</b>读调料表
     * 并按实际投入量算出需求，向<b>生产仓</b>要货。于是实测：
     * <pre>
     * 文员按计划生成领料单 → 7 行（4 原料 + 3 包材），没有调料
     * 仓管照单拣货、转运、收货
     * 报工                → 409「需要 1.6kg，可用 0kg，请联系仓管补料」
     *                        香辛料 0.8kg / 黄油调味料 0.8kg（= 10 g/kg × 80kg 投入）
     * </pre>
     * 而全厂原料仓那两样各有 20kg —— <b>货在，只是领料单上根本没有这一行</b>，
     * 用户无从知道要把它们领进生产仓。这正是「凡是拦住人的地方都要告诉他下一步」被违反的地方。
     *
     * <p>普遍性: F006 有 21 条调料行、LIUSHANMEN 15 条，不是个例。
     *
     * <h3>🔴 2026-08-18 的「修复」从未在生产环境真正生效过（2026-09-01 订正此文档）</h3>
     * 那次改动的行内注释曾写「投入 kg 是算得出来的 —— 见 {@link #plannedRawInputKg} 的说明」，
     * 依据是汇总本单 RAW 明细行的 {@code requiredQty}。<b>这句话不成立</b>：BOM 编辑器对
     * RAW/AUXILIARY 强制 {@code standardQuantity=null}（产品口径：原料/辅料在 BOM 里只登记
     * 配方资格，见上面主循环 requiredQty 那段注释），于是 RAW 行的 {@code requiredQty} 恒为
     * {@code null} ⇒ {@link #plannedRawInputKg} 恒返回 {@code null} ⇒ 调料需求量在生产环境
     * 从来没有算出来过，一直是「按实际领用」。2026-09-01 LIUSHANMEN 实测
     * {@code MR20260901-0001}（熟肉饼）：3 行原料 + 7 行辅料全部「按实际领用」，唯一算出来的
     * 是 1 行包材（走的是主循环那条口径，不经过这里）。删承诺要连描述一起删——这段文档就是
     * 那次删除。
     *
     * <h3>真正的修法：本单投入量是人当场填的，不是能反推的（owner 2026-09-01 拍板）</h3>
     * 早上定产量 → 人据此决定「这批领多少原料」→ 这个数字作为 {@code generateFromPlan} 的
     * {@code plannedRawInputKg} 参数，由前端「按生产计划生成领料单」弹窗人工填入（可选，kg），
     * 随请求一路传到这里。有了它，调料需求量才真正按「每 kg 投入」配比展开；不填 = 沿用旧行为，
     * 留空「按实际领用」，⛔ 不猜、不编 0。{@link #plannedRawInputKg(FactoryMaterialRequisition)}
     * 只作兜底——在当前 BOM 编辑器强制 RAW.standardQuantity=null 的产品口径下几乎总是返回
     * null，保留只是为了不破坏万一存量 BOM 行确实带标准用量的旧数据。
     *
     * <h3>🔴 2026-11-10: 调料这一段读库失败不能把整张领料单回滚</h3>
     * {@code generateFromPlan} 是写事务。调料表 / 物料档案的查询原来就在这个事务里跑:
     * 仓库方法自带事务拦截器, 以「参与」方式加入调用方事务, 抛错时把<b>整个</b>事务标成 rollback-only ——
     * 原来 {@code seasoningsOfPlanBom} 里的 catch 接住了异常也没用, 提交时 {@code UnexpectedRollbackException},
     * 整单 500、主料行一起没了 (PostgreSQL 上更直接: 同一连接里一条语句报错, 后面的 INSERT 全部
     * 「current transaction is aborted」)。与 #1558 详情接口的 L1 是同一个形状。
     *
     * <p>修法: 这一段的<b>全部读库</b> (调料表 + 每行的物料名 / 自备料 / 库存单位) 另起
     * {@code REQUIRES_NEW} 只读事务 ({@link #resolveSeasoningRows}), 失败只回滚它自己; 外层写事务保留
     * (单据要落库)。REQUIRES_NEW 里读到的实体出来就是 detached 的, 所以那边只带出值
     * ({@link SeasoningRow}), 明细实体在外层事务里新建。
     *
     * <p>失败时<b>一行调料都不追加</b> (不留半截), 返回 {@code UNAVAILABLE} 并打 WARN ——
     * ⛔ 不是「这个配方没有调料」, 也不编数量。调用方把它写到单据的 {@code seasoningItemsStatus} 上。
     *
     * @return {@link FactoryMaterialRequisitionService#SEASONING_ITEMS_OK} /
     *         {@link FactoryMaterialRequisitionService#SEASONING_ITEMS_UNAVAILABLE}
     */
    private String appendSeasoningItems(String factoryId, List<BomRecipeItem> bomItems,
                                        FactoryMaterialRequisition mr, BigDecimal userPlannedRawInputKg) {
        String recipeId = bomItems.get(0).getRecipeId();
        java.util.Set<String> already = mr.getItems().stream()
                .map(FactoryMaterialRequisitionItem::getMaterialTypeId)
                .filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.toSet());
        // 调料用量是 g / kg【投入原料】, 所以先要有「本单计划投多少 kg 原料」。
        // 权威口径: 调用方 (generateFromPlan) 传入的 userPlannedRawInputKg —— 人在「按计划生成」
        // 弹窗里填的当场决定, 不是能反推的主数据 (owner 2026-09-01 拍板, 见上方类注释)。
        // 缺省 (null/非正数) 才退回按 RAW 明细行求和的兜底 plannedRawInputKg(mr) —— 在当前
        // BOM 编辑器强制 RAW.standardQuantity=null 的产品口径下, 兜底几乎总是返回 null。
        // (纯计算, 不读库, 留在外层。)
        BigDecimal effectiveRawInputKg = (userPlannedRawInputKg != null && userPlannedRawInputKg.signum() > 0)
                ? userPlannedRawInputKg
                : plannedRawInputKg(mr);
        List<SeasoningRow> rows;
        try {
            rows = inReadOnlyTx(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW,
                    () -> resolveSeasoningRows(factoryId, bomItems, already, effectiveRawInputKg));
        } catch (RuntimeException e) {
            log.warn("[领料单] 调料读取失败, 领料单照常生成但未追加任何调料行, 需人工补调料 factory={} recipe={}: {}",
                    factoryId, recipeId, e.toString());
            return SEASONING_ITEMS_UNAVAILABLE;
        }
        for (SeasoningRow row : rows) {
            FactoryMaterialRequisitionItem item = new FactoryMaterialRequisitionItem();
            item.setRequisition(mr);
            item.setMaterialTypeId(row.materialTypeId());
            item.setMaterialName(row.materialName());
            item.setMaterialCategory(FactoryMaterialRequisitionItem.MaterialCategory.AUXILIARY);
            item.setSelfSupplied(row.selfSupplied());
            item.setUnit(row.unit());
            item.setRequiredQty(row.requiredQty());
            // ⚠️ 明细行实体没有备注字段, 配方用量(g/kg)只进日志, ⛔ 不往 materialName 里塞
            //    —— 那会污染所有显示这个名字的地方(打印单/列表/确认领料预填)。
            mr.getItems().add(item);
        }
        if (!rows.isEmpty()) {
            log.info("[领料单] 追加调料 {} 行 recipe={}", rows.size(), recipeId);
        }
        return SEASONING_ITEMS_OK;
    }

    /** 一条要追加的调料行 —— 只有值, 不带任何托管实体 (它产自 REQUIRES_NEW 事务, 出来就是 detached)。 */
    private record SeasoningRow(String materialTypeId, String materialName, Boolean selfSupplied,
                                String unit, BigDecimal requiredQty) { }

    /**
     * 调料行这一段的全部读库, 只在 {@link #appendSeasoningItems} 起的 REQUIRES_NEW 只读事务里调。
     * 任一查询抛错就整段抛出 (由调用方降级为「不追加调料行」), ⛔ 不在这里吞掉。
     *
     * @param alreadyOnRequisition 主循环已经列上的物料 id (只读, 不改调用方的集合)
     */
    private List<SeasoningRow> resolveSeasoningRows(String factoryId, List<BomRecipeItem> bomItems,
                                                    java.util.Set<String> alreadyOnRequisition,
                                                    BigDecimal effectiveRawInputKg) {
        java.util.Set<String> already = new java.util.HashSet<>(alreadyOnRequisition);
        List<SeasoningRow> rows = new ArrayList<>();
        for (com.cretas.aims.entity.bom.BomSeasoningItem s : seasoningsOfPlanBom(bomItems)) {
            String mtId = s.getMaterialTypeId();
            // ⚠️ 没绑物料档案的调料行只是配方文本, 领不出实物 —— 跳过, 不造一条领不动的行。
            if (mtId == null || mtId.isBlank() || already.contains(mtId)) {
                continue;
            }
            // 自备料快照 (缺陷 47, owner 2026-09-02 裁定): 冰水/水/蒸汽/现场自制高汤等
            // 「没有库存一说」的调料 —— 这一行是本方法(appendSeasoningItems)存在的直接原因
            // (今晚冰水在⑤搅拌撞的墙)。true 时该行仍然出现(配方提醒), 但确认领料/调拨
            // 会跳过它, 不做批次查找、不因库存不足拦截 —— 见 autoAllocatePickedBatchesIfMissing
            // / relocatePickedMaterialToWorkshop / transferToFactory 的 unpickedPendingRows。
            String stockUnit = resolveMaterialStockUnit(factoryId, mtId);
            String unit = stockUnit != null ? stockUnit : "kg";
            // 🔴 2026-08-18 曾以为这里能自动算出来("投入 kg 是算得出来的"), 但那个前提
            //    (RAW 行有 requiredQty) 在本产品口径下不成立, 从未在生产环境真正生效过 ——
            //    一直是「按实际领用」, 见上方类注释。2026-09-01: 改吃调用方传入的人工填报值
            //    (effectiveRawInputKg)。真实代价: 80kg 投料 × 10g/kg 正确答案是 0.8kg,
            //    没有这个数字时操作员只能凭经验估, 实测填成了 1。
            rows.add(new SeasoningRow(mtId, resolveLiveMaterialName(mtId, s.getName()),
                    isSelfSupplied(factoryId, mtId), unit, seasoningRequiredQty(s, effectiveRawInputKg, unit)));
            already.add(mtId);
        }
        return rows;
    }

    /**
     * 计划 BOM 对应的调料表 —— 建单 ({@link #resolveSeasoningRows}) 与确认领料的配比 ({@link #getDetailForPicking})
     * 共用这一份, ⛔ 不各自去找配方 (形态 D)。口径: 取 BOM 第一行所属配方的调料。
     *
     * <p>两个调用方都在自己的 REQUIRES_NEW 只读事务里调它, 查询失败<b>直接抛出</b>, 由调用方降级并标出状态
     * (建单 {@code seasoningItemsStatus=UNAVAILABLE} / 详情 {@code auxiliaryAutoCalc=UNAVAILABLE})。
     * 2026-11-10 之前这里 catch 后返回空 list —— 那样「读失败」与「配方没有调料」无法区分, 且 catch 挡不住
     * 仓库事务拦截器已经把事务标成 rollback-only。
     *
     * @return 永不为 null; 无仓库 / 无配方返回空 list
     */
    private List<com.cretas.aims.entity.bom.BomSeasoningItem> seasoningsOfPlanBom(List<BomRecipeItem> bomItems) {
        if (bomSeasoningItemRepository == null || bomItems == null || bomItems.isEmpty()) {
            return List.of();
        }
        String recipeId = bomItems.get(0).getRecipeId();
        if (recipeId == null || recipeId.isBlank()) {
            return List.of();
        }
        List<com.cretas.aims.entity.bom.BomSeasoningItem> seasonings =
                bomSeasoningItemRepository.findByRecipeIdOrderBySeqAsc(recipeId);
        return seasonings == null ? List.of() : seasonings;
    }

    /**
     * 兜底: 从<b>已经算好的</b> RAW 明细行求和出投入原料质量 (kg)。
     *
     * <p>⚠️ 权威口径是 {@code generateFromPlan} 的 {@code plannedRawInputKg} 参数
     * (人工填报, 见 {@link #appendSeasoningItems} 类注释), <b>不是这个方法</b>。这里只在
     * 参数缺省时兜底 —— 而在当前 BOM 编辑器强制 RAW/AUXILIARY {@code standardQuantity=null}
     * 的产品口径下, RAW 行 {@code requiredQty} 恒为 {@code null}, 本方法因此几乎总是返回
     * {@code null} (2026-08-18 那次曾以为这条路能自动算出投入 kg, 从未在生产环境真正生效过)。
     * 保留是为了不破坏万一存量 BOM 行确实带标准用量的旧数据, ⛔ 不是当前依赖的路径。
     *
     * <p>直接汇总<b>已经算好的</b> RAW 明细行（上面那个循环已做过单位换算），
     * ⛔ 不从 BOM 再算一遍：同一个数两份实现迟早漂（本仓形态 D）。
     *
     * <p>只认质量单位。计数单位的原料（个 / 只 / 件）与 kg 之间<b>没有通用换算</b>，
     * 硬折就是编数 —— 这类行不计入分母。
     *
     * @return 算不出时返回 {@code null}（⛔ 不返回 0：0 会让下游算出「需要 0 kg 调料」，
     *         那是个看起来很确定的假答案）
     */
    private java.util.Map<String, BigDecimal> resolveInputShares(String factoryId, ProductionPlan plan) {
        // 🔴 2026-09-05: 这段两级解析原本写在这里, 已抽到 PlanInputShareResolver ——
        //    缺料预警 (ProductionPlanServiceImpl#scanMaterialAdvisory) 要用同一份份额,
        //    复制过去就是第二份, 而这段正好是最容易漂的那一种: 两个数据源 +「什么时候读哪个」
        //    是隐含的时序条件。行为逐字不变, 只是搬了家。
        if (planInputShareResolver == null) {
            return java.util.Map.of();
        }
        return planInputShareResolver.resolve(factoryId, plan);
    }

    private BigDecimal plannedRawInputKg(FactoryMaterialRequisition mr) {
        if (mr == null || mr.getItems() == null) {
            return null;
        }
        BigDecimal total = null;
        for (FactoryMaterialRequisitionItem it : mr.getItems()) {
            if (it == null
                    || it.getMaterialCategory() != FactoryMaterialRequisitionItem.MaterialCategory.RAW
                    || it.getRequiredQty() == null) {
                continue;
            }
            BigDecimal kg = massToKg(it.getRequiredQty(), it.getUnit());
            if (kg == null) {
                continue;   // 计数单位的原料: 不硬折
            }
            total = total == null ? kg : total.add(kg);
        }
        return total != null && total.signum() > 0 ? total : null;
    }

    /**
     * 质量单位 → kg。⛔ 不是质量单位就返回 null, 不猜。
     *
     * <p>🔴 2026-09-06: 实现搬到
     * {@link com.cretas.aims.service.bom.SeasoningRatioContract#massToKg} —— 结单成本侧的
     * 「辅料先估」要用<b>同一条</b>折算, 复制过去就是第三份 (本仓形态 D)。这里保留同名薄封装,
     * 调用点一个字没改, 行为逐字不变 (那个方法就是从这里搬过去的, 含各分支的 scale)。
     */
    private BigDecimal massToKg(BigDecimal qty, String unit) {
        return com.cretas.aims.service.bom.SeasoningRatioContract.massToKg(qty, unit);
    }

    /**
     * 单条调料的需求量。
     *
     * <p><b>口径是「单锅基准」</b>：{@code dosagePerKgG} × 投入 kg ÷ 1000。
     * 计划阶段还不知道会分几锅，所以<b>不含</b> {@code subsequentPotRatio} 那一层放大
     * —— 报工时 {@code ProcessSheetServiceImpl} 会按真实锅次重算，那才是权威值。
     * 这里给的是<b>下限</b>，让拣货员有个数可依，而不是从零开始猜。
     *
     * <p>⛔ 算不出就返回 {@code null}（保持原来的留空行为），不返回 0。
     * 与报工侧一致：{@code COOKING} 段且 {@code countInSeasoning=false} 的不计入。
     */
    private BigDecimal seasoningRequiredQty(com.cretas.aims.entity.bom.BomSeasoningItem s,
                                            BigDecimal plannedRawInputKg, String targetUnit) {
        // 🔴 2026-09-06: 配比公式 + 「哪些行不计入」的判定搬到
        //    SeasoningRatioContract#requiredGrams —— 结单成本侧「辅料先估」要用同一条口径,
        //    复制过去就是第三份 (本仓形态 D / 硬约束 8)。原来这里的三段 null 判断
        //    (入参为空 / COOKING 且不计入 / 无配比) 逐条搬了过去, 行为不变。
        BigDecimal grams = com.cretas.aims.service.bom.SeasoningRatioContract
                .requiredGrams(s, plannedRawInputKg);
        if (grams == null) {
            return null;
        }
        String u = targetUnit == null ? "kg" : targetUnit.trim();
        if ("g".equalsIgnoreCase(u) || "克".equals(u)) {
            return grams.setScale(3, java.math.RoundingMode.HALF_UP);
        }
        if ("kg".equalsIgnoreCase(u) || "千克".equals(u) || "公斤".equals(u)) {
            return grams.divide(new BigDecimal("1000"), 3, java.math.RoundingMode.HALF_UP);
        }
        // ⛔ 调料的库存单位不是质量单位(袋/包/瓶…)时不硬折 —— 留空让人填
        return null;
    }

    /**
     * 解析领料需求单的来源仓 = 采购实际落点仓。
     *
     * <p>优先用 {@link com.cretas.aims.service.factory.WarehouseResolver#resolvePurchaseInboundWh}
     * (读 {@code PURCHASE_INBOUND_DEFAULT} 配置, 否则回退 WH-LOG), 使采购进原料仓的工厂领料能从原料仓
     * 拣到已入库原料; 未配置的工厂回退 WH-LOG = 现状 (向后兼容, 零行为变化)。
     *
     * <p>防御回退 (resolver 未注入 / 返回空 / 抛异常时): 老 LOGISTICS 类型仓查找 → 任意仓库, 避免
     * 来源仓为 null 破坏下游 FEFO 自动分配 ({@code autoAllocatePickedBatchesIfMissing} 按
     * {@code sourceWarehouseId} 挑批次)。
     */
    private String resolveRequisitionSourceWarehouseId(String factoryId) {
        if (warehouseResolver != null) {
            try {
                String resolved = warehouseResolver.resolvePurchaseInboundWh(factoryId);
                if (resolved != null && !resolved.isBlank()) {
                    return resolved;
                }
            } catch (Exception e) {
                log.warn("解析采购落点仓失败, 回退 LOGISTICS 仓查找: factory={} ({})", factoryId, e.getMessage());
            }
        }
        // 防御回退 1: 老 LOGISTICS 类型仓 (与拆分前 P1-4 行为一致)
        List<FactoryWarehouse> logisticsList = warehouseRepository
                .findByFactoryIdAndTypeAndDeletedAtIsNullOrderByCodeAsc(factoryId, WarehouseType.LOGISTICS);
        if (!logisticsList.isEmpty()) {
            return logisticsList.get(0).getId();
        }
        // 防御回退 2: 任意仓库 (避免来源仓为 null 破坏 FEFO 自动分配)
        List<FactoryWarehouse> anyList = warehouseRepository
                .findByFactoryIdAndDeletedAtIsNullOrderByCodeAsc(factoryId);
        return anyList.isEmpty() ? null : anyList.get(0).getId();
    }

    @Override
    @Transactional(readOnly = true)
    public FactoryMaterialRequisition getById(String factoryId, String id) {
        FactoryMaterialRequisition mr = repository.findByIdAndFactoryIdAndDeletedAtIsNull(id, factoryId)
                .orElseThrow(() -> new BusinessException(404, "领料单不存在: " + id)
                        .withHint("请刷新领料单列表后重新选择").withHintTarget("id"));
        // 触发懒加载
        mr.getItems().size();
        return mr;
    }

    /** 加行锁读领料单 (PESSIMISTIC_WRITE, 带工厂与未删除过滤), 并触发明细懒加载。 */
    private FactoryMaterialRequisition lockById(String factoryId, String id) {
        FactoryMaterialRequisition mr = repository.findByIdAndFactoryIdForUpdate(id, factoryId)
                .orElseThrow(() -> new BusinessException(404, "领料单不存在: " + id)
                        .withHint("请刷新领料单列表后重新选择").withHintTarget("id"));
        mr.getItems().size();
        return mr;
    }

    @Override
    public FactoryMaterialRequisition getDetailForPicking(String factoryId, String id,
                                                          com.cretas.aims.security.AuthenticatedActor actor) {
        // ⛔ 本方法刻意不带 @Transactional (独立审查 #1558 L1): 详情 (查看 / 调拨 / 签收 / 确认领料都走这里)
        // 不能被辅料配比拖垮。配比要读计划、BOM、调料、保密名单, 任何一步抛错, 若与单据同一个事务,
        // 仓库调用的事务拦截器会把它标成 rollback-only —— 方法里 catch 住也没用, 提交时 UnexpectedRollbackException,
        // 整个详情 500。所以: 单据自己一个只读事务; 配比另起 REQUIRES_NEW 只读事务, 失败只影响配比。
        FactoryMaterialRequisition mr = inReadOnlyTx(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRED,
                () -> getById(factoryId, id));
        AuxDosage aux;
        try {
            aux = inReadOnlyTx(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW,
                    () -> resolveAuxiliaryDosage(factoryId, mr, actor));
        } catch (RuntimeException e) {
            log.warn("[领料单] 辅料配比读取失败, 详情照常返回、辅料改人工填 factory={} requisition={}: {}",
                    factoryId, id, e.toString());
            aux = new AuxDosage(AUX_AUTO_CALC_UNAVAILABLE, Map.of());
        }
        // 只在配比整段成功之后才写进明细 (失败时一个字段都没动过)
        for (FactoryMaterialRequisitionItem it : mr.getItems()) {
            if (it != null && it.getMaterialCategory() == MaterialCategory.AUXILIARY) {
                it.setDosagePerKgG(aux.dosageByMaterial().get(it.getMaterialTypeId()));
            }
        }
        mr.setAuxiliaryAutoCalc(aux.status());
        return mr;
    }

    /** 事务管理器缺失 (构造器单测) 时直接执行; 线上由 Spring 注入。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    private <T> T inReadOnlyTx(int propagation, java.util.function.Supplier<T> work) {
        if (transactionManager == null) {
            return work.get();
        }
        org.springframework.transaction.support.TransactionTemplate tx =
                new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        tx.setReadOnly(true);
        tx.setPropagationBehavior(propagation);
        return tx.execute(status -> work.get());
    }

    /** 辅料配比的结果: 状态 + 物料 id → dosagePerKgG (只含要给的行)。 */
    private record AuxDosage(String status, Map<String, BigDecimal> dosageByMaterial) { }

    /**
     * 给辅料行填确认领料用的配比 ({@code dosagePerKgG}), 返回 {@code auxiliaryAutoCalc}。
     *
     * <h3>为什么在这里 (2026-11-10)</h3>
     * 确认领料弹窗原来自己查「生产计划 → BOM 调料」拿配比; 仓管 (warehouse_worker / warehouse_manager)
     * 的 production 模块是 none, 两跳都 403 还弹 sticky 错误, 辅料只能手填。仓管读得到的是领料单,
     * 所以配比由这里带出。⛔ 没有为此给仓管放开生产计划 / BOM 的读权限。
     *
     * <h3>口径</h3>
     * 与建单 {@link #appendSeasoningItems} 同一份调料表 ({@link #seasoningsOfPlanBom}) 与同一条
     * 「哪些行参与」规则 ({@link com.cretas.aims.service.bom.SeasoningRatioContract}): COOKING 段不计入调料的不给,
     * 没有可用配比的不给; 同一物料多行时取第一行 (建单也是先到先得)。
     *
     * <h3>工艺保密 (按厂开关, 默认关)</h3>
     * 配比就是配方。计划牵涉的产品 (锚点 + 目标成品 + 钉住配方的产品, 与 {@code ProcessSecretGuardInterceptor}
     * 同一个集合) 里只要有一个调用者无完整查看权, 就一行都不给、调料表也不读, 返回 {@code PROCESS_SECRET}。
     * 判定用 {@code permitsViewFull} (与 BOM 调料接口的 {@code @ProcessSecretGuard(VIEW_FULL)} 同一个 decide);
     * 字段名在出口裁剪的配比词表里, 响应出口再兜一层。保密服务缺失时同样不给 (fail-closed)。
     */
    private AuxDosage resolveAuxiliaryDosage(String factoryId, FactoryMaterialRequisition mr,
                                             com.cretas.aims.security.AuthenticatedActor actor) {
        Set<String> auxMaterials = new HashSet<>();
        for (FactoryMaterialRequisitionItem it : mr.getItems()) {
            if (it != null && it.getMaterialCategory() == MaterialCategory.AUXILIARY
                    && it.getMaterialTypeId() != null && !it.getMaterialTypeId().isBlank()) {
                auxMaterials.add(it.getMaterialTypeId());
            }
        }
        String planId = mr.getProductionPlanId();
        if (auxMaterials.isEmpty() || planId == null || planId.isBlank()) {
            return new AuxDosage(AUX_AUTO_CALC_NO_RATIO, Map.of());
        }
        ProductionPlan plan = productionPlanRepository.findByIdAndFactoryId(planId, factoryId).orElse(null);
        if (plan == null) {
            return new AuxDosage(AUX_AUTO_CALC_NO_RATIO, Map.of());
        }
        if (!mayReadPlanRecipe(factoryId, plan, actor, "GET material-requisition:" + mr.getId())) {
            return new AuxDosage(AUX_AUTO_CALC_PROCESS_SECRET, Map.of());
        }
        Map<String, BigDecimal> dosageByMaterial = new HashMap<>();
        for (com.cretas.aims.entity.bom.BomSeasoningItem s
                : seasoningsOfPlanBom(PlanBomItems.resolve(factoryId, plan, bomRecipeItemRepository))) {
            String mtId = s.getMaterialTypeId();
            if (mtId == null || mtId.isBlank()
                    || !com.cretas.aims.service.bom.SeasoningRatioContract.countsTowardSeasoningCost(s)
                    || !com.cretas.aims.service.bom.SeasoningRatioContract.hasUsableRatio(s)) {
                continue;
            }
            if (auxMaterials.contains(mtId)) {
                dosageByMaterial.putIfAbsent(mtId, s.getDosagePerKgG());
            }
        }
        return new AuxDosage(dosageByMaterial.isEmpty() ? AUX_AUTO_CALC_NO_RATIO : AUX_AUTO_CALC_AVAILABLE,
                Map.copyOf(dosageByMaterial));
    }

    /** 调用者能否看这张计划牵涉的全部产品的完整工艺; 本厂没有保密产品时直接放行 (默认全关)。 */
    private boolean mayReadPlanRecipe(String factoryId, ProductionPlan plan,
                                      com.cretas.aims.security.AuthenticatedActor actor, String resourceRef) {
        if (processSecretAccessService == null) {
            log.warn("[领料单] 工艺保密服务未注入, 不给辅料配比 factory={}", factoryId);
            return false;
        }
        if (processSecretAccessService.protectedProductTypeIds(factoryId).isEmpty()) {
            return true;
        }
        Set<String> products = com.cretas.aims.service.processsecret.ProcessSecretPlanProducts.of(plan,
                recipeId -> bomRecipeRepository == null
                        ? Optional.empty()
                        : bomRecipeRepository.findById(recipeId)
                                .filter(r -> factoryId.equals(r.getFactoryId()))
                                .map(com.cretas.aims.entity.bom.BomRecipe::getProductTypeId));
        // 钉住的配方解析不了产品 (配方仓库缺失) 而本厂有保密产品: 不能确认牵涉谁, 不给
        if (bomRecipeRepository == null && !PlanBomItems.pinnedRecipeIds(plan).isEmpty()) {
            return false;
        }
        for (String productTypeId : products) {
            if (!processSecretAccessService.permitsViewFull(actor, factoryId, productTypeId, resourceRef)) {
                return false;
            }
        }
        return true;
    }

    @Override
    @Transactional(readOnly = true)
    public Page<FactoryMaterialRequisition> list(String factoryId, Status status, Pageable pageable) {
        if (status == null) {
            return repository.findByFactoryIdAndDeletedAtIsNull(factoryId, pageable);
        }
        return repository.findByFactoryIdAndStatusAndDeletedAtIsNull(factoryId, status, pageable);
    }

    /** 用户输入当字面量: % _ 和转义符 ! 本身都转义 (查询里 LIKE ... ESCAPE '!'), 输入「50%」不再匹配一切。 */
    static String likePattern(String v) {
        if (v == null || v.isBlank()) return null;
        return "%" + com.cretas.aims.dto.production.ProductionPlanListFilter.escapeLike(
                v.trim().toLowerCase(java.util.Locale.ROOT)) + "%";
    }

    @Override
    @Transactional(readOnly = true)
    public Page<FactoryMaterialRequisition> list(String factoryId, Status status, String keyword, String planNumber,
                                                 java.time.LocalDate fromDate, java.time.LocalDate toDate,
                                                 Pageable pageable) {
        return repository.search(factoryId, status, likePattern(keyword), likePattern(planNumber),
                fromDate, toDate, pageable);
    }

    @Override
    @Transactional(readOnly = true)
    public List<MaterialSummaryRow> summarizeByMaterial(String factoryId, Status status, String keyword,
                                                        String planNumber, java.time.LocalDate fromDate,
                                                        java.time.LocalDate toDate) {
        List<MaterialSummaryRow> rows = new java.util.ArrayList<>();
        for (Object[] r : repository.summarizeByMaterial(factoryId, status, Status.CANCELLED, likePattern(keyword),
                likePattern(planNumber), fromDate, toDate)) {
            java.math.BigDecimal picked = (java.math.BigDecimal) r[3];
            java.math.BigDecimal issued = (java.math.BigDecimal) r[4];
            java.math.BigDecimal returned = (java.math.BigDecimal) r[5];
            rows.add(new MaterialSummaryRow((String) r[0], (String) r[1], (String) r[2], picked, issued, returned,
                    issued.subtract(returned)));
        }
        return rows;
    }

    @Override
    @Transactional(readOnly = true)
    public List<FactoryMaterialRequisition> listByPlan(String factoryId, String productionPlanId) {
        return repository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(factoryId, productionPlanId);
    }

    @Override
    @Transactional
    public FactoryMaterialRequisition startPicking(String factoryId, String id, Long operatorId) {
        runConfiguredValidation(factoryId, "UPDATE", java.util.Map.of(
            "status", "PICKING",
            "planId", id != null ? id : ""));
        FactoryMaterialRequisition mr = getById(factoryId, id);
        assertStatus(mr, Status.PENDING);
        mr.setStatus(Status.PICKING);
        mr.setPickedBy(operatorId);
        return repository.save(mr);
    }

    @Override
    @Transactional
    @SuppressWarnings("unchecked")
    public FactoryMaterialRequisition confirmPicking(String factoryId, String id, Long operatorId, List<Map<String, Object>> items) {
        FactoryMaterialRequisition mr = getById(factoryId, id);
        assertStatus(mr, Status.PICKING);

        Map<String, FactoryMaterialRequisitionItem> byId = new HashMap<>();
        for (FactoryMaterialRequisitionItem it : mr.getItems()) {
            byId.put(it.getId(), it);
        }

        for (Map<String, Object> input : items) {
            String itemId = (String) input.get("itemId");
            FactoryMaterialRequisitionItem item = byId.get(itemId);
            if (item == null) continue;
            Object pickedQty = input.get("pickedQty");
            if (pickedQty != null) {
                item.setPickedQty(new BigDecimal(pickedQty.toString()));
            }
            item.setBatchNumbers(coerceBatchRows(input.get("batchNumbers"), item));
        }

        mr.setPickedBy(operatorId);
        mr.setPickedAt(LocalDateTime.now());
        return repository.save(mr);
    }

    /**
     * 把请求里的 {@code batchNumbers} 收成 {@code [{batchNo, qty}]}，形状不对就<b>当场拒绝</b>。
     *
     * <p>🔴 原来这里是一次<b>未检查的强转</b>:
     *
     * <pre>
     * if (batches instanceof List) {
     *     item.setBatchNumbers((List&lt;Map&lt;String, Object&gt;&gt;) batches);
     * }
     * </pre>
     *
     * <p>泛型擦除让 {@code ["LSM-OPEN-YADUI-001"]} 这种<b>字符串列表也能存进去</b>,
     * {@code instanceof List} 拦不住元素类型。字段是 jsonb 且声明为
     * {@code List<Map<String,Object>>}, 于是直到<b>响应序列化那一刻</b>才抛
     * {@code HttpMessageNotWritableException: Class java.lang.String not subtype of Map},
     * 用户拿到的是通用 500「系统处理异常，请稍后重试(追踪码 XXX)」。
     *
     * <p>⚠️ <b>更坏的是事务已经提交</b> —— picked_qty 写进去了, 只有响应炸了。
     * 用户以为没成功会重试, 而实际状态已经变了。2026-08-01 prod 实测
     * (六膳门 MR20260801-0001): picked_qty 四行全部写入, batch_numbers 存成裸字符串。
     *
     * <p>现在: 形状不对 → 400 + 明确指出字段与期望形状; 不传/空 → 返回 null, 由
     * {@code transferToFactory} 走 FEFO 自动分配(它本来就支持)。
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> coerceBatchRows(
            Object raw, FactoryMaterialRequisitionItem item) {
        if (raw == null) {
            // 不传 = 不指定批次, 留给 transferToFactory 做 FEFO 分配。
            return item.getBatchNumbers();
        }
        if (!(raw instanceof List<?> list)) {
            throw new BusinessException(400, "batchNumbers 必须是数组")
                    .withCode("REQUISITION_BATCH_ROWS_INVALID")
                    .withHint("每个元素形如 {\"batchNo\":\"批次号\",\"qty\":数量}；"
                            + "不指定批次时可以整个不传，系统会按先进先出自动分配")
                    .withHintTarget("batchNumbers");
        }
        if (list.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> rows = new ArrayList<>(list.size());
        for (Object element : list) {
            if (!(element instanceof Map<?, ?> map)) {
                throw new BusinessException(400,
                        "物料「" + item.getMaterialName() + "」的 batchNumbers 元素必须是对象，"
                        + "收到的是 " + (element == null ? "null" : element.getClass().getSimpleName()))
                        .withCode("REQUISITION_BATCH_ROW_SHAPE_INVALID")
                        .withHint("每个元素形如 {\"batchNo\":\"批次号\",\"qty\":数量}；"
                                + "只传批次号字符串是不够的，系统需要知道每个批次领了多少")
                        .withHintTarget("batchNumbers");
            }
            rows.add((Map<String, Object>) map);
        }
        return rows;
    }

    @Override
    @Transactional
    public FactoryMaterialRequisition transferToFactory(String factoryId, String id, Long operatorId) {
        // 排查 2026-11-10 C3: 与取消同一把行锁 —— 不锁时「取消」读到备料中、「调拨」同时把料搬走, 后提交的取消
        //   把单子改成已取消, 料却悬在生产仓 (领料单没有乐观锁版本列, 后写覆盖前写)。
        FactoryMaterialRequisition mr = lockById(factoryId, id);
        assertStatus(mr, Status.PICKING);
        // 与修改计划归属共用计划行锁，调拨必须读取锁内的最新合同。
        ProductionPlan plan = productionPlanRepository
                .findByIdAndFactoryIdForUpdate(mr.getProductionPlanId(), factoryId)
                .orElseThrow(() -> new BusinessException(409, "领料调拨失败: 关联生产计划不存在或不属于当前工厂")
                        .withCode("PRODUCTION_REQUISITION_PLAN_NOT_FOUND")
                        .withHint("请刷新领料单并核对关联生产计划")
                        .withHintTarget(mr.getProductionPlanId())
                        .withSeverity("BLOCKING"));

        // 防呆 (Rule 4 幂等 + 反假成功): 调拨前必须已「确认领料」录入实际拣货数量。若所有行 picked_qty
        // 均为 null/0, 说明仓管跳过了确认领料直接点调拨 → 之前会静默把状态推到 TRANSFERRED 并返 200
        // (相relocate/outbound 两个循环全 skip, 零库存移动), 用户以为「已调拨」实则料没搬 → 假成功。
        // 现 loud-block, 明确告诉仓管下一步动作。
        boolean anyPicked = mr.getItems().stream()
                .anyMatch(it -> it.getPickedQty() != null
                        && it.getPickedQty().compareTo(BigDecimal.ZERO) > 0);
        if (!anyPicked) {
            throw new BusinessException(409, "调拨失败: 该领料单尚未确认领料数量, 无料可调拨到生产仓")
                    .withCode("PRODUCTION_REQUISITION_NOT_PICKED")
                    .withHint("请先点击「确认领料」逐物料录入实际拣货数量, 再执行调拨")
                    .withSeverity("BLOCKING");
        }

        // 「用量待定」行 (BOM 只登记配方资格、没有参考用量, 见 generateFromPlan) 必须录了实际领用数量
        // 才准调拨。上面的 anyPicked 是 anyMatch —— 只要有一行填了就放行, 而没填的行 issuedQty=null
        // 会被 autoAllocate/relocate 两个循环整个 skip: 料没搬, 却照样推到 TRANSFERRED 返 200。
        // 有参考用量的行至少还能在打印单上看出漏了多少; 待定行连个对照数字都没有, 只能在这里 loud-block。
        //
        // 🔴 2026-09-02 owner 卡点 (#469 追加): 原判据 `pickedQty == null || <= 0` 把「显式填 0」
        // 和「没填(null)」当成同一件事一起拒 —— 与前端 list.vue submitConfirm 的 missingPending
        // 曾经的旧判据同一个缺陷。两侧语义必须对齐, ⛔ 不许各自演化:
        //   null / 未设置 → 我不知道领了多少 (原闸真正在防的场景: issuedQty=null 会被下面
        //                    autoAllocate/relocate 两个循环整个 skip, 料没搬却推到 TRANSFERRED)
        //                    → 仍然 loud-block, 错误码不变
        //   0             → 这次一个都不领, 是明确的事实, 不是「不知道」→ 放行 (见下方
        //                    setIssuedQty 之后, autoAllocate/relocate 循环会把它记为「明确跳过」,
        //                    与 null 造成的 skip 在日志里分得开)
        //   > 0           → 正常领用, 照旧
        // LIUSHANMEN 现场 7 味辅料 + L1 纸箱库存全是 0, 如实填 0 却被这道闸当场拒收, 卡在
        // 「确认领料」通过之后的下一步(调拨), 报工链路整段演示不了。
        //
        // 缺陷 47 (owner 2026-09-02 裁定) 追加: 自备料 (冰水/水/蒸汽/现场自制高汤) 「没有库存
        // 一说」, 留空是常态而不是漏填 —— ⛔ 不能扩大这条闸的口径去覆盖它 (硬约束: 只在这两条
        // 路径上放宽, 不弱化对其它行的保护), 而是把它排除在这道闸之外: 与「有参考用量的行」不
        // 同, 它压根不需要「录入实际领用数量」这件事本身。
        //
        // 终审追加 (2026-09-02): 判据不能只认行快照 —— 见 resolveLiveSelfSuppliedMaterialTypeIds
        // 的类注释 (领料早于报工, 快照可能定格在 owner 勾选自备料之前)。一次性批量查活值,
        // 与下面 autoAllocate/relocate 两处共用同一份, 不重复查询。
        Set<String> liveSelfSuppliedMaterialTypeIds =
                resolveLiveSelfSuppliedMaterialTypeIds(factoryId, mr.getItems());
        List<String> unpickedPendingRows = mr.getItems().stream()
                .filter(it -> !isEffectivelySelfSupplied(it, liveSelfSuppliedMaterialTypeIds))
                .filter(it -> it.getRequiredQty() == null)
                .filter(it -> it.getPickedQty() == null)
                .map(this::materialLabel)
                .toList();
        if (!unpickedPendingRows.isEmpty()) {
            throw new BusinessException(409, String.format(
                    "调拨失败: 原料「%s」按实际领用, 必须先在「确认领料」录入实际领用数量",
                    String.join("」「", unpickedPendingRows)))
                    .withCode("PRODUCTION_REQUISITION_PENDING_QTY_NOT_PICKED")
                    .withHint("这些原料在 BOM 中只登记配方资格、没有参考用量, "
                            + "系统不会替你猜数量 —— 请点「确认领料」逐一称重录入后再调拨")
                    .withSeverity("BLOCKING");
        }

        // 所有行 issued_qty = picked_qty
        for (FactoryMaterialRequisitionItem it : mr.getItems()) {
            it.setIssuedQty(it.getPickedQty());
        }

        // P0-5 / 2026-07-03 物理迁移: 领料确认后, 把已拣批次从原料仓(主仓, WH-LOG) 实际转移到生产仓
        // (WORKSHOP, WH-WKS)。此前只建 DRAFT InternalTransfer (不移库存) → 料从不真正到达生产仓, 客户
        // 料流 (采购→原料仓→领料→生产仓→报工从生产仓扣) 断裂。现按已拣批次逐一划出源仓、在生产仓建批次,
        // 保留单价/单位/效期/批号血缘。幂等: 状态机 PICKING→TRANSFERRED 已防重放, batch_row 内再记
        // workshopBatchId 二次防呆。
        String targetWarehouseId = resolveWorkshopWarehouseId(factoryId, mr);
        // 防呆 (客户原话「你告诉他这个东西你要收多少就行了」): 仓管确认领料只录数量, 系统按 FEFO 从
        // 原料仓自动分配领料批次。若某行确认时已带批次 (前端预选/老单) 则不动。
        autoAllocatePickedBatchesIfMissing(factoryId, mr, plan, liveSelfSuppliedMaterialTypeIds);
        relocatePickedMaterialToWorkshop(
                factoryId, mr, plan, targetWarehouseId, operatorId, liveSelfSuppliedMaterialTypeIds);

        mr.setStatus(Status.TRANSFERRED);
        mr.setTransferredBy(operatorId);
        mr.setTransferredAt(LocalDateTime.now());

        // 🔒🔒 2026-07-03 双扣防呆 (bug #3): 不再创建「备料调出」InternalTransfer。实际库存迁移已由
        // 上方 relocatePickedMaterialToWorkshop 完成 (源仓批次划出 + 生产仓建同物料新批次)。此前额外建
        // 一张 DRAFT InternalTransfer 号称「可追溯审计凭证」, 但 DRAFT 与真实调拨单在「调拨管理」列表里
        // 无法区分, 是一个可被走完的动作单。#1177 打通同厂调拨的提交→审批→发货→签收按钮后, 被训练「把单子
        // 走完」的仓管会 提交→审批→发货 (TransferServiceImpl.shipTransfer → deductSourceInventory 按
        // 物料 FEFO 二次扣减真实库存, 很可能扣到别的批次) → 签收/确认 (createTargetInventory 再建一张生产
        // 仓批次) → 原料被扣两遍 + 生产仓重复批次, 全程 HTTP 200 零拦截 = 静默库存双扣。
        // 审计留痕由需求单自身承载: 状态 TRANSFERRED + transferredBy/transferredAt + 每行 batchNumbers
        // 携 workshopBatchId, 精确记录「哪个源批次划出多少 → 哪个生产仓批次」。
        // ⛔ 不要为了「在调拨管理里可见」重新加回这张 transfer —— 它就是双扣陷阱的根源。outboundTransferId
        // 字段保留 (向后兼容历史数据), 新流程留 null。
        return repository.save(mr);
    }

    /**
     * 解析该领料单的目标生产仓 (WORKSHOP/WH-WKS) id。优先用 generateFromPlan 预填的 targetWarehouseId,
     * 缺失 (老单/未 seed) 时按 WORKSHOP 类型回退查询。仍无 → 防呆 loud-fail (不静默跳过物理迁移)。
     */
    private String resolveWorkshopWarehouseId(String factoryId, FactoryMaterialRequisition mr) {
        String targetWarehouseId = mr.getTargetWarehouseId();
        if ((targetWarehouseId == null || targetWarehouseId.isBlank()) && warehouseRepository != null) {
            List<FactoryWarehouse> workshopList = warehouseRepository
                    .findByFactoryIdAndTypeAndDeletedAtIsNullOrderByCodeAsc(factoryId, WarehouseType.WORKSHOP);
            if (!workshopList.isEmpty()) {
                targetWarehouseId = workshopList.get(0).getId();
                mr.setTargetWarehouseId(targetWarehouseId);
            }
        }
        if (targetWarehouseId == null || targetWarehouseId.isBlank()) {
            throw new BusinessException(409, "领料调拨失败: 未找到该工厂的生产仓 (WORKSHOP/WH-WKS)")
                    .withCode("PRODUCTION_WORKSHOP_WAREHOUSE_NOT_FOUND")
                    .withHint("请先在「工厂配置 → 仓库管理」维护生产/车间仓后再确认领料")
                    .withSeverity("BLOCKING");
        }
        return targetWarehouseId;
    }

    /**
     * 领料调拨物理迁移的两个循环 ({@link #autoAllocatePickedBatchesIfMissing} /
     * {@link #relocatePickedMaterialToWorkshop}) 共用的"该行本次要不要处理"判据 + 留痕。
     *
     * <p>🔴 2026-09-02 owner 卡点 (#469 追加): "明确跳过"(issuedQty=0, 这次一个都不领)
     * 和"因为 issuedQty=null 而跳过"(该行本来就有参考用量, 允许留空领用, 与"待定行"
     * 无关 —— 待定行的 null 在 {@code transferToFactory} 前面那道
     * {@code unpickedPendingRows} 闸就已经 loud-block 了, 到不了这里) 在语义上完全相反,
     * 必须在日志里分得开 —— 否则事后没人能回答"那一味到底是没领, 还是系统漏了"。
     * ⛔ 两处循环各写一份判据会漂(形态 D: 同一个东西有两份, 它一定会漂), 只在这一处定义。
     *
     * @return true 表示该行本次不处理(调用方应 continue); false 表示 issued > 0, 正常处理
     */
    private boolean skipUnissuedRow(FactoryMaterialRequisition mr, FactoryMaterialRequisitionItem it,
                                     BigDecimal issued, String stage) {
        if (issued == null) {
            log.info("⏭️ {} 跳过(未设置) 物料需求单 {} 物料 {}: issuedQty=null —— 该行有参考用量,"
                            + " 允许留空领用, 不是「本次未领」",
                    stage, mr.getRequisitionNo(), materialLabel(it));
            return true;
        }
        if (issued.compareTo(BigDecimal.ZERO) <= 0) {
            log.info("⏭️ {} 明确跳过(本次未领) 物料需求单 {} 物料 {}: issuedQty={}",
                    stage, mr.getRequisitionNo(), materialLabel(it), issued.toPlainString());
            return true;
        }
        return false;
    }

    /**
     * 防呆自动分批: 仓管确认领料只录「实际拣货数量」(picked_qty), 不选批次。调拨前按 FEFO (先到期先出)
     * 从原料仓 (mr.sourceWarehouseId, 缺失回退工厂全仓) 自动为每行分配领料批次, 写进 batch_numbers,
     * 供 {@link #relocatePickedMaterialToWorkshop} 逐批划出。已带批次的行 (前端预选 / 老单) 跳过。
     * 库存不足 → loud-fail (honest, 不静默少领), 明确告诉仓管缺口。
     */
    private void autoAllocatePickedBatchesIfMissing(String factoryId,
                                                     FactoryMaterialRequisition mr,
                                                     ProductionPlan plan,
                                                     Set<String> liveSelfSuppliedMaterialTypeIds) {
        if (materialBatchRepository == null) {
            return; // relocate 会再报 UNAVAILABLE
        }
        String sourceWarehouseId = mr.getSourceWarehouseId();
        for (FactoryMaterialRequisitionItem it : mr.getItems()) {
            // 缺陷 47 (owner 2026-09-02 裁定): 自备料「没有库存一说」——无论 issuedQty 是多少
            // (含被前端预填成正数的参考量), 都不做批次查找。⛔ 放在 skipUnissuedRow 之前:
            // 那道闸只在 issued<=0/null 时才跳过, 而自备料要**无条件**跳过。判据是快照或活值
            // 任一为 true (见 isEffectivelySelfSupplied), 不是单查行快照。
            if (isEffectivelySelfSupplied(it, liveSelfSuppliedMaterialTypeIds)) {
                log.info("⏭️ 领料自动分批 跳过(自备料) 物料需求单 {} 物料 {}: 现场取用, 不查库存",
                        mr.getRequisitionNo(), materialLabel(it));
                continue;
            }
            BigDecimal issued = it.getIssuedQty();
            if (skipUnissuedRow(mr, it, issued, "领料自动分批")) {
                continue;
            }
            List<Map<String, Object>> existing = it.getBatchNumbers();
            if (existing != null && !existing.isEmpty()) {
                continue; // 已选批次 (前端预选或老单), 尊重之
            }
            String materialTypeId = it.getMaterialTypeId();
            List<MaterialBatch> candidates = findEligibleSourceBatches(
                    factoryId, plan, materialTypeId, sourceWarehouseId);

            BigDecimal remaining = issued;
            List<Map<String, Object>> allocated = new ArrayList<>();
            for (MaterialBatch b : candidates) {
                if (remaining.compareTo(BigDecimal.ZERO) <= 0) {
                    break;
                }
                BigDecimal avail = b.getCurrentQuantity();
                if (avail == null || avail.compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                BigDecimal take = avail.min(remaining);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("batchId", b.getId());
                row.put("batchNumber", b.getBatchNumber());
                row.put("qty", take.toPlainString());
                allocated.add(row);
                remaining = remaining.subtract(take);
            }
            if (remaining.compareTo(BigDecimal.ZERO) > 0) {
                String supplyScopeHint = com.cretas.aims.service.processentry.ProductionMaterialSupplyScope
                        .description(plan, resolveMaterialMainCategory(factoryId, it.getMaterialTypeId()));
                throw new BusinessException(409, String.format(
                        "领料调拨失败: 物料 %s 原料仓可用库存不足以领出 %s (尚缺 %s)%s",
                        materialLabel(it), issued.toPlainString(), remaining.toPlainString(),
                        supplyScopeHint == null ? "" : "。" + supplyScopeHint))
                        .withCode("PRODUCTION_REQUISITION_TRANSFER_INSUFFICIENT_STOCK")
                        .withHint(supplyScopeHint == null
                                ? "请核对原料仓实际库存, 或在「确认领料」调低该物料拣货数量"
                                : supplyScopeHint)
                        .withHintTarget(it.getId())
                        .withSeverity("BLOCKING");
            }
            it.setBatchNumbers(allocated);
            log.info("✅ 领料自动分批 物料需求单 {} 物料 {}: 按 FEFO 分配 {} 个批次共 {}{}",
                    mr.getRequisitionNo(), materialLabel(it), allocated.size(),
                    issued.toPlainString(), it.getUnit() != null ? it.getUnit() : "");
        }
    }

    /**
     * 领料 FEFO 必须沿用生产计划冻结的库存所有权范围。普通计划保持原有公司库存查询；
     * 客户库存生产只允许同客户、且与计划销售订单归属一致的客户库存，绝不回退到公司库存。
     *
     * <p>🔒 2026-09-02 owner 裁定 (来料加工首跑失败修复): 辅料/包材(含调料)不受上面这条限制 ——
     * 它们本就该由工厂自有库存出、计入加工费而非客户物料成本, 与「工厂备料生产」同一条件。
     * ⛔ RAW 逐字不变: 仍必须走下面的客户库存严格分支, 绝不回退公司库存。</p>
     */
    private List<MaterialBatch> findEligibleSourceBatches(String factoryId,
                                                           ProductionPlan plan,
                                                           String materialTypeId,
                                                           String sourceWarehouseId) {
        if (plan.getMaterialSupplyMode() != MaterialSupplyMode.CUSTOMER_SUPPLIED
                || ProductionInventoryOwnershipGuard.isCompanyStockEligibleCategory(
                        resolveMaterialMainCategory(factoryId, materialTypeId))) {
            List<MaterialBatch> candidates = Collections.emptyList();
            if (sourceWarehouseId != null && !sourceWarehouseId.isBlank()) {
                candidates = materialBatchRepository.findAvailableBatchesFEFOByWarehouse(
                        factoryId, materialTypeId, sourceWarehouseId);
            }
            // 仅公司库存的历史领料单允许无 warehouse 批次回退；通用 FEFO 本身排除客户库存。
            return candidates.isEmpty()
                    ? materialBatchRepository.findAvailableBatchesFEFO(factoryId, materialTypeId)
                    : candidates;
        }

        ProductionInventoryOwnershipGuard.requireCustomerSuppliedPlanLineage(plan, "生产领料");
        if (sourceWarehouseId == null || sourceWarehouseId.isBlank()) {
            throw new BusinessException(409, "客户专属库存领料缺少来源仓库")
                    .withCode("CUSTOMER_STOCK_REQUISITION_SOURCE_WAREHOUSE_REQUIRED")
                    .withHint("请重新按生产计划生成领料单，让系统带出原料仓")
                    .withHintTarget("sourceWarehouseId")
                    .withSeverity("BLOCKING");
        }
        if (plan.getSourceOrderId() == null || plan.getSourceOrderId().isBlank()) {
            return materialBatchRepository
                    .findAvailableUnassignedCustomerOwnedBatchesFEFOByWarehouseForUpdate(
                            factoryId, materialTypeId, sourceWarehouseId, plan.getCustomerId());
        }
        return materialBatchRepository
                .findAvailableCustomerSuppliedBatchesFEFOByWarehouseForUpdate(
                        factoryId, materialTypeId, sourceWarehouseId,
                        plan.getCustomerId(), plan.getSourceOrderId());
    }

    /**
     * 物料大类 (原料/辅料/包材) —— 权威来源 {@code RawMaterialType.mainCategory}
     * (DB NOT NULL + CHECK 约束, 100% 覆盖, 见 {@link com.cretas.aims.entity.material.MaterialMainCategory})。
     * ⛔ 不查 BOM 行自带的 {@code materialCategory} 副本 —— 那是编辑器可改的独立字段,
     * 与本方法找批次时用的口径不同源会漂 (形态 D)。查不到 (repository 未注入/物料不存在)
     * 一律返回 null, {@link ProductionInventoryOwnershipGuard#isCompanyStockEligibleCategory}
     * 对 null 按最严格口径处理, 不会误放宽。
     */
    private String resolveMaterialMainCategory(String factoryId, String materialTypeId) {
        if (rawMaterialTypeRepository == null || materialTypeId == null) {
            return null;
        }
        try {
            return rawMaterialTypeRepository.findByIdAndFactoryId(materialTypeId, factoryId)
                    .map(com.cretas.aims.entity.RawMaterialType::getMainCategory)
                    .orElse(null);
        } catch (Exception e) {
            log.debug("读取物料大类失败: {} ({})", materialTypeId, e.getMessage());
            return null;
        }
    }

    /**
     * 自备料 (缺陷 47, owner 2026-09-02 裁定「它没有所谓的库存一说」) —— 权威来源
     * {@code RawMaterialType.selfSupplied}。查不到 (repository 未注入/物料不存在)
     * 一律返回 false, 不猜自备 (与 {@link #resolveMaterialMainCategory} 同一条纪律,
     * 只是保守方向相反: 那边"查不到"要按最严格口径处理, 这边"查不到"同样不放宽 ——
     * 默认仍然扣库存/仍然拦, 不会因为查询失败而意外放过一个本该扣库存的物料)。
     */
    private boolean isSelfSupplied(String factoryId, String materialTypeId) {
        if (rawMaterialTypeRepository == null || materialTypeId == null) {
            return false;
        }
        try {
            return rawMaterialTypeRepository.findByIdAndFactoryId(materialTypeId, factoryId)
                    .map(com.cretas.aims.entity.RawMaterialType::getSelfSupplied)
                    .map(Boolean.TRUE::equals)
                    .orElse(false);
        } catch (Exception e) {
            log.debug("读取物料自备料标记失败: {} ({})", materialTypeId, e.getMessage());
            return false;
        }
    }

    /**
     * 缺陷 47 终审追加 (2026-09-02): 领料这一侧原来只读**行快照** {@code it.getSelfSupplied()}
     * (生成需求单那一刻定格), 而报工那侧 {@link #isSelfSupplied} 读的是**物料档案活值**。
     * 两者不同源, 后果: 领料单在 owner 勾「自备料」<b>之前</b>已生成 ⇒ 快照 false, 而领料
     * 发生在报工之前 ⇒ 这一行 requiredQty=null && pickedQty=null 仍会被
     * {@code unpickedPendingRows} 收走, 卡在「确认领料」, 报工那道豁免根本走不到。
     *
     * <p>批量按本单出现的 materialTypeId 一次性查活值 (⛔ 不在循环里逐行查, 那是 N+1)。
     * 只在 transferToFactory 调用一次, 结果传给下面两个私有方法与 unpickedPendingRows 共用 ——
     * 三处必须读同一份, 否则又是「同一个东西多份会漂」(形态 D) 的另一个实例。
     *
     * @return 该需求单里"物料档案活值=自备料"的 materialTypeId 集合; repository 未注入/
     *         查询失败一律返回空集 (不放宽, 与 {@link #isSelfSupplied} 同一条纪律)。
     */
    private Set<String> resolveLiveSelfSuppliedMaterialTypeIds(
            String factoryId, List<FactoryMaterialRequisitionItem> items) {
        if (rawMaterialTypeRepository == null || items == null || items.isEmpty()) {
            return Set.of();
        }
        Set<String> materialTypeIds = items.stream()
                .map(FactoryMaterialRequisitionItem::getMaterialTypeId)
                .filter(Objects::nonNull)
                .collect(java.util.stream.Collectors.toSet());
        if (materialTypeIds.isEmpty()) {
            return Set.of();
        }
        try {
            return rawMaterialTypeRepository.findByIdIn(materialTypeIds).stream()
                    // findByIdIn 不按 factoryId 过滤 (repository 注释: 工厂隔离由调用方逐行校验) ——
                    // 这里补上, 否则跨厂撞 id 会把别的工厂的自备料标记读进本厂的判定。
                    .filter(mt -> factoryId.equals(mt.getFactoryId()))
                    .filter(mt -> Boolean.TRUE.equals(mt.getSelfSupplied()))
                    .map(com.cretas.aims.entity.RawMaterialType::getId)
                    .collect(java.util.stream.Collectors.toSet());
        } catch (Exception e) {
            log.debug("批量读取自备料活值失败, 视为空集(不放宽): {}", e.getMessage());
            return Set.of();
        }
    }

    /**
     * 快照 true <b>或</b>活值 true 都算自备料 —— 单向加宽。
     *
     * <p>活值 true (owner 刚勾上) ⇒ 豁免, 即使这张单是勾选之前生成的老单, 也不必重建。
     * 活值改回 false <b>不会</b>让已经按自备料生成的老单重新去查库存/扣库存 —— 快照定格的
     * 审计意图 (「这条单当初是不是按自备料展开的」) 保住, 这里只是在快照之上<b>再加一条</b>
     * 能命中的条件, 不覆盖快照。
     */
    private boolean isEffectivelySelfSupplied(
            FactoryMaterialRequisitionItem it, Set<String> liveSelfSuppliedMaterialTypeIds) {
        return Boolean.TRUE.equals(it.getSelfSupplied())
                || (it.getMaterialTypeId() != null
                        && liveSelfSuppliedMaterialTypeIds.contains(it.getMaterialTypeId()));
    }

    /**
     * 物理迁移: 逐已拣批次把 issued 数量从源批次 (原料仓) 划出, 在生产仓建同物料新批次。
     * 保留单价/单位/效期/批号血缘。把新建的生产仓批次 id 回写进 batch_numbers 行 (workshopBatchId),
     * 供关单退料时精确反向划出。幂等: batch_row 已带 workshopBatchId → 跳过 (二次防呆)。
     */
    private void relocatePickedMaterialToWorkshop(String factoryId,
                                                  FactoryMaterialRequisition mr,
                                                  ProductionPlan plan,
                                                  String targetWarehouseId,
                                                  Long operatorId,
                                                  Set<String> liveSelfSuppliedMaterialTypeIds) {
        if (materialBatchRepository == null) {
            throw new BusinessException(500, "领料调拨失败: MaterialBatchRepository 未注入")
                    .withCode("PRODUCTION_REQUISITION_TRANSFER_UNAVAILABLE")
                    .withHint("请联系管理员检查后端库存服务配置")
                    .withSeverity("BLOCKING");
        }
        // 🔴 越仓批次的拒绝<b>整体前置</b>到这里 (2026-08-18)。原来它写在下面的迁移主循环里,
        //    撞上就地抛 —— 一次只报得出<b>第一个</b>物料, 而实测 MR20260818-0004 是两个
        //    (封膜 + 成品盒) 同时越仓。前置一遍才能把它们一次列全, 也保证抛出时一行库存都还没动。
        assertPickedBatchesAllInSourceWarehouse(factoryId, mr);
        for (FactoryMaterialRequisitionItem it : mr.getItems()) {
            // 缺陷 47 (owner 2026-09-02 裁定): 自备料「没有库存一说」——即使 issuedQty 是正数
            // (前端预填的参考量), 这里也不做批次划出。⛔ 必须放在 skipUnissuedRow 之前, 且必须
            // 放在下方"缺少领料批次"校验之前: 自备料从没被 autoAllocatePickedBatchesIfMissing
            // 分配过批次, 若不在此提前跳过, issued>0 时会撞上那条 400「缺少领料批次」。判据是
            // 快照或活值任一为 true (见 isEffectivelySelfSupplied), 不是单查行快照。
            if (isEffectivelySelfSupplied(it, liveSelfSuppliedMaterialTypeIds)) {
                log.info("⏭️ 领料划出生产仓 跳过(自备料) 物料需求单 {} 物料 {}: 现场取用, 不产生批次消耗",
                        mr.getRequisitionNo(), materialLabel(it));
                continue;
            }
            BigDecimal issued = it.getIssuedQty();
            if (skipUnissuedRow(mr, it, issued, "领料划出生产仓")) {
                continue;
            }
            List<Map<String, Object>> batchRows = it.getBatchNumbers();
            if (batchRows == null || batchRows.isEmpty()) {
                throw new BusinessException(400, String.format(
                        "领料调拨失败: 物料 %s 已发 %s 但缺少领料批次, 无法迁移到生产仓",
                        materialLabel(it), issued.toPlainString()))
                        .withCode("PRODUCTION_REQUISITION_TRANSFER_BATCH_REQUIRED")
                        .withHint("请先在拣货确认时补录该物料的领料批次")
                        .withHintTarget(it.getId())
                        .withSeverity("BLOCKING");
            }
            List<Map<String, Object>> rebuilt = new ArrayList<>(batchRows.size());
            for (Map<String, Object> batchRow : batchRows) {
                Map<String, Object> mutableRow = new LinkedHashMap<>(batchRow);
                BigDecimal moveQty = batchQuantity(batchRow);
                // 幂等: 已迁移过 (带 workshopBatchId) / 零量行 → 原样保留, 不重复划出
                if (!needsRelocation(batchRow)) {
                    rebuilt.add(mutableRow);
                    continue;
                }
                MaterialBatch source = loadRelocationSourceBatch(factoryId, it, batchRow);
                if (!factoryId.equals(source.getFactoryId())) {
                    throw new BusinessException(403, "领料调拨失败: 批次不属于当前工厂 " + source.getId())
                            .withHint("请切换到正确工厂或核对批次").withSeverity("BLOCKING");
                }
                // ⛔ 不要在这里再写一份「批次是否属于来源仓」的判断 —— 唯一定义在
                //    assertPickedBatchesAllInSourceWarehouse (本方法开头已调用)。写第二份的下场是
                //    它只报得出第一个物料, 而且注定与聚合版的口径漂开 (形态 D)。
                if (it.getMaterialTypeId() != null
                        && !it.getMaterialTypeId().equals(source.getMaterialTypeId())) {
                    throw new BusinessException(409, "领料调拨失败: 批次物料与领料行不一致")
                            .withCode("PRODUCTION_REQUISITION_BATCH_MATERIAL_MISMATCH")
                            .withHint("请重新确认领料，由系统按该物料选择批次")
                            .withHintTarget(it.getId())
                            .withSeverity("BLOCKING");
                }
                ProductionInventoryOwnershipGuard.assertMaterialBatchAllowed(
                        plan, source, resolveMaterialMainCategory(factoryId, it.getMaterialTypeId()),
                        it.getId());
                // 交接单 11-11 二.1: 划出会新建一条 AVAILABLE 的生产仓批次。来源是不良品 / 质检中 / 过期 / 报废时,
                // 这一步等于把不可投产的料换个批号变成可用 —— 与 use / consume 同一道状态判断, 在动库存之前拦。
                if (source.getStatus() != null && source.getStatus().blocksProduction()) {
                    throw new BusinessException(409, String.format("领料调拨失败: 物料 %s 批次 %s %s",
                            materialLabel(it), source.getBatchNumber(), source.getStatus().productionBlockedReason()))
                            .withCode("PRODUCTION_REQUISITION_BATCH_NOT_USABLE")
                            .withHint(source.getStatus().productionBlockedHint())
                            .withHintTarget(it.getId())
                            .withSeverity("BLOCKING");
                }
                BigDecimal available = source.getCurrentQuantity();
                if (available.compareTo(moveQty) < 0) {
                    throw new BusinessException(409, String.format(
                            "领料调拨失败: 物料 %s 批次 %s 可用 %s 不足以调出 %s",
                            materialLabel(it), source.getBatchNumber(),
                            available.toPlainString(), moveQty.toPlainString()))
                            .withCode("PRODUCTION_REQUISITION_TRANSFER_INSUFFICIENT_STOCK")
                            .withHint("请核对原料仓实际库存或调整领料数量")
                            .withHintTarget(it.getId())
                            .withSeverity("BLOCKING");
                }
                // 源批次划出 (原料仓库存减少)
                BigDecimal used = source.getUsedQuantity() != null ? source.getUsedQuantity() : BigDecimal.ZERO;
                source.setUsedQuantity(used.add(moveQty));
                if (source.getCurrentQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                    source.setStatus(MaterialBatchStatus.DEPLETED);
                }
                materialBatchRepository.save(source);

                // 生产仓建同物料新批次 (库存增加), 保留单价/单位/效期血缘
                MaterialBatch workshop = new MaterialBatch();
                workshop.setId(UUID.randomUUID().toString());
                workshop.setFactoryId(factoryId);
                workshop.setBatchNumber(buildWorkshopBatchNumber(source.getBatchNumber()));
                workshop.setMaterialTypeId(it.getMaterialTypeId() != null
                        ? it.getMaterialTypeId() : source.getMaterialTypeId());
                workshop.setSupplierId(source.getSupplierId());
                workshop.setReceiptQuantity(moveQty);
                workshop.setUsedQuantity(BigDecimal.ZERO);
                workshop.setReservedQuantity(BigDecimal.ZERO);
                workshop.setQuantityUnit(source.getQuantityUnit() != null
                        ? source.getQuantityUnit() : (it.getUnit() != null ? it.getUnit() : "kg"));
                workshop.setUnitPrice(source.getUnitPrice());
                workshop.setReceiptDate(LocalDate.now());
                workshop.setProductionDate(source.getProductionDate());
                workshop.setExpireDate(source.getExpireDate());
                // 搬仓不改变所有权或销售订单血缘。客户库存仍属于原客户，且库存生产场景继续保持未绑定订单。
                workshop.setOwnership(source.getOwnership());
                workshop.setOwnerCustomerId(source.getOwnerCustomerId());
                workshop.setSourceSalesOrderId(source.getSourceSalesOrderId());
                workshop.setSourceSalesOrderItemId(source.getSourceSalesOrderItemId());
                workshop.setWarehouseId(targetWarehouseId);
                workshop.setStatus(MaterialBatchStatus.AVAILABLE);
                workshop.setCreatedBy(operatorId != null ? operatorId : 0L);
                workshop.setSourceDocType("MATERIAL_REQUISITION");
                workshop.setSourceDocId(mr.getId());
                materialBatchRepository.save(workshop);

                mutableRow.put("workshopBatchId", workshop.getId());
                rebuilt.add(mutableRow);
                log.info("✅ 领料迁移 物料需求单 {} 物料 {}: 源批次 {} 划出 {} → 生产仓批次 {}",
                        mr.getRequisitionNo(), materialLabel(it), source.getId(),
                        moveQty.toPlainString(), workshop.getId());
            }
            it.setBatchNumbers(rebuilt);
        }
    }

    /** {@link #onHandByWarehouseOrNull} 里代表「批次没有仓库归属」的键, 不会与真实仓库 id 撞。 */
    private static final String NO_WAREHOUSE_KEY = "__NO_WAREHOUSE__";

    /**
     * 这一行已拣批次是否还需要物理迁移。
     *
     * <p>⚠️ <b>只此一份定义</b> —— {@link #assertPickedBatchesAllInSourceWarehouse} 与
     * {@link #relocatePickedMaterialToWorkshop} 的主循环都调它。两处各写一份的下场是:
     * 前置校验会把「已迁移过」的行当成待迁移行再校验一次, 于是一张已经转运成功的单子
     * 重放时被自己的防呆拦住。
     */
    private boolean needsRelocation(Map<String, Object> batchRow) {
        Object existingWks = batchRow.get("workshopBatchId");
        if (existingWks != null && !existingWks.toString().isBlank()) {
            return false;
        }
        return batchQuantity(batchRow).compareTo(BigDecimal.ZERO) > 0;
    }

    /** 解析并锁定一行已拣批次对应的源批次。前置校验与迁移主循环共用, 保证「批次不存在」只有一种口径。 */
    private MaterialBatch loadRelocationSourceBatch(String factoryId,
                                                    FactoryMaterialRequisitionItem it,
                                                    Map<String, Object> batchRow) {
        String batchId = resolveBatchId(factoryId, batchRow);
        return materialBatchRepository.findByIdAndFactoryIdForUpdate(batchId, factoryId)
                .orElseThrow(() -> new BusinessException(400, String.format(
                        "领料调拨失败: 物料 %s 批次 %s 不存在",
                        materialLabel(it), batchId))
                        .withCode("PRODUCTION_REQUISITION_TRANSFER_BATCH_NOT_FOUND")
                        .withHint("请核对领料批次后重新确认领料")
                        .withHintTarget(it.getId())
                        .withSeverity("BLOCKING"));
    }

    /**
     * 前置校验: 已拣批次必须全部落在领料单的<b>来源仓</b>。越仓就拒绝, 并把
     * <b>哪个物料 / 来源仓有多少 / 货实际在哪个仓有多少</b> 一次说清。
     *
     * <h3>🔴 这道闸修的不是「它拒绝了」, 是那句无效指引 (2026-08-18 prod 实测)</h3>
     * MR20260818-0004 (F006, 来源仓=原料仓 WH-RAW, 目标仓=生产仓 WH-WKS) 转运返回:
     * <pre>
     * 409 PRODUCTION_REQUISITION_BATCH_WAREHOUSE_MISMATCH
     * message   : 领料调拨失败: 批次不属于领料单来源仓库
     * actionHint: 请重新确认领料，由系统按来源仓先进先出选择批次
     * </pre>
     * 拒绝<b>是对的</b> —— 挑中的批次确实不在来源仓。但那句指引是<b>无效指引</b>:
     * 「封膜」「成品盒」在原料仓 <b>0 件</b>, 全部库存在生产仓 (封膜 20 卷 / 成品盒 1100 盒),
     * 来源仓 FEFO 重算多少次都挑不到 —— 用户只会反复重试直到放弃。
     * 本仓判据八「凡是拦住人的地方都要告诉下一步该做什么」在这里是破的。
     *
     * <h3>为什么会挑到别的仓的批次</h3>
     * {@link #findEligibleSourceBatches} 在来源仓查空之后<b>回退到全厂查询</b>
     * (那个回退本意是照顾无仓库归属的历史批次), 于是把生产仓的批次也拣了进来。
     * ⚠️ 本次<b>不动</b>那个回退 —— 拒绝本身是正确行为, 这里只负责把话说清楚。
     *
     * <h3>⛔ 不许伪造数字</h3>
     * 在手量查不出来 (仓库/批次查询失败) 时如实说「查不出来」,
     * ⛔ 不要用 0 顶替 —— 「不知道」被写成「是 0」会把人支去下采购单。
     * 查询<b>成功</b>而某个仓没有条目, 那才是真的 0 (查询自带 {@code 余量 > 0} 过滤)。
     */
    private void assertPickedBatchesAllInSourceWarehouse(String factoryId,
                                                         FactoryMaterialRequisition mr) {
        String sourceWarehouseId = mr.getSourceWarehouseId();
        if (sourceWarehouseId == null || sourceWarehouseId.isBlank()) {
            return; // 老单没有来源仓 → 无从校验 (与改造前同一行为)
        }
        // 逐物料收集越仓的行, 保持单据行序 —— 用户是对着单子看的
        Map<String, FactoryMaterialRequisitionItem> offenders = new LinkedHashMap<>();
        for (FactoryMaterialRequisitionItem it : mr.getItems()) {
            BigDecimal issued = it.getIssuedQty();
            if (issued == null || issued.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            List<Map<String, Object>> rows = it.getBatchNumbers();
            if (rows == null || rows.isEmpty()) {
                continue; // 缺批次是另一类错, 由迁移主循环按既有口径报
            }
            for (Map<String, Object> row : rows) {
                if (!needsRelocation(row)) {
                    continue;
                }
                MaterialBatch source = loadRelocationSourceBatch(factoryId, it, row);
                if (!sourceWarehouseId.equals(source.getWarehouseId())) {
                    offenders.putIfAbsent(
                            it.getId() != null ? it.getId() : materialLabel(it), it);
                }
            }
        }
        if (offenders.isEmpty()) {
            return;
        }

        Map<String, String> labelCache = new HashMap<>();
        String sourceLabel = warehouseLabel(factoryId, sourceWarehouseId, labelCache);
        String targetWarehouseId = mr.getTargetWarehouseId();
        String targetLabel = targetWarehouseId == null || targetWarehouseId.isBlank()
                ? null : warehouseLabel(factoryId, targetWarehouseId, labelCache);

        List<String> details = new ArrayList<>();
        boolean anyUnknown = false;
        boolean anyInTarget = false;
        boolean anyElsewhere = false;
        for (FactoryMaterialRequisitionItem it : offenders.values()) {
            String unit = it.getUnit() != null && !it.getUnit().isBlank() ? it.getUnit() : "";
            Map<String, BigDecimal> byWarehouse =
                    onHandByWarehouseOrNull(factoryId, it.getMaterialTypeId());
            if (byWarehouse == null) {
                anyUnknown = true;
                details.add(String.format("%s: 各仓在手量查不出来(库存查询失败), 需要人工核对",
                        materialLabel(it)));
                continue;
            }
            BigDecimal atSource = byWarehouse.get(sourceWarehouseId);
            List<String> elsewhere = new ArrayList<>();
            byWarehouse.entrySet().stream()
                    .filter(e -> !sourceWarehouseId.equals(e.getKey()))
                    .sorted(Map.Entry.<String, BigDecimal>comparingByValue().reversed())
                    .forEach(e -> elsewhere.add(String.format("%s %s%s",
                            warehouseLabel(factoryId, e.getKey(), labelCache),
                            plain(e.getValue()), unit)));
            boolean inTarget = targetWarehouseId != null && byWarehouse.containsKey(targetWarehouseId);
            anyInTarget |= inTarget;
            anyElsewhere |= byWarehouse.keySet().stream()
                    .anyMatch(w -> !sourceWarehouseId.equals(w) && !w.equals(targetWarehouseId));
            details.add(String.format("%s: 来源仓「%s」可领用 %s%s; %s",
                    materialLabel(it), sourceLabel,
                    plain(atSource == null ? BigDecimal.ZERO : atSource), unit,
                    elsewhere.isEmpty()
                            ? "全厂其它仓也没有可领用余量"
                            : "货在 " + String.join(" / ", elsewhere)));
        }

        StringBuilder hint = new StringBuilder();
        if (anyInTarget && targetLabel != null) {
            hint.append(String.format(
                    "这些料已经在目标仓「%s」了, 再从「%s」调一次调不出来 —— 请在「确认领料」把这几行的拣货数量改成 0 "
                            + "(货已在生产仓, 报工可以直接扣); ", targetLabel, sourceLabel));
        }
        if (anyElsewhere) {
            hint.append(String.format(
                    "在别的仓的那几样, 先用「库存调拨」把它们调到「%s」再确认领料, "
                            + "或者把这张领料单的来源仓改成货实际所在的仓; ", sourceLabel));
        }
        if (anyUnknown) {
            hint.append("在手量查不出来的那几行, 请到「库存查询」人工核对后再决定; ");
        }
        hint.append(String.format("⛔ 直接重试「确认领料」没有用 —— 来源仓「%s」没有这些物料, "
                + "系统按来源仓先进先出同样挑不出批次。", sourceLabel));

        FactoryMaterialRequisitionItem first = offenders.values().iterator().next();
        throw new BusinessException(409, String.format(
                "领料调拨失败: %d 个物料的库存不在领料单来源仓「%s」—— %s",
                offenders.size(), sourceLabel, String.join("; ", details)))
                .withCode("PRODUCTION_REQUISITION_BATCH_WAREHOUSE_MISMATCH")
                .withHint(hint.toString())
                .withHintTarget(first.getId())
                .withSeverity("BLOCKING");
    }

    /**
     * 某物料的可用在手量按仓库分组。
     *
     * @return {@code null} 表示<b>查不出来</b>(仓库不可用/查询失败); 非 null 是权威读数 ——
     *         里面没有的仓就是真的 0 (查询自带「余量 &gt; 0」过滤)。
     *         ⛔ 调用方不许把 null 当 0, 那是把「不知道」翻译成「是 0」。
     */
    private Map<String, BigDecimal> onHandByWarehouseOrNull(String factoryId, String materialTypeId) {
        if (materialBatchRepository == null || materialTypeId == null || materialTypeId.isBlank()) {
            return null;
        }
        try {
            Map<String, BigDecimal> out = new LinkedHashMap<>();
            for (Object[] row : materialBatchRepository
                    .sumAvailableGroupedByWarehouse(factoryId, materialTypeId)) {
                if (row == null || row.length < 2 || row[1] == null) {
                    continue;
                }
                String warehouseId = row[0] == null ? NO_WAREHOUSE_KEY : row[0].toString();
                out.put(warehouseId, new BigDecimal(row[1].toString()));
            }
            return out;
        } catch (RuntimeException e) {
            // ⛔ 查询失败 ≠ 在手 0。留 null, 让文案如实说「查不出来」。
            log.warn("[领料越仓] 各仓在手量查不出来 factory={} material={}: {}",
                    factoryId, materialTypeId, e.getMessage());
            return null;
        }
    }

    /** 仓库 id → 「名称(代码)」。查不到就原样回 id (⛔ 不编一个名字出来)。 */
    private String warehouseLabel(String factoryId, String warehouseId, Map<String, String> cache) {
        if (warehouseId == null || NO_WAREHOUSE_KEY.equals(warehouseId)) {
            return "未归仓批次";
        }
        String cached = cache.get(warehouseId);
        if (cached != null) {
            return cached;
        }
        String label = warehouseId;
        if (warehouseRepository != null) {
            try {
                FactoryWarehouse w = warehouseRepository.findById(warehouseId).orElse(null);
                if (w != null && factoryId.equals(w.getFactoryId())) {
                    String name = w.getName() != null && !w.getName().isBlank() ? w.getName() : null;
                    String code = w.getCode() != null && !w.getCode().isBlank() ? w.getCode() : null;
                    if (name != null && code != null) {
                        label = name + "(" + code + ")";
                    } else if (name != null) {
                        label = name;
                    } else if (code != null) {
                        label = code;
                    }
                }
            } catch (RuntimeException e) {
                log.warn("[领料越仓] 仓库名查不出来 {}: {}", warehouseId, e.getMessage());
            }
        }
        cache.put(warehouseId, label);
        return label;
    }

    /** 数量去掉尾随 0, 免得文案里出现 "20.000000 卷"。 */
    private static String plain(BigDecimal value) {
        if (value == null) {
            return "?";
        }
        return value.stripTrailingZeros().toPlainString();
    }

    /** 生产仓批次号: 源批号 + "-WKS-" + 短 UUID, 满足 batch_number 唯一约束。 */
    private String buildWorkshopBatchNumber(String sourceBatchNumber) {
        String base = (sourceBatchNumber != null && !sourceBatchNumber.isBlank()) ? sourceBatchNumber : "MR";
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String candidate = base + "-WKS-" + suffix;
        return candidate.length() > 64 ? candidate.substring(candidate.length() - 64) : candidate;
    }

    @Override
    @Transactional
    public FactoryMaterialRequisition receive(String factoryId, String id, Long operatorId) {
        FactoryMaterialRequisition mr = getById(factoryId, id);
        assertStatus(mr, Status.TRANSFERRED);
        mr.setStatus(Status.ISSUED);
        mr.setReceivedBy(operatorId);
        mr.setReceivedAt(LocalDateTime.now());
        return repository.save(mr);
    }

    @Override
    @Transactional
    public FactoryMaterialRequisition close(String factoryId, String id, Long operatorId) {
        return close(factoryId, id, operatorId, List.of());
    }

    @Override
    @Transactional
    public FactoryMaterialRequisition close(String factoryId, String id, Long operatorId, List<Map<String, Object>> closeItems) {
        FactoryMaterialRequisition mr = getById(factoryId, id);
        if (mr.getStatus() != Status.ISSUED && mr.getStatus() != Status.IN_USE) {
            throw new BusinessException(409, "状态 " + mr.getStatus() + " 不允许关单")
                    .withHint("请刷新领料单列表查看最新状态");
        }

        // 🔴🔒🔒 2026-07-04 关单-前-小结 防呆 (幻库存 + 永久卡死 修复, F006 live 复现):
        //   物料消耗采「延迟扣减」设计 — 报工时写 MaterialConsumption (未结, batchId=生产仓 WKS 批次) 但
        //   不扣 WKS.usedQuantity; 直到「小结」才逐笔扣 WKS.usedQuantity。若在小结前关单:
        //     ① computeWorkshopRemaining 读到 WKS.currentQuantity 仍 = 全额 issued (扣减尚未落地) →
        //        误判「未消耗剩余 = 全额」→ 把已被报工消耗的料一并退回原料仓 (幻库存 +已报工量) +
        //        drawDownWorkshopBatchesForItem 把 WKS 批次划空;
        //     ② 随后「小结」对已被划空的 WKS 批次扣减 → afterCurrent < 0 → 「批次可用不足」409;
        //        CLOSED 不能 reopen、cancel() 拒绝 CLOSED → 永久卡死, 真实报工消耗永远无法结算。
        //   防呆 (fool-proof Rule 5 明确下一步 + Rule 2 显示条数): 本单 WKS 批次尚有未结报工消耗时
        //   loud-block 关单, 引导先完成小结。小结后关单 (WKS.currentQuantity 已 = issued − 实耗) 走既有
        //   正确路径 (#1202 post-settle), 不受影响; 无 WKS 物化批次的老单/未走物理迁移单不触发 (行为不变);
        //   未报工即关单 (无未结消耗) 亦正常退全额 (issued 未被消耗, 应退回)。
        //
        //   ⚠️ 2026-07-04 收窄 (bug fix, 首版 #1215 误伤): 该守卫只对「存货生产 (SAFETY_STOCK) 计划」有效 ——
        //   `interimSettledAt IS NULL` 仅在小结 (InterimSettleServiceImpl, 仅 SAFETY_STOCK) 路径才被盖戳。
        //   非 SAFETY_STOCK 计划走「结单」(ProductionPlanServiceImpl.settleProduction → postMaterialBatchConsumption)
        //   即时扣减 usedQuantity, 永不盖 interimSettledAt → 其消耗行恒 `interimSettledAt IS NULL` 但早已落库扣减,
        //   并非「待小结」。若不区分计划族, 结单族的领料单 (报工+结单后, 计划已 COMPLETED) 会被此守卫永久 409,
        //   而其 hint「请先小结」指向的小结端对结单族 400 (仅存货生产可小结) → 死路。故仅在计划确为 SAFETY_STOCK
        //   (真存在「小结-待结算」窗口) 时才 count-and-block; 计划非 SAFETY_STOCK / 无 planId / 计划查不到 →
        //   无该窗口, 守卫不触发, 结单族领料单正常关单退料。
        //
        //   ⓘ 2026-07-04 根修后 (MaterialConsumptionRepository.stampInterimSettledForPlan): 结单族计划结单时
        //   已给其报工消耗行打戳 → 残留 #2 (跨计划投料把结单族未结行留在他单 WKS 批次 → 本守卫误 count 永久 409)
        //   随结单族结单即闭合。此处 isInterimSettlePlan 收窄门控退化为「冗余而安全」(结单族行结单后非 null, 天然
        //   不被 countUnsettledConsumptionByBatchIds 统计), 保留以防结单前跨计划窗口 + 语义清晰, 本 PR 不移除。
        // C2 (2026-11-10): 先按批次 id 排序锁住本单全部生产仓批次, 再数未结消耗、再按现存退料。
        //   ① 撤销小结在同一把行锁下还回用量并清消耗戳; 不先锁, 它可能在「数完 = 0」与按现存退料之间提交
        //      → 退走的料里含有又变回未结的消耗。
        //   ② 锁序与撤回报工 / 撤销小结 / 小结一致 (都按批次 id 排序先锁), 同一张单有多个生产仓批次时不互相死锁。
        //   下方 computeWorkshopRemaining / drawDown 的 ForUpdate 都是已持有的锁。
        if (materialBatchRepository != null) {
            for (String wksId : new TreeSet<>(collectWorkshopBatchIds(mr))) {
                materialBatchRepository.findByIdAndFactoryIdForUpdate(wksId, factoryId);
            }
        }
        // 排查 2026-11-10 C6: 结单族 (非存货生产) 计划同样有「已报工、还没扣生产仓」的窗口 —— 逐道录入
        //   (ClerkProcessEntry.writeConsumption) 写消耗但不扣 WKS.usedQuantity, 结单 (settleProduction) 才扣并打戳。
        //   这时关单会按 WKS 现存 (= 全额) 退回原料仓, 原料仓多出已经用掉的料。
        //   口径用盘点同一个查询 sumUnsettledConsumptionGroupedByBatch: 只算逐道录入的延迟扣减行 (productionBatchId ∈
        //   process_sheet_rows), 即时扣减的老消耗行不算; 结单打戳后天然落在谓词外, 结单后关单不受影响。
        if (!isInterimSettlePlan(factoryId, mr.getProductionPlanId())
                && mr.getProductionPlanId() != null && !mr.getProductionPlanId().isBlank()) {
            List<String> workshopBatchIds = collectWorkshopBatchIds(mr);
            if (!workshopBatchIds.isEmpty()) {
                if (materialConsumptionRepository == null) {
                    throw new IllegalStateException("消耗仓储未注入, 无法判断关单前是否还有未结单的报工消耗 (排查 C6)");
                }
                BigDecimal pending = BigDecimal.ZERO;
                for (Object[] row : materialConsumptionRepository
                        .sumUnsettledConsumptionGroupedByBatch(factoryId, workshopBatchIds)) {
                    if (row != null && row.length > 1 && row[1] instanceof BigDecimal q) {
                        pending = pending.add(q);
                    }
                }
                if (pending.signum() > 0 && settlementStillPending(factoryId, mr.getProductionPlanId())) {
                    throw new BusinessException(409, String.format(
                            "关单失败: 本领料单的料还有 %s 已报工但计划还没结单, 现在关单会把已经用掉的料退回原料仓",
                            pending.stripTrailingZeros().toPlainString()))
                            .withCode("PRODUCTION_REQUISITION_CLOSE_BEFORE_SETTLEMENT")
                            .withHint("请先在「生产计划 → 结单」按实际领用结单 (别的计划在本单生产仓批次上报的工也要先结单 / 小结), 再回到本单关单退料")
                            .withHintTarget(mr.getId())
                            .withSeverity("BLOCKING");
                }
            }
        }
        if (isInterimSettlePlan(factoryId, mr.getProductionPlanId())) {
            List<String> workshopBatchIds = collectWorkshopBatchIds(mr);
            if (!workshopBatchIds.isEmpty() && materialConsumptionRepository != null) {
                long unsettled = materialConsumptionRepository
                        .countUnsettledConsumptionByBatchIds(factoryId, workshopBatchIds);
                if (unsettled > 0) {
                    throw new BusinessException(409, String.format(
                            "关单失败: 本领料单尚有 %d 笔报工消耗未小结, 无法关单退料", unsettled))
                            .withCode("PRODUCTION_REQUISITION_CLOSE_BEFORE_SETTLE")
                            .withHint("请先在「生产计划 → 小结」完成本次报工消耗的结算, 再回到本单关单退料")
                            .withHintTarget(mr.getId())
                            .withSeverity("BLOCKING");
                }
            }
        }

        // 自动计算退料 returned = 生产仓未消耗剩余 − 损耗
        Map<String, BigDecimal> wastageByItemId = parseWastageByItemId(closeItems);
        for (FactoryMaterialRequisitionItem it : mr.getItems()) {
            BigDecimal issued = it.getIssuedQty() != null ? it.getIssuedQty() : BigDecimal.ZERO;
            BigDecimal wastage = wastageByItemId.getOrDefault(it.getId(),
                    it.getWastageQty() != null ? it.getWastageQty() : BigDecimal.ZERO);
            if (wastage.compareTo(BigDecimal.ZERO) < 0) {
                throw invalidReturnQuantity(it, issued, BigDecimal.ZERO, wastage);
            }
            // 🔴🔒🔒 2026-07-03 幻库存修复 (bug #1): consumedQty 是死字段 (整个 main 代码零个 setConsumedQty
            //   调用点, grep 确认)。旧算法 returned = issued − consumed(恒 0) − wastage → 恒退回全部发出量,
            //   即使报工/小结实际消耗了一部分 → 被消耗的料被重复加回原料仓 = 幽灵库存 (issued 55.556, 实耗 20,
            //   旧代码退 55.556 而非 35.556 → +20 phantom)。
            //   真实"未消耗剩余"= 领料时物化到生产仓 (WKS) 的该行批次现存合计: 领料按 issued 建 WKS 批,
            //   报工/小结逐笔扣 WKS.usedQuantity → currentQuantity = issued − 实际消耗。故:
            //     returned = WKS现存 − wastage   (= 物理退回原料仓的量 = 未消耗剩余)
            //     consumed = issued − WKS现存    (真实消耗, 回写死字段供打印/核算)
            WorkshopRemaining wr = computeWorkshopRemaining(factoryId, it);
            BigDecimal consumed;
            BigDecimal returned;
            if (wr.hasWorkshopBatch()) {
                consumed = issued.subtract(wr.remaining());
                if (consumed.signum() < 0) {
                    consumed = BigDecimal.ZERO; // 数据异常防御: WKS 现存 > 发出量 → 消耗不为负 (不放大退回)
                }
                returned = wr.remaining().subtract(wastage);
            } else {
                // 无 WKS 物化批次 (撤单前旧数据 / 未走物理迁移的单): 无物理锚可推导, 沿用死字段口径 (≡0), 不臆造。
                consumed = it.getConsumedQty() != null ? it.getConsumedQty() : BigDecimal.ZERO;
                returned = issued.subtract(consumed).subtract(wastage);
            }
            if (returned.compareTo(BigDecimal.ZERO) < 0) {
                // honest-fail: 损耗 > 生产仓未消耗剩余 (WKS balance < expected) → 数据矛盾, 不静默造负库存。
                throw invalidReturnQuantity(it, issued, consumed, wastage);
            }
            it.setWastageQty(wastage);
            it.setConsumedQty(consumed);
            it.setReturnedQty(returned);
        }
        for (FactoryMaterialRequisitionItem it : mr.getItems()) {
            BigDecimal returned = it.getReturnedQty();
            if (returned != null && returned.compareTo(BigDecimal.ZERO) > 0) {
                executeMaterialReturn(factoryId, mr, it, returned, operatorId);
            }
            // 2026-07-03: 物理迁移反向收尾。领料时 issued 已从原料仓迁到生产仓 (WKS 新批次)。关单时
            // 退回料 (returned) 经上方 executeMaterialReturn 加回原料仓源批次; 这里把 (returned + wastage)
            // 从生产仓 WKS 批次划出, 令 WKS 批次归零 (issued = 报工消耗 + 退回 + 损耗), 避免生产仓幽灵库存。
            BigDecimal wastage = it.getWastageQty() != null ? it.getWastageQty() : BigDecimal.ZERO;
            BigDecimal drawFromWorkshop = (returned != null ? returned : BigDecimal.ZERO).add(wastage);
            if (drawFromWorkshop.compareTo(BigDecimal.ZERO) > 0) {
                drawDownWorkshopBatchesForItem(factoryId, it, drawFromWorkshop);
            }
        }
        mr.setStatus(Status.CLOSED);
        mr.setClosedBy(operatorId);
        mr.setClosedAt(LocalDateTime.now());

        // 🔒🔒 2026-07-03 双退防呆 (bug #3 同因 sweep): 不再创建「退料调入」InternalTransfer。退料回原料仓
        // 已由上方 executeMaterialReturn 完成 (源批次已用量减回 + 负数 MaterialConsumption 留痕), 生产仓
        // 侧由 drawDownWorkshopBatchesForItem 划平。此前额外建的 DRAFT 退料调入单同为可走完的动作单, 仓管
        // 走完 → 再次 FEFO 扣生产仓库存 + 在原料仓重复建批次 → 退料被处理两遍 (与备料调出对称的双计陷阱)。
        // 审计留痕由 ProductionMaterialReturn (EXECUTED) + MaterialConsumption (负数, MATERIAL_RETURN) 承载。
        // ⛔ 不要为「调拨管理可见」重新加回。returnTransferId 字段保留兼容历史数据, 新流程留 null。
        return repository.save(mr);
    }

    @Override
    @Transactional
    public FactoryMaterialRequisition cancel(String factoryId, String id, Long operatorId, String reason) {
        // 排查 2026-11-10 C3: 先锁领料单行再判状态 (与调拨同一把锁), 并发调拨提交后这里读到的就是已调拨
        FactoryMaterialRequisition mr = lockById(factoryId, id);
        if (mr.getStatus() == Status.CLOSED || mr.getStatus() == Status.CANCELLED) {
            throw new BusinessException(409, "状态 " + mr.getStatus() + " 不允许取消")
                    .withHint("请刷新领料单列表查看最新状态");
        }
        // 排查 2026-11-10 C3: 料已经调到生产仓 (已调拨 / 已签收 / 生产中) 就不许取消。
        //   原来取消只改状态不退料 ⇒ 料悬在生产仓、原料仓少了, 之后关单又 409 (已取消不能关), 没有出路。
        //   不选「取消时自动退料」: 退多少要扣掉已报工消耗、还要先小结 —— 那套判断只在关单里有一份
        //   (close: 锁生产仓批次 → 数未结消耗 → 按现存退料 → 划平生产仓), 在取消里再写一份必然漂 (形态 D)。
        //   所以引导走关单退料这一条已验证的路。
        if (mr.getStatus() == Status.TRANSFERRED || mr.getStatus() == Status.ISSUED
                || mr.getStatus() == Status.IN_USE) {
            throw new BusinessException(409, "领料单 " + mr.getRequisitionNo() + " 的料已调拨到生产仓, 不能取消")
                    .withCode("PRODUCTION_REQUISITION_CANCEL_AFTER_TRANSFER")
                    .withHint(mr.getStatus() == Status.TRANSFERRED
                            ? "料已调到生产仓: 请先签收, 再「关单」把没用掉的料退回原料仓"
                            : "料已在生产仓: 请用「关单」把没用掉的料退回原料仓 (有未小结的报工要先小结)")
                    .withHintTarget(mr.getId())
                    .withSeverity("BLOCKING");
        }
        mr.setStatus(Status.CANCELLED);
        mr.setRemarks((mr.getRemarks() == null ? "" : mr.getRemarks() + " | ") + "取消原因: " + reason);
        return repository.save(mr);
    }

    /**
     * C1 生产仓幽灵库存 (排查报告 2026-11-10, Steve 裁定 B: 撤回时直接退回原料仓, 不拦撤回)。
     *
     * <p>场景: 领料 100 → App 报工在生产仓批次占 30 → 关单按可用 70 退回原料仓, 生产仓批次「用掉 70、占着 30、
     * 已用完」→ 撤回报工放掉占用 30。不做本步, 生产仓批次就是「可用 30、状态已用完」: 重新报工要求可用状态,
     * 领料单已关不能再关/取消, 这 30 没有任何出路, 原料仓却少了 30。
     *
     * <p>做法与关单退料<b>同一条路</b> ({@link #restoreBatchUsedQuantity} + {@link #writeMaterialReturnTrace} +
     * {@link #writeProductionMaterialReturn}), 生产仓侧照关单那样划平。领料行回写: 实用 −qty、退回 +qty。
     */
    @Override
    @Transactional
    public BigDecimal returnToSourceIfRequisitionClosed(String factoryId, String workshopBatchId, BigDecimal qty,
                                                        Long operatorId, String reasonRef) {
        if (qty == null || qty.signum() <= 0 || workshopBatchId == null || workshopBatchId.isBlank()) {
            return BigDecimal.ZERO;
        }
        MaterialBatch wks = materialBatchRepository.findByIdAndFactoryIdForUpdate(workshopBatchId, factoryId)
                .orElse(null);
        if (wks == null || !"MATERIAL_REQUISITION".equals(wks.getSourceDocType())
                || wks.getSourceDocId() == null || wks.getSourceDocId().isBlank()) {
            return BigDecimal.ZERO; // 不是领料单物化的生产仓批次 (原料仓批次 / 在制批次): 不归本路径管
        }
        // 锁序: 生产仓批次 (上一行, 调用方也已锁) → 领料单 → 原料批次; 关单也是先锁生产仓批次再动原料批次。
        FactoryMaterialRequisition mr = repository.findByIdAndFactoryIdForUpdate(wks.getSourceDocId(), factoryId)
                .orElse(null);
        if (mr == null || mr.getStatus() != Status.CLOSED) {
            return BigDecimal.ZERO; // 未关单: 料留在生产仓, 之后关单会按生产仓现存退回 (原路径)
        }

        FactoryMaterialRequisitionItem item = null;
        Map<String, Object> row = null;
        for (FactoryMaterialRequisitionItem candidate : mr.getItems()) {
            if (candidate.getBatchNumbers() == null) {
                continue;
            }
            for (Map<String, Object> candidateRow : candidate.getBatchNumbers()) {
                Object wksId = candidateRow == null ? null : candidateRow.get("workshopBatchId");
                if (wksId != null && workshopBatchId.equals(wksId.toString())) {
                    item = candidate;
                    row = candidateRow;
                    break;
                }
            }
            if (item != null) {
                break;
            }
        }
        if (item == null) {
            // 生产仓批次说它来自这张单, 单上却找不到它 ⇒ 数据矛盾。⛔ 不悄悄把料留在生产仓 (那正是要修的幽灵库存)。
            throw new BusinessException(409, String.format(
                    "撤回失败: 生产仓批次 %s 来自已关单的领料单 %s, 但单上找不到对应的领料行, 无法把 %s 退回原料仓",
                    wks.getBatchNumber(), mr.getRequisitionNo(), qty.stripTrailingZeros().toPlainString()))
                    .withCode("REVERSAL_CLOSED_REQUISITION_ROW_MISSING")
                    .withHint("请联系管理员核对该领料单的批次明细后再撤回")
                    .withHintTarget(mr.getId())
                    .withSeverity("BLOCKING");
        }
        BigDecimal workshopAvailable = wks.getCurrentQuantity();
        BigDecimal consumed = item.getConsumedQty() != null ? item.getConsumedQty() : BigDecimal.ZERO;
        if (workshopAvailable.compareTo(qty) < 0 || consumed.compareTo(qty) < 0) {
            throw new BusinessException(409, String.format(
                    "撤回失败: 已关单领料单 %s 物料 %s 要退回原料仓 %s, 但生产仓批次可用 %s、领料单记的实用 %s, 账对不上",
                    mr.getRequisitionNo(), materialLabel(item), qty.stripTrailingZeros().toPlainString(),
                    workshopAvailable.stripTrailingZeros().toPlainString(),
                    consumed.stripTrailingZeros().toPlainString()))
                    .withCode("REVERSAL_CLOSED_REQUISITION_QTY_MISMATCH")
                    .withHint("请联系管理员核对该领料单与生产仓批次的数量后再撤回")
                    .withHintTarget(mr.getId())
                    .withSeverity("BLOCKING");
        }

        // 原料仓: 源批次已用量减回 + 负数退料流水 + 已执行的生产退料单 (与关单退料同一组写入)
        String sourceBatchId = resolveBatchId(factoryId, row);
        MaterialBatch source = materialBatchRepository.findByIdAndFactoryIdForUpdate(sourceBatchId, factoryId)
                .orElseThrow(() -> new BusinessException(409, String.format(
                        "撤回失败: 已关单领料单 %s 的原料批次 %s 不存在, 无法把 %s 退回原料仓",
                        mr.getRequisitionNo(), sourceBatchId, qty.stripTrailingZeros().toPlainString()))
                        .withCode("PRODUCTION_MATERIAL_RETURN_BATCH_NOT_FOUND")
                        .withHint("请联系管理员核对领料批次后再撤回")
                        .withHintTarget(mr.getId())
                        .withSeverity("BLOCKING"));
        restoreBatchUsedQuantity(factoryId, source, item, qty);
        writeMaterialReturnTrace(factoryId, mr, item, source, qty, operatorId, reasonRef);
        writeProductionMaterialReturn(factoryId, mr, item, source.getId(), qty);

        // 生产仓: 照关单那样划平 (已用 +qty), 归零即已用完
        BigDecimal wksUsed = wks.getUsedQuantity() != null ? wks.getUsedQuantity() : BigDecimal.ZERO;
        wks.setUsedQuantity(wksUsed.add(qty));
        if (wks.getCurrentQuantity().compareTo(BigDecimal.ZERO) <= 0) {
            // 交接单 11-11 二.1: 数量用尽不盖掉质量结论 (不良品/质检中/过期/报废保持原状态)
            wks.setStatus(MaterialBatchStatus.whenExhausted(wks.getStatus(), MaterialBatchStatus.DEPLETED));
        }
        materialBatchRepository.save(wks);

        // 领料行: 这 qty 不再是「实用」, 而是「退回」
        item.setConsumedQty(consumed.subtract(qty));
        item.setReturnedQty((item.getReturnedQty() != null ? item.getReturnedQty() : BigDecimal.ZERO).add(qty));
        repository.save(mr);
        log.info("C1 撤回后退回原料仓: 领料单 {} 物料 {} 生产仓批次 {} → 原料批次 {} 退回 {} ({})",
                mr.getRequisitionNo(), materialLabel(item), wks.getId(), source.getId(),
                qty.toPlainString(), reasonRef);
        return qty;
    }

    // ---------- helpers ----------

    /**
     * 关单-前-小结 防呆的计划族判定: 该计划是否为「存货生产 (SAFETY_STOCK)」——即真正存在「小结-待结算」窗口
     * (报工写未结消耗、暂不扣 WKS.usedQuantity, 直到小结才逐笔扣) 的唯一计划族。只有此族的 {@code interimSettledAt
     * IS NULL} 消耗才代表「待小结、尚未落库扣减」; 非此族 (结单路径即时扣减、永不盖戳) 的 null 戳消耗早已扣减,
     * 不可当作待结算而阻止关单。planId 缺失 / 计划查不到 → 保守视为「非小结族」(无待结算窗口 → 守卫不触发)。
     */
    /**
     * 排查 C6: 本计划还能结单 (没有结单记录、没取消) 才拦关单 —— 拦了要有出路。
     * 已结单的计划还挂着未打戳的消耗行 (prod 实测: MR20261104-0002 的计划已结单, 仍有 3 行未打戳; 跨计划投料或老数据),
     * 结单不能再做 (PRODUCTION_ALREADY_SETTLED), 这时再拦就是永久死路 (与 #1215 首版误伤同形) ⇒ 不拦, 按原逻辑关单并记日志。
     */
    private boolean settlementStillPending(String factoryId, String productionPlanId) {
        if (productionSettlementRepository == null || productionPlanRepository == null) {
            throw new IllegalStateException("结单/计划仓储未注入, 无法判断关单前是否还能结单 (排查 C6)");
        }
        boolean cancelled = productionPlanRepository.findByIdAndFactoryId(productionPlanId, factoryId)
                .map(p -> p.getStatus() == com.cretas.aims.entity.enums.ProductionPlanStatus.CANCELLED)
                .orElse(true);
        if (cancelled) {
            return false;
        }
        boolean settled = productionSettlementRepository
                .findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(factoryId, productionPlanId).isPresent();
        if (settled) {
            log.warn("关单: 计划 {} 已结单, 生产仓批次上仍有未打戳的报工消耗 (不拦, 按现存退料)", productionPlanId);
        }
        return !settled;
    }

    private boolean isInterimSettlePlan(String factoryId, String productionPlanId) {
        if (productionPlanId == null || productionPlanId.isBlank() || productionPlanRepository == null) {
            return false;
        }
        return productionPlanRepository.findByIdAndFactoryId(productionPlanId, factoryId)
                .map(p -> p.getSourceType() == com.cretas.aims.entity.enums.PlanSourceType.SAFETY_STOCK)
                .orElse(false);
    }

    /**
     * 收集本领料单全部行在生产仓 (WKS) 物化的批次 id (领料迁移时回写进 {@code batchNumbers[*].workshopBatchId})。
     * 关单-前-小结 防呆据此定位「小结将扣减、关单将划空」的同一批次集合。无 WKS 锚 (老单/未走物理迁移) → 空集。
     */
    private List<String> collectWorkshopBatchIds(FactoryMaterialRequisition mr) {
        List<String> ids = new ArrayList<>();
        for (FactoryMaterialRequisitionItem it : mr.getItems()) {
            List<Map<String, Object>> rows = it.getBatchNumbers();
            if (rows == null) {
                continue;
            }
            for (Map<String, Object> row : rows) {
                Object wks = row.get("workshopBatchId");
                if (wks != null && !wks.toString().isBlank()) {
                    ids.add(wks.toString());
                }
            }
        }
        return ids;
    }

    private Map<String, BigDecimal> parseWastageByItemId(List<Map<String, Object>> closeItems) {
        Map<String, BigDecimal> result = new HashMap<>();
        if (closeItems == null) {
            return result;
        }
        for (Map<String, Object> item : closeItems) {
            if (item == null || item.get("itemId") == null) {
                continue;
            }
            Object wastage = item.get("wastageQty");
            result.put(item.get("itemId").toString(), wastage == null ? BigDecimal.ZERO : new BigDecimal(wastage.toString()));
        }
        return result;
    }

    private BusinessException invalidReturnQuantity(FactoryMaterialRequisitionItem item,
                                                    BigDecimal issued,
                                                    BigDecimal consumed,
                                                    BigDecimal wastage) {
        return new BusinessException(400, String.format(
                "退料数据异常: 物料 %s 发出 %s, 实用 %s, 损耗 %s, 用量+损耗不能大于发出量",
                materialLabel(item), issued.toPlainString(), consumed.toPlainString(), wastage.toPlainString()))
                .withCode("PRODUCTION_MATERIAL_RETURN_INVALID_QUANTITY")
                .withHint("请核对实用量和损耗后重新关单")
                .withHintTarget(item.getId())
                .withSeverity("BLOCKING");
    }

    private void executeMaterialReturn(String factoryId,
                                       FactoryMaterialRequisition requisition,
                                       FactoryMaterialRequisitionItem item,
                                       BigDecimal returned,
                                       Long operatorId) {
        if (materialBatchRepository == null) {
            throw new BusinessException(500, "退料回库失败: MaterialBatchRepository 未注入")
                    .withCode("PRODUCTION_MATERIAL_RETURN_STOCK_RESTORE_UNAVAILABLE")
                    .withHint("请联系管理员检查后端库存服务配置")
                    .withSeverity("BLOCKING");
        }
        List<Map<String, Object>> batchRows = item.getBatchNumbers();
        if (batchRows == null || batchRows.isEmpty()) {
            throw new BusinessException(400, String.format(
                    "退料回库失败: 物料 %s 退回 %s 但缺少领料批次",
                    materialLabel(item), returned.toPlainString()))
                    .withCode("PRODUCTION_MATERIAL_RETURN_BATCH_REQUIRED")
                    .withHint("请先补录该物料领料批次后再关单")
                    .withHintTarget(item.getId())
                    .withSeverity("BLOCKING");
        }

        BigDecimal remaining = returned;
        for (Map<String, Object> batchRow : batchRows) {
            if (remaining.compareTo(BigDecimal.ZERO) <= 0) {
                break;
            }
            BigDecimal issuedFromBatch = batchQuantity(batchRow);
            if (issuedFromBatch.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            BigDecimal returnQty = remaining.min(issuedFromBatch);
            String batchId = resolveBatchId(factoryId, batchRow);
            MaterialBatch batch = materialBatchRepository.findByIdAndFactoryIdForUpdate(batchId, factoryId)
                    .orElseThrow(() -> new BusinessException(400, String.format(
                            "退料回库失败: 物料 %s 批次 %s 不存在, 退回量 %s",
                            materialLabel(item), batchId, returnQty.toPlainString()))
                            .withCode("PRODUCTION_MATERIAL_RETURN_BATCH_NOT_FOUND")
                            .withHint("请核对领料批次后重新关单")
                            .withHintTarget(item.getId())
                            .withSeverity("BLOCKING"));
            restoreBatchUsedQuantity(factoryId, batch, item, returnQty);
            writeMaterialReturnTrace(factoryId, requisition, item, batch, returnQty, operatorId, null);
            writeProductionMaterialReturn(factoryId, requisition, item, batch.getId(), returnQty);
            remaining = remaining.subtract(returnQty);
        }

        if (remaining.compareTo(BigDecimal.ZERO) > 0) {
            throw new BusinessException(400, String.format(
                    "退料回库失败: 物料 %s 退回 %s, 领料批次可退数量不足, 剩余 %s 未匹配",
                    materialLabel(item), returned.toPlainString(), remaining.toPlainString()))
                    .withCode("PRODUCTION_MATERIAL_RETURN_BATCH_QTY_MISMATCH")
                    .withHint("请核对领料批次数量和退回量后重新关单")
                    .withHintTarget(item.getId())
                    .withSeverity("BLOCKING");
        }
    }

    private void restoreBatchUsedQuantity(String factoryId,
                                          MaterialBatch batch,
                                          FactoryMaterialRequisitionItem item,
                                          BigDecimal returnQty) {
        if (!factoryId.equals(batch.getFactoryId())) {
            throw new BusinessException(403, "退料回库失败: 批次不属于当前工厂 " + batch.getId())
                    .withHint("请切换到正确工厂或核对批次")
                    .withSeverity("BLOCKING");
        }
        BigDecimal used = batch.getUsedQuantity() != null ? batch.getUsedQuantity() : BigDecimal.ZERO;
        if (used.compareTo(returnQty) < 0) {
            throw new BusinessException(400, String.format(
                    "退料回库失败: 物料 %s 批次 %s 已用量 %s 小于退回量 %s",
                    materialLabel(item), batch.getId(), used.toPlainString(), returnQty.toPlainString()))
                    .withCode("PRODUCTION_MATERIAL_RETURN_USED_QTY_UNDERFLOW")
                    .withHint("请核对报工消耗和退料数量后重新关单")
                    .withHintTarget(item.getId())
                    .withSeverity("BLOCKING");
        }
        batch.setUsedQuantity(used.subtract(returnQty));
        // 退料恢复后若批次曾被打满 USED_UP 或 DEPLETED (两者都是"耗尽终态", 见
        // ReportReversalServiceImpl.restoreMaterialBatchConsumption / MaterialBatchServiceImpl.releaseBatchReservation
        // 的同 pattern), 且退料后现存 > 0, 必须退出耗尽状态，保留质检结论和预留前的冻品形态。
        // FEFO/FIFO 查询硬编码 status='AVAILABLE' 捞不到, 库存被冻结不可用 (2026-07 F006 事故: 10 批 67.40kg 冻结)。
        if ((batch.getStatus() == MaterialBatchStatus.USED_UP || batch.getStatus() == MaterialBatchStatus.DEPLETED)
                && batch.getCurrentQuantity().compareTo(BigDecimal.ZERO) > 0) {
            // 判过不合格的批次退料回来仍是不良品 (交接单 11-11 二.1)
            batch.setStatus(batch.statusAfterRelease(com.cretas.aims.service.quality.release.MaterialQcRejectionGuard
                    .statusWhenRestored(qcReleaseRecordRepository, processTimeLimitEventRepository, batch)));
        }
        materialBatchRepository.save(batch);
    }

    /**
     * 计算该领料行在生产仓 (WKS) 物化批次的现存合计 + 是否存在 WKS 锚。关单时据此推导真实消耗与可退量:
     * 领料迁移时按 issued 在生产仓建 WKS 批 (id 记于 {@code batchNumbers[*].workshopBatchId}), 报工/小结
     * 逐笔扣 WKS.usedQuantity → 现存 (currentQuantity) = issued − 实际消耗 = 未消耗剩余。
     *
     * <p>用 {@code findByIdAndFactoryIdForUpdate} 悲观锁读 (与随后 {@link #drawDownWorkshopBatchesForItem}
     * 划出同锁, 消除 compute→drawdown 之间的 TOCTOU)。记录了 workshopBatchId 但批次已不存在 → 视作 0 现存
     * (已划平/删除, 诚实不臆造可退量)。同一 WKS 批次去重只计一次。
     */
    private WorkshopRemaining computeWorkshopRemaining(String factoryId, FactoryMaterialRequisitionItem item) {
        List<Map<String, Object>> batchRows = item.getBatchNumbers();
        if (batchRows == null || batchRows.isEmpty() || materialBatchRepository == null) {
            return new WorkshopRemaining(false, BigDecimal.ZERO);
        }
        boolean hasWks = false;
        BigDecimal remaining = BigDecimal.ZERO;
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> row : batchRows) {
            Object wksId = row.get("workshopBatchId");
            if (wksId == null || wksId.toString().isBlank()) {
                continue;
            }
            if (!seen.add(wksId.toString())) {
                continue; // 去重: 同一 WKS 批次只计一次
            }
            hasWks = true;
            MaterialBatch wks = materialBatchRepository
                    .findByIdAndFactoryIdForUpdate(wksId.toString(), factoryId).orElse(null);
            if (wks == null) {
                continue; // 记录了 WKS 批次但已不存在 → 视作 0 现存 (诚实)
            }
            BigDecimal cur = wks.getCurrentQuantity();
            if (cur != null && cur.signum() > 0) {
                remaining = remaining.add(cur);
            }
        }
        return new WorkshopRemaining(hasWks, remaining);
    }

    /** {@link #computeWorkshopRemaining} 返回值: 是否存在 WKS 物化批次 + 现存合计。 */
    private record WorkshopRemaining(boolean hasWorkshopBatch, BigDecimal remaining) {
    }

    /**
     * 关单反向收尾: 从该行领料时物化的生产仓 (WKS) 批次划出 {@code qtyToDraw} = (退回 + 损耗),
     * 令生产仓批次归零, 避免退料 (已加回原料仓) 后生产仓仍留幽灵库存造成双计。
     *
     * <p>WKS 批次 id 记录在 {@code item.batchNumbers[*].workshopBatchId} (领料迁移时回写)。按记录顺序
     * 逐批划出。诚实处理: 记录了 workshopBatchId 但批次已不存在 → warn 跳过 (不阻断关单退料主流程);
     * 全部划完仍有剩余 (报工从原料仓而非生产仓消耗的不一致配置, 或重复关单) → warn, 不静默造负库存。
     */
    private void drawDownWorkshopBatchesForItem(String factoryId,
                                                FactoryMaterialRequisitionItem item,
                                                BigDecimal qtyToDraw) {
        if (materialBatchRepository == null || qtyToDraw == null
                || qtyToDraw.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        List<Map<String, Object>> batchRows = item.getBatchNumbers();
        if (batchRows == null || batchRows.isEmpty()) {
            return;
        }
        BigDecimal remaining = qtyToDraw;
        for (Map<String, Object> batchRow : batchRows) {
            if (remaining.compareTo(BigDecimal.ZERO) <= 0) {
                break;
            }
            Object wksId = batchRow.get("workshopBatchId");
            if (wksId == null || wksId.toString().isBlank()) {
                continue;
            }
            MaterialBatch wks = materialBatchRepository
                    .findByIdAndFactoryIdForUpdate(wksId.toString(), factoryId)
                    .orElse(null);
            if (wks == null) {
                log.warn("关单退料: 物料需求单行 {} 生产仓批次 {} 不存在, 跳过生产仓划出",
                        item.getId(), wksId);
                continue;
            }
            BigDecimal available = wks.getCurrentQuantity();
            if (available.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            BigDecimal draw = remaining.min(available);
            BigDecimal used = wks.getUsedQuantity() != null ? wks.getUsedQuantity() : BigDecimal.ZERO;
            wks.setUsedQuantity(used.add(draw));
            if (wks.getCurrentQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                // 交接单 11-11 二.1: 数量用尽不盖掉质量结论 (不良品/质检中/过期/报废保持原状态)
                wks.setStatus(MaterialBatchStatus.whenExhausted(wks.getStatus(), MaterialBatchStatus.DEPLETED));
            }
            materialBatchRepository.save(wks);
            remaining = remaining.subtract(draw);
        }
        if (remaining.compareTo(BigDecimal.ZERO) > 0) {
            log.warn("关单退料: 物料需求单行 {} 生产仓批次可划出量不足, 剩余 {} 未从生产仓划出 "
                    + "(报工可能从原料仓而非生产仓消耗, 或重复关单)", item.getId(), remaining.toPlainString());
        }
    }

    private void writeMaterialReturnTrace(String factoryId,
                                          FactoryMaterialRequisition requisition,
                                          FactoryMaterialRequisitionItem item,
                                          MaterialBatch batch,
                                          BigDecimal returnQty,
                                          Long operatorId,
                                          String reasonRef) {
        BigDecimal unitPrice = batch.getUnitPrice() != null ? batch.getUnitPrice() : BigDecimal.ZERO;
        MaterialConsumption trace = new MaterialConsumption();
        trace.setFactoryId(factoryId);
        trace.setProductionPlanId(requisition.getProductionPlanId());
        trace.setBatchId(batch.getId());
        trace.setQuantity(returnQty.negate());
        trace.setUnitPrice(unitPrice);
        trace.setTotalCost(returnQty.negate().multiply(unitPrice));
        trace.setConsumptionTime(LocalDateTime.now());
        trace.setConsumedAt(LocalDateTime.now());
        trace.setRecordedBy(operatorId != null ? operatorId : 0L);
        trace.setMaterialTypeId(item.getMaterialTypeId());
        // ⛔ 保持裸字面量: VoucherConsumptionSourceCoverageContractTest 按 setSourceType("...") 扫写入点做凭证裁定;
        //    值必须等于 SOURCE_MATERIAL_RETURN (取消计划判据靠它排除退料)。
        trace.setSourceType("MATERIAL_RETURN");
        trace.setNotes("production material return: requisition=" + requisition.getId() + ", item=" + item.getId()
                + (reasonRef == null || reasonRef.isBlank() ? "" : ", reason=" + reasonRef));
        materialConsumptionRepository.save(trace);
    }

    private void writeProductionMaterialReturn(String factoryId,
                                               FactoryMaterialRequisition requisition,
                                               FactoryMaterialRequisitionItem item,
                                               String batchId,
                                               BigDecimal returnQty) {
        ProductionMaterialReturn materialReturn = new ProductionMaterialReturn();
        materialReturn.setFactoryId(factoryId);
        materialReturn.setRequisitionId(requisition.getId());
        materialReturn.setRequisitionItemId(item.getId());
        materialReturn.setMaterialTypeId(item.getMaterialTypeId());
        materialReturn.setMaterialBatchId(batchId);
        materialReturn.setReturnQuantity(returnQty);
        materialReturn.setReturnStatus(ProductionMaterialReturn.ReturnStatus.EXECUTED);
        productionMaterialReturnRepository.save(materialReturn);
    }

    private String resolveBatchId(String factoryId, Map<String, Object> batchRow) {
        Object explicitId = firstNonNull(batchRow, "batchId", "materialBatchId", "id");
        if (explicitId != null && !explicitId.toString().isBlank()) {
            return explicitId.toString();
        }
        Object batchNo = firstNonNull(batchRow, "batchNo", "batchNumber");
        if (batchNo != null && !batchNo.toString().isBlank()) {
            return materialBatchRepository.findByFactoryIdAndBatchNumber(factoryId, batchNo.toString())
                    .map(MaterialBatch::getId)
                    .orElseThrow(() -> new BusinessException(400, "退料回库失败: 批次号不存在 " + batchNo)
                            .withCode("PRODUCTION_MATERIAL_RETURN_BATCH_NOT_FOUND")
                            .withHint("请核对领料批次后重新关单")
                            .withSeverity("BLOCKING"));
        }
        throw new BusinessException(400, "退料回库失败: 领料批次缺少 batchId/materialBatchId/batchNo")
                .withCode("PRODUCTION_MATERIAL_RETURN_BATCH_REQUIRED")
                .withHint("请补录领料批次后重新关单")
                .withSeverity("BLOCKING");
    }

    private Object firstNonNull(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Object value = map.get(key);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private BigDecimal batchQuantity(Map<String, Object> batchRow) {
        Object value = firstNonNull(batchRow, "qty", "quantity", "pickedQty", "issuedQty");
        return value == null ? BigDecimal.ZERO : new BigDecimal(value.toString());
    }

    private String materialLabel(FactoryMaterialRequisitionItem item) {
        if (item.getMaterialName() != null && !item.getMaterialName().isBlank()) {
            return item.getMaterialName();
        }
        return item.getMaterialTypeId() != null ? item.getMaterialTypeId() : item.getId();
    }

    /**
     * 生成当天单号。
     *
     * <h3>🔴 2026-08-18 prod 实测: 原来按「条数 + 1」发号, 会重复发号</h3>
     * 实体上有 {@code @Where(clause = "deleted_at IS NULL")}, 它<b>静默作用到那条 JPQL count</b>,
     * 于是「今天发过几个号」被算成「今天还活着几张单」。F006 当天 6 张单里 1 张被软删,
     * count 数到 5 → 发号 {@code MR20260818-0006} → 撞上<b>已经存在的</b> 0006 →
     * 唯一约束冲突 → 用户看到「数据已存在，请勿重复提交」, 而他一次都没重复点。
     * <b>当天剩下的时间里一张领料单都建不出来</b>, 因为每次都发同一个号。
     *
     * <p>⚠️ 本仓形态 A: 那个 count 查的不是我想知道的东西 —— 我想知道「发到第几号」,
     * 它答的是「还剩几张」。软删一张就永久错位一个号。
     *
     * <p>改成读<b>已发出的最大号</b>(native 查询, 绕开 {@code @Where}, 看得到软删除行) + 1。
     * 号一旦发出去就不再复用, 哪怕那张单后来被删。
     */
    private String generateRequisitionNo(String factoryId) {
        String datePart = LocalDateTime.now().format(DATE_FMT);
        String prefix = "MR" + datePart;
        // ⚠️ LIKE 的通配串在 Java 侧拼好再传。写成 CONCAT(:prefix, '%') 时 Postgres 报
        //    `could not determine data type of parameter $2` —— native 查询里参数没有类型上下文,
        //    它推不出来。2026-08-18 实测: 修复上线后建单从 409 变成 500, 更难看。
        int next = nextSequenceAfterMax(repository.findMaxRequisitionNo(factoryId, prefix + "%"));
        return String.format("%s-%04d", prefix, next);
    }

    /**
     * 从「当天最大单号」推下一个序号。
     *
     * <p>⛔ 解析不出来时回落到 1 会<b>再次撞号</b>, 所以解析失败要抛 —— 与其发一个必然冲突的号,
     * 不如明说单号规则被破坏了。返回 1 只在「当天确实还没有单」时发生。
     */
    private int nextSequenceAfterMax(String maxNo) {
        if (maxNo == null || maxNo.isBlank()) {
            return 1;   // 当天第一张
        }
        int dash = maxNo.lastIndexOf('-');
        String tail = dash >= 0 && dash + 1 < maxNo.length() ? maxNo.substring(dash + 1) : null;
        if (tail == null || tail.isBlank() || !tail.chars().allMatch(Character::isDigit)) {
            throw new BusinessException(500, "领料单号规则异常, 无法生成新单号: " + maxNo)
                    .withHint("请联系管理员核对该工厂当天的单号")
                    .withHintTarget("requisition_no");
        }
        return Integer.parseInt(tail) + 1;
    }

    private void assertStatus(FactoryMaterialRequisition mr, Status expected) {
        if (mr.getStatus() != expected) {
            throw new BusinessException(409, "状态不匹配: 需要 " + expected + ", 当前 " + mr.getStatus())
                    .withHint("请刷新领料单列表查看最新状态");
        }
    }
}

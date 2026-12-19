package com.cretas.aims.service.factory.impl;

import com.cretas.aims.repository.ProductionSettlementRepository;
import com.cretas.aims.dto.factory.ByproductCreditDTO;
import com.cretas.aims.dto.factory.CreateStocktakeRequest;
import com.cretas.aims.dto.factory.StocktakeDiffPreviewDTO;
import com.cretas.aims.dto.factory.StocktakeDTO;
import com.cretas.aims.dto.factory.StocktakeItemUpdateDTO;
import com.cretas.aims.dto.factory.StocktakeDefectCountRequest;
import com.cretas.aims.dto.factory.StocktakeRecountRequest;
import com.cretas.aims.dto.factory.StocktakeCancelRequest;
import com.cretas.aims.dto.finance.VoucherEntrySpec;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.MaterialBatchAdjustment;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionSettlement;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.enums.VoucherType;
import com.cretas.aims.entity.enums.DefectCountOutcome;
import com.cretas.aims.entity.factory.FactoryStocktake;
import com.cretas.aims.entity.factory.FactoryStocktakeItem;
import com.cretas.aims.entity.inventory.FinishedGoodsAdjustmentLog;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.MaterialBatchAdjustmentRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.factory.FactoryStocktakeItemRepository;
import com.cretas.aims.repository.factory.FactoryStocktakeRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsAdjustmentLogRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.factory.FactoryStocktakeService;
import com.cretas.aims.service.inventory.ByproductCreditService;
import com.cretas.aims.service.production.DefectCountResolver;
import com.cretas.aims.service.voucher.VoucherService;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.workflow.WorkflowEngineService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * 工厂盘点任务服务实现 (SP7 §5.1).
 *
 * <p>红线 §3.4:
 * <ul>
 *   <li>apply() 必须在 APPROVED 状态下执行，幂等防重</li>
 *   <li>库存变动通过 MaterialBatchAdjustment 留痕</li>
 *   <li>角色检查通过 requestRole 参数（非 SecurityContext，C1 孪生坑）</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FactoryStocktakeServiceImpl implements FactoryStocktakeService {

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.inventory.FinishedGoodsReservationLock finishedGoodsReservationLock;

    @Autowired
    private com.cretas.aims.service.quality.FinishedGoodsRecallGuard finishedGoodsRecallGuard;

    @Autowired(required = false)
    private com.cretas.aims.service.quality.release.QcReleaseService qcReleaseService;

    private final FactoryStocktakeRepository stocktakeRepo;
    private final FactoryStocktakeItemRepository stocktakeItemRepo;
    private final MaterialBatchRepository materialBatchRepo;

    /**
     * 交接单 11-11 二.1: 数量恢复把「已用完 / 已耗尽」翻回能用之前, 问一次这批是不是判过不合格
     * ({@code MaterialQcRejectionGuard#statusWhenRestored})。field-inject 不改既有构造器; 走到恢复分支却没注入时
     * 闸直接报错, ⛔ 不当「没判过」恢复成可用。prod Spring 恒注入。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.quality.QcReleaseRecordRepository qcReleaseRecordRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.foodsafety.ProcessTimeLimitEventRepository processTimeLimitEventRepository;
    private final MaterialBatchAdjustmentRepository adjustmentRepo;
    private final FinishedGoodsBatchRepository finishedGoodsBatchRepo;
    private final FinishedGoodsAdjustmentLogRepository finishedGoodsAdjustmentLogRepo;
    /** 🔴 Fix (previewDiff materialName 空白, 2026-07): 按 batch.materialTypeId 反查物料名, 镜像 StocktakeBulkImportServiceImpl.loadMaterialNames。 */
    private final RawMaterialTypeRepository rawMaterialTypeRepo;
    private final ProductTypeRepository productTypeRepo;
    /**
     * 🔴🔒🔒 生产仓「延迟扣减」盘点盲区修复 (2026-07-04): 快照/漂移比对须从货架实物量扣掉
     * 未小结的报工消耗 (报工写未结 MaterialConsumption 但不扣 usedQuantity, 小结才扣)。
     */
    private final MaterialConsumptionRepository materialConsumptionRepo;
    /** 盘点补录待办要读结单时的三态结论 (2026-08-27)。 */
    private final ProductionSettlementRepository productionSettlementRepository;
    private final ProductionBatchRepository productionBatchRepository;

    @Autowired
    private UnitContractService unitContractService;

    @Autowired(required = false)
    private UserRepository userRepository;

    /** 纪律排查 B2: 工厂级「允许本人审批」。未注入 = 开关关 (四眼照旧)。 */
    @Autowired(required = false)
    private com.cretas.aims.service.workflow.FactorySelfApprovalGate selfApprovalGate;

    /** SP12 §5.2: optional — 测试时不注入 (required=false 打破构造器注入限制) */
    @Autowired(required = false)
    private WorkflowEngineService workflowEngine;

    @Autowired(required = false)
    private com.cretas.aims.service.ProductionReportCorrectionService productionReportCorrectionService;

    @Autowired
    private InventoryLowStockEventPublisher inventoryLowStockEventPublisher;

    /**
     * 原料盘点差异过账 (Decision 3: 长期一致 — 逐项 UI 盘点 + 批量导入 apply 都过账)。
     * optional — voucherService 不注入时不过账 (向后兼容 + 测试不强制); 镜像 workflowEngine。
     */
    @Autowired(required = false)
    private VoucherService voucherService;

    // -------------------------------------------------------
    // 原料盘点差异过账 科目 (China GAAP, seed V20260701_02)。科目已 Steve 确认 (2026-07-02)。
    //   NORMAL/逐项 盘盈:  借 1403 原材料 / 贷 6301 营业外收入
    //   NORMAL/逐项 盘亏:  借 6602 管理费用 / 贷 1403 原材料
    //   OPENING 期初:      借 1403 原材料 / 贷 4001 实收资本 (盘盈方向); 盘亏方向借贷互换
    //      — 期初建账不进 6301 营业外收入, 避免虚增建账当期损益。
    //   Decision 3: 逐项 UI 盘点 (importMode=null) 现在也按 NORMAL 过账 (修复原料盘点不过账的历史缺口);
    //               apply 状态守卫 (!=APPLIED 才跑) 保证每单只过账一次, 无双过账。
    //   Decision 2: 期初/盘盈 绝不混 — 科目不同 (4001 vs 6301) + 摘要不同 + 来源业务类型不同 (可分别筛)。
    // -------------------------------------------------------
    private static final String SUBJECT_INVENTORY_CODE = "1403";
    private static final String SUBJECT_INVENTORY_NAME = "原材料";
    private static final String SUBJECT_FINISHED_GOODS_CODE = "1405";
    private static final String SUBJECT_FINISHED_GOODS_NAME = "库存商品";
    private static final String SUBJECT_SURPLUS_INCOME_CODE = "6301";
    private static final String SUBJECT_SURPLUS_INCOME_NAME = "营业外收入";
    private static final String SUBJECT_SHORTAGE_LOSS_CODE = "6602";
    private static final String SUBJECT_SHORTAGE_LOSS_NAME = "管理费用";
    private static final String SUBJECT_OPENING_EQUITY_CODE = "4001";
    private static final String SUBJECT_OPENING_EQUITY_NAME = "实收资本";
    /** 常规盘盈/盘亏 凭证来源业务类型 (逐项 + 批量 NORMAL 共用; 与 stocktakeId 组成幂等键)。*/
    private static final String VOUCHER_SOURCE_TYPE_NORMAL = "FACTORY_STOCKTAKE";
    /** 期初建账 凭证来源业务类型 (独立, 便于财务分开筛选/核对, Decision 2)。*/
    private static final String VOUCHER_SOURCE_TYPE_OPENING = "FACTORY_STOCKTAKE_OPENING";

    // -------------------------------------------------------
    // 月底约束：>=threshold 日才允许发起盘点
    // prod 默认 29（月底）；test env 可设 1 以跳过限制便于 E2E 验证
    // -------------------------------------------------------
    @Value("${cretas.stocktake.month-end-threshold:29}")
    private int monthEndThreshold;

    @Override
    @Transactional
    public StocktakeDTO initiate(String factoryId, CreateStocktakeRequest req, Long userId) {
        return initiateInternal(factoryId, req, userId, null, null);
    }

    @Override
    @Transactional
    public StocktakeDTO initiate(String factoryId, CreateStocktakeRequest req, Long userId,
            FactoryStocktake.ImportMode importMode) {
        if (importMode == FactoryStocktake.ImportMode.OPENING) {
            throw new BusinessException(400, "OPENING 期初导入必须使用已解析批次范围入口")
                    .withCode("STOCKTAKE_OPENING_BATCH_SCOPE_REQUIRED");
        }
        return initiateInternal(factoryId, req, userId, importMode, null);
    }

    @Override
    @Transactional
    public StocktakeDTO initiateOpeningScoped(String factoryId, CreateStocktakeRequest req, Long userId,
            List<String> materialBatchIds) {
        return initiateInternal(factoryId, req, userId, FactoryStocktake.ImportMode.OPENING,
                materialBatchIds);
    }

    @Override
    @Transactional
    public StocktakeDTO cancel(String stocktakeId, String factoryId, StocktakeCancelRequest request,
            Long actorId) {
        if (request == null || request.getExpectedVersion() == null) {
            throw new BusinessException(400, "expectedVersion 为必填字段")
                    .withCode("STOCKTAKE_VERSION_REQUIRED");
        }
        String reason = request.getReason() == null ? "" : request.getReason().trim();
        if (reason.isBlank()) {
            throw new BusinessException(400, "取消原因不能为空")
                    .withCode("STOCKTAKE_CANCEL_REASON_REQUIRED");
        }
        if (reason.length() > 500) {
            throw new BusinessException(400, "取消原因不能超过500字")
                    .withCode("STOCKTAKE_CANCEL_REASON_TOO_LONG");
        }

        FactoryStocktake stocktake = findAndValidateForUpdate(stocktakeId, factoryId);
        assertExpectedVersion(stocktake, request.getExpectedVersion());
        if (stocktake.getStatus() != FactoryStocktake.Status.INITIATED
                && stocktake.getStatus() != FactoryStocktake.Status.COUNTING) {
            throw new BusinessException(409,
                    "当前盘点任务状态 [" + stocktake.getStatus() + "] 不支持取消，只能取消未提交的盘点")
                    .withCode("STOCKTAKE_CANCEL_STATE_INVALID")
                    .withHint("请刷新盘点详情确认当前状态；此入口只能取消未提交的盘点，请勿重复取消或修改已生效记录。");
        }
        if (stocktake.getWorkflowInstanceId() != null
                || stocktake.getSubmittedBy() != null
                || stocktake.getSubmittedAt() != null
                || stocktake.getApprovedBy() != null
                || stocktake.getApprovedAt() != null
                || stocktake.getAppliedBy() != null
                || stocktake.getAppliedAt() != null) {
            throw new BusinessException(409, "该盘点已有提交或审批证据，不能取消")
                    .withCode("STOCKTAKE_CANCEL_SUBMITTED")
                    .withHint("请在盘点详情核对提交和审批记录，并联系审批负责人按原流程处理。");
        }
        if (actorId == null || !Objects.equals(stocktake.getInitiatedBy(), actorId)) {
            throw new BusinessException(403, "只有盘点发起人可以取消该盘点")
                    .withCode("STOCKTAKE_CANCEL_MAKER_ONLY");
        }
        if (userRepository == null || userRepository.findByIdAndFactoryId(actorId, factoryId)
                .filter(user -> Boolean.TRUE.equals(user.getIsActive()))
                .isEmpty()) {
            throw new BusinessException(403, "取消人不是当前工厂的激活用户")
                    .withCode("STOCKTAKE_CANCEL_ACTOR_INVALID");
        }

        stocktake.setStatus(FactoryStocktake.Status.CANCELLED);
        stocktake.setCancelledBy(actorId);
        stocktake.setCancelledAt(LocalDateTime.now());
        stocktake.setCancelReason(reason);
        // Flush before mapping so the optimistic-lock version returned to the caller is
        // the persisted version (before + 1), matching the next conditional request.
        FactoryStocktake saved = stocktakeRepo.saveAndFlush(stocktake);
        log.info("盘点任务已取消 stocktakeId={} factoryId={} actorId={}", stocktakeId, factoryId, actorId);
        return toDetailedDTO(saved, factoryId);
    }

    private StocktakeDTO initiateInternal(String factoryId, CreateStocktakeRequest req, Long userId,
            FactoryStocktake.ImportMode importMode, List<String> scopedMaterialBatchIds) {
        // 月底约束 — OPENING 期初建账 除外 (客户任意日建账, Decision 4)。
        // 全局 threshold 不降 (NORMAL/逐项盘点仍受月底约束), 只对 OPENING / 临时盘点跳过。
        // 🔒 fool-proof Rule 5 (2026-07): 月底约束此前无任何例外出口 (疑似失窃/货损等
        // 需要立即清点的场景被死死挡到月底) — 加 adHoc 逃生舱, 不新增枚举值/不动 DB CHECK
        // (project memory: 加枚举新值易漏迁移放宽 CHECK, 这里用轻量 boolean 规避)。
        boolean opening = importMode == FactoryStocktake.ImportMode.OPENING;
        boolean adHoc = req.isAdHoc();
        LocalDateTime inventoryCutoffAt = LocalDateTime.now();
        LocalDate today = inventoryCutoffAt.toLocalDate();
        String periodMonth = YearMonth.from(inventoryCutoffAt).toString();
        if (!opening && !adHoc && today.getDayOfMonth() < monthEndThreshold) {
            LocalDate nextAllowedDate = today.withDayOfMonth(monthEndThreshold);
            throw new BusinessException(409,
                    "盘点任务只能在月底（" + monthEndThreshold + "日后）发起，当前是 " + today +
                    "，下次可发起日期: " + nextAllowedDate)
                    .withHint("等到 " + monthEndThreshold + " 日再发起");
        }
        if (adHoc) {
            log.info("SP7: 临时/专项盘点发起 (跳过月底约束) factoryId={} warehouseId={} today={} reason={}",
                    factoryId, req.getWarehouseId(), today, req.getAdHocReason());
        }

        // 防重复发起（同仓库同月份已有未完成盘点）
        FactoryStocktake.InventoryScope inventoryScope = req.getInventoryScope() == null
                ? FactoryStocktake.InventoryScope.RAW_MATERIAL : req.getInventoryScope();
        if (opening && inventoryScope != FactoryStocktake.InventoryScope.RAW_MATERIAL) {
            throw new BusinessException(400, "期初建账当前仅支持原料库存")
                    .withCode("STOCKTAKE_OPENING_SCOPE_INVALID");
        }
        List<FactoryStocktake> activeStocktakes = inventoryScope == FactoryStocktake.InventoryScope.RAW_MATERIAL
                ? stocktakeRepo.findActiveStocktakesForWarehouseAndMonth(
                        factoryId, req.getWarehouseId(), periodMonth)
                : stocktakeRepo.findActiveStocktakesForWarehouseAndMonth(
                        factoryId, req.getWarehouseId(), periodMonth, inventoryScope);
        if (!activeStocktakes.isEmpty()) {
            FactoryStocktake blocking = activeStocktakes.get(0);
            throw new BusinessException(409,
                    "盘点单 " + blocking.getStocktakeNo() + " 当前状态为「" +
                            blocking.getStatus().getDisplayLabel() + "」。" +
                            duplicateStocktakeNextAction(blocking.getStatus()))
                    .withCode("DUPLICATE_STOCKTAKE");
        }

        FactoryStocktake stocktake = new FactoryStocktake();
        stocktake.setFactoryId(factoryId);
        stocktake.setStocktakeNo(generateStocktakeNo(factoryId));
        stocktake.setWarehouseId(req.getWarehouseId());
        stocktake.setInventoryScope(inventoryScope);
        stocktake.setPeriodMonth(periodMonth);
        stocktake.setInventoryCutoffAt(inventoryCutoffAt);
        stocktake.setReconciliationEndAt(inventoryCutoffAt);
        String reconciliationPreset = normalizeReconciliationPreset(req.getReconciliationPreset());
        stocktake.setReconciliationPreset(reconciliationPreset);
        stocktake.setReconciliationStartAt(resolveReconciliationStart(
                factoryId, req.getWarehouseId(), inventoryCutoffAt, reconciliationPreset,
                req.getReconciliationStartAt()));
        stocktake.setStatus(FactoryStocktake.Status.INITIATED);
        stocktake.setInitiatedBy(userId);
        stocktake.setInitiatedAt(inventoryCutoffAt);
        stocktake.setNotes(req.getNotes());
        stocktake.setImportMode(importMode); // null = 逐项 UI 盘点; NORMAL/OPENING = 批量导入

        if (inventoryScope == FactoryStocktake.InventoryScope.FINISHED_GOODS) {
            List<FactoryStocktakeItem> finishedItems = finishedGoodsBatchRepo
                    .findByFactoryIdAndWarehouseId(factoryId, req.getWarehouseId()).stream()
                    .filter(batch -> !FinishedGoodsBatch.Status.REVERSED.equals(batch.getStatus()))
                    .filter(batch -> finishedGoodsPhysicalQty(batch).compareTo(BigDecimal.ZERO) > 0)
                    .map(batch -> {
                        FactoryStocktakeItem item = new FactoryStocktakeItem();
                        item.setStocktake(stocktake);
                        item.setFinishedGoodsBatchId(batch.getId());
                        item.setProductTypeId(batch.getProductTypeId());
                        item.setQuantityUnit(batch.getUnit());
                        item.setSystemQty(finishedGoodsPhysicalQty(batch).setScale(4, RoundingMode.HALF_UP));
                        return item;
                    }).collect(Collectors.toList());
            if (finishedItems.isEmpty()) {
                throw new BusinessException(409, "所选仓库没有可盘点的成品批次，请选择有成品库存的仓库")
                        .withCode("FINISHED_GOODS_STOCKTAKE_EMPTY");
            }
            stocktake.setItems(finishedItems);
            FactoryStocktake saved = stocktakeRepo.save(stocktake);
            log.info("SP7: 成品盘点任务已创建 factoryId={} stocktakeNo={} warehouseId={} itemCount={}",
                    factoryId, saved.getStocktakeNo(), req.getWarehouseId(), finishedItems.size());
            return toDetailedDTO(saved, factoryId);
        }

        // 快照该仓库所有 MaterialBatch 的当前库存
        List<MaterialBatch> batches = materialBatchRepo.findByFactoryIdAndWarehouseId(
                factoryId, req.getWarehouseId());
        if (opening) {
            batches = resolveOpeningBatchScope(factoryId, req.getWarehouseId(), scopedMaterialBatchIds, batches);
        }
        rejectOutsourceBatches(batches);
        // 🔴 Fix (🔒🔒 生产仓延迟扣减盲区, 2026-07-04): 逐批预取未小结报工消耗量 (见 loadUnsettledByBatch)。
        Map<String, BigDecimal> unsettledByBatch = loadUnsettledByBatch(factoryId,
                batches.stream().map(MaterialBatch::getId).collect(Collectors.toList()));
        List<FactoryStocktakeItem> items = new ArrayList<>();
        for (MaterialBatch batch : batches) {
            FactoryStocktakeItem item = new FactoryStocktakeItem();
            item.setStocktake(stocktake);
            item.setMaterialBatchId(batch.getId());
            // This legacy snapshot column stores the inventory identity used by the
            // batch. Raw batches use materialTypeId; WIP/product batches use
            // productTypeId. The public DTO splits the two identities again.
            item.setRawMaterialTypeId(inventoryTypeId(batch));
            item.setQuantityUnit(batch.getQuantityUnit());
            // 🔴 Fix (🔒🔒 phantom-variance): 快照「货架实物量」= receiptQuantity − usedQuantity − 未小结报工消耗,
            // 既不是 gross receiptQuantity, 也不是可用量 getCurrentQuantity()(= receipt − used − reserved)。
            // 仓管盘点数的是货架上肉眼可见的实物: 已领用(used)的货已物理离开货架 → 扣减;
            // 预留(reserved)是逻辑占用(下游订单/生产计划挂占), 货物物理上仍在货架上 → 不扣减。
            //   • 用 gross receiptQuantity → 已领用量被误计为盘亏(旧幻影短缺 bug, #1201 已修)。
            //   • 用 getCurrentQuantity()(含 −reserved) → 预留量被误计为盘盈(#1201 overshoot)。
            // 🔴 生产仓延迟扣减盲区 (2026-07-04, 本次修): 报工写「未小结」MaterialConsumption 但不扣 usedQuantity
            //   (小结才扣)。故生产仓 WKS 批次 getPhysicalQuantity()(=receipt−used) 仍含「已投产但账面未扣」的量,
            //   高于仓管真正数到的货架实物。若不减未小结消耗: 仓管诚实数少 → 假盘亏 6 → 假 借6602/贷1403 凭证,
            //   随后小结对已被盘点划空 (receipt 下移) 的批次 usedQuantity+=6 扣成负 → 409 永久卡死 + 关单亦 409。
            //   减去未小结消耗后账面=真实货架实物 → 零差异 → 无假凭证 + 无 receipt 平移 → 小结正常扣减不 409。
            //   领料即时扣减 / #1201/#1213 原料仓场景无未结消耗 → 减 0, 口径不变。与 receipt−used 组合只减一次,
            //   无 double-subtract (getPhysicalQuantity 本身不含未结消耗, 小结扣 used 时同事务清 interimSettledAt)。
            // getPhysicalQuantity() 为 @Transient 计算属性, receiptQuantity=null 时返回 ZERO (恒非 null)。
            BigDecimal physical = batch.getPhysicalQuantity() != null
                    ? batch.getPhysicalQuantity() : BigDecimal.ZERO;
            BigDecimal shelf = physicalShelf(physical, unsettledByBatch.get(batch.getId()));
            item.setSystemQty(shelf.setScale(6, RoundingMode.HALF_UP));
            items.add(item);
        }
        stocktake.setItems(items);

        FactoryStocktake saved = stocktakeRepo.save(stocktake);
        log.info("SP7: 盘点任务已创建 factoryId={} stocktakeNo={} warehouseId={}",
                factoryId, saved.getStocktakeNo(), req.getWarehouseId());
        return toDetailedDTO(saved, factoryId);
    }

    @Override
    public List<Map<String, Object>> listPendingDefectCounts(String factoryId) {
        return productionSettlementRepository.findPendingDefectCounts(factoryId).stream()
                .map(st -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("settlementId", st.getId());
                    row.put("productionPlanId", st.getProductionPlanId());
                    row.put("planNumber", st.getPlanNumber());
                    row.put("settledAt", st.getSettledAt());
                    row.put("actualFinishedQuantity", st.getActualFinishedQuantity());
                    row.put("quantityUnit", st.getQuantityUnit());
                    // ⛔ 两种「没回答」必须分得开: 存量从没被问过 vs 人主动答了没清点。
                    //    合并会让「流程当时没有这一问」和「有人选择不清点」变得不可分,
                    //    而后者是可以追责的, 前者不是。
                    row.put("reason", st.getDefectCountOutcome() == null
                            ? "NEVER_ASKED" : "NOT_COUNTED");
                    return row;
                })
                .toList();
    }

    @Override
    @Transactional
    public Map<String, Object> completePendingDefectCount(String factoryId, String productionPlanId,
            StocktakeDefectCountRequest request, Long userId) {
        boolean listed = productionSettlementRepository.findPendingDefectCounts(factoryId).stream()
                .anyMatch(s -> productionPlanId.equals(s.getProductionPlanId()));
        if (!listed) {
            throw new BusinessException(409, "该生产计划已完成补录，或不属于当前工厂的待办")
                    .withCode("STOCKTAKE_DEFECT_COUNT_NOT_PENDING");
        }

        // 先锁结单，再重读状态，避免两个盘点窗口同时完成同一条待办。
        var settlement = productionSettlementRepository
                .findByFactoryIdAndProductionPlanIdForUpdate(factoryId, productionPlanId)
                .orElseThrow(() -> new BusinessException(404, "找不到该工厂的生产结单待办")
                        .withCode("STOCKTAKE_DEFECT_COUNT_NOT_FOUND"));
        if (settlement.getDefectCountOutcome() != null
                && settlement.getDefectCountOutcome() != DefectCountOutcome.NOT_COUNTED) {
            throw new BusinessException(409, "这条待办已完成，不能重复补录")
                    .withCode("STOCKTAKE_DEFECT_COUNT_ALREADY_COMPLETED");
        }

        DefectCountResolver.Resolved resolved = DefectCountResolver.resolve(
                request.getOutcome(), request.getDefectQuantity());
        settlement.setDefectCountOutcome(resolved.outcome());
        settlement.setDefectQuantity(resolved.quantity());

        List<com.cretas.aims.entity.ProductionBatch> queriedBatches =
                productionBatchRepository.findByFactoryIdAndProductionPlanId(factoryId, productionPlanId);
        List<com.cretas.aims.entity.ProductionBatch> batches = queriedBatches == null ? List.of() : queriedBatches.stream()
                .filter(Objects::nonNull)
                .filter(batch -> Objects.equals(factoryId, batch.getFactoryId()))
                .filter(batch -> !"CLERK_WIP".equals(batch.getBatchType()))
                .toList();
        DefectCountResolver.BackfillDecision backfill = DefectCountResolver.decideBatchBackfill(
                resolved, batches.size());
        boolean backfilledBatch = false;
        if (backfill.write() && hasProvableLegacyGoodOutput(factoryId, settlement, batches.get(0))) {
            com.cretas.aims.entity.ProductionBatch batch = batches.get(0);
            batch.setDefectQuantity(backfill.quantity());
            batch.setActualQuantity(batch.getGoodQuantity().add(backfill.quantity()));
            batch.calculateMetrics();
            productionBatchRepository.save(batch);
            backfilledBatch = true;
        }
        productionSettlementRepository.save(settlement);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("productionPlanId", productionPlanId);
        result.put("outcome", resolved.outcome());
        result.put("defectQuantity", resolved.quantity());
        result.put("formalBatchCount", batches.size());
        result.put("backfilled", backfilledBatch);
        result.put("backfillSkipReason", backfilledBatch ? null
                : (backfill.write() ? "LEGACY_GOOD_OUTPUT_NOT_PROVABLE" : backfill.skipReason()));
        result.put("completedBy", userId);
        String message;
        if (backfilledBatch && resolved.outcome() == DefectCountOutcome.NONE_CONFIRMED) {
            message = "已清点确认零，不良品待办已完成，关联批次已同步为 0";
        } else if (backfilledBatch) {
            message = "不良品数量已补录，关联批次已同步";
        } else if (batches.size() > 1) {
            message = "不良品结论已记录；该计划有多个正式批次，系统未猜测回填到任何批次";
        } else {
            message = "不良品结论已记录；没有唯一正式批次可回填";
        }
        result.put("message", message);
        return result;
    }

    /**
     * A stocktake correction may repair a legacy batch only when the pre-existing
     * good output is already independently readable.  A defect count alone cannot
     * manufacture that good quantity or its unit.
     */
    private boolean hasProvableLegacyGoodOutput(String factoryId, ProductionSettlement settlement,
                                                com.cretas.aims.entity.ProductionBatch batch) {
        if (settlement == null || batch == null
                || settlement.getActualFinishedQuantity() == null
                || batch.getActualQuantity() == null
                || batch.getGoodQuantity() == null
                || batch.getUnit() == null || settlement.getQuantityUnit() == null) {
            return false;
        }
        String batchUnit = batch.getUnit().trim();
        String settlementUnit = settlement.getQuantityUnit().trim();
        if (batchUnit.isEmpty() || settlementUnit.isEmpty() || !sameUnit(factoryId, batchUnit, settlementUnit)) {
            return false;
        }
        return batch.getActualQuantity().compareTo(settlement.getActualFinishedQuantity()) == 0
                && batch.getGoodQuantity().compareTo(batch.getActualQuantity()) == 0;
    }

    private boolean sameUnit(String factoryId, String left, String right) {
        if (left == null || right == null) return false;
        if (unitContractService == null) {
            throw new IllegalStateException("UnitContractService is required for unit identity checks");
        }
        String canonicalLeft = unitContractService.storageUnit(factoryId, left);
        String canonicalRight = unitContractService.storageUnit(factoryId, right);
        return canonicalLeft != null && !canonicalLeft.isBlank()
                && Objects.equals(canonicalLeft, canonicalRight);
    }

    
    public Map<String, Object> getInitiateConstraint() {
        LocalDate today = LocalDate.now();
        boolean canInitiateToday = today.getDayOfMonth() >= monthEndThreshold;
        // 与 initiate() 同一算法: 当月 threshold 日 (若本月无该日, withDayOfMonth 会抛异常
        // 但 threshold 恒 <=29, 每月都有29日, 不会踩月末天数不足)。
        LocalDate nextAllowedDate = canInitiateToday ? today : today.withDayOfMonth(monthEndThreshold);
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("monthEndThreshold", monthEndThreshold);
        result.put("canInitiateToday", canInitiateToday);
        result.put("today", today);
        LocalDateTime serverNow = LocalDateTime.now();
        result.put("serverNow", serverNow);
        result.put("periodMonth", YearMonth.from(serverNow).toString());
        result.put("nextAllowedDate", nextAllowedDate);
        return result;
    }

    @Override
    @Transactional
    public void updateItems(String stocktakeId, String factoryId, List<StocktakeItemUpdateDTO> updates, Long userId) {
        FactoryStocktake stocktake = findAndValidateForUpdate(stocktakeId, factoryId);
        if (stocktake.getStatus() != FactoryStocktake.Status.INITIATED
                && stocktake.getStatus() != FactoryStocktake.Status.COUNTING
                && stocktake.getStatus() != FactoryStocktake.Status.REJECTED) {
            throw new BusinessException(409,
                    "当前盘点任务状态 [" + stocktake.getStatus() + "] 已锁定盘点证据，不能修改实盘数量")
                    .withCode("STOCKTAKE_COUNT_EVIDENCE_LOCKED")
                    .withHint("待审批、已审批或已应用的盘点必须保留审批时证据；如需更正，请先由审批人驳回");
        }
        // 状态流转到 COUNTING
        if (stocktake.getStatus() == FactoryStocktake.Status.INITIATED
                || stocktake.getStatus() == FactoryStocktake.Status.REJECTED) {
            stocktake.setStatus(FactoryStocktake.Status.COUNTING);
            if (stocktake.getCountingStartedAt() == null) {
                stocktake.setCountingStartedAt(LocalDateTime.now());
            }
            stocktake.setCountedBy(userId);
            // A rejected task starts a new evidence cycle. Old approval metadata must
            // never make the revised count look as if it had already been reviewed.
            stocktake.setSubmittedBy(null);
            stocktake.setSubmittedAt(null);
            stocktake.setApprovedBy(null);
            stocktake.setApprovedAt(null);
            stocktake.setRejectReason(null);
            stocktake.setSelfConfirmedZeroDifference(false);
        }

        for (StocktakeItemUpdateDTO update : updates) {
            FactoryStocktakeItem item = stocktake.getItems().stream()
                    .filter(i -> i.getId().equals(update.getItemId()))
                    .findFirst()
                    .orElseThrow(() -> new BusinessException(404,
                            "盘点明细行不存在: " + update.getItemId()));

            boolean finishedGoods = item.getFinishedGoodsBatchId() != null;
            validateInventoryScale(update.getActualQty(), "实盘数量", finishedGoods ? 2 : 6);
            item.setActualQty(update.getActualQty().setScale(finishedGoods ? 4 : 6, RoundingMode.HALF_UP));
            if (update.getPhotoUrls() != null) {
                item.setPhotoUrls(update.getPhotoUrls());
            }
            if (update.getNotes() != null) {
                item.setNotes(update.getNotes());
            }
            // 计算差异
            if (item.getSystemQty() != null && item.getActualQty() != null) {
                BigDecimal diff = item.getActualQty().subtract(item.getSystemQty());
                item.setDifferenceQty(diff);
                int cmp = diff.compareTo(BigDecimal.ZERO);
                if (cmp > 0) {
                    item.setDifferenceType(FactoryStocktakeItem.DifferenceType.SURPLUS);
                } else if (cmp < 0) {
                    item.setDifferenceType(FactoryStocktakeItem.DifferenceType.SHORTAGE);
                } else {
                    item.setDifferenceType(FactoryStocktakeItem.DifferenceType.MATCH);
                }
            }
        }
        stocktakeRepo.save(stocktake);
    }

    private static void validateInventoryScale(BigDecimal value, String fieldName, int scale) {
        if (value == null) {
            return;
        }
        if (value.stripTrailingZeros().scale() > scale) {
            throw new BusinessException(400,
                    fieldName + "最多保留" + scale + "位小数，请按库存数量精度重新填写: " + value.toPlainString())
                    .withCode("STOCKTAKE_QTY_SCALE_EXCEEDED")
                    .withHint("请在预览或提交前按库存数量精度修改，避免数量被舍入");
        }
    }

    private String normalizeReconciliationPreset(String preset) {
        String normalized = preset == null || preset.isBlank()
                ? "LAST_APPLIED" : preset.trim().toUpperCase();
        if (!java.util.Set.of("LAST_APPLIED", "LAST_7_DAYS", "MONTH", "QUARTER", "YEAR", "CUSTOM")
                .contains(normalized)) {
            throw new BusinessException(400, "不支持的对账回溯范围: " + preset)
                    .withCode("STOCKTAKE_RECONCILIATION_PRESET_INVALID");
        }
        return normalized;
    }

    private LocalDateTime resolveReconciliationStart(String factoryId, String warehouseId,
            LocalDateTime cutoff, String preset, LocalDateTime customStart) {
        LocalDateTime start = switch (preset) {
            case "LAST_7_DAYS" -> cutoff.minusDays(7);
            case "MONTH" -> cutoff.withDayOfMonth(1).toLocalDate().atStartOfDay();
            case "QUARTER" -> {
                int firstMonth = ((cutoff.getMonthValue() - 1) / 3) * 3 + 1;
                yield cutoff.withMonth(firstMonth).withDayOfMonth(1).toLocalDate().atStartOfDay();
            }
            case "YEAR" -> cutoff.with(TemporalAdjusters.firstDayOfYear()).toLocalDate().atStartOfDay();
            case "CUSTOM" -> {
                if (customStart == null) {
                    throw new BusinessException(400, "自定义对账范围必须提供开始时间")
                            .withCode("STOCKTAKE_RECONCILIATION_START_REQUIRED");
                }
                yield customStart;
            }
            default -> stocktakeRepo
                    .findFirstByFactoryIdAndWarehouseIdAndStatusOrderByAppliedAtDesc(
                            factoryId, warehouseId, FactoryStocktake.Status.APPLIED)
                    .map(previous -> previous.getInventoryCutoffAt() != null
                            ? previous.getInventoryCutoffAt() : previous.getAppliedAt())
                    .orElse(cutoff.withDayOfMonth(1).toLocalDate().atStartOfDay());
        };
        if (start == null) {
            start = cutoff.withDayOfMonth(1).toLocalDate().atStartOfDay();
        }
        if (start.isAfter(cutoff)) {
            throw new BusinessException(400, "对账回溯开始时间不能晚于盘点基准时间")
                    .withCode("STOCKTAKE_RECONCILIATION_RANGE_INVALID");
        }
        return start;
    }

    @Override
    @Transactional
    public void submit(String stocktakeId, String factoryId, Long userId) {
        submitForApproval(stocktakeId, factoryId, userId);
    }

    @Override
    @Transactional
    public void approve(String stocktakeId, String factoryId, Long approverId, String requestRole) {
        approve(stocktakeId, factoryId, approverId, requestRole, null);
    }

    @Override
    @Transactional
    public void approve(String stocktakeId, String factoryId, Long approverId, String requestRole,
            Long expectedVersion) {
        approve(stocktakeId, factoryId, approverId, requestRole, expectedVersion, null);
    }

    @Override
    @Transactional
    public void approve(String stocktakeId, String factoryId, Long approverId, String requestRole,
            Long expectedVersion, String selfApprovalReason) {
        // 角色检查（C1 孪生坑：不用 SecurityContext）
        assertApprovalAuthority(factoryId, approverId, requestRole);
        FactoryStocktake stocktake = findAndValidateForUpdate(stocktakeId, factoryId);
        assertExpectedVersion(stocktake, expectedVersion);
        assertStatus(stocktake, FactoryStocktake.Status.PENDING_APPROVAL, "审批");
        boolean hasDifference = normalizeAndValidateEvidence(stocktake);
        boolean sameMaker = Objects.equals(stocktake.getInitiatedBy(), approverId)
                || Objects.equals(stocktake.getCountedBy(), approverId)
                || Objects.equals(stocktake.getSubmittedBy(), approverId);
        // 纪律排查 B2 (Owner 2026-11-10): 工厂开了「允许本人审批」时可自批, 必须写原因并留痕。
        com.cretas.aims.service.workflow.FactorySelfApprovalGate.Decision selfDecision =
                com.cretas.aims.service.workflow.FactorySelfApprovalGate.decide(
                        selfApprovalGate, factoryId, hasDifference && sameMaker, selfApprovalReason);
        if (selfDecision.forbidden()) {
            throw new BusinessException(409, "存在盘盈/盘亏时，发起人、盘点录入人或提交人不能审批自己的盘点")
                    .withCode("STOCKTAKE_SELF_APPROVAL_FORBIDDEN")
                    .withHint("请由另一名财务经理或工厂管理员复核审批; "
                            + com.cretas.aims.service.workflow.FactorySelfApprovalGate.SWITCH_HINT);
        }
        markSelfApproval(stocktake, selfDecision);
        stocktake.setStatus(FactoryStocktake.Status.APPROVED);
        stocktake.setApprovedBy(approverId);
        stocktake.setApprovedAt(LocalDateTime.now());
        stocktake.setSelfConfirmedZeroDifference(!hasDifference && sameMaker);
        stocktakeRepo.save(stocktake);
        log.info("SP7: 盘点任务已审批 stocktakeId={} approverId={}", stocktakeId, approverId);
    }

    @Override
    @Transactional
    public void reject(String stocktakeId, String factoryId, String reason, Long userId, String requestRole) {
        assertApprovalAuthority(factoryId, userId, requestRole);
        FactoryStocktake stocktake = findAndValidateForUpdate(stocktakeId, factoryId);
        assertStatus(stocktake, FactoryStocktake.Status.PENDING_APPROVAL, "驳回");
        stocktake.setStatus(FactoryStocktake.Status.REJECTED);
        stocktake.setRejectReason(reason);
        stocktake.setApprovedBy(userId);
        stocktake.setApprovedAt(LocalDateTime.now());
        stocktakeRepo.save(stocktake);
        log.info("SP7: 盘点任务已驳回 stocktakeId={} reason={}", stocktakeId, reason);
    }

    /**
     * 盘点审批角色守卫 (W2 验证战役修复, 2026-06-10)。
     *
     * <p>原实现比对大写常量 "FINANCE"/"FACTORY_SUPER_ADMIN"/"PLATFORM_SUPER_ADMIN"，
     * 而 JWT/request attribute "role" 携带的是小写角色码 (factory_super_admin 等,
     * 见 FactoryUserRole 枚举)，且 "FINANCE"/"PLATFORM_SUPER_ADMIN" 根本不是合法角色码
     * → 三个条件永远不匹配，盘点审批/驳回对所有人 403 (审批环节整体死路, test env
     * 盘点链 E2E 解锁后首跑即暴露)。修: 按真实角色码集合判断, 大小写不敏感兜底。
     */
    private static final java.util.Set<String> STOCKTAKE_APPROVAL_ROLES = java.util.Set.of(
            "finance_manager", "factory_super_admin", "platform_admin");

    private static final java.util.Set<String> STOCKTAKE_RECOUNT_ROLES = java.util.Set.of(
            "warehouse_manager", "warehouse_worker", "factory_super_admin", "platform_admin");

    /** 纪律排查 B2: 盘点差异审批权限码 (默认 = STOCKTAKE_APPROVAL_ROLES, 各厂可改)。 */
    @Autowired(required = false)
    private com.cretas.aims.service.workflow.ApprovalAuthority approvalAuthority;

    private void assertApprovalAuthority(String factoryId, Long approverId, String requestRole) {
        if (approvalAuthority == null) {
            // 手工构造的单测没有注入权限服务: 按默认名单 (= 权限码的默认授权)
            assertApprovalRole(requestRole);
            return;
        }
        if (!approvalAuthority.canApprove(factoryId, approverId,
                com.cretas.aims.service.impl.PermissionServiceImpl.APPROVAL_STOCKTAKE)) {
            throw new BusinessException(403, "当前账号没有盘点差异审批权限")
                    .withHint("默认由财务经理或工厂管理员审批; 工厂管理员可在权限配置里把「盘点差异审批」授给其他岗位");
        }
    }

    private void assertApprovalRole(String requestRole) {
        String normalized = requestRole == null ? "" : requestRole.toLowerCase();
        if (!STOCKTAKE_APPROVAL_ROLES.contains(normalized)) {
            throw new BusinessException(403,
                    "盘点审批需要财务经理或工厂管理员角色，当前角色：" + requestRole)
                    .withHint("请联系财务经理 (finance_manager) 或工厂超管审批");
        }
    }

    private void assertRecountRole(String requestRole) {
        String normalized = requestRole == null ? "" : requestRole.toLowerCase();
        if (!STOCKTAKE_RECOUNT_ROLES.contains(normalized)) {
            throw new BusinessException(403,
                    "漂移后重盘需要仓库写权限，当前角色：" + requestRole)
                    .withCode("STOCKTAKE_RECOUNT_ROLE_FORBIDDEN")
                    .withHint("请联系仓储主管或工厂管理员处理");
        }
    }

    /**
     * 生效：写差异到 MaterialBatch + 生成 MaterialBatchAdjustment。
     * 红线 §3.4: 必须经 APPROVED 状态；幂等防重；原子事务。
     * ⚠️ 蓝图 §3.4: 通过 MaterialBatchAdjustment 留痕，不直接裸调 materialBatchRepo.save()。
     */
    @Override
    @Transactional
    public void apply(String stocktakeId, String factoryId, Long userId) {
        apply(stocktakeId, factoryId, userId, null);
    }

    @Override
    @Transactional
    public void apply(String stocktakeId, String factoryId, Long userId, Long expectedVersion) {
        if (finishedGoodsReservationLock != null) {
            finishedGoodsReservationLock.beforeMultiBatchWrite(factoryId);
        }
        FactoryStocktake stocktake = findAndValidateForUpdate(stocktakeId, factoryId);
        assertExpectedVersion(stocktake, expectedVersion);

        // 幂等防重
        if (stocktake.getStatus() == FactoryStocktake.Status.APPLIED) {
            throw new BusinessException(409,
                    "盘点任务已于 " + stocktake.getAppliedAt() + " 生效，请勿重复操作")
                    .withCode("ALREADY_APPLIED")
                    .withHint("查看已生效记录");
        }
        assertStatus(stocktake, FactoryStocktake.Status.APPROVED, "生效");
        normalizeAndValidateEvidence(stocktake);

        if (stocktake.getInventoryScope() == FactoryStocktake.InventoryScope.FINISHED_GOODS) {
            applyFinishedGoods(stocktake, factoryId, userId);
            return;
        }

        // Validate every immutable snapshot identity before any inventory mutation. This is
        // deliberately broader than the non-zero difference set: a zero-difference apply is
        // still a final audited lock operation and must not silently accept a cross-tenant row.
        for (FactoryStocktakeItem item : stocktake.getItems()) {
            MaterialBatch identityBatch = materialBatchRepo.findByIdAndFactoryId(
                            item.getMaterialBatchId(), factoryId)
                    .orElseThrow(() -> new BusinessException(409,
                            "盘点批次不存在或不属于当前工厂: " + item.getMaterialBatchId())
                            .withCode("STOCKTAKE_BATCH_IDENTITY_MISMATCH"));
            if (!Objects.equals(stocktake.getWarehouseId(), identityBatch.getWarehouseId())
                    || !Objects.equals(item.getRawMaterialTypeId(), inventoryTypeId(identityBatch))) {
                throw new BusinessException(409,
                        "盘点批次的仓库或物料身份已不一致: " + identityBatch.getBatchNumber())
                        .withCode("STOCKTAKE_BATCH_IDENTITY_MISMATCH");
            }
        }

        // ---------------------------------------------------------------
        // Bug2 修复: 漂移守卫 — differenceQty 是"实盘数量 − 快照 systemQty"的冻结值
        // (计数 updateItems() 时算出)。如果批次在"计数"与"生效 apply"之间被并发
        // 消耗/入库改变了 (quantityBefore 漂移), 直接把这个冻结差异套到当前实时
        // quantityBefore 上既不是实盘结果也不是干净对账 (曾在客户租户产生莫名的
        // 0.5 困惑差异)。诚实失败 (禁止降级): 生效前统一预检全部待过账行, 任一批次
        // 漂移就整体拦截并给出可操作提示, 不静默套用过期差异。全部一致才进入第二遍
        // 真正 mutate (与 ReportReversalServiceImpl 的"先验证全部, 再统一执行"两阶段
        // 模式一致), 避免部分生效。
        // ---------------------------------------------------------------
        java.util.Map<String, MaterialBatch> batchCache = new java.util.LinkedHashMap<>();
        // 🔴 Fix (🔒🔒 生产仓延迟扣减盲区, 2026-07-04): 漂移比对的 live 口径也须减去「当前」未小结报工消耗,
        // 与快照口径 (货架实物 = physical − 未结消耗) 保持一致 — 否则生产仓 WKS 有真实变异时会被误判漂移拦截。
        // physical−unsettled 在小结前后是不变量 (小结把量从「未结消耗桶」移到 usedQuantity, 两侧同减 physical),
        // 故窗口内发生小结不会误报漂移; 而若窗口内又有新报工 (unsettled 增大) 则 live≠snapshot → 正当漂移拦截。
        List<String> driftCandidateBatchIds = stocktake.getItems().stream()
                .filter(it -> it.getDifferenceQty() != null
                        && it.getDifferenceQty().compareTo(BigDecimal.ZERO) != 0)
                .map(FactoryStocktakeItem::getMaterialBatchId)
                .collect(Collectors.toList());
        Map<String, BigDecimal> unsettledByBatch = loadUnsettledByBatch(factoryId, driftCandidateBatchIds);
        List<String> driftedBatches = new ArrayList<>();
        for (FactoryStocktakeItem item : stocktake.getItems()) {
            if (item.getDifferenceQty() == null ||
                    item.getDifferenceQty().compareTo(BigDecimal.ZERO) == 0) {
                continue;
            }
            MaterialBatch batch = materialBatchRepo.findById(item.getMaterialBatchId()).orElse(null);
            if (batch == null) {
                continue; // 批次已不存在 — 下面的主循环会照常 warn 跳过, 无需在此重复处理
            }
            batchCache.put(item.getMaterialBatchId(), batch);
            // 🔴 Fix (🔒🔒): 漂移比对必须与快照同口径 — snapshot 为「货架实物量」(receipt − used − 未结消耗),
            // live 也取 physical − 未结消耗, 否则:
            //   • 每个 usedQuantity>0 的批次会被误判为"盘点后漂移"而永久拦截生效 (STOCKTAKE_DRIFT),
            //     使消耗过的批次无法盘点 (#1201 修的口径);
            //   • 若用含 −reserved 的 getCurrentQuantity(), 有预留的批次 live≠snapshot 又会误判漂移
            //     (#1201 overshoot) —— snapshot 用 physical, live 也必须 physical;
            //   • 生产仓 WKS 批次若不减未结消耗, 有真实盘亏时 live(=physical) ≠ snapshot(=physical−未结) → 误判漂移。
            BigDecimal physicalLive = batch.getPhysicalQuantity() != null
                    ? batch.getPhysicalQuantity() : BigDecimal.ZERO;
            BigDecimal liveQty = physicalShelf(physicalLive, unsettledByBatch.get(item.getMaterialBatchId()));
            BigDecimal snapshotQty = item.getSystemQty() != null ? item.getSystemQty() : BigDecimal.ZERO;
            if (rawInventoryDrifted(liveQty, snapshotQty)) {
                driftedBatches.add(String.format("%s(盘点时=%s, 当前=%s)",
                        batch.getBatchNumber() != null ? batch.getBatchNumber() : batch.getId(),
                        snapshotQty, liveQty));
            }
        }
        if (!driftedBatches.isEmpty()) {
            throw new BusinessException(409,
                    "以下批次在盘点计数后库存已发生变动，无法按旧差异生效，请重新盘点: "
                            + String.join("；", driftedBatches))
                    .withCode("STOCKTAKE_DRIFT")
                    .withHint("请重新发起该批次的盘点或先处理完并发出入库后再生效；历史四位快照也可能需要重盘");
        }

        // Decision 3: 逐项 + 批量 都过账 (voucherService 可用即过账)。科目按 importMode 选 (null → NORMAL)。
        boolean posting = voucherService != null;
        BigDecimal surplusValue = BigDecimal.ZERO;   // Σ 盘盈行 value (正)
        BigDecimal shortageValue = BigDecimal.ZERO;  // Σ |盘亏行 value| (正)
        int uncostedCount = 0;                       // unitPrice=null 无法估值 → 排除出凭证

        for (FactoryStocktakeItem item : stocktake.getItems()) {
            if (item.getDifferenceQty() == null ||
                    item.getDifferenceQty().compareTo(BigDecimal.ZERO) == 0) {
                continue; // 差异为 0 的行跳过
            }

            // 读取当前批次 (复用预检阶段已取的实例, 避免二次查询/防止两次读取间再度漂移)
            MaterialBatch batch = batchCache.get(item.getMaterialBatchId());
            if (batch == null) {
                log.warn("SP7 apply: 批次不存在，跳过 batchId={}", item.getMaterialBatchId());
                continue;
            }
            // 委外厂手里的料数量只走委外单 (#1723 复审 低5); 发起时已拦, 这里兜住发起闸之前建的盘点单。
            com.cretas.aims.service.quality.release.MaterialBatchHoldService.assertNotOutsourceQuantityEdit(batch);

            // 差异是 delta (= 实盘 − 快照货架实物量), 把它加到 receiptQuantity 上即可让
            // getPhysicalQuantity() (= receipt − used) 精确落到实盘真值 —— used/reserved 不变,
            // receiptQuantity 平移 delta ⇒ 货架实物 + 可用量 同步平移 delta。⚠️ 这里必须用
            // receiptQuantity 作 quantityBefore (不是 getPhysicalQuantity()/getCurrentQuantity()):
            // systemQty 快照已在货架实物口径扣过 used, 若这里再拿扣过 used 的量作基准会二次扣减 used
            // (双减)。快照口径=货架实物(receipt−used), 应用口径=receiptQuantity, 二者配套。
            // 例: receipt=100/used=0/reserved=30, 实盘=95 → systemQty=100, delta=−5,
            //     quantityBefore=receipt=100, quantityAfter=95 ⇒ physical=95=实盘, available=95−30=65 (无幻影)。
            BigDecimal quantityBefore = batch.getReceiptQuantity() != null
                    ? batch.getReceiptQuantity() : BigDecimal.ZERO;
            BigDecimal quantityAfter = quantityBefore.add(item.getDifferenceQty());
            // 防止盘点后数量为负
            if (quantityAfter.compareTo(BigDecimal.ZERO) < 0) {
                quantityAfter = BigDecimal.ZERO;
            }

            // 差异估值 (仅批量导入过账时): value = realizedDelta × unitPrice。
            //   realizedDelta = 实际发生的余量变化 (clamp 后), 保证凭证与库存变动一致, 不高估损耗。
            //   诚实 null: unitPrice=null (被价格脱敏/未录价) → 排除出凭证, 数量仍调整, 绝不臆造价值。
            if (posting) {
                BigDecimal realizedDelta = quantityAfter.subtract(quantityBefore);
                if (realizedDelta.compareTo(BigDecimal.ZERO) != 0) {
                    BigDecimal unitPrice = batch.getUnitPrice();
                    if (unitPrice == null) {
                        uncostedCount++;
                        log.warn("SP7 apply(import): unitPrice=null 未录价, 差异行排除出财务凭证 (数量仍调整) "
                                + "batchId={} realizedDelta={}", item.getMaterialBatchId(), realizedDelta);
                    } else {
                        BigDecimal itemValue = realizedDelta.multiply(unitPrice)
                                .setScale(2, RoundingMode.HALF_UP);
                        if (itemValue.signum() > 0) {
                            surplusValue = surplusValue.add(itemValue);
                        } else if (itemValue.signum() < 0) {
                            shortageValue = shortageValue.add(itemValue.negate());
                        }
                    }
                }
            }

            // 创建 audit 记录（红线 §3.4：每次变动必须有 MaterialBatchAdjustment）
            MaterialBatchAdjustment adj = new MaterialBatchAdjustment();
            adj.setId(UUID.randomUUID().toString());
            adj.setMaterialBatchId(item.getMaterialBatchId());
            adj.setAdjustmentType("STOCKTAKE");
            adj.setQuantityBefore(quantityBefore);
            adj.setAdjustmentQuantity(quantityAfter.subtract(quantityBefore));
            adj.setQuantityAfter(quantityAfter);
            adj.setReason("盘点生效 [" + stocktake.getStocktakeNo() + "] 差异: " +
                    item.getDifferenceType() + " " + item.getDifferenceQty());
            adj.setAdjustmentTime(LocalDateTime.now());
            adj.setAdjustedBy(userId);
            adj.setNotes("stocktakeId=" + stocktakeId);
            adjustmentRepo.save(adj);

            // 更新批次数量（null 安全，通过 receiptQuantity 字段）
            batch.setReceiptQuantity(quantityAfter);

            // Bug1 修复: 盘盈把批次从 0 恢复为正数后, 必须同步把 stale 的 USED_UP/DEPLETED
            // 消耗终态重置为 AVAILABLE — 否则批次继续被 findAvailable / FEFO 等查询排除,
            // 恢复的库存在报工/发货/领料 picker 里不可见 = 事实上仍然"丢失"。反向: 盘亏把批次
            // 耗光时同步置 USED_UP, 与 markBatchAsUsedUp / adjustBatchQuantity 的耗尽语义一致。
            // 镜像 ReportReversalServiceImpl.restoreMaterialBatchConsumption /
            // InterimSettleReversalServiceImpl 的恢复判定 (USED_UP/DEPLETED → AVAILABLE
            // 当且仅当剩余可用量 > 0); 其他状态 (EXPIRED/SCRAPPED/DEFECTIVE/RESERVED/INSPECTING
            // 等各自独立生命周期) 不动, 避免误改无关状态机。
            BigDecimal availableAfter = batch.getCurrentQuantity(); // receiptQuantity - usedQuantity - reservedQuantity
            if (availableAfter != null && availableAfter.compareTo(BigDecimal.ZERO) > 0
                    && (batch.getStatus() == MaterialBatchStatus.USED_UP
                        || batch.getStatus() == MaterialBatchStatus.DEPLETED)) {
                // 判过不合格的批次盘盈回来仍是不良品 (交接单 11-11 二.1)
                batch.setStatus(com.cretas.aims.service.quality.release.MaterialQcRejectionGuard.statusWhenRestored(
                    qcReleaseRecordRepository, processTimeLimitEventRepository, batch));
            } else if (availableAfter != null && availableAfter.compareTo(BigDecimal.ZERO) == 0
                    && batch.getStatus() == MaterialBatchStatus.AVAILABLE) {
                batch.setStatus(MaterialBatchStatus.USED_UP);
            }

            materialBatchRepo.save(batch);
            if (item.getDifferenceQty().compareTo(BigDecimal.ZERO) < 0) {
                inventoryLowStockEventPublisher.publishIfLowStock(factoryId, batch, "ADJUST");
            }
        }

        // 原料盘点差异过账 (与库存调整同一 @Transactional — 过账失败则整个 apply 回滚,
        // 绝不留下"库存已调但凭证未过"的不一致态)。逐项 + 批量 一致过账 (Decision 3)。
        if (posting) {
            postStocktakeVoucher(stocktake, factoryId, surplusValue, shortageValue, uncostedCount, userId);
        }

        stocktake.setStatus(FactoryStocktake.Status.APPLIED);
        stocktake.setAppliedAt(LocalDateTime.now());
        stocktake.setAppliedBy(userId);
        stocktakeRepo.save(stocktake);
        log.info("SP7: 盘点任务已生效 stocktakeId={} importMode={}", stocktakeId, stocktake.getImportMode());
    }

    private void applyFinishedGoods(FactoryStocktake stocktake, String factoryId, Long userId) {
        Map<String, FinishedGoodsBatch> locked = new LinkedHashMap<>();
        List<String> drifted = new ArrayList<>();
        for (FactoryStocktakeItem item : stocktake.getItems()) {
            if (item.getFinishedGoodsBatchId() == null || item.getMaterialBatchId() != null) {
                throw new BusinessException(409, "成品盘点明细身份不完整")
                        .withCode("STOCKTAKE_BATCH_IDENTITY_MISMATCH");
            }
            FinishedGoodsBatch batch = finishedGoodsBatchRepo
                    .findStocktakeBatchForUpdate(item.getFinishedGoodsBatchId(), factoryId)
                    .orElseThrow(() -> new BusinessException(409,
                            "成品盘点批次不存在或不属于当前工厂: " + item.getFinishedGoodsBatchId())
                            .withCode("STOCKTAKE_BATCH_IDENTITY_MISMATCH"));
            if (!Objects.equals(stocktake.getWarehouseId(), batch.getWarehouseId())
                    || !Objects.equals(item.getProductTypeId(), batch.getProductTypeId())) {
                throw new BusinessException(409, "成品盘点批次的仓库或产品身份已不一致: " + batch.getBatchNumber())
                        .withCode("STOCKTAKE_BATCH_IDENTITY_MISMATCH");
            }
            locked.put(batch.getId(), batch);
            if (item.getDifferenceQty() != null && item.getDifferenceQty().signum() != 0) {
                BigDecimal live = finishedGoodsPhysicalQty(batch).setScale(2, RoundingMode.HALF_UP);
                BigDecimal snapshot = item.getSystemQty().setScale(2, RoundingMode.HALF_UP);
                if (live.compareTo(snapshot) != 0) {
                    drifted.add(batch.getBatchNumber() + "(盘点时=" + snapshot + ", 当前=" + live + ")");
                }
            }
        }
        if (!drifted.isEmpty()) {
            throw new BusinessException(409, "以下成品批次在计数后库存已变化，无法按旧差异生效: "
                    + String.join("；", drifted)).withCode("STOCKTAKE_DRIFT");
        }

        BigDecimal surplusValue = BigDecimal.ZERO;
        BigDecimal shortageValue = BigDecimal.ZERO;
        int uncostedCount = 0;
        for (FactoryStocktakeItem item : stocktake.getItems()) {
            BigDecimal delta = item.getDifferenceQty();
            if (delta == null || delta.signum() == 0) continue;
            FinishedGoodsBatch batch = locked.get(item.getFinishedGoodsBatchId());
            BigDecimal before = nz(batch.getProducedQuantity());
            BigDecimal after = before.add(delta).setScale(4, RoundingMode.HALF_UP);
            BigDecimal floor = batch.outOfStockQuantity();
            if (after.compareTo(floor) < 0) {
                throw new BusinessException(409, "成品实盘数量不能使累计入库量低于"
                        + (nz(batch.getSampleConsumedQuantity()).signum() > 0 ? "已发货与抽样消耗的合计: " : "已发货量: ")
                        + batch.getBatchNumber())
                        .withCode("FINISHED_GOODS_STOCKTAKE_SHIPPED_FLOOR");
            }
            BigDecimal realized = after.subtract(before);
            if (batch.getUnitCost() == null) {
                uncostedCount++;
            } else {
                BigDecimal value = realized.multiply(batch.getUnitCost()).setScale(2, RoundingMode.HALF_UP);
                if (value.signum() > 0) surplusValue = surplusValue.add(value);
                else if (value.signum() < 0) shortageValue = shortageValue.add(value.abs());
            }
            finishedGoodsAdjustmentLogRepo.save(FinishedGoodsAdjustmentLog.builder()
                    .factoryId(factoryId).batchId(batch.getId())
                    .adjustmentQuantity(realized).beforeProduced(before).afterProduced(after)
                    .reason("成品盘点生效 [" + stocktake.getStocktakeNo() + "] 差异: " + item.getDifferenceType())
                    .referenceType("STOCKTAKE").operatorId(userId).build());
            batch.setProducedQuantity(after);
            if (realized.signum() > 0 && FinishedGoodsBatch.Status.DEPLETED.equals(batch.getStatus())) {
                if (finishedGoodsRecallGuard.staysDefectiveOnRestore(batch)) {
                    batch.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
                } else if (batch.getAvailableQuantity().signum() > 0
                        && batch.getProductionPlanId() != null && !batch.getProductionPlanId().isBlank()) {
                    Objects.requireNonNull(qcReleaseService, "QcReleaseService")
                            .applyStocktakePlanHold(factoryId, batch);
                }
            }
            batch.reconcileQuantityStatus(realized);
            finishedGoodsBatchRepo.save(batch);
        }
        if (voucherService != null) {
            postStocktakeVoucher(stocktake, factoryId, surplusValue, shortageValue, uncostedCount, userId);
        }
        stocktake.setStatus(FactoryStocktake.Status.APPLIED);
        stocktake.setAppliedAt(LocalDateTime.now());
        stocktake.setAppliedBy(userId);
        stocktakeRepo.save(stocktake);
        log.info("SP7: 成品盘点任务已生效 stocktakeId={}", stocktake.getId());
    }

    private static BigDecimal finishedGoodsPhysicalQty(FinishedGoodsBatch batch) {
        return batch.physicalBalance().max(BigDecimal.ZERO);
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    /**
     * 原料盘点差异过账。NORMAL/逐项=盘盈/盘亏损益; OPENING=期初建账权益 (Decision 2/3)。
     *
     * <p>逐项 UI 盘点 (importMode=null) 按 NORMAL 过账 — 修复原料盘点历史不过账缺口。
     * 复用 {@link VoucherService#createManual} (与半成品盘点同一过账机制, 非平行路径),
     * 经 (来源业务类型, stocktakeId) 唯一约束幂等; apply 状态守卫保证每单只跑一次 → 无双过账;
     * createManual 借贷必平校验 + 直建 POSTED。全部差异行 unitPrice=null → 不过账 (仅 warn), 绝不臆造价值。
     *
     * <p>Decision 2: 期初 (OPENING) 与 盘盈 (NORMAL) 绝不混 — 贷方科目不同 (4001 vs 6301)、
     * 摘要不同 ("期初建账" vs "盘点")、来源业务类型不同 (可分别筛选核对)。
     */
    private void postStocktakeVoucher(FactoryStocktake stocktake, String factoryId,
            BigDecimal surplusValue, BigDecimal shortageValue, int uncostedCount, Long userId) {
        boolean hasSurplus = surplusValue.signum() > 0;
        boolean hasShortage = shortageValue.signum() > 0;
        if (!hasSurplus && !hasShortage) {
            if (uncostedCount > 0) {
                log.warn("SP7 apply: 全部差异行未录价(unitPrice=null), 不过账凭证 stocktakeNo={} uncosted={}",
                        stocktake.getStocktakeNo(), uncostedCount);
            }
            return;
        }

        boolean opening = stocktake.getImportMode() == FactoryStocktake.ImportMode.OPENING;
        boolean finishedGoods = stocktake.getInventoryScope() == FactoryStocktake.InventoryScope.FINISHED_GOODS;
        String inventoryCode = finishedGoods ? SUBJECT_FINISHED_GOODS_CODE : SUBJECT_INVENTORY_CODE;
        String inventoryName = finishedGoods ? SUBJECT_FINISHED_GOODS_NAME : SUBJECT_INVENTORY_NAME;
        String no = stocktake.getStocktakeNo();
        List<VoucherEntrySpec> entries = new ArrayList<>();

        if (opening) {
            // 期初建账: 借 原材料 / 贷 实收资本 (盘盈方向); 盘亏方向借贷互换。不进 6301。
            if (hasSurplus) {
                entries.add(new VoucherEntrySpec(inventoryCode, inventoryName,
                        surplusValue, null, "期初建账入库 " + no));
                entries.add(new VoucherEntrySpec(SUBJECT_OPENING_EQUITY_CODE, SUBJECT_OPENING_EQUITY_NAME,
                        null, surplusValue, "期初建账权益 " + no));
            }
            if (hasShortage) {
                entries.add(new VoucherEntrySpec(SUBJECT_OPENING_EQUITY_CODE, SUBJECT_OPENING_EQUITY_NAME,
                        shortageValue, null, "期初建账冲减权益 " + no));
                entries.add(new VoucherEntrySpec(inventoryCode, inventoryName,
                        null, shortageValue, "期初建账减少存货 " + no));
            }
        } else {
            // NORMAL 常规盘点: 盘盈 借原材料/贷营业外收入; 盘亏 借管理费用/贷原材料。
            if (hasSurplus) {
                entries.add(new VoucherEntrySpec(inventoryCode, inventoryName,
                        surplusValue, null, (finishedGoods ? "成品盘盈 " : "原料盘盈 ") + no));
                entries.add(new VoucherEntrySpec(SUBJECT_SURPLUS_INCOME_CODE, SUBJECT_SURPLUS_INCOME_NAME,
                        null, surplusValue, (finishedGoods ? "成品盘盈收益 " : "原料盘盈收益 ") + no));
            }
            if (hasShortage) {
                entries.add(new VoucherEntrySpec(SUBJECT_SHORTAGE_LOSS_CODE, SUBJECT_SHORTAGE_LOSS_NAME,
                        shortageValue, null, (finishedGoods ? "成品盘亏损耗 " : "原料盘亏损耗 ") + no));
                entries.add(new VoucherEntrySpec(inventoryCode, inventoryName,
                        null, shortageValue, (finishedGoods ? "成品盘亏库存减少 " : "原料盘亏库存减少 ") + no));
            }
        }

        String summary = no + (opening ? " 原料期初建账" : (finishedGoods ? " 成品盘点" : " 原料盘点"))
                + (hasSurplus ? "盘盈" : "") + (hasShortage ? "盘亏" : "") + "凭证";
        String sourceType = opening ? VOUCHER_SOURCE_TYPE_OPENING : VOUCHER_SOURCE_TYPE_NORMAL;
        voucherService.createManual(factoryId, VoucherType.INVENTORY_STOCKTAKE,
                LocalDate.now(), entries, sourceType, stocktake.getId(), summary, userId);
        log.info("SP7 apply: 已过账差异凭证 stocktakeNo={} mode={} sourceType={} 盘盈={} 盘亏={} uncosted={}",
                no, stocktake.getImportMode(), sourceType, surplusValue, shortageValue, uncostedCount);
    }

    @Override
    public StocktakeDiffPreviewDTO previewDiff(String stocktakeId, String factoryId) {
        FactoryStocktake stocktake = findAndValidate(stocktakeId, factoryId);
        StocktakeDiffPreviewDTO preview = new StocktakeDiffPreviewDTO();
        preview.setStocktakeId(stocktakeId);
        preview.setStocktakeNo(stocktake.getStocktakeNo());
        preview.setPeriodMonth(stocktake.getPeriodMonth());
        preview.setInventoryCutoffAt(effectiveInventoryCutoff(stocktake));
        preview.setCountingStartedAt(stocktake.getCountingStartedAt());
        preview.setReconciliationStartAt(stocktake.getReconciliationStartAt());
        preview.setReconciliationEndAt(stocktake.getReconciliationEndAt() != null
                ? stocktake.getReconciliationEndAt() : effectiveInventoryCutoff(stocktake));

        if (stocktake.getInventoryScope() == FactoryStocktake.InventoryScope.FINISHED_GOODS) {
            Map<String, FinishedGoodsBatch> finishedById = finishedGoodsBatchRepo
                    .findAllById(stocktake.getItems().stream()
                            .map(FactoryStocktakeItem::getFinishedGoodsBatchId)
                            .filter(Objects::nonNull).toList()).stream()
                    .filter(batch -> factoryId.equals(batch.getFactoryId()))
                    .collect(Collectors.toMap(FinishedGoodsBatch::getId, batch -> batch, (a, b) -> a));
            List<StocktakeDiffPreviewDTO.DiffLine> lines = new ArrayList<>();
            int surplus = 0, shortage = 0, match = 0;
            for (FactoryStocktakeItem item : stocktake.getItems()) {
                StocktakeDiffPreviewDTO.DiffLine line = new StocktakeDiffPreviewDTO.DiffLine();
                line.setItemId(item.getId());
                line.setFinishedGoodsBatchId(item.getFinishedGoodsBatchId());
                line.setSystemQty(item.getSystemQty());
                line.setActualQty(item.getActualQty());
                line.setDifferenceQty(item.getDifferenceQty());
                line.setDifferenceType(item.getDifferenceType() == null ? null : item.getDifferenceType().name());
                FinishedGoodsBatch batch = finishedById.get(item.getFinishedGoodsBatchId());
                if (batch != null) {
                    line.setBatchNumber(batch.getBatchNumber());
                    line.setMaterialName(batch.getProductName());
                    line.setQuantityUnit(batch.getUnit());
                }
                if (item.getDifferenceQty() != null && item.getDifferenceQty().signum() != 0) lines.add(line);
                if (item.getDifferenceType() == FactoryStocktakeItem.DifferenceType.SURPLUS) surplus++;
                else if (item.getDifferenceType() == FactoryStocktakeItem.DifferenceType.SHORTAGE) shortage++;
                else if (item.getDifferenceType() == FactoryStocktakeItem.DifferenceType.MATCH) match++;
            }
            preview.setDiffLines(lines);
            preview.setSurplusCount(surplus);
            preview.setShortageCount(shortage);
            preview.setMatchCount(match);
            return preview;
        }

        // 🔴 Fix (materialName 空白, 2026-07): 批量反查 batch → materialTypeId → 物料名,
        // 镜像 StocktakeBulkImportServiceImpl.loadMaterialNames() 的解法, 避免 previewDiff
        // 表格「物料名称」列一直渲染空白 (此前只 setBatchNumber, 从未 setMaterialName)。
        List<String> batchIds = stocktake.getItems().stream()
                .map(FactoryStocktakeItem::getMaterialBatchId)
                .filter(id -> id != null && !id.isBlank())
                .collect(Collectors.toList());
        Map<String, MaterialBatch> batchById = materialBatchRepo.findAllById(batchIds).stream()
                .filter(batch -> factoryId.equals(batch.getFactoryId()))
                .filter(batch -> Objects.equals(stocktake.getWarehouseId(), batch.getWarehouseId()))
                .collect(Collectors.toMap(MaterialBatch::getId, b -> b, (a, b) -> a));
        List<String> typeIds = batchById.values().stream()
                .map(MaterialBatch::getMaterialTypeId)
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .collect(Collectors.toList());
        Map<String, String> nameByTypeId = rawMaterialTypeRepo.findAllById(typeIds).stream()
                .filter(material -> factoryId.equals(material.getFactoryId()))
                .collect(Collectors.toMap(RawMaterialType::getId, RawMaterialType::getName, (a, b) -> a));
        List<String> productTypeIds = batchById.values().stream()
                .map(MaterialBatch::getProductTypeId)
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .collect(Collectors.toList());
        Map<String, String> productNameByTypeId = productTypeRepo.findAllById(productTypeIds).stream()
                .filter(product -> factoryId.equals(product.getFactoryId()))
                .collect(Collectors.toMap(ProductType::getId, ProductType::getName, (a, b) -> a));

        List<StocktakeDiffPreviewDTO.DiffLine> lines = new ArrayList<>();
        int surplus = 0, shortage = 0, match = 0;
        for (FactoryStocktakeItem item : stocktake.getItems()) {
            StocktakeDiffPreviewDTO.DiffLine line = new StocktakeDiffPreviewDTO.DiffLine();
            line.setItemId(item.getId());
            line.setMaterialBatchId(item.getMaterialBatchId());
            line.setFinishedGoodsBatchId(item.getFinishedGoodsBatchId());
            line.setSystemQty(item.getSystemQty());
            line.setActualQty(item.getActualQty());
            line.setDifferenceQty(item.getDifferenceQty());
            String differenceType = item.getDifferenceType() != null ? item.getDifferenceType().name() : null;
            if (differenceType == null && item.getDifferenceQty() != null
                    && item.getDifferenceQty().compareTo(BigDecimal.ZERO) == 0) {
                differenceType = FactoryStocktakeItem.DifferenceType.MATCH.name();
            }
            line.setDifferenceType(differenceType);

            // 获取批次号 + 物料名称用于展示
            MaterialBatch batch = batchById.get(item.getMaterialBatchId());
            if (batch != null) {
                line.setBatchNumber(batch.getBatchNumber());
                line.setQuantityUnit(batch.getQuantityUnit());
                line.setMaterialName(batch.getMaterialTypeId() != null
                        ? nameByTypeId.get(batch.getMaterialTypeId())
                        : productNameByTypeId.get(batch.getProductTypeId()));
            }

            // This endpoint is the approval/application impact preview: zero-difference
            // rows remain visible in the stocktake detail, not in affected-batch output.
            if (item.getDifferenceQty() != null
                    && item.getDifferenceQty().compareTo(BigDecimal.ZERO) != 0) {
                lines.add(line);
            }
            if (FactoryStocktakeItem.DifferenceType.SURPLUS.name().equals(differenceType)) surplus++;
            else if (FactoryStocktakeItem.DifferenceType.SHORTAGE.name().equals(differenceType)) shortage++;
            else if (FactoryStocktakeItem.DifferenceType.MATCH.name().equals(differenceType)) match++;
        }
        preview.setDiffLines(lines);
        preview.setSurplusCount(surplus);
        preview.setShortageCount(shortage);
        preview.setMatchCount(match);
        return preview;
    }

    @Override
    public Page<StocktakeDTO> list(String factoryId, FactoryStocktake.Status status, Pageable pageable) {
        Page<FactoryStocktake> page = stocktakeRepo.findByFactoryIdAndOptionalStatus(factoryId, status, pageable);
        // #1844 L-1: 仓库名整页一次查(本厂未删仓库), ⛔ 不逐行按 id 查(N+1)。
        Map<String, String> warehouseNames = page.getContent().stream().anyMatch(s -> s.getWarehouseId() != null)
                ? warehouseNamesOf(factoryId) : Map.of();
        return page.map(stocktake -> enrichHeader(StocktakeDTO.from(stocktake), stocktake, factoryId, warehouseNames));
    }

    /** 本厂未删除仓库的 id → 名称; 仓库仓储未装配时返回空表(名称留 null, 不拿 id 冒充)。 */
    private Map<String, String> warehouseNamesOf(String factoryId) {
        if (factoryWarehouseRepository == null) return Map.of();
        Map<String, String> names = new HashMap<>();
        for (com.cretas.aims.entity.factory.FactoryWarehouse w
                : factoryWarehouseRepository.findByFactoryIdAndDeletedAtIsNullOrderByCodeAsc(factoryId)) {
            if (w.getId() != null && w.getName() != null) names.put(w.getId(), w.getName());
        }
        return names;
    }

    @Override
    public StocktakeDTO getDetail(String stocktakeId, String factoryId) {
        FactoryStocktake stocktake = findAndValidate(stocktakeId, factoryId);
        return toDetailedDTO(stocktake, factoryId);
    }

    @Override
    @Transactional
    public StocktakeDTO recountAfterDrift(String stocktakeId, String factoryId,
            StocktakeRecountRequest request, Long userId, String requestRole) {
        if (finishedGoodsReservationLock != null) {
            finishedGoodsReservationLock.beforeMultiBatchWrite(factoryId);
        }
        assertRecountRole(requestRole);
        if (request == null || request.getExpectedVersion() == null) {
            throw new BusinessException(400, "expectedVersion 为必填字段")
                    .withCode("STOCKTAKE_VERSION_REQUIRED");
        }
        String reason = request.getReason() == null ? "" : request.getReason().trim();
        if (reason.isBlank()) {
            throw new BusinessException(400, "重盘原因不能为空")
                    .withCode("STOCKTAKE_RECOUNT_REASON_REQUIRED");
        }

        FactoryStocktake source = findAndValidateForUpdate(stocktakeId, factoryId);
        if (source.getStatus() == FactoryStocktake.Status.RECOUNT_REQUIRED) {
            if (Objects.equals(source.getRecountSourceVersion(), request.getExpectedVersion())
                    && Objects.equals(source.getRecountReason(), reason)
                    && source.getRecountStocktakeId() != null) {
                FactoryStocktake existing = stocktakeRepo.findByIdAndFactoryIdForUpdate(
                                source.getRecountStocktakeId(), factoryId)
                        .orElseThrow(() -> new BusinessException(409,
                                "重盘任务关联记录不存在，不能静默补建")
                                .withCode("STOCKTAKE_RECOUNT_LINK_MISSING")
                                .withHint("请保留原盘点单，联系工厂管理员核查关联重盘单，不要重复创建"));
                return toDetailedDTO(existing, factoryId);
            }
            throw new BusinessException(409, "该盘点任务已发起重盘，不能更换原因或版本重复恢复")
                    .withCode("STOCKTAKE_RECOUNT_ALREADY_REQUESTED")
                    .withHint("请刷新原盘点单并打开已关联的重盘单继续处理");
        }

        assertExpectedVersion(source, request.getExpectedVersion());
        assertStatus(source, FactoryStocktake.Status.APPROVED, "漂移后重新盘点");
        if (!hasCurrentInventoryDrift(source, factoryId)) {
            throw new BusinessException(409, "当前库存已与盘点快照一致，无需作废已审批盘点")
                    .withCode("STOCKTAKE_RECOUNT_NOT_REQUIRED")
                    .withHint("请刷新并核对原盘点明细；库存未漂移时继续处理原已审批盘点单");
        }

        FactoryStocktake recount = createRecountStocktake(source, factoryId, userId, reason);
        source.setStatus(FactoryStocktake.Status.RECOUNT_REQUIRED);
        source.setRecountRequestedBy(userId);
        source.setRecountRequestedAt(LocalDateTime.now());
        source.setRecountReason(reason);
        source.setRecountSourceVersion(request.getExpectedVersion());
        source.setRecountStocktakeId(recount.getId());
        // The fresh task carries the reverse link; the approved source keeps all
        // snapshot, actual-count, approval, and workflow fields untouched.
        stocktakeRepo.save(recount);
        stocktakeRepo.save(source);
        return toDetailedDTO(recount, factoryId);
    }

    private FactoryStocktake createRecountStocktake(FactoryStocktake source, String factoryId,
            Long userId, String reason) {
        LocalDateTime cutoff = LocalDateTime.now();
        FactoryStocktake recount = new FactoryStocktake();
        recount.setId(UUID.randomUUID().toString());
        recount.setFactoryId(factoryId);
        recount.setStocktakeNo(generateStocktakeNo(factoryId));
        recount.setWarehouseId(source.getWarehouseId());
        recount.setInventoryScope(source.getInventoryScope() == null
                ? FactoryStocktake.InventoryScope.RAW_MATERIAL : source.getInventoryScope());
        recount.setPeriodMonth(source.getPeriodMonth());
        recount.setInventoryCutoffAt(cutoff);
        recount.setReconciliationEndAt(cutoff);
        String preset = source.getReconciliationPreset();
        recount.setReconciliationPreset(preset == null || preset.isBlank() ? "LAST_APPLIED" : preset);
        LocalDateTime sourceStart = source.getReconciliationStartAt();
        recount.setReconciliationStartAt(sourceStart != null && !sourceStart.isAfter(cutoff)
                ? sourceStart : cutoff.withDayOfMonth(1).toLocalDate().atStartOfDay());
        recount.setStatus(FactoryStocktake.Status.INITIATED);
        recount.setInitiatedBy(userId);
        recount.setInitiatedAt(cutoff);
        recount.setImportMode(source.getImportMode());
        recount.setNotes("漂移后重盘：" + reason);
        recount.setRecountSourceStocktakeId(source.getId());

        if (recount.getInventoryScope() == FactoryStocktake.InventoryScope.FINISHED_GOODS) {
            List<FactoryStocktakeItem> items = finishedGoodsBatchRepo
                    .findByFactoryIdAndWarehouseId(factoryId, source.getWarehouseId()).stream()
                    .filter(batch -> !FinishedGoodsBatch.Status.REVERSED.equals(batch.getStatus()))
                    .filter(batch -> finishedGoodsPhysicalQty(batch).compareTo(BigDecimal.ZERO) > 0)
                    .map(batch -> {
                        FactoryStocktakeItem item = new FactoryStocktakeItem();
                        item.setStocktake(recount);
                        item.setFinishedGoodsBatchId(batch.getId());
                        item.setProductTypeId(batch.getProductTypeId());
                        item.setQuantityUnit(batch.getUnit());
                        item.setSystemQty(finishedGoodsPhysicalQty(batch).setScale(4, RoundingMode.HALF_UP));
                        return item;
                    }).collect(Collectors.toList());
            if (items.isEmpty()) {
                throw new BusinessException(409, "当前仓库没有可重新盘点的成品库存")
                        .withCode("FINISHED_GOODS_STOCKTAKE_EMPTY")
                        .withHint("请在成品库存中核对原仓库的现有批次，保留原盘点单并由仓储主管处理");
            }
            recount.setItems(items);
            return recount;
        }

        List<MaterialBatch> batches = materialBatchRepo.findByFactoryIdAndWarehouseId(
                factoryId, source.getWarehouseId());
        if (source.getImportMode() == FactoryStocktake.ImportMode.OPENING) {
            List<String> selectedBatchIds = source.getItems() == null ? List.of() : source.getItems().stream()
                    .map(FactoryStocktakeItem::getMaterialBatchId)
                    .toList();
            batches = resolveOpeningBatchScope(factoryId, source.getWarehouseId(), selectedBatchIds, batches);
        }
        rejectOutsourceBatches(batches);
        Map<String, BigDecimal> unsettledByBatch = loadUnsettledByBatch(factoryId,
                batches.stream().map(MaterialBatch::getId).collect(Collectors.toList()));
        List<FactoryStocktakeItem> items = new ArrayList<>();
        for (MaterialBatch batch : batches) {
            FactoryStocktakeItem item = new FactoryStocktakeItem();
            item.setStocktake(recount);
            item.setMaterialBatchId(batch.getId());
            item.setRawMaterialTypeId(inventoryTypeId(batch));
            item.setQuantityUnit(batch.getQuantityUnit());
            BigDecimal physical = batch.getPhysicalQuantity() != null
                    ? batch.getPhysicalQuantity() : BigDecimal.ZERO;
            item.setSystemQty(physicalShelf(physical, unsettledByBatch.get(batch.getId()))
                    .setScale(6, RoundingMode.HALF_UP));
            items.add(item);
        }
        recount.setItems(items);
        return recount;
    }

    private boolean hasCurrentInventoryDrift(FactoryStocktake source, String factoryId) {
        List<FactoryStocktakeItem> candidates = source.getItems() == null ? List.of() : source.getItems().stream()
                .filter(item -> item.getDifferenceQty() != null
                        && item.getDifferenceQty().compareTo(BigDecimal.ZERO) != 0)
                .toList();
        if (candidates.isEmpty()) return false;

        if (source.getInventoryScope() == FactoryStocktake.InventoryScope.FINISHED_GOODS) {
            for (FactoryStocktakeItem item : candidates) {
                FinishedGoodsBatch batch = finishedGoodsBatchRepo
                        .findByIdAndFactoryIdForUpdate(item.getFinishedGoodsBatchId(), factoryId)
                        .orElseThrow(() -> new BusinessException(409,
                                "盘点成品批次不存在或不属于当前工厂")
                                .withCode("STOCKTAKE_BATCH_IDENTITY_MISMATCH")
                                .withHint("请保留原盘点单，由仓储主管核对该成品批次所属工厂和现有库存"));
                if (!Objects.equals(source.getWarehouseId(), batch.getWarehouseId())) {
                    throw new BusinessException(409, "盘点成品批次仓库身份已不一致")
                            .withCode("STOCKTAKE_BATCH_IDENTITY_MISMATCH")
                            .withHint("请保留原盘点快照，由仓储主管核对该成品批次的调拨记录和当前仓库");
                }
                BigDecimal live = finishedGoodsPhysicalQty(batch).setScale(2, RoundingMode.HALF_UP);
                BigDecimal snapshot = item.getSystemQty() == null ? BigDecimal.ZERO
                        : item.getSystemQty().setScale(2, RoundingMode.HALF_UP);
                if (live.compareTo(snapshot) != 0) return true;
            }
            return false;
        }

        List<String> batchIds = candidates.stream().map(FactoryStocktakeItem::getMaterialBatchId).toList();
        Map<String, BigDecimal> unsettledByBatch = loadUnsettledByBatch(factoryId, batchIds);
        for (FactoryStocktakeItem item : candidates) {
            MaterialBatch batch = materialBatchRepo.findByIdAndFactoryIdForUpdate(
                            item.getMaterialBatchId(), factoryId)
                    .orElseThrow(() -> new BusinessException(409,
                            "盘点批次不存在或不属于当前工厂")
                            .withCode("STOCKTAKE_BATCH_IDENTITY_MISMATCH")
                            .withHint("请保留原盘点单，由仓储主管核对该物料批次所属工厂和现有库存"));
            if (!Objects.equals(source.getWarehouseId(), batch.getWarehouseId())) {
                throw new BusinessException(409, "盘点批次仓库身份已不一致")
                        .withCode("STOCKTAKE_BATCH_IDENTITY_MISMATCH")
                        .withHint("请保留原盘点快照，由仓储主管核对该物料批次的调拨记录和当前仓库");
            }
            BigDecimal physical = batch.getPhysicalQuantity() != null
                    ? batch.getPhysicalQuantity() : BigDecimal.ZERO;
            BigDecimal live = physicalShelf(physical, unsettledByBatch.get(item.getMaterialBatchId()));
            BigDecimal snapshot = item.getSystemQty() == null ? BigDecimal.ZERO : item.getSystemQty();
            if (rawInventoryDrifted(live, snapshot)) return true;
        }
        return false;
    }

    static boolean rawInventoryDrifted(BigDecimal live, BigDecimal snapshot) {
        // 旧四位快照无法安全区分；任何差异均拒绝生效并提示重盘。
        return live.compareTo(snapshot) != 0;
    }

    private String duplicateStocktakeNextAction(FactoryStocktake.Status status) {
        return switch (status) {
            case INITIATED, COUNTING -> "请先完成录入并提交，或联系有权限的人驳回该盘点单";
            case PENDING_APPROVAL -> "正在等待审批，请联系审批人处理";
            case APPROVED -> "已审批待生效，生效后才能发起新的盘点";
            case APPLIED, REJECTED, RECOUNT_REQUIRED, CANCELLED -> throw new IllegalArgumentException(
                    "盘点单已结束，不应阻止新盘点: " + status);
        };
    }

    @Override
    @Transactional
    public String submitForApproval(String stocktakeId, String factoryId, Long userId) {
        FactoryStocktake stocktake = findAndValidateForUpdate(stocktakeId, factoryId);
        if (stocktake.getStatus() == FactoryStocktake.Status.PENDING_APPROVAL) {
            if (stocktake.getWorkflowInstanceId() != null && !stocktake.getWorkflowInstanceId().isBlank()) {
                return stocktake.getWorkflowInstanceId();
            }
            throw new BusinessException(409, "历史待审批盘点未关联 OA 实例，不能静默补建")
                    .withCode("STOCKTAKE_LEGACY_WORKFLOW_MISSING")
                    .withHint("请按受控迁移流程处理历史记录");
        }
        if (stocktake.getStatus() != FactoryStocktake.Status.COUNTING &&
            stocktake.getStatus() != FactoryStocktake.Status.INITIATED &&
            stocktake.getStatus() != FactoryStocktake.Status.REJECTED) {
            throw new BusinessException(409,
                    "当前盘点任务状态 [" + stocktake.getStatus() + "] 不支持提交审批，需要 COUNTING 或 INITIATED 或 REJECTED（重提）"
                    + " — 请前往[审批中心]查看进行中的审批")
                .withHint("前往审批中心");
        }
        assertAllItemsCounted(stocktake);

        if (workflowEngine == null) {
            throw new BusinessException(503, "审批运行时暂不可用")
                    .withCode("OA_RUNTIME_UNAVAILABLE");
        }
        stocktake.setSubmittedBy(userId);
        stocktake.setSubmittedAt(LocalDateTime.now());
        // 驳回后重提: 上一轮的本人审批留痕不带到新一轮
        stocktake.setSelfApproved(false);
        stocktake.setSelfApprovalReason(null);

        // ⚠️ 2026-08-27: 这一句原本只在下面的 else 分支里(没配审批流时)调。提到这里有两个理由:
        //   ① 它把 differenceQty / differenceType 归一化好 —— 下面构造流程上下文要读它们,
        //      读未归一化的值会把一个**过期的**差异发给审批人。
        //   ② 它顺带守着「明细不完整」与「差异漂移」两条。配了审批流的那条路上,
        //      这两条守卫此前要到 approve/apply 才触发(applyWorkflowAction 也调它) ——
        //      提前到提交时失败, 拒绝的还是同一批东西, 只是不再白白惊动审批人。
        boolean hasDifference = normalizeAndValidateEvidence(stocktake);

        Optional<ApprovalWorkflowInstance> instance = workflowEngine.startWorkflowIfConfigured(
                factoryId, "INVENTORY_ADJUSTMENT", stocktakeId,
                buildStocktakeWorkflowContext(stocktake, hasDifference), userId);
        if (instance.isPresent()) {
            stocktake.setWorkflowInstanceId(instance.get().getId());
            // 🔴 2026-08-28: 此前这里**无条件**设 PENDING_APPROVAL, 从不看实例是不是**已经结束了**。
            //
            // 审批流允许 start -> condition -> end 这种走法(例如「零差异直接通过」),
            // 那样实例在**创建的那一刻**就已经是 APPROVED —— 之后**永远不会有人来 transition**。
            // 而把盘点单同步成 APPROVED 的代码只长在 transitionNode 的处理里,
            // 于是单据被钉死在 PENDING_APPROVAL: 审不了(OA 没有可操作节点)、
            // 驳不了(直接驳回接口返 410, 只许走 OA)、也应用不了(需 APPROVED)。
            //
            // 生产实测(2026-08-28, F006 ST-202608-6B907387): 55 行零差异,
            // 实例 APPROVED/currentNodeIds=[], 而盘点单 PENDING_APPROVAL/approvedBy=null,
            // **没有任何前进路径**。
            //
            // ⇒ 实例已进终态就照抄它的结论, ⛔ 不要假设「有实例 == 还要等人审」。
            ApprovalWorkflowInstance started = instance.get();
            // ⚠️ status 用 @Builder.Default 给了 RUNNING, 但 Lombok 会把初始化器**搬进 builder
            //    并从字段上移除** —— 走 `new ApprovalWorkflowInstance()` 时它是 **null**。
            //    所以下面必须按「只有明确的终态才特殊处理」来写, ⛔ 不能用穷举 else 兜底,
            //    否则 null 会掉进配置错误那一支, 把一批与本改动无关的用例打红。
            ApprovalWorkflowInstance.InstanceStatus started_ = started.getStatus();
            if (started_ == ApprovalWorkflowInstance.InstanceStatus.APPROVED) {
                stocktake.setStatus(FactoryStocktake.Status.APPROVED);
                stocktake.setApprovedBy(userId);
                stocktake.setApprovedAt(LocalDateTime.now());
                // 没有任何人复核过 —— 与「未配审批流直接通过」是同一种性质, 如实记下来。
                stocktake.setSelfConfirmedZeroDifference(!hasDifference);
                if (hasDifference) {
                    // 配置者让有差异的单子免审是他的选择, 但这绕开了双人复核, 必须留下信号。
                    log.warn("SP12: 盘点存在差异却被审批流在创建时直接通过 —— 该工厂的 "
                            + "INVENTORY_ADJUSTMENT 流程把有差异的单子也路由到了 end/APPROVED. "
                            + "stocktakeId={} factoryId={} instanceId={}",
                            stocktakeId, factoryId, started.getId());
                }
            } else if (started_ == ApprovalWorkflowInstance.InstanceStatus.REJECTED) {
                stocktake.setStatus(FactoryStocktake.Status.REJECTED);
            } else if (started_ == ApprovalWorkflowInstance.InstanceStatus.CANCELLED
                    || started_ == ApprovalWorkflowInstance.InstanceStatus.TIMEOUT) {
                // 在**创建的那一刻**就取消/超时, 只可能是流程配错了。
                // ⛔ 不要落到 PENDING_APPROVAL —— 那正是本次修复要消灭的那种卡死。
                throw new BusinessException(409, "库存调整审批流程配置有问题：实例刚创建就进入了 "
                        + started_ + " 态，盘点无法提交")
                        .withCode("STOCKTAKE_WORKFLOW_TERMINAL_ON_START")
                        .withHint("请检查该工厂的库存调整审批流程定义，确认入口路径不会直接走到取消/超时");
            } else {
                // RUNNING, 或 status 为 null(见上面 Lombok 那条) —— 都按「还要等人审」处理。
                stocktake.setStatus(FactoryStocktake.Status.PENDING_APPROVAL);
            }
        } else {
            if (hasDifference) {
                throw new BusinessException(409, "存在数量差异，必须先配置并发布库存调整审批流程")
                        .withCode("STOCKTAKE_APPROVAL_WORKFLOW_REQUIRED")
                        .withHint("请由工厂管理员在审批流程中配置并发布库存调整审批");
            }
            stocktake.setStatus(FactoryStocktake.Status.APPROVED);
            stocktake.setApprovedBy(userId);
            stocktake.setApprovedAt(LocalDateTime.now());
        }

        stocktakeRepo.save(stocktake);
        log.info("SP12: 盘点任务已提交审批 stocktakeId={} workflowInstanceId={}",
                stocktakeId, stocktake.getWorkflowInstanceId());
        return stocktake.getWorkflowInstanceId();
    }

    @Override
    @Transactional
    public FactoryStocktake applyWorkflowAction(String factoryId, String stocktakeId, String instanceId,
            Long actorId, String actorRole, HistoryAction action, String notes) {
        return applyWorkflowActionInternal(factoryId, stocktakeId, instanceId, actorId, actorRole, null, action, notes);
    }

    @Override
    @Transactional
    public FactoryStocktake applyWorkflowActionAtNode(String factoryId, String stocktakeId, String instanceId,
            Long actorId, String actorRole, String expectedNodeId, HistoryAction action, String notes) {
        if (expectedNodeId == null || expectedNodeId.isBlank()) {
            throw com.cretas.aims.service.workflow.WorkflowEngineService.taskNodeChanged();
        }
        return applyWorkflowActionInternal(factoryId, stocktakeId, instanceId, actorId, actorRole,
                expectedNodeId, action, notes);
    }

    /** {@code expectedNodeId} 非空 = 节点在盘点单行锁内由引擎核对 (SEC-APPROVAL-NODE-1201 R1)。 */
    private FactoryStocktake applyWorkflowActionInternal(String factoryId, String stocktakeId, String instanceId,
            Long actorId, String actorRole, String expectedNodeId, HistoryAction action, String notes) {
        FactoryStocktake stocktake = findAndValidateForUpdate(stocktakeId, factoryId);
        if (workflowEngine == null) {
            throw new BusinessException(503, "OA 审批服务不可用").withCode("STOCKTAKE_WORKFLOW_UNAVAILABLE");
        }
        ApprovalWorkflowInstance instance = workflowEngine.getInstance(factoryId, instanceId)
                .orElseThrow(() -> new BusinessException(404, "OA 审批实例不存在")
                        .withCode("STOCKTAKE_WORKFLOW_NOT_FOUND"));
        if (!"INVENTORY_ADJUSTMENT".equals(instance.getModuleCode())
                || !stocktakeId.equals(instance.getBusinessEntityId())
                || !instanceId.equals(stocktake.getWorkflowInstanceId())) {
            throw new BusinessException(400, "OA 审批实例与盘点任务不匹配")
                    .withCode("STOCKTAKE_WORKFLOW_IDENTITY_MISMATCH");
        }
        if (instance.getStatus() != ApprovalWorkflowInstance.InstanceStatus.RUNNING) {
            if (expectedNodeId != null) {
                throw com.cretas.aims.service.workflow.WorkflowEngineService.actionOnEndedInstance(instance.getStatus());
            }
            return stocktake;
        }
        // 纪律排查 B2 / #1580 权限审查 1: 现网盘点审批只走这里 (StocktakeController 直接审批恒 410),
        // 盘点差异审批权限码要在这里判, 否则「谁能批」改了不生效。批准与驳回同一个权限。
        // 未注入 (手工构造的单测) 时沿用改动前行为: 由 OA 节点的审批角色决定。
        if (approvalAuthority != null
                && (action == HistoryAction.APPROVE || action == HistoryAction.REJECT)
                && !approvalAuthority.canApprove(factoryId, actorId,
                        com.cretas.aims.service.impl.PermissionServiceImpl.APPROVAL_STOCKTAKE)) {
            throw new BusinessException(403, "当前账号没有盘点差异审批权限")
                    .withCode("STOCKTAKE_APPROVAL_PERMISSION_REQUIRED")
                    .withHint("默认由财务经理或工厂管理员审批; 工厂管理员可在「系统设置 → 审批规则 → 谁能审批」里调整");
        }
        if (action == HistoryAction.REJECT && (notes == null || notes.isBlank())) {
            throw new BusinessException(422, "驳回盘点必须填写原因")
                    .withCode("STOCKTAKE_REJECT_REASON_REQUIRED");
        }
        boolean hasDifference = normalizeAndValidateEvidence(stocktake);
        boolean sameMaker = Objects.equals(stocktake.getInitiatedBy(), actorId)
                || Objects.equals(stocktake.getCountedBy(), actorId)
                || Objects.equals(stocktake.getSubmittedBy(), actorId);
        // 纪律排查 B2: OA 审批意见 (notes) 即本人审批原因。
        com.cretas.aims.service.workflow.FactorySelfApprovalGate.Decision selfDecision =
                com.cretas.aims.service.workflow.FactorySelfApprovalGate.decide(selfApprovalGate, factoryId,
                        action == HistoryAction.APPROVE && hasDifference && sameMaker, notes);
        if (selfDecision.forbidden()) {
            throw new BusinessException(409, "存在盘盈/盘亏时，发起人、录入人或提交人不能审批自己的盘点")
                    .withCode("STOCKTAKE_SELF_APPROVAL_FORBIDDEN")
                    .withHint(com.cretas.aims.service.workflow.FactorySelfApprovalGate.SWITCH_HINT);
        }
        if (selfDecision.selfApproved()) {
            // 多节点审批流里任何一个节点是本人批的都留痕 (不只最后一个节点)
            stocktake.setSelfApproved(true);
            stocktake.setSelfApprovalReason(selfDecision.reason());
        }
        ApprovalWorkflowInstance updated = expectedNodeId != null
                ? workflowEngine.transitionNode(instanceId, actorId, actorRole, action, notes, expectedNodeId)
                : workflowEngine.transitionNode(instanceId, actorId, actorRole, action, notes);
        if (updated.getStatus() == ApprovalWorkflowInstance.InstanceStatus.APPROVED) {
            stocktake.setStatus(FactoryStocktake.Status.APPROVED);
            stocktake.setApprovedBy(actorId);
            stocktake.setApprovedAt(LocalDateTime.now());
            stocktake.setSelfConfirmedZeroDifference(!hasDifference && sameMaker);
        } else if (updated.getStatus() == ApprovalWorkflowInstance.InstanceStatus.REJECTED) {
            stocktake.setStatus(FactoryStocktake.Status.REJECTED);
            stocktake.setRejectReason(notes);
            stocktake.setApprovedBy(actorId);
            stocktake.setApprovedAt(LocalDateTime.now());
        }
        return stocktakeRepo.save(stocktake);
    }

    /** 本人审批留痕 (纪律排查 B2)。不是本人审批时清掉, 防止驳回后重提的单带着旧标记。 */
    private static void markSelfApproval(FactoryStocktake stocktake,
            com.cretas.aims.service.workflow.FactorySelfApprovalGate.Decision decision) {
        stocktake.setSelfApproved(decision.selfApproved());
        stocktake.setSelfApprovalReason(decision.selfApproved() ? decision.reason() : null);
    }

    private void assertAllItemsCounted(FactoryStocktake stocktake) {
        long uncounted = stocktake.getItems() == null ? 0 : stocktake.getItems().stream()
                .filter(item -> item.getActualQty() == null)
                .count();
        if (uncounted > 0) {
            throw new BusinessException(400, "尚有" + uncounted + "行未盘点，空白不等于账实一致")
                    .withCode("STOCKTAKE_ITEMS_UNCOUNTED")
                    .withHint("请逐行录入，或使用“全部按账面数量填入”后保存暂存");
        }
    }

    private void enrichItemIdentity(StocktakeDTO dto, FactoryStocktake stocktake, String factoryId) {
        if (dto.getItems() == null || dto.getItems().isEmpty()) {
            return;
        }
        if (stocktake.getInventoryScope() == FactoryStocktake.InventoryScope.FINISHED_GOODS) {
            Map<String, FinishedGoodsBatch> finishedById = finishedGoodsBatchRepo
                    .findAllById(dto.getItems().stream()
                            .map(StocktakeDTO.StocktakeItemDTO::getFinishedGoodsBatchId)
                            .filter(Objects::nonNull).toList()).stream()
                    .filter(batch -> factoryId.equals(batch.getFactoryId()))
                    .filter(batch -> Objects.equals(stocktake.getWarehouseId(), batch.getWarehouseId()))
                    .collect(Collectors.toMap(FinishedGoodsBatch::getId, batch -> batch, (a, b) -> a));
            dto.getItems().forEach(item -> {
                FinishedGoodsBatch batch = finishedById.get(item.getFinishedGoodsBatchId());
                if (batch == null) return;
                item.setBatchNumber(batch.getBatchNumber());
                item.setProductTypeId(batch.getProductTypeId());
                item.setMaterialCode(batch.getProductTypeId());
                item.setMaterialName(batch.getProductName());
                item.setQuantityUnit(batch.getUnit());
            });
            return;
        }
        List<String> batchIds = dto.getItems().stream()
                .map(StocktakeDTO.StocktakeItemDTO::getMaterialBatchId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<String, MaterialBatch> batchById = materialBatchRepo.findAllById(batchIds).stream()
                .filter(batch -> factoryId.equals(batch.getFactoryId()))
                .filter(batch -> Objects.equals(stocktake.getWarehouseId(), batch.getWarehouseId()))
                .collect(Collectors.toMap(MaterialBatch::getId, batch -> batch, (left, right) -> left));
        List<String> materialTypeIds = batchById.values().stream()
                .map(MaterialBatch::getMaterialTypeId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<String, RawMaterialType> materialById = rawMaterialTypeRepo.findAllById(materialTypeIds).stream()
                .filter(material -> factoryId.equals(material.getFactoryId()))
                .collect(Collectors.toMap(RawMaterialType::getId, material -> material, (left, right) -> left));
        List<String> productTypeIds = batchById.values().stream()
                .map(MaterialBatch::getProductTypeId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<String, ProductType> productById = productTypeRepo.findAllById(productTypeIds).stream()
                .filter(product -> factoryId.equals(product.getFactoryId()))
                .collect(Collectors.toMap(ProductType::getId, product -> product, (left, right) -> left));
        dto.getItems().forEach(item -> {
            MaterialBatch batch = batchById.get(item.getMaterialBatchId());
            if (batch == null) {
                return;
            }
            item.setBatchNumber(batch.getBatchNumber());
            item.setQuantityUnit(batch.getQuantityUnit());
            RawMaterialType material = materialById.get(batch.getMaterialTypeId());
            if (material != null) {
                item.setRawMaterialTypeId(material.getId());
                item.setProductTypeId(null);
                item.setMaterialCode(material.getCode());
                item.setMaterialName(material.getName());
                return;
            }
            ProductType product = productById.get(batch.getProductTypeId());
            if (product != null) {
                item.setRawMaterialTypeId(null);
                item.setProductTypeId(product.getId());
                item.setMaterialCode(product.getCode());
                item.setMaterialName(product.getName());
            }
        });
    }

    private String inventoryTypeId(MaterialBatch batch) {
        if (batch.getMaterialTypeId() != null && !batch.getMaterialTypeId().isBlank()) {
            return batch.getMaterialTypeId();
        }
        return batch.getProductTypeId();
    }

    private StocktakeDTO toDetailedDTO(FactoryStocktake stocktake, String factoryId) {
        StocktakeDTO dto = enrichHeader(StocktakeDTO.from(stocktake), stocktake, factoryId);
        enrichItemIdentity(dto, stocktake, factoryId);
        enrichReportCorrectionWarnings(dto, factoryId);
        dto.setApprovalEvidence(buildApprovalEvidence(dto));
        return dto;
    }

    private void enrichReportCorrectionWarnings(StocktakeDTO dto, String factoryId) {
        if (productionReportCorrectionService == null || dto.getItems() == null) return;
        if (FactoryStocktake.InventoryScope.FINISHED_GOODS.name().equals(dto.getInventoryScope())) {
            List<String> finishedBatchIds = dto.getItems().stream()
                    .map(StocktakeDTO.StocktakeItemDTO::getFinishedGoodsBatchId)
                    .filter(Objects::nonNull).distinct().toList();
            List<String> planIds = finishedGoodsBatchRepo.findAllById(finishedBatchIds).stream()
                    .filter(batch -> factoryId.equals(batch.getFactoryId()))
                    .filter(batch -> Objects.equals(dto.getWarehouseId(), batch.getWarehouseId()))
                    .map(FinishedGoodsBatch::getProductionPlanId)
                    .filter(Objects::nonNull).distinct().toList();
            List<com.cretas.aims.dto.production.ProductionReportCorrectionDTO> warnings =
                    productionReportCorrectionService.approvedForPlans(factoryId, planIds);
            if (!warnings.isEmpty()) {
                dto.setReportCorrectionWarningMessage("本批次存在经审批修正的报工数据，请重点核对实物数量");
                dto.setReportCorrectionWarnings(warnings);
            }
            return;
        }
        List<String> productTypeIds = dto.getItems().stream()
                .map(StocktakeDTO.StocktakeItemDTO::getProductTypeId)
                .filter(Objects::nonNull).distinct().toList();
        List<com.cretas.aims.dto.production.ProductionReportCorrectionDTO> warnings =
                productionReportCorrectionService.approvedForProducts(factoryId, productTypeIds);
        if (!warnings.isEmpty()) {
            dto.setReportCorrectionWarningMessage("相关半成品存在经审批修正的报工数据，请重点核对实物数量");
            dto.setReportCorrectionWarnings(warnings);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.factory.FactoryWarehouseRepository factoryWarehouseRepository;

    /** 详情: 单条按 id 查仓库名。 */
    private StocktakeDTO enrichHeader(StocktakeDTO dto, FactoryStocktake stocktake, String factoryId) {
        if (factoryWarehouseRepository != null && dto.getWarehouseId() != null && dto.getWarehouseName() == null) {
            factoryWarehouseRepository.findByIdAndFactoryIdAndDeletedAtIsNull(dto.getWarehouseId(), factoryId)
                    .ifPresent(w -> dto.setWarehouseName(w.getName()));
        }
        return enrichHeaderRest(dto, stocktake, factoryId);
    }

    /** 列表: 仓库名取自整页预查的 {@code warehouseNames}。 */
    private StocktakeDTO enrichHeader(StocktakeDTO dto, FactoryStocktake stocktake, String factoryId,
                                      Map<String, String> warehouseNames) {
        if (dto.getWarehouseId() != null && dto.getWarehouseName() == null) {
            dto.setWarehouseName(warehouseNames.get(dto.getWarehouseId()));
        }
        return enrichHeaderRest(dto, stocktake, factoryId);
    }

    private StocktakeDTO enrichHeaderRest(StocktakeDTO dto, FactoryStocktake stocktake, String factoryId) {
        LocalDateTime effectiveCutoff = effectiveInventoryCutoff(stocktake);
        if (dto.getInventoryCutoffAt() == null) {
            dto.setInventoryCutoffAt(effectiveCutoff);
        }
        if (dto.getReconciliationEndAt() == null) {
            dto.setReconciliationEndAt(effectiveCutoff);
        }
        dto.setInitiatedByDisplay(actorDisplay(factoryId, stocktake.getInitiatedBy()));
        dto.setCountedByDisplay(actorDisplay(factoryId, stocktake.getCountedBy()));
        dto.setSubmittedByDisplay(actorDisplay(factoryId, stocktake.getSubmittedBy()));
        dto.setApprovedByDisplay(actorDisplay(factoryId, stocktake.getApprovedBy()));
        dto.setAppliedByDisplay(actorDisplay(factoryId, stocktake.getAppliedBy()));
        dto.setCancelledByDisplay(actorDisplay(factoryId, stocktake.getCancelledBy()));
        return dto;
    }

    private LocalDateTime effectiveInventoryCutoff(FactoryStocktake stocktake) {
        if (stocktake.getInventoryCutoffAt() != null) return stocktake.getInventoryCutoffAt();
        if (stocktake.getInitiatedAt() != null) return stocktake.getInitiatedAt();
        return stocktake.getCreatedAt();
    }

    private String actorDisplay(String factoryId, Long userId) {
        if (userId == null) return null;
        if (userRepository == null) return "用户 " + userId;
        return userRepository.findByIdAndFactoryId(userId, factoryId)
                .map(user -> {
                    String username = user.getUsername();
                    return user.getFullName() != null && !user.getFullName().isBlank()
                            ? user.getFullName() + (username == null ? "" : "（" + username + "）")
                            : (username != null ? username : "用户 " + userId);
                })
                .orElse("用户 " + userId);
    }

    private StocktakeDTO.ApprovalEvidence buildApprovalEvidence(StocktakeDTO dto) {
        StocktakeDTO.ApprovalEvidence evidence = new StocktakeDTO.ApprovalEvidence();
        List<StocktakeDTO.StocktakeItemDTO> items = dto.getItems() == null ? List.of() : dto.getItems();
        Map<String, BigDecimal> surplusByUnit = new LinkedHashMap<>();
        Map<String, BigDecimal> shortageByUnit = new LinkedHashMap<>();
        int counted = 0, match = 0, surplus = 0, shortage = 0;
        for (StocktakeDTO.StocktakeItemDTO item : items) {
            if (item.getActualQty() == null) continue;
            counted++;
            BigDecimal difference = item.getDifferenceQty() != null
                    ? item.getDifferenceQty() : item.getActualQty().subtract(item.getSystemQty());
            String unit = item.getQuantityUnit() == null ? "-" : item.getQuantityUnit();
            if (difference.signum() > 0) {
                surplus++;
                surplusByUnit.merge(unit, difference, BigDecimal::add);
            } else if (difference.signum() < 0) {
                shortage++;
                shortageByUnit.merge(unit, difference.abs(), BigDecimal::add);
            } else {
                match++;
            }
        }
        evidence.setTotalCount(items.size());
        evidence.setCountedCount(counted);
        evidence.setUncountedCount(items.size() - counted);
        evidence.setMatchCount(match);
        evidence.setSurplusCount(surplus);
        evidence.setShortageCount(shortage);
        evidence.setSurplusQuantityByUnit(surplusByUnit);
        evidence.setShortageQuantityByUnit(shortageByUnit);
        evidence.setInventoryImpact(surplus > 0 || shortage > 0);
        evidence.setInventoryImpactMessage(surplus > 0 || shortage > 0
                ? "存在盘盈/盘亏，应用差异后将调整库存"
                : "零差异，不会调整库存；应用后完成盘点");
        return evidence;
    }

    /** Recomputes evidence under the stocktake row lock; never trusts a UI summary. */
    /**
     * 提交进 OA 时随流程一起带过去的上下文 —— 条件节点(SpEL)判的就是这些变量。
     *
     * <h4>为什么要有它</h4>
     *
     * <p>2026-08-27 实测: 采购与调拨各有一个 {@code buildXxxWorkflowContext},
     * 里面带 {@code amount} —— 它们的条件节点靠这个做金额分级(采购 ¥30000 / 销售 ¥5000)。
     * 而盘点这里原本是手写的 {@code Map.of} 三个字段(单号/期间/仓库),
     * <b>一个可判的量都没有</b>。⇒ 盘点的阈值分级不是「没人配」, 是<b>配了也没得判</b>。</p>
     *
     * <h4>⛔ 为什么没有 amount</h4>
     *
     * <p>盘点明细上<b>没有金额</b>: {@code FactoryStocktakeItem} 只有数量, 差异预览 DTO 也只有条数。
     * 要算差异金额得去 join 批次单价 —— 那是在造第二份「这批货值多少」的口径,
     * 而本仓对成本口径(移动加权/成本卡)已经有主。⇒ 这里只发<b>已经存在且精确</b>的量。
     * 真要按金额分级, 应当先决定用哪一份成本口径, 那是单独一件事。</p>
     *
     * <h4>⚠️ 数量按单位分开发, 不跨单位求和</h4>
     *
     * <p>1kg + 1件 = 2 没有意义。所以盘盈/盘亏用 {@code Map<单位, 数量>},
     * 与 {@code buildApprovalEvidence} 里既有的 {@code surplusQuantityByUnit} 同一形状。
     * SpEL 判得了: {@code #shortageQuantityByUnit['kg'] > 100}。</p>
     *
     * <p>⚠️ 必须在 {@link #normalizeAndValidateEvidence} <b>之后</b>调 ——
     * 它依赖已归一化的 {@code differenceQty} / {@code differenceType}。</p>
     */
    private Map<String, Object> buildStocktakeWorkflowContext(FactoryStocktake stocktake,
                                                              boolean hasDifference) {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("stocktakeNo", stocktake.getStocktakeNo());
        context.put("periodMonth", stocktake.getPeriodMonth());
        context.put("warehouseId", stocktake.getWarehouseId());
        context.put("inventoryScope", stocktake.getInventoryScope() == null
                ? null : stocktake.getInventoryScope().name());

        Map<String, BigDecimal> surplusByUnit = new LinkedHashMap<>();
        Map<String, BigDecimal> shortageByUnit = new LinkedHashMap<>();
        int surplus = 0, shortage = 0, match = 0;
        for (FactoryStocktakeItem item : stocktake.getItems()) {
            BigDecimal diff = item.getDifferenceQty();
            if (diff == null) {
                continue;
            }
            String unit = item.getQuantityUnit() == null ? "-" : item.getQuantityUnit();
            if (diff.signum() > 0) {
                surplus++;
                surplusByUnit.merge(unit, diff, BigDecimal::add);
            } else if (diff.signum() < 0) {
                shortage++;
                shortageByUnit.merge(unit, diff.abs(), BigDecimal::add);
            } else {
                match++;
            }
        }
        context.put("totalCount", stocktake.getItems().size());
        context.put("matchCount", match);
        context.put("surplusCount", surplus);
        context.put("shortageCount", shortage);
        context.put("differenceCount", surplus + shortage);
        context.put("hasDifference", hasDifference);
        context.put("surplusQuantityByUnit", surplusByUnit);
        context.put("shortageQuantityByUnit", shortageByUnit);
        return context;
    }

    private boolean normalizeAndValidateEvidence(FactoryStocktake stocktake) {
        assertAllItemsCounted(stocktake);
        boolean hasDifference = false;
        for (FactoryStocktakeItem item : stocktake.getItems()) {
            if (item.getSystemQty() == null || item.getActualQty() == null) {
                throw new BusinessException(409, "盘点快照或实盘数量不完整")
                        .withCode("STOCKTAKE_EVIDENCE_INCOMPLETE");
            }
            BigDecimal expected = item.getActualQty().subtract(item.getSystemQty());
            if (item.getDifferenceQty() != null
                    && item.getDifferenceQty().compareTo(expected) != 0) {
                throw new BusinessException(409, "盘点差异已发生漂移，请重新打开并复核")
                        .withCode("STOCKTAKE_EVIDENCE_DRIFT");
            }
            item.setDifferenceQty(expected);
            if (expected.signum() > 0) {
                item.setDifferenceType(FactoryStocktakeItem.DifferenceType.SURPLUS);
                hasDifference = true;
            } else if (expected.signum() < 0) {
                item.setDifferenceType(FactoryStocktakeItem.DifferenceType.SHORTAGE);
                hasDifference = true;
            } else {
                item.setDifferenceType(FactoryStocktakeItem.DifferenceType.MATCH);
            }
        }
        return hasDifference;
    }

    private void assertExpectedVersion(FactoryStocktake stocktake, Long expectedVersion) {
        if (expectedVersion != null && !Objects.equals(expectedVersion, stocktake.getVersion())) {
            throw new BusinessException(409, "盘点数据已更新，请刷新后重新核对")
                    .withCode("STALE_STOCKTAKE_VERSION");
        }
    }

    /**
     * SP12 §5.2 + 红线 R1: 仅供 workflow callback 调用，不对外暴露 REST。
     * 校验 workflowInstanceId 不为 null（有审批流经历），状态必须 APPROVED。
     */
    @Override
    @Transactional
    public void executeAdjustment(String stocktakeId) {
        FactoryStocktake stocktake = stocktakeRepo.findById(stocktakeId)
                .orElseThrow(() -> new BusinessException(404, "盘点任务不存在: " + stocktakeId));

        // 红线 R1: 必须有 workflowInstanceId（不允许绕过 workflow）
        boolean directNoApproval = stocktake.getWorkflowInstanceId() == null
                && stocktake.getStatus() == FactoryStocktake.Status.APPROVED
                && stocktake.getSubmittedBy() != null
                && stocktake.getSubmittedAt() != null
                && stocktake.getApprovedBy() != null
                && stocktake.getApprovedAt() != null;
        if (stocktake.getWorkflowInstanceId() == null && !directNoApproval) {
            throw new BusinessException(403,
                    "盘点调账必须经过 INVENTORY_ADJUSTMENT 工作流审批，无法直接调账")
                    .withCode("WORKFLOW_BYPASS_FORBIDDEN")
                    .withHint("请先通过工作流提交审批");
        }

        // 幂等防重
        if (stocktake.getStatus() == FactoryStocktake.Status.APPLIED) {
            throw new BusinessException(409,
                    "盘点任务已于 " + stocktake.getAppliedAt() + " 生效，请勿重复操作")
                    .withCode("ALREADY_APPLIED")
                    .withHint("查看已生效记录");
        }
        assertStatus(stocktake, FactoryStocktake.Status.APPROVED, "生效");

        // 复用 apply() 的库存调整逻辑
        apply(stocktakeId, stocktake.getFactoryId(), null);
    }

    // -------------------------------------------------------
    // private helpers
    // -------------------------------------------------------

    /**
     * 委外仓 (委外厂手里的料) 不能盘点: 盘点生效直接平移 receiptQuantity, 会绕过委外单的发料 / 退料 / 损耗,
     * 委外结存与委外单对不上 (#1723 复审 低5)。委外厂的料差异请在委外单上退料或登记损耗。
     */
    private static void rejectOutsourceBatches(List<MaterialBatch> batches) {
        if (batches != null && batches.stream()
                .anyMatch(com.cretas.aims.service.quality.release.MaterialBatchHoldService::isOutsourceBatch)) {
            throw new BusinessException(409, "委外仓是委外厂手里的料, 不能盘点; 差异请到委外单上退料或登记损耗")
                    .withCode("STOCKTAKE_OUTSOURCE_WAREHOUSE")
                    .withHint("到委外单上操作退料 / 损耗");
        }
    }

    private List<MaterialBatch> resolveOpeningBatchScope(String factoryId, String warehouseId,
            List<String> requestedBatchIds, List<MaterialBatch> warehouseBatches) {
        if (requestedBatchIds == null || requestedBatchIds.isEmpty()) {
            throw new BusinessException(400, "OPENING 盘点必须明确选择至少一个库存批次")
                    .withCode("STOCKTAKE_OPENING_BATCH_SCOPE_INVALID");
        }
        List<String> normalizedIds = new ArrayList<>(requestedBatchIds.size());
        for (String requestedId : requestedBatchIds) {
            if (requestedId == null || requestedId.isBlank() || !requestedId.equals(requestedId.trim())) {
                throw new BusinessException(400, "OPENING 盘点批次范围必须是非空且唯一的真实批次 ID")
                        .withCode("STOCKTAKE_OPENING_BATCH_SCOPE_INVALID");
            }
            normalizedIds.add(requestedId);
        }
        if (normalizedIds.stream().distinct().count() != normalizedIds.size()) {
            throw new BusinessException(400, "OPENING 盘点批次范围必须是非空且唯一的真实批次 ID")
                    .withCode("STOCKTAKE_OPENING_BATCH_SCOPE_INVALID");
        }

        Map<String, MaterialBatch> batchesById = warehouseBatches.stream()
                .filter(batch -> batch != null && !batch.isDeleted())
                .filter(batch -> factoryId.equals(batch.getFactoryId()))
                .filter(batch -> warehouseId.equals(batch.getWarehouseId()))
                .collect(Collectors.toMap(MaterialBatch::getId, batch -> batch, (left, right) -> left));
        if (normalizedIds.stream().anyMatch(id -> !batchesById.containsKey(id))) {
            throw new BusinessException(409, "OPENING 盘点批次必须全部属于当前工厂和仓库且仍有效")
                    .withCode("STOCKTAKE_OPENING_BATCH_SCOPE_INVALID")
                    .withHint("请刷新当前仓库库存后重新选择期初导入行");
        }
        return normalizedIds.stream().map(batchesById::get).toList();
    }

    /**
     * 🔴🔒🔒 生产仓延迟扣减盲区 (2026-07-04): 逐批查未小结报工消耗量 (报工写未结
     * MaterialConsumption 但不即时扣 usedQuantity, 小结才扣)。返回 batchId → Σ未结消耗量,
     * 无未结消耗的批次不在 map 中 (调用方 {@link #physicalShelf} 按 0 处理 → 口径不变)。
     * 空/全 null 输入短路返回空 map, 不打无谓 SQL。谓词与 #1215 关单守卫同源, 继承其正确域。
     */
    private Map<String, BigDecimal> loadUnsettledByBatch(String factoryId, List<String> batchIds) {
        Map<String, BigDecimal> map = new java.util.HashMap<>();
        if (batchIds == null || batchIds.isEmpty()) {
            return map;
        }
        List<String> ids = batchIds.stream()
                .filter(java.util.Objects::nonNull)
                .distinct()
                .collect(Collectors.toList());
        if (ids.isEmpty()) {
            return map;
        }
        for (Object[] row : materialConsumptionRepo.sumUnsettledConsumptionGroupedByBatch(factoryId, ids)) {
            if (row == null || row.length < 2 || row[0] == null) {
                continue;
            }
            map.put((String) row[0], toBigDecimal(row[1]));
        }
        return map;
    }

    /**
     * 货架实物量 = max(0, physical − 未结报工消耗)。clamp 到 0 防超投场景 (未结消耗 > physical,
     * 小结本身会 BATCH_INSUFFICIENT 拦) 下算出负账面 → 反被仓管数 0 误判为假盘盈。unsettled=null → 减 0。
     */
    private static BigDecimal physicalShelf(BigDecimal physical, BigDecimal unsettled) {
        BigDecimal p = physical != null ? physical : BigDecimal.ZERO;
        BigDecimal u = unsettled != null ? unsettled : BigDecimal.ZERO;
        BigDecimal shelf = p.subtract(u);
        return shelf.signum() < 0 ? BigDecimal.ZERO : shelf;
    }

    /** SUM(BigDecimal) 聚合结果类型 driver 可能返 BigDecimal/别的 Number, 统一转 BigDecimal (不丢精度)。 */
    private static BigDecimal toBigDecimal(Object v) {
        if (v == null) {
            return BigDecimal.ZERO;
        }
        if (v instanceof BigDecimal) {
            return (BigDecimal) v;
        }
        return new BigDecimal(v.toString());
    }

    private FactoryStocktake findAndValidate(String stocktakeId, String factoryId) {
        FactoryStocktake stocktake = stocktakeRepo.findById(stocktakeId)
                .orElseThrow(() -> new BusinessException(404, "盘点任务不存在: " + stocktakeId));
        if (!factoryId.equals(stocktake.getFactoryId())) {
            throw new BusinessException(403, "无权操作该盘点任务");
        }
        return stocktake;
    }

    private FactoryStocktake findAndValidateForUpdate(String stocktakeId, String factoryId) {
        return stocktakeRepo.findByIdAndFactoryIdForUpdate(stocktakeId, factoryId)
                .orElseThrow(() -> new BusinessException(404,
                        "盘点任务不存在或不属于当前工厂: " + stocktakeId));
    }

    private void assertStatus(FactoryStocktake stocktake, FactoryStocktake.Status expected, String action) {
        if (stocktake.getStatus() != expected) {
            throw new BusinessException(409,
                    "当前盘点任务状态 [" + stocktake.getStatus() + "] 不支持操作 [" + action + "]，需要状态: " + expected);
        }
    }

    private void assertNotApplied(FactoryStocktake stocktake) {
        if (stocktake.getStatus() == FactoryStocktake.Status.APPLIED) {
            throw new BusinessException(409,
                    "盘点任务已于 " + stocktake.getAppliedAt() + " 生效，无法修改")
                    .withCode("ALREADY_APPLIED");
        }
    }

    @Override
    @Transactional(readOnly = true)
    public List<ByproductCreditDTO> listByproductCredits(String stocktakeId, String factoryId) {
        findAndValidate(stocktakeId, factoryId);
        List<FactoryStocktakeItem> items = stocktakeItemRepo.findByStocktakeId(stocktakeId);
        List<ByproductCreditDTO> result = new ArrayList<>();
        for (FactoryStocktakeItem item : items) {
            MaterialBatch batch = materialBatchRepo
                    .findByIdAndFactoryId(item.getMaterialBatchId(), factoryId).orElse(null);
            // 只挑副产批次 —— byproductSourceReportId 非 null 是唯一判据 (Task 2/4 定的)
            if (batch == null || batch.getByproductSourceReportId() == null) continue;
            result.add(toByproductCredit(batch, item.getActualQty()));
        }
        return result;
    }

    @Override
    @Transactional
    public ByproductCreditDTO confirmByproductPrice(String stocktakeId, String factoryId,
            String batchId, BigDecimal unitPrice, Long userId) {
        FactoryStocktake stocktake = findAndValidate(stocktakeId, factoryId);
        // 已过账的盘点单不再让人改单价 —— 抵扣额已经进过成本, 改了会和已出的数字对不上。
        if (stocktake.getStatus() == FactoryStocktake.Status.APPLIED) {
            throw new BusinessException(409, "盘点单已过账，不能再修改副产单价");
        }
        // 禁降级: null 不是「确认为 0」, 必须由调用方明确给值
        if (unitPrice == null) {
            throw new BusinessException(400, "请填写副产单价；未确认请不要提交");
        }
        // 0 允许 (「确认这批不值钱」是真实结论); 负数不允许 —— 那会凭空抬高主产品成本
        if (unitPrice.compareTo(BigDecimal.ZERO) < 0) {
            throw new BusinessException(400, "副产单价不能为负");
        }
        // fail-closed 三连: 属于本工厂 / 是副产批次 / 在这张盘点单里
        FactoryStocktakeItem item = stocktakeItemRepo.findByStocktakeId(stocktakeId).stream()
                .filter(row -> batchId.equals(row.getMaterialBatchId()))
                .findFirst()
                .orElseThrow(() -> new BusinessException(404, "该批次不在本次盘点范围内"));
        MaterialBatch batch = materialBatchRepo.findByIdAndFactoryId(batchId, factoryId)
                .orElseThrow(() -> new BusinessException(404, "副产批次不存在或不属于当前工厂"));
        if (batch.getByproductSourceReportId() == null) {
            throw new BusinessException(400, "该批次不是副产批次，不能确认副产单价");
        }

        batch.setByproductUnitPrice(unitPrice);
        batch.setByproductPriceConfirmedAt(LocalDateTime.now());
        batch.setByproductPriceConfirmedBy(userId);
        materialBatchRepo.save(batch);
        log.info("副产单价已确认 stocktakeId={} batchId={} unitPrice={} by={}",
                stocktakeId, batchId, unitPrice, userId);
        return toByproductCredit(batch, item.getActualQty());
    }

    /**
     * 组装一行副产抵扣。
     *
     * <p>🔴 抵扣额走 {@code ByproductCreditService.creditOf} 这个<b>唯一入口</b>, 基数是
     * <b>盘点重量</b>而非报工重量 —— 盘点以实物为准 (Steve 2026-07-31)。任一入参为 null
     * 时它返回 null 而不是 0, 这里原样透传, 不臆造。</p>
     */
    private ByproductCreditDTO toByproductCredit(MaterialBatch batch, BigDecimal stocktakeQty) {
        BigDecimal reported = batch.getReceiptQuantity();
        BigDecimal difference = (stocktakeQty == null || reported == null)
                ? null
                : stocktakeQty.subtract(reported);
        boolean confirmed = batch.getByproductUnitPrice() != null
                && batch.getByproductPriceConfirmedAt() != null;
        return ByproductCreditDTO.builder()
                .batchId(batch.getId())
                .batchNumber(batch.getBatchNumber())
                .materialTypeId(batch.getMaterialTypeId())
                // 查不到就是 null —— 不拿 id 冒充名称
                .materialName(rawMaterialTypeRepo.findById(batch.getMaterialTypeId())
                        .map(RawMaterialType::getName).orElse(null))
                .unit(batch.getQuantityUnit())
                .sourceReportId(batch.getByproductSourceReportId())
                .reportedQuantity(reported)
                .stocktakeQuantity(stocktakeQty)
                .differenceQuantity(difference)
                .unitPrice(batch.getByproductUnitPrice())
                .priceConfirmedAt(batch.getByproductPriceConfirmedAt())
                .priceConfirmedBy(batch.getByproductPriceConfirmedBy())
                // 未确认时不参与抵扣: 有价无时间 = 参考价, creditOf 只认已确认的价
                .credit(ByproductCreditService.creditOf(
                        stocktakeQty, confirmed ? batch.getByproductUnitPrice() : null))
                .creditStatus(confirmed ? "CONFIRMED" : "PENDING")
                .build();
    }

    private String generateStocktakeNo(String factoryId) {
        String month = YearMonth.now().format(DateTimeFormatter.ofPattern("yyyyMM"));
        return "ST-" + month + "-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }
}

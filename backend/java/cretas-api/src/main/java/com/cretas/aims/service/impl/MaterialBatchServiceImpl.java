package com.cretas.aims.service.impl;

import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.dto.common.PageRequest;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.material.ConvertToFrozenRequest;
import com.cretas.aims.dto.material.UndoFrozenRequest;
import com.cretas.aims.dto.material.CreateMaterialBatchRequest;
import com.cretas.aims.dto.material.UpdateMaterialBatchRequest;
import com.cretas.aims.dto.material.MaterialBatchDTO;
import com.cretas.aims.dto.material.MaterialBatchListFilter;
import com.cretas.aims.dto.material.MaterialBatchExportDTO;
import com.cretas.aims.dto.material.MaterialStockSummaryDTO;
import com.cretas.aims.utils.ExcelUtil;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.MaterialBatchAdjustment;
import com.cretas.aims.entity.material.MaterialBatchDateCorrection;
import com.cretas.aims.entity.MaterialConsumption;
import com.cretas.aims.entity.ProductionPlanBatchUsage;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.ResourceNotFoundException;
import com.cretas.aims.mapper.MaterialBatchMapper;
import com.cretas.aims.repository.MaterialBatchAdjustmentRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.ProductionPlanBatchUsageRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.SupplierRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.bom.BomRecipeItemRepository;
import com.cretas.aims.entity.bom.BomRecipe;
import com.cretas.aims.repository.factory.FactoryMaterialRequisitionRepository;
import com.cretas.aims.repository.inventory.PurchaseReceiveRecordRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import org.springframework.beans.factory.annotation.Autowired;
import com.cretas.aims.security.DataScopeContext;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.utils.SecurityUtils;
import com.cretas.aims.service.FuturePlanMatchingService;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.annotation.DataScope;
import com.cretas.aims.service.rules.annotation.RuleEvaluate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.dao.DataIntegrityViolationException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 原材料批次服务实现
 *
 * <p>本服务类负责原材料批次相关的所有业务逻辑处理，包括批次创建、更新、查询、FIFO出库、过期处理等核心功能。</p>
 *
 * <h3>核心功能模块</h3>
 * <ol>
 *   <li><b>批次管理</b>
 *     <ul>
 *       <li>创建批次：入库操作，自动生成批次号，计算到期日期</li>
 *       <li>更新批次：修改批次信息（仅限可用状态）</li>
 *       <li>删除批次：删除未使用的批次</li>
 *       <li>查询批次：支持多种条件查询和分页</li>
 *     </ul>
 *   </li>
 *   <li><b>库存管理</b>
 *     <ul>
 *       <li>FIFO出库：按先进先出原则推荐出库批次</li>
 *       <li>批次预留：为生产计划预留原材料</li>
 *       <li>批次使用：记录原材料使用，更新数量</li>
 *       <li>数量调整：调整批次数量（如损耗、盘点等）</li>
 *     </ul>
 *   </li>
 *   <li><b>过期管理</b>
 *     <ul>
 *       <li>过期检测：自动检测即将过期和已过期的批次</li>
 *       <li>过期处理：批量更新过期批次状态</li>
 *       <li>预警提醒：提供过期预警功能</li>
 *     </ul>
 *   </li>
 *   <li><b>统计分析</b>
 *     <ul>
 *       <li>库存统计：统计库存数量、价值等</li>
 *       <li>低库存预警：检测低于安全库存的材料</li>
 *       <li>使用历史：记录批次使用历史</li>
 *     </ul>
 *   </li>
 * </ol>
 *
 * <h3>业务规则</h3>
 * <ul>
 *   <li><b>批次号生成</b>：自动生成唯一批次号，格式：MT-YYYYMMDD-XXXX</li>
 *   <li><b>到期日期计算</b>：如果未提供，根据原材料类型的保质期自动计算</li>
 *   <li><b>数量管理</b>：可用数量 = 入库数量 - 已用数量 - 预留数量</li>
 *   <li><b>状态流转</b>：AVAILABLE -> RESERVED -> IN_USE -> DEPLETED</li>
 *   <li><b>FIFO原则</b>：出库时优先使用最早入库的批次</li>
 *   <li><b>权限控制</b>：所有操作都基于工厂ID进行数据隔离</li>
 * </ul>
 *
 * <h3>事务管理</h3>
 * <p>关键业务方法使用@Transactional注解，确保数据一致性：</p>
 * <ul>
 *   <li>创建、更新、删除操作：使用@Transactional确保原子性</li>
 *   <li>数量调整：使用@Transactional确保数量计算的准确性</li>
 *   <li>批量操作：使用@Transactional确保批量操作的一致性</li>
 * </ul>
 *
 * <h3>异常处理</h3>
 * <ul>
 *   <li><b>ResourceNotFoundException</b>：当查询的资源不存在时抛出</li>
 *   <li><b>BusinessException</b>：当业务规则不满足时抛出（如数量不足、状态不允许等）</li>
 *   <li><b>IllegalArgumentException</b>：当参数不合法时抛出</li>
 * </ul>
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2025-01-09
 * @see MaterialBatchService 服务接口
 * @see MaterialBatchRepository 数据访问层
 * @see MaterialBatch 实体类
 */
@Service
public class MaterialBatchServiceImpl implements MaterialBatchService {
    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.service.material.MaterialPreviewPrices previewPrices;

    // Reservation consumes availability. Converting reservations to usage leaves availability unchanged.
    private static MaterialBatchStatus reservationStatus(MaterialBatchStatus prior, BigDecimal available,
                                                         BigDecimal pendingConsumption) {
        return available.signum() == 0 && pendingConsumption.signum() == 0 ? MaterialBatchStatus.DEPLETED : prior;
    }

    private static BigDecimal consumptionPrice(MaterialBatch batch) {
        return batch.getUnitPrice() != null ? batch.getUnitPrice() : BigDecimal.ZERO;
    }

    /** Project only whitelisted fields. Never mutate a managed entity, even in a read-only transaction. */
    @Override
    @Transactional(readOnly = true)
    public Map<String, Object> previewChange(String factoryId, String batchId, PreviewOperation operation,
            BigDecimal quantity, String planId, Long actor, String reason, UpdateMaterialBatchRequest update) {
        MaterialBatch batch = materialBatchRepository.findByIdAndFactoryId(batchId, factoryId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次", "id", batchId));
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, batch.getCreatedBy(), "material_batches");
        RawMaterialType type = materialTypeRepository.findByIdAndFactoryId(batch.getMaterialTypeId(), factoryId)
                .orElseThrow(() -> new BusinessException("原料类型不存在"));
        var before = new LinkedHashMap<String, Object>();
        before.put("batchId", batchId);
        before.put("batchNumber", batch.getBatchNumber());
        before.put("materialName", type.getName());
        before.put("unit", batch.getQuantityUnit() == null ? type.getUnit() : batch.getQuantityUnit());
        before.put("status", batch.getStatus());
        before.put("receiptQuantity", batch.getReceiptQuantity());
        before.put("reservedQuantity", batch.getReservedQuantity());
        before.put("usedQuantity", batch.getUsedQuantity());
        before.put("availableQuantity", batch.getRemainingQuantity());
        var after = new LinkedHashMap<>(before);
        BigDecimal available = batch.getRemainingQuantity();
        BigDecimal reserved = batch.getReservedQuantity();
        switch (operation) {
            case UPDATE -> {
                runConfiguredValidation(factoryId, "UPDATE", Map.of("batchId", batchId,
                        "quantity", BigDecimal.ZERO, "materialTypeId", ""));
                if (batch.getStatus() != MaterialBatchStatus.AVAILABLE) {
                    throw new BusinessException(409, "只能修改可用状态的批次")
                            .withHint(ErrorMessages.text("illegalState.hint"));
                }
                before.put("storageLocation", batch.getStorageLocation());
                before.put("notes", batch.getNotes());
                after.put("storageLocation", update.getStorageLocation() == null ? batch.getStorageLocation()
                        : locationCatalog.requireConfiguredLocation(factoryId, update.getStorageLocation()));
                after.put("notes", update.getNotes() == null ? batch.getNotes() : update.getNotes());
            }
            case ADJUST -> {
                com.cretas.aims.service.quality.release.MaterialBatchHoldService.assertNotOutsourceQuantityEdit(batch);
                if (quantity == null || quantity.signum() < 0) throw new IllegalArgumentException("调整数量不能为负数");
                BigDecimal target = quantity.setScale(6, RoundingMode.HALF_UP);
                BigDecimal delta = target.subtract(available);
                after.put("availableQuantity", target);
                after.put("receiptQuantity", batch.getReceiptQuantity().add(delta));
                var adjustment = new LinkedHashMap<String, Object>();
                adjustment.put("quantity", delta.abs());
                adjustment.put("reason", reason);
                adjustment.put("adjustedBy", actor);
                adjustment.put("adjustmentType", delta.signum() > 0 ? "INCREASE" : "DECREASE");
                after.put("adjustment", adjustment);
            }
            case RESERVE, RELEASE, CONSUME -> {
                String verb = switch (operation) {
                    case RESERVE -> "预留";
                    case RELEASE -> "释放";
                    default -> "消耗";
                };
                if (quantity == null || quantity.signum() <= 0) throw new IllegalArgumentException(verb + "数量必须大于0");
                if (operation == PreviewOperation.RESERVE && (planId == null || planId.isBlank())) {
                    throw new IllegalArgumentException("预留需要生产计划编号");
                }
                if (planId != null && !planId.isBlank() && productionPlanRepository.findById(planId)
                        .filter(p -> factoryId.equals(p.getFactoryId())).isEmpty()) {
                    throw new BusinessException(404, "生产计划不存在: " + planId);
                }
                if (operation != PreviewOperation.RELEASE) {
                    validateProductionPlanRef(planId);
                    assertMaterialBatchUsable(batch);
                    assertIssuable(factoryId, batch, planId);
                }
                before.put("productionPlanId", planId);
                after.put("productionPlanId", planId);
                after.put("quantity", quantity);
                if (operation == PreviewOperation.RESERVE) {
                    if (available.compareTo(quantity) < 0) throw new BusinessException(409, "批次剩余数量不足以预留")
                            .withHint(ErrorMessages.text("material.previewStockHint"));
                    after.put("reservedQuantity", reserved.add(quantity));
                    after.put("availableQuantity", available.subtract(quantity));
                    after.put("status", reservationStatus(batch.getStatus(), available.subtract(quantity), BigDecimal.ZERO));
                    after.put("newPlanUsage", Map.of("plannedQuantity", quantity, "reservedQuantity", quantity,
                            "usedQuantity", BigDecimal.ZERO));
                } else {
                    boolean consume = operation == PreviewOperation.CONSUME;
                    if (consume) runConfiguredValidation(factoryId, "CONSUME", Map.of("batchId", batchId, "quantity", quantity));
                    if (reserved.compareTo(quantity) < 0) throw new BusinessException(409, "预留数量不足以" + verb)
                            .withHint(ErrorMessages.text("material.previewStockHint"));
                    after.put("reservedQuantity", reserved.subtract(quantity));
                    if (consume) {
                        batch.assertConsumptionInvariant();
                        after.put("usedQuantity", batch.getUsedQuantity().add(quantity));
                        var prices = previewPrices.forActor(factoryId, actor);
                        BigDecimal price = consumptionPrice(batch);
                        before.put("unitPrice", prices.display(price));
                        after.put("consumption", Map.of("quantity", quantity, "recordedBy", actor,
                                "unitPrice", prices.display(price), "totalCost", prices.display(quantity.multiply(price)),
                                "sourceType", planId == null ? "MANUAL_ISSUE" : "PRODUCTION_ISSUE"));
                        after.put("status", reservationStatus(batch.getStatus(), available, reserved.subtract(quantity)));
                    } else {
                        after.put("availableQuantity", available.add(quantity));
                        if (batch.getStatus() == MaterialBatchStatus.DEPLETED && available.add(quantity).signum() > 0) {
                            after.put("status", com.cretas.aims.service.quality.release.MaterialQcRejectionGuard
                                    .statusWhenRestored(qcReleaseRecordRepository, processTimeLimitEventRepository, batch));
                        }
                    }
                    productionPlanBatchUsageRepository.findByProductionPlanIdAndMaterialBatchId(planId, batchId)
                            .ifPresent(usage -> {
                                BigDecimal left = usage.getReservedQuantity().subtract(quantity);
                                before.put("planUsage", Map.of("id", usage.getId(), "reservedQuantity",
                                        usage.getReservedQuantity(), "usedQuantity", usage.getUsedQuantity()));
                                after.put("planUsage", !consume && left.signum() <= 0
                                        ? Map.of("id", usage.getId(), "deleted", true)
                                        : Map.of("id", usage.getId(), "reservedQuantity", left, "usedQuantity",
                                                consume ? usage.getUsedQuantity().add(quantity) : usage.getUsedQuantity()));
                            });
                }
            }
        }
        return Map.of("status", "PREVIEW", "currentValues", before, "newValues", after,
                "message", "请核对原料批次和变更明细，确认后执行。");
    }
    private static final Logger log = LoggerFactory.getLogger(MaterialBatchServiceImpl.class);
    private static final String SOURCE_DOC_REQUIRED_MESSAGE =
            "创建批次必须指定来源单据(采购入库/退货/盘点),仓库无单不可建库存";
    private static final String SOURCE_DOC_REQUIRED_HINT =
            "请从采购入库、退货入库或盘点单发起；历史数据或批量迁移请走 LEGACY_IMPORT 并申请 inventory:legacy_import 授权";
    private static final String LEGACY_IMPORT_SOURCE_DOC_TYPE = "LEGACY_IMPORT";
    private static final String LEGACY_IMPORT_PERMISSION = "inventory:legacy_import";
    public static final String CUSTOMER_MATERIAL_RECEIPT_SOURCE_DOC_TYPE = "CUSTOMER_MATERIAL_RECEIPT";
    /**
     * 期初建账 (opening inventory onboarding) 来源单据类型。建账时凭空建立起始库存,
     * <b>不产生应付账款</b> (与采购入库 PURCHASE_RECEIVE 相反) —— 期初存货的对方科目是
     * 实收资本 (4001), 不是供应商应付 (2202)。会计过账由 OpeningInventoryService 单独完成
     * (借 1403 原材料 / 贷 4001 实收资本)。此处只把 OPENING 列入 createMaterialBatch 的
     * <b>no-AP allowlist</b>: 即使经 createMaterialBatch 建 OPENING 批次也绝不触发 recordPayable。
     */
    private static final String OPENING_SOURCE_DOC_TYPE = "OPENING";

    private final MaterialBatchRepository materialBatchRepository;
    private final MaterialBatchAdjustmentRepository materialBatchAdjustmentRepository;
    private final RawMaterialTypeRepository materialTypeRepository;
    private final MaterialBatchMapper materialBatchMapper;
    /** 储存位置是受控词表 —— 判据只有一份, 见 WarehouseLocationCatalog。
     *  ⚠️ 用字段注入而不是构造器注入: 这几个类在测试里被直接 new 42 处,
     *  改构造器签名会一次打断全部, 与本次改动无关。 */
    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.service.warehouse.WarehouseLocationCatalog locationCatalog;

    /**
     * 批次挂源头个体前的校验(本厂/未撤销 + 锁个体行)。必注入 —— null 时只要请求带了
     * sourceIndividualId 就拒绝(fail closed), ⛔ 不当「不校验」放过去。
     */
    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.service.source.SourceIndividualService sourceIndividualService;

    /** 抽样消耗流水; required=false 仅为手工构造的单测。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.quality.QcSampleStockMovementRepository sampleMovementRepository;

    private final MaterialConsumptionRepository materialConsumptionRepository;
    private final ProductionPlanBatchUsageRepository productionPlanBatchUsageRepository;
    private final ExcelUtil excelUtil;
    private final FuturePlanMatchingService futurePlanMatchingService;

    @Autowired
    private SupplierRepository supplierRepository;

    @Autowired(required = false)
    private PurchaseReceiveRecordRepository purchaseReceiveRecordRepository;

    /**
     * 入库日期更正台账 (2026-08-20)。
     *
     * <p>⛔ 刻意<b>不是</b> {@code required = false}: 本类里其它 optional 依赖 null 时是
     * fail-open(跳过一道校验), 而这个 null 意味着<b>改了不留痕</b> —— 那正是本轮要消灭的东西。
     * required=true 让缺 bean 在启动时就炸, 而不是在某次更正时安静地少写一行审计。
     */
    @Autowired
    private com.cretas.aims.repository.material.MaterialBatchDateCorrectionRepository
            materialBatchDateCorrectionRepository;

    @Autowired
    private com.cretas.aims.repository.material.MaterialBatchCostCorrectionRepository
            materialBatchCostCorrectionRepository;

    /**
     * 质检放行记录 (D-S411-04 M2): 改批次状态前查这批原料是否已被质检判定不合格。
     * 必注入 —— null 不能当「没判过」放过去。
     */
    @Autowired
    private com.cretas.aims.repository.quality.QcReleaseRecordRepository qcReleaseRecordRepository;

    /** 工序超时复检判废 (缺口 14) 也是「判了不合格」: 与质检放行记录一起进 MaterialQcRejectionGuard。必注入。 */
    @Autowired
    private com.cretas.aims.repository.foodsafety.ProcessTimeLimitEventRepository processTimeLimitEventRepository;

    /** 更正原因落库列是 varchar(255) —— 与 material_batch_adjustments.reason 对齐。 */
    private static final int CORRECTION_REASON_MAX_LENGTH = 255;

    /**
     * 校验 MaterialConsumption.productionPlanId 前置存在性 (optional — null → fail-open,
     * 与本类既有的 purchaseReceiveRecordRepository 约定一致)。
     */
    @Autowired(required = false)
    private com.cretas.aims.repository.ProductionPlanRepository productionPlanRepository;
    @Autowired(required = false)
    private FactoryMaterialRequisitionRepository factoryMaterialRequisitionRepository;
    @Autowired(required = false)
    private SalesOrderRepository salesOrderRepository;
    @Autowired(required = false)
    private PermissionService permissionService;
    @Autowired(required = false)
    private UserRepository userRepository;
    /** Canvas V2: DB-driven validation rules */
    @Autowired(required = false)
    private com.cretas.aims.engine.ValidationRuleEvaluator validationRuleEvaluator;

    /** Round 9 Fix (R8-α Gap #3): Canvas dynamic field persistence. */
    @Autowired(required = false)
    private com.cretas.aims.engine.DynamicFieldService dynamicFieldService;

    /**
     * Round 10 Task 3 — 3rd hook of Canvas Integration Template for material_batch.
     * Publishes MaterialBatchCreatedEvent so factory-configured trigger chains on the
     * material_batch module can react to all batch sources (not just purchase receive).
     */
    @Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher applicationEventPublisher;

    /** 纪律排查 A3: 放行闸 + 放行台账。未装配时任何放行都拒绝 (fail-closed), 不构成放行的改状态不受影响。 */
    @Autowired(required = false)
    private com.cretas.aims.service.discipline.MaterialBatchReleaseGuard materialBatchReleaseGuard;

    /** D1 双仓流转 (2026-05-10 spec, PR #309 A1=A) — 入库默认 WH-LOG. */
    @Autowired
    private com.cretas.aims.service.factory.WarehouseResolver warehouseResolver;

    /**
     * SP7 §3.3 仓库库存守卫 (W1 红线 #03): 入库前校验仓库类型 ↔ 物料大类匹配.
     * 仓管员无库存自主权 — 不能往错类型仓库收货.
     * optional + fail-open: 守卫对 legacy (LOGISTICS/WORKSHOP/null) 仓库自动放行,
     * 仅对已设阶段语义类型 (RAW/WIP/FINISHED/SALTED) 的仓库强制约束,
     * 防止误拦 F006 现有 legacy 仓库入库.
     */
    @Autowired(required = false)
    private com.cretas.aims.service.factory.WarehouseInventoryGuardService warehouseInventoryGuardService;

    /** T159-B R4: 写入时维度单位校验 (optional — null → fail-open). */
    @Autowired(required = false)
    private com.cretas.aims.service.uom.MaterialUomConverter materialUomConverter;

    @Autowired(required = false)
    private UnitContractService unitContractService;

    /** Rebuilds weighted-average cost after normalizing every stock layer to the material master unit. */
    @Autowired(required = false)
    private com.cretas.aims.service.inventory.cost.MaterialMovingAverageCalculator materialMovingAverageCalculator;

    /** Sprint 6 W2-B: 数据权限解析器 (optional). */
    @Autowired(required = false)
    private DataScopeResolver dataScopeResolver;

    /** BOM 过滤 (领料批次防呆, T-BOM-FILTER): 取 BOM 明细原料类型列表. */
    @Autowired
    private BomRecipeItemRepository bomRecipeItemRepository;

    /** C-074/C-075/X-10: 补录时效锁 — T-3 及更早拒绝 (optional, fail-open 向后兼容). */
    @Autowired(required = false)
    private com.cretas.aims.util.BackdateWindowValidator backdateWindowValidator;

    @Autowired
    private InventoryLowStockEventPublisher inventoryLowStockEventPublisher;

    /** #1844 L-d: 解除来源个体挂载的留痕 (同事务写, 写不进去就回滚)。 */
    @Autowired(required = false)
    private com.cretas.aims.repository.datacenter.OperationLogRepository operationLogRepository;

    /**
     * 一物一码 (转录 6.9 行62/68/105): 批次号由编码规则原子序号系统生成, 不手填防重码。
     * optional + fail-open: 无 EncodingRule 配置时回退到默认 MB-{FACTORY}-{YYYYMMDD}-{SEQ} 格式
     * (见 generateUniqueBatchNumber), 不阻断入库。
     */
    @Autowired(required = false)
    private com.cretas.aims.service.EncodingRuleService encodingRuleService;

    // Manual constructor (Lombok @RequiredArgsConstructor not working)
    public MaterialBatchServiceImpl(
            MaterialBatchRepository materialBatchRepository,
            MaterialBatchAdjustmentRepository materialBatchAdjustmentRepository,
            RawMaterialTypeRepository materialTypeRepository,
            MaterialBatchMapper materialBatchMapper,
            MaterialConsumptionRepository materialConsumptionRepository,
            ProductionPlanBatchUsageRepository productionPlanBatchUsageRepository,
            ExcelUtil excelUtil,
            FuturePlanMatchingService futurePlanMatchingService) {
        this.materialBatchRepository = materialBatchRepository;
        this.materialBatchAdjustmentRepository = materialBatchAdjustmentRepository;
        this.materialTypeRepository = materialTypeRepository;
        this.materialBatchMapper = materialBatchMapper;
        this.materialConsumptionRepository = materialConsumptionRepository;
        this.productionPlanBatchUsageRepository = productionPlanBatchUsageRepository;
        this.excelUtil = excelUtil;
        this.futurePlanMatchingService = futurePlanMatchingService;
    }

    /** Resolve the current inventory row scope and reject a path factory mismatch. */
    private DataScopeContext inventoryScope(String factoryId) {
        var actor = com.cretas.aims.security.AuthenticatedActor.fromCurrentRequest().orElse(null);
        if (actor != null) {
            if (actor.hasFactoryBypass()) return DataScopeContext.builder().userId(actor.id())
                    .factoryId(factoryId).roleCode(actor.role()).scope(com.cretas.aims.entity.enums.DataScope.ALL).column("created_by").build();
            if (actor.isPlatformAdmin() || !factoryId.equals(actor.factoryId()))
                throw new AccessDeniedException("Inventory factory does not match authenticated identity");
        } else if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes() != null) {
            throw new AccessDeniedException("Authenticated inventory identity is required");
        }
        DataScopeContext context = DataScopeContext.current();
        if (context == null && SecurityUtils.currentUserId() != null) {
            if (dataScopeResolver == null) {
                throw new AccessDeniedException("Unable to resolve authenticated data scope");
            }
            context = dataScopeResolver.resolve(SecurityUtils.currentUserId());
            if (context == null) {
                throw new AccessDeniedException("Unable to resolve authenticated data scope");
            }
        }
        if (context == null) {
            throw new AccessDeniedException("Authenticated inventory context is required");
        }
        if (context.getScope() == null) {
            throw new AccessDeniedException("Authenticated inventory scope is required");
        }
        if (context.getFactoryId() == null || context.getFactoryId().isBlank()) {
            throw new AccessDeniedException("Authenticated inventory factory is required");
        }
        if (!context.getFactoryId().equals(factoryId)) {
            throw new AccessDeniedException("Inventory factory does not match authenticated factory");
        }
        return context;
    }

    /** Return null for explicit ALL/no context, a creator list for row-scoped users, or empty for CUSTOM. */
    private List<Long> inventoryCreatorIds(String factoryId) {
        return inventoryCreatorIds(inventoryScope(factoryId));
    }

    private List<Long> inventoryCreatorIds(DataScopeContext context) {
        if (context == null || !context.isFiltered()) {
            return null;
        }
        if (context.getScope() == com.cretas.aims.entity.enums.DataScope.CUSTOM) {
            return Collections.emptyList();
        }
        if (context.getUserId() == null) {
            return Collections.emptyList();
        }
        if (context.getScope() == com.cretas.aims.entity.enums.DataScope.SELF) {
            return List.of(context.getUserId());
        }
        if (context.getScope() == com.cretas.aims.entity.enums.DataScope.SELF_AND_BELOW
                || context.getScope() == com.cretas.aims.entity.enums.DataScope.DEPT_AND_BELOW) {
            List<Long> chain = dataScopeResolver == null
                    ? List.of(context.getUserId())
                    : dataScopeResolver.resolveCreatedByChain(context);
            return chain == null || chain.isEmpty()
                    ? List.of(context.getUserId()) : chain;
        }
        return null;
    }

    private User authenticatedInventoryActor(String factoryId) {
        var typed = com.cretas.aims.security.AuthenticatedActor.fromCurrentRequest().orElse(null);
        if (typed != null && (typed.isPlatformAdmin() || !factoryId.equals(typed.factoryId())))
            throw new AccessDeniedException("Inventory actor does not belong to the requested factory");
        Long userId = typed == null ? SecurityUtils.currentUserId() : typed.id();
        if (userId == null || userRepository == null) {
            throw new AccessDeniedException("Authenticated inventory actor is required");
        }
        User actor = (typed == null ? userRepository.findById(userId)
                : userRepository.findByIdAndFactoryId(userId, typed.factoryId())).orElse(null);
        if (actor == null || actor.getFactoryId() == null || !factoryId.equals(actor.getFactoryId())) {
            throw new AccessDeniedException("Inventory actor does not belong to the requested factory");
        }
        return actor;
    }

    private void requireInventoryReadPermission(String factoryId) {
        var typed = com.cretas.aims.security.AuthenticatedActor.fromCurrentRequest().orElse(null);
        if (typed != null && typed.hasFactoryBypass()) return;
        User actor = authenticatedInventoryActor(factoryId);
        if (permissionService == null || !permissionService.hasAnyPermission(actor,
                "warehouse:read_write", "warehouse:read", "inventory:read_write", "inventory:read")) {
            throw new AccessDeniedException("Inventory read permission is required");
        }
    }

    private void requireProductionSelectionPermission(String factoryId) {
        var typed = com.cretas.aims.security.AuthenticatedActor.fromCurrentRequest().orElse(null);
        if (typed != null && typed.hasFactoryBypass()) return;
        User actor = authenticatedInventoryActor(factoryId);
        if (permissionService == null || !permissionService.hasAnyPermission(actor,
                "production:read_write", "production:read")) {
            throw new AccessDeniedException("Production read permission is required for BOM selection");
        }
    }

    private void runConfiguredValidation(String factoryId, String operation, java.util.Map<String, Object> context) {
        if (validationRuleEvaluator == null) return;
        try {
            validationRuleEvaluator.validate(factoryId, "material_batch", operation, context);
        } catch (com.cretas.aims.exception.BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Canvas validation non-blocking error: {}", e.getMessage());
        }
    }

    @Override
    @RuleEvaluate(value = "INVENTORY", target = "request")
    @Transactional
    public MaterialBatchDTO createMaterialBatch(String factoryId, CreateMaterialBatchRequest request, Long userId) {
        boolean freeGift = "FREE_GIFT".equals(request.getSourceDocType());
        if (request.getReceiptQuantity() == null || request.getReceiptQuantity().signum() <= 0) {
            throw new BusinessException(400, "入库数量必须大于0");
        }
        if (request.getTotalWeight() == null || request.getTotalWeight().signum() <= 0) {
            throw new BusinessException(400, "入库总重量必须大于0");
        }
        if (request.getTotalValue() == null || request.getTotalValue().signum() < 0
                || (!freeGift && request.getTotalValue().signum() == 0)) {
            throw new BusinessException(400, freeGift
                    ? "赠品入库总价值不能为负数"
                    : "采购等普通入库总价值必须大于0");
        }
        if (request.getUnitPrice() != null && request.getUnitPrice().signum() < 0) {
            throw new BusinessException(400, "单价不能为负数");
        }
        boolean keyedFreeGift = freeGift
                && ((request.getSourceLineNo() != null && !request.getSourceLineNo().isBlank())
                || (request.getSourceEventKey() != null && !request.getSourceEventKey().isBlank()));
        if (keyedFreeGift && ((request.getTotalValue() != null && request.getTotalValue().signum() != 0)
                || (request.getUnitPrice() != null && request.getUnitPrice().signum() != 0))) {
            throw new BusinessException(400, "带来源行幂等键的FREE_GIFT赠品入库必须保持总价值和单价为0");
        }
        if (!freeGift && request.getUnitPrice() != null && request.getUnitPrice().signum() == 0) {
            throw new BusinessException(400, "采购等普通入库单价必须大于0");
        }
        if (freeGift) {
            if (keyedFreeGift && (request.getSourceDocId() == null || request.getSourceDocId().isBlank()
                    || request.getSourceLineNo() == null || request.getSourceLineNo().isBlank())) {
                throw new BusinessException(400, "带来源行幂等键的赠品入库必须同时提供来源单据ID和来源行号");
            }
            if (supplierRepository == null
                    || supplierRepository.findByIdAndFactoryId(request.getSupplierId(), factoryId).isEmpty()) {
                throw new BusinessException(404, "供应商不存在或不属于当前工厂");
            }
        }
        if (keyedFreeGift) {
            // Serialize receipts for this material before either the idempotency lookup or
            // the cost-layer query: different source lines must not lose a WAC update.
            if (materialTypeRepository.lockByFactoryIdAndIdIn(factoryId,
                    List.of(request.getMaterialTypeId())).isEmpty()) {
                throw new BusinessException(404, "原材料不存在或不属于当前工厂");
            }
            if (request.getSourceDocId() == null || request.getSourceDocId().isBlank()
                    || request.getSourceLineNo() == null || request.getSourceLineNo().isBlank()) {
                throw new BusinessException(400, "赠品入库必须提供来源单据ID和来源行号");
            }
            request.setSourceEventKey(request.getSourceDocId() + "#line:" + request.getSourceLineNo());
            if (request.getSourceEventKey().length() > 64) {
                throw new BusinessException(400, "赠品来源单据ID和行号组合过长，无法建立幂等键");
            }
            if (supplierRepository == null
                    || supplierRepository.findByIdAndFactoryId(request.getSupplierId(), factoryId).isEmpty()) {
                throw new BusinessException(404, "供应商不存在或不属于当前工厂");
            }
            MaterialBatch existing = materialBatchRepository
                    .findByFactoryIdAndSourceDocTypeAndSourceEventKey(factoryId, "FREE_GIFT",
                            request.getSourceEventKey()).orElse(null);
            if (existing != null) {
                String expectedWarehouseId = request.getWarehouseId() != null && !request.getWarehouseId().isBlank()
                        ? request.getWarehouseId() : warehouseResolver.resolveLogisticsId(factoryId);
                BigDecimal expectedWeightPerUnit = request.getWeightPerUnit() != null
                        ? request.getWeightPerUnit()
                        : request.getTotalWeight().divide(request.getReceiptQuantity(), 4,
                                java.math.RoundingMode.HALF_UP);
                if (!Objects.equals(existing.getSourceDocId(), request.getSourceDocId())
                        || existing.getUnitPrice() == null || existing.getUnitPrice().signum() != 0
                        || !Objects.equals(existing.getMaterialTypeId(), request.getMaterialTypeId())
                        || !Objects.equals(existing.getSupplierId(), request.getSupplierId())
                        || !Objects.equals(existing.getWarehouseId(), expectedWarehouseId)
                        || !Objects.equals(existing.getReceiptDate(), request.getReceiptDate())
                        || !unitsEquivalent(factoryId, existing.getQuantityUnit(), request.getQuantityUnit())
                        || existing.getReceiptQuantity() == null
                        || existing.getReceiptQuantity().compareTo(request.getReceiptQuantity()) != 0
                        || existing.getWeightPerUnit() == null
                        || existing.getWeightPerUnit().compareTo(expectedWeightPerUnit) != 0
                        || existing.getTotalWeight() == null
                        || request.getTotalWeight() == null
                        || existing.getTotalWeight().compareTo(request.getTotalWeight()) != 0) {
                    throw new BusinessException(409, "赠品来源行幂等键已用于不同入库内容，已拒绝覆盖")
                            .withHint("请使用原来源行的完整入库内容重试，或为不同来源行提供新的来源行号");
                }
                return materialBatchMapper.toDTO(existing);
            }
        }
        // C-074/C-075/X-10: 补录时效锁 — 入库日期不得早于 T-maxDays (默认 T-2)
        if (backdateWindowValidator != null) {
            backdateWindowValidator.assertWithinWindow(factoryId, request.getReceiptDate(), "原料入库");
        }
        runConfiguredValidation(factoryId, "CREATE", java.util.Map.of(
            "quantity", request.getReceiptQuantity() != null ? request.getReceiptQuantity() : java.math.BigDecimal.ZERO,
            "materialTypeId", request.getMaterialTypeId() != null ? request.getMaterialTypeId() : "",
            "productionDate", request.getReceiptDate() != null ? request.getReceiptDate().toString() : ""));
        // P0-17: 入库必须有发起单校验
        validateSourceDoc(request, factoryId, userId);
        // 验证并获取原材料类型
        var materialType = materialTypeRepository.findById(request.getMaterialTypeId())
            .orElseThrow(() -> new ResourceNotFoundException("原材料类型不存在"));
        if (freeGift && !Objects.equals(factoryId, materialType.getFactoryId())) {
            throw new BusinessException(404, "原材料不存在或不属于当前工厂");
        }
        if (keyedFreeGift && materialUomConverter == null && materialType.getUnit() != null
                && !unitsEquivalent(factoryId, materialType.getUnit(), request.getQuantityUnit())) {
            throw new BusinessException(503, "赠品单位换算服务不可用，不能将包装数量当作主单位数量")
                    .withHintTarget("quantityUnit");
        }

        // T159-B R4: UoM dimension guard at 入库 (receipt) write time.
        checkInboundUnitCompatible(materialType, request.getQuantityUnit());

        // 来源个体: 必须本厂、未撤销; 校验同时锁个体行到本事务提交(与撤销串行)。
        String linkedSourceIndividualId =
                requireLinkableSourceIndividual(factoryId, request.getSourceIndividualId());

        // 创建批次
        MaterialBatch batch = materialBatchMapper.toEntity(request, factoryId, userId.longValue());
        if (freeGift) batch.setOriginalReceiptQuantity(request.getReceiptQuantity());
        batch.setSourceIndividualId(linkedSourceIndividualId);
        batch.setSourceEventKey(request.getSourceEventKey());
        // 生成UUID作为ID
        batch.setId(java.util.UUID.randomUUID().toString());
        // D1 双仓流转 (PR #310 §5.5): 入库默认 WH-LOG (物流仓). DTO 显式传则用 DTO 值.
        if (batch.getWarehouseId() == null) {
            batch.setWarehouseId(warehouseResolver.resolveLogisticsId(factoryId));
        }

        // SP7 §3.3 (W1 红线 #03): 原料入库前校验目标仓库类型 — 原料只能入 RAW/SALTED/legacy 仓.
        // 守卫在 save 之前抛 422, 不污染事务. legacy/null 类型仓库自动放行.
        if (warehouseInventoryGuardService != null) {
            warehouseInventoryGuardService.assertCanReceive(batch.getWarehouseId(), factoryId, "RAW");
        }

        // 自动计算到期日期（如果未提供）
        if (batch.getExpireDate() == null && materialType.getShelfLifeDays() != null) {
            LocalDate expireDate = request.getReceiptDate().plusDays(materialType.getShelfLifeDays());
            batch.setExpireDate(expireDate);
            log.info("自动计算到期日期: receiptDate={}, shelfLifeDays={}, expireDate={}",
                request.getReceiptDate(), materialType.getShelfLifeDays(), expireDate);
        }

        // 一物一码: 批次号系统自动生成 (转录 6.9 行68/105 流水号自动生成, 防手敲重码)。
        // 复用 EncodingRule (MATERIAL_BATCH) 原子序号; 忽略前端任何手填值。
        String batchNumber = generateUniqueBatchNumber(generateMaterialBatchNumber(factoryId));
        batch.setBatchNumber(batchNumber);
        try {
            batch = freeGift ? materialBatchRepository.saveAndFlush(batch)
                    : materialBatchRepository.save(batch);
        } catch (DataIntegrityViolationException duplicate) {
            if (freeGift) {
                throw new BusinessException(409, "该赠品来源单据行已被其他请求入库，请刷新后使用原批次")
                        .withHint("请刷新并复用已存在的赠品批次，不要重复入库");
            }
            throw duplicate;
        }
        // Keyed gifts must have a valid cost layer before publishing receipt events.
        updateMovingAvgPrice(materialType, batch.getReceiptQuantity(), batch.getUnitPrice(),
                batch.getId(), keyedFreeGift);
        log.info("创建原材料批次成功: batchNumber={}", batch.getBatchNumber());

        // Round 9 Fix (R8-α Gap #3 per-module template): persist Canvas V3 dynamic fields.
        // Customer-configured fields like 农残检测结果, 供应商批次证明, 运输温度记录
        // now land in the cf_* columns of material_batches. Previously silently dropped.
        if (dynamicFieldService != null && request.getCustomFields() != null && !request.getCustomFields().isEmpty()) {
            try {
                dynamicFieldService.setDynamicFields(factoryId, "material_batch", batch.getId(), request.getCustomFields());
            } catch (Exception e) {
                log.warn("Canvas dynamic fields save failed for material batch {}: {}", batch.getId(), e.getMessage());
            }
        }

        // Round 10 Fix (R8-α Gap #1 template 3rd hook): publish MaterialBatchCreatedEvent so
        // factory-configured trigger chains on the material_batch module can react to all
        // batch sources (return/gain/manual), not just the purchase-receive path which
        // already emits MaterialReceivedEvent. Silent failure here must not break batch creation.
        if (applicationEventPublisher != null) {
            try {
                applicationEventPublisher.publishEvent(new com.cretas.aims.event.MaterialBatchCreatedEvent(
                        this, factoryId, batch.getId(), batch.getBatchNumber(),
                        batch.getMaterialTypeId(), batch.getReceiptQuantity(),
                        request.getSourceDocType(), request.getSourceDocId()));
            } catch (Exception e) {
                log.warn("Publish MaterialBatchCreatedEvent failed for batch {}: {}", batch.getId(), e.getMessage());
            }
        }

        // 自动匹配到未来生产计划
        try {
            var matchResults = futurePlanMatchingService.matchBatchToFuturePlans(batch);
            if (!matchResults.isEmpty()) {
                log.info("批次 {} 自动匹配到 {} 个未来计划", batch.getBatchNumber(), matchResults.size());
            }
        } catch (Exception e) {
            // 匹配失败不影响批次创建，只记录日志
            log.warn("批次 {} 自动匹配未来计划失败: {}", batch.getBatchNumber(), e.getMessage());
        }

        return materialBatchMapper.toDTO(batch);
    }

    /**
     * P0-17: 入库必须关联有效的发起单
     * - sourceDocType == null: 向后兼容历史数据, warn log 但允许
     * - MANUAL_ADJUST: 必填 remark (notes)
     * - 其他类型: sourceDocId 必填, 且验证单据存在
     */
    /**
     * T159-B R4: 防呆 — 校验入库单位与原料主数据规范单位的计量维度.
     *
     * <p>如 {@code materialUomConverter} 未注入 (旧测试环境) → fail-open.
     * 如 {@code quantityUnit} 为空 → fail-open (兼容未填单位的存量数据).
     *
     * @param materialType  已加载的原料主数据
     * @param quantityUnit  入库请求中的单位
     */
    private void checkInboundUnitCompatible(RawMaterialType materialType, String quantityUnit) {
        if (materialUomConverter == null) return;   // fail-OPEN: converter not wired
        if (quantityUnit == null || quantityUnit.isBlank()) return;  // fail-OPEN: unit missing
        if (!materialUomConverter.isWriteUnitCompatible(materialType.getId(), quantityUnit)) {
            String materialName = materialType.getName() != null ? materialType.getName() : materialType.getId();
            String canonicalUnit = materialType.getUnit() != null ? materialType.getUnit() : "?";
            throw new BusinessException(409,
                    String.format("「%s」入库单位(%s)与原料主数据单位(%s)计量维度不符，" +
                                    "请改为同维度单位（如该原料按%s计量）",
                            materialName, quantityUnit, canonicalUnit, canonicalUnit))
                    .withHint(String.format("请将入库单位改为与「%s」主数据单位(%s)同维度的单位",
                            materialName, canonicalUnit))
                    .withSeverity("BLOCKING");
        }
    }

    private boolean unitsEquivalent(String factoryId, String left, String right) {
        if (left == null || right == null) return left == right;
        if (unitContractService != null) {
            String leftStorage = unitContractService.storageUnit(factoryId, left);
            String rightStorage = unitContractService.storageUnit(factoryId, right);
            return leftStorage != null && !leftStorage.isBlank() && leftStorage.equals(rightStorage);
        }
        return UnitContractServiceImpl.crossLanguageCode(left)
                .equals(UnitContractServiceImpl.crossLanguageCode(right));
    }

    private void validateSourceDoc(CreateMaterialBatchRequest request, String factoryId, Long userId) {
        String type = request.getSourceDocType();
        String id = request.getSourceDocId();

        if (type == null || type.isBlank()) {
            throw new BusinessException(400, SOURCE_DOC_REQUIRED_MESSAGE)
                    .withHint(SOURCE_DOC_REQUIRED_HINT)
                    .withHintTarget("sourceDocType")
                    .withSeverity("BLOCKING");
        }

        switch (type) {
            case "MANUAL_ADJUST":
                if (request.getNotes() == null || request.getNotes().isBlank()) {
                    throw new BusinessException(400, "手工调整入库必须填写备注作为凭证")
                            .withHint("请在备注栏填写调整原因/凭证号").withHintTarget("notes");
                }
                break;
            case "PURCHASE_RECEIVE":
                if (id == null || id.isBlank()) {
                    throw new BusinessException(400, "入库必须关联有效的发起单 (PURCHASE_RECEIVE sourceDocId 为空)")
                            .withHint("请选择关联的采购到货通知").withHintTarget("sourceDocId");
                }
                if (purchaseReceiveRecordRepository == null || !purchaseReceiveRecordRepository.existsById(id)) {
                    throw new BusinessException(404, "入库必须关联有效的发起单: 采购到货通知 " + id + " 不存在")
                            .withHint("请确认到货通知单号或重新选择");
                }
                break;
            case "MATERIAL_REQUISITION_RETURN":
                if (id == null || id.isBlank()) {
                    throw new BusinessException(400, "入库必须关联有效的发起单 (MATERIAL_REQUISITION_RETURN sourceDocId 为空)")
                            .withHint("请选择关联的领料退料单").withHintTarget("sourceDocId");
                }
                if (factoryMaterialRequisitionRepository == null || !factoryMaterialRequisitionRepository.existsById(id)) {
                    throw new BusinessException(404, "入库必须关联有效的发起单: 领料退料单 " + id + " 不存在")
                            .withHint("请确认领料退料单号或重新选择");
                }
                break;
            case "SALES_RETURN":
                if (id == null || id.isBlank()) {
                    throw new BusinessException(400, "入库必须关联有效的发起单 (SALES_RETURN sourceDocId 为空)")
                            .withHint("请选择关联的销售退货单").withHintTarget("sourceDocId");
                }
                // SalesReturn entity 暂未建, 仅记录引用, 不强校验存在性
                log.info("P0-17: 销售退货入库 sourceDocId={} (SalesReturn 单据校验暂 skip)", id);
                break;
            case CUSTOMER_MATERIAL_RECEIPT_SOURCE_DOC_TYPE:
                if (id == null || id.isBlank()) {
                    throw new BusinessException(400, "入库必须关联有效的发起单 (CUSTOMER_MATERIAL_RECEIPT sourceDocId 为空)")
                            .withHint("请选择关联的销售订单").withHintTarget("sourceDocId");
                }
                if (salesOrderRepository == null || salesOrderRepository.findById(id)
                        .filter(order -> Objects.equals(factoryId, order.getFactoryId()))
                        .isEmpty()) {
                    throw new BusinessException(404, "入库必须关联有效的发起单: 销售订单 " + id + " 不存在")
                            .withHint("请确认销售订单属于当前工厂, 或重新选择销售订单");
                }
                break;
            case "INVENTORY_GAIN":
                // B9 (客户原话 4850s): 仓库盘点产生的盘盈入库, 不需 sourceDocId, 但 notes 必填说明盘点单号/原因
                if (request.getNotes() == null || request.getNotes().isBlank()) {
                    throw new BusinessException(400, "盘盈入库必须在备注中说明盘点单号或原因")
                            .withHint("请在备注栏填写盘点单号/原因").withHintTarget("notes");
                }
                log.info("B9: 盘盈入库 notes={}", request.getNotes());
                break;
            case "FREE_GIFT":
                // B10 (客户原话 4929s): 供应商赠品入库, 不需 sourceDocId, 但 notes 必填说明来源供应商
                if (request.getNotes() == null || request.getNotes().isBlank()) {
                    throw new BusinessException(400, "赠品入库必须在备注中说明来源供应商")
                            .withHint("请在备注栏填写来源供应商").withHintTarget("notes");
                }
                log.info("B10: 赠品入库 notes={}", request.getNotes());
                break;
            case OPENING_SOURCE_DOC_TYPE:
                // 期初建账 (opening inventory onboarding): 凭空建立起始库存, 不需 sourceDocId,
                // 不产生应付账款 (对方科目=实收资本 4001, 由 OpeningInventoryService 过账)。
                // 属 no-AP allowlist —— 唯一目的是让 createMaterialBatch 认识 OPENING 而不落 default 分支报错。
                log.info("OPENING: 期初建账入库 (no-AP) materialTypeId={} notes={}",
                        request.getMaterialTypeId(), request.getNotes());
                break;
            // TODO 出库类型 (客户原话 4947s): INVENTORY_LOSS 盘亏出库 / INTERNAL_USE 领用出库
            //   出库链路不走 MaterialBatchService.createMaterialBatch (这里只管入库),
            //   需在 sales shipment / warehouse outbound service 另开分支, 本轮范围外.
            case LEGACY_IMPORT_SOURCE_DOC_TYPE:
                requireLegacyImportPermission(factoryId, userId);
                break;
            default:
                throw new BusinessException(400, "不支持的 sourceDocType: " + type)
                        .withHint("请使用支持的入库类型 (MANUAL_ADJUST/PURCHASE_RECEIVE/MATERIAL_REQUISITION_RETURN/SALES_RETURN/CUSTOMER_MATERIAL_RECEIPT/INVENTORY_GAIN/FREE_GIFT/LEGACY_IMPORT/OPENING)");
        }
    }

    /**
     * W4 红线: 有库存自主权的角色 (可删批次)。
     *
     * <p>张权 (F006 仓管员) 转录铁律: 纯操作员 (warehouse_worker / operator) 无库存自主权,
     * 库存变动必须走单据 + 审批。本集合是 allowlist (fail-closed): 不在集合内的角色一律拦截
     * 批次删除。
     *
     * <p>⚠️ 2026-08-20 收窄: 本集合<b>不再</b>用于 PUT 的账实字段守卫 —— 那道闸现在
     * 对所有角色一视同仁 (见 {@link #inventoryFieldChangedByRequest})。此处仅剩 DELETE
     * 一个调用点, 是<b>刻意保留</b>的: 删批次与"改账实数量"是两件事, owner 本轮只裁定了后者,
     * 删除维持原有角色分级。
     *
     * <p>平台管理员单独 bypass (见 isPrivilegedInventoryRole), 与 RequireRoleInterceptor 策略一致。
     */
    private static final java.util.Set<String> INVENTORY_MUTATION_ROLES = java.util.Set.of(
            "factory_super_admin", "warehouse_manager");

    /** 平台级管理员角色, 始终放行 (与 JwtAuthInterceptor / RequireRoleInterceptor 一致)。 */
    private static final java.util.Set<String> PLATFORM_ADMIN_ROLES = java.util.Set.of(
            "platform_admin", "super_admin", "developer", "platform_super_admin");

    private void requireLegacyImportPermission(String factoryId, Long userId) {
        var actor = com.cretas.aims.security.AuthenticatedActor.fromCurrentExecution().orElse(null);
        User user = userRepository != null && userId != null && actor != null
                && actor.type() == com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER
                && userId.equals(actor.id()) && actor.factoryId() != null && !actor.factoryId().isBlank()
                ? userRepository.findByIdAndFactoryId(userId, actor.factoryId()).orElse(null)
                : null;
        boolean allowed = user != null
                && Objects.equals(factoryId, user.getFactoryId())
                && permissionService != null
                && permissionService.hasPermission(user, LEGACY_IMPORT_PERMISSION);
        if (!allowed) {
            throw new BusinessException(403, "LEGACY_IMPORT 创建批次需要专门权限 " + LEGACY_IMPORT_PERMISSION)
                    .withHint("请联系管理员授权 inventory:legacy_import，或改从采购入库、退货入库、盘点单发起")
                    .withHintTarget("sourceDocType")
                    .withSeverity("BLOCKING");
        }
    }

    /**
     * 判断角色是否有库存自主权 (可改入库量 / 删批次)。
     * null 角色 = 内部/AI-tool 调用 (写操作另由 W0 WriteGuard 把关) → 放行。
     */
    private boolean isPrivilegedInventoryRole(String callerRole) {
        if (callerRole == null) {
            return true; // 内部调用路径, 跳过角色守卫
        }
        String normalized = callerRole.toLowerCase();
        return PLATFORM_ADMIN_ROLES.contains(normalized)
                || INVENTORY_MUTATION_ROLES.contains(normalized);
    }

    /**
     * 账实字段守卫: 判断本次 PUT 是否试图改动"账实数量 / 成本 / 溯源归属"字段。
     *
     * <p><b>2026-08-20 内控收窄 (owner 裁定)</b>: 原先这道闸只拦非特权角色 —— 仓管主管
     * (warehouse_manager)、工厂总监 (factory_super_admin)、财务、平台管理员都能从"编辑批次"
     * 弹窗里直接改数量, 而 prod 实测普通仓储主管正好带 warehouse=rw / inventory=rw。
     * owner 原话: "包括所有其他权限、财务、工厂总监, 都应该是到盘点与期初库存去盘点的时候才能改,
     * 不能够直接编辑批次。" ⇒ 本闸<b>对所有角色一视同仁</b>, 不留任何 bypass。
     *
     * <p>账实字段的判据是"改了它, 库存账/成本账/溯源链就被直接改写, 且不留调整痕迹":
     * <ul>
     *   <li>receiptQuantity —— 库存台账本身 + 出成率分母</li>
     *   <li>quantityUnit —— 同一个数字换单位 = 悄悄改写账实 (箱→kg), 比改数量更隐蔽</li>
     *   <li>weightPerUnit / totalWeight —— 重量口径, mapper 借 totalWeight 反推 weightPerUnit</li>
     *   <li>unitPrice / totalValue —— 成本核算, mapper 借 totalValue 反推 unitPrice</li>
     *   <li>materialTypeId —— 改了等于把这批货的库存从 A 品类搬到 B 品类, 两边账同时错</li>
     *   <li>supplierId —— 应付归属 + 溯源链源头, 在溯源系统里属于批次身份而非描述</li>
     *   <li>receiptDate —— <b>2026-08-20 新纳入</b>。它不是"描述"而是<b>顺序与期间</b>:
     *       FIFO/FEFO 的排序键就是它 (MaterialBatchRepository 里 10+ 条查询写着
     *       {@code ORDER BY m.receiptDate ASC}), 改一天就换了哪一批先被消耗;
     *       同时它是期间归属 (按入库日期取数的报表/AI 工具直接按它切区间)。
     *       ⚠️ 上一轮把它归进描述性字段, 理由是"盘点改不了日期, 锁了是 dead-end" ——
     *       那个理由成立, 所以本轮是<b>锁 + 修</b>一起做: 正路见
     *       {@link #correctReceiptDate}, 会写带新旧值的审计台账。</li>
     * </ul>
     *
     * <p>不在此列的是<b>描述性信息</b>, 仓管随手补录是合理的, 任何角色都可直接改:
     * boxCount (DTO 自己写着"粗略统计用, 不参与库存计算")、expireDate、notes、
     * storageLocation、qualityCertificate、factoryNumber、originPlace。
     *
     * <p>⚠️ 判据是<b>值真的变了</b>, 不是"请求里带了这个字段" —— 前端 partial body 与 RN
     * 若回传原值不应被拦 (否则连改备注都 403)。
     *
     * @return 被改动的账实字段名 (DTO 属性名), 没有改动则返回 {@code null}
     */
    private String inventoryFieldChangedByRequest(MaterialBatch batch, UpdateMaterialBatchRequest request) {
        if (request.getReceiptQuantity() != null
                && !numericEquals(request.getReceiptQuantity(), batch.getReceiptQuantity())) {
            return "receiptQuantity";
        }
        if (request.getUnitPrice() != null
                && !numericEquals(request.getUnitPrice(), batch.getUnitPrice())) {
            return "unitPrice";
        }
        if (request.getWeightPerUnit() != null
                && !numericEquals(request.getWeightPerUnit(), batch.getWeightPerUnit())) {
            return "weightPerUnit";
        }
        // totalWeight / totalValue 是计算属性 (mapper 借它们反推 weightPerUnit / unitPrice),
        // 发这两个 = 间接改重量/成本 → 同样视为账实变更。
        if (request.getTotalWeight() != null
                && !numericEquals(request.getTotalWeight(), batch.getTotalWeight())) {
            return "totalWeight";
        }
        if (request.getTotalValue() != null
                && !numericEquals(request.getTotalValue(), batch.getTotalValue())) {
            return "totalValue";
        }
        // ↓ 2026-08-20 新增的三个: 单位 / 原料类型 / 供应商。
        if (request.getQuantityUnit() != null
                && !textEquals(request.getQuantityUnit(), batch.getQuantityUnit())) {
            return "quantityUnit";
        }
        if (request.getMaterialTypeId() != null
                && !textEquals(request.getMaterialTypeId(), batch.getMaterialTypeId())) {
            return "materialTypeId";
        }
        if (request.getSupplierId() != null
                && !textEquals(request.getSupplierId(), batch.getSupplierId())) {
            return "supplierId";
        }
        // ↓ 2026-08-20 第二轮新增: 入库日期 (FIFO/FEFO 排序键 + 期间归属)。
        if (request.getReceiptDate() != null
                && !Objects.equals(request.getReceiptDate(), batch.getReceiptDate())) {
            return "receiptDate";
        }
        return null;
    }

    /** 账实字段的中文名 (给用户看的报错文案用, 不要吐 DTO 属性名给店长/仓管)。 */
    private static final java.util.Map<String, String> INVENTORY_FIELD_LABELS = java.util.Map.ofEntries(
            java.util.Map.entry("receiptQuantity", "入库数量"),
            java.util.Map.entry("unitPrice", "单价"),
            java.util.Map.entry("weightPerUnit", "每单位重量"),
            java.util.Map.entry("totalWeight", "入库总重量"),
            java.util.Map.entry("totalValue", "入库总价值"),
            java.util.Map.entry("quantityUnit", "数量单位"),
            java.util.Map.entry("materialTypeId", "原料类型"),
            java.util.Map.entry("supplierId", "供应商"),
            java.util.Map.entry("receiptDate", "入库日期"));

    /**
     * 被拦时该往哪去 —— <b>按字段分</b>。
     *
     * <p>⛔ 不能全部指向盘点: 盘点只改数量, 它<b>改不了日期</b>。把入库日期的报错也指过去,
     * 用户会照着走一趟盘点、发现改不了、然后认定系统坏了 —— 那是把一个死路换成一条更长的死路。
     * 本仓形态 D′:「一个会误报的提示, 比没有提示更糟。」
     */
    private static final String HINT_GO_STOCKTAKE =
            "请到「仓储管理 → 盘点与期初库存」发起盘点单据修改, 盘点会留下调整痕迹; "
                    + "存储位置/备注/过期日期/箱数/厂号/产地等描述信息可以直接编辑";
    private static final String HINT_GO_RECEIPT_DATE_CORRECTION =
            "入库日期请用「更正入库日期」功能修改 (需填写更正原因, 会记录改前改后的日期); "
                    + "盘点改不了日期, 别去那里找";

    private static String lockedFieldHint(String lockedField) {
        return "receiptDate".equals(lockedField) ? HINT_GO_RECEIPT_DATE_CORRECTION : HINT_GO_STOCKTAKE;
    }

    /** 字符串值相等比较 (null 安全; 空串与 null 视为同一种"没值")。 */
    private boolean textEquals(String a, String b) {
        String left = (a == null || a.isBlank()) ? null : a.trim();
        String right = (b == null || b.isBlank()) ? null : b.trim();
        return Objects.equals(left, right);
    }

    /** BigDecimal 值相等比较 (忽略 scale, null 安全)。 */
    private boolean numericEquals(BigDecimal a, BigDecimal b) {
        if (a == null && b == null) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return a.compareTo(b) == 0;
    }

    @Override
    @Transactional
    public MaterialBatchDTO updateMaterialBatch(String factoryId, String batchId, UpdateMaterialBatchRequest request) {
        return updateMaterialBatch(factoryId, batchId, request, null);
    }

    @Override
    @Transactional
    public MaterialBatchDTO updateMaterialBatch(String factoryId, String batchId,
                                                UpdateMaterialBatchRequest request, String callerRole) {
        runConfiguredValidation(factoryId, "UPDATE", java.util.Map.of(
            "batchId", batchId,
            "quantity", request.getReceiptQuantity() != null ? request.getReceiptQuantity() : java.math.BigDecimal.ZERO,
            "materialTypeId", request.getMaterialTypeId() != null ? request.getMaterialTypeId() : ""));
        MaterialBatch batch = materialBatchRepository.findByIdAndFactoryIdForUpdate(batchId, factoryId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次", "id", batchId));

        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, batch.getCreatedBy(), "material_batches");

        BigDecimal requestedReceipt = request.getReceiptQuantity();
        BigDecimal used = batch.getUsedQuantity() == null ? BigDecimal.ZERO : batch.getUsedQuantity();
        if (requestedReceipt != null && requestedReceipt.compareTo(used) < 0) {
            throw new BusinessException(409, "收货量不能低于已用量 " + used.stripTrailingZeros().toPlainString())
                    .withCode("MATERIAL_RECEIPT_BELOW_USED")
                    .withHint("请刷新批次核对已用量。库存差异请通过盘点或库存调整处理")
                    .withHintTarget("receiptQuantity");
        }

        // 账实红线 (2026-08-20 owner 裁定): 任何角色都不能经"编辑批次"直接改账实数量/成本/溯源归属/入库日期。
        // ⚠️ 这里刻意**不看 callerRole** —— 仓管主管/工厂总监/财务/平台管理员一律拦。
        // 每一个被锁的字段都有一条**留痕的正路**, 报错按字段指过去 (⛔ 不许出现只锁不给路的字段):
        //   数量/成本/单位/类型/供应商 → 盘点与期初库存, 或 POST /{batchId}/adjust  (写 MaterialBatchAdjustment)
        //   入库日期                   → POST /{batchId}/receipt-date-correction     (写 MaterialBatchDateCorrection)
        // 描述性字段 (storageLocation/notes/expireDate/boxCount/factoryNumber/originPlace 等) 仍放行。
        String lockedField = inventoryFieldChangedByRequest(batch, request);
        if (lockedField != null) {
            String label = INVENTORY_FIELD_LABELS.getOrDefault(lockedField, lockedField);
            throw new BusinessException(403,
                    "「" + label + "」属于账实数据, 不能直接编辑批次修改")
                    .withHint(lockedFieldHint(lockedField))
                    .withHintTarget(lockedField)
                    .withSeverity("BLOCKING");
        }

        // 只能更新可用状态的批次
        if (batch.getStatus() != MaterialBatchStatus.AVAILABLE) {
            throw new BusinessException(409, "只能修改可用状态的批次")
                    .withHint("请刷新批次列表查看最新状态");
        }

        // 来源个体: null = 不修改(partial); 非 null 必须本厂、未撤销, 并锁个体行(与撤销串行)。
        String linkedSourceIndividualId = null;
        if (request.getSourceIndividualId() != null) {
            // #1968 M-2: 已挂个体时不许经编辑直接改挂到另一个个体 —— 那等于不留痕地把原个体从召回范围里摘掉;
            // 必须先走「解除挂载」(原因必填、写日志、已消耗批次另需权限) 再挂新的。回显同一个 id 照常放行。
            String requestedId = request.getSourceIndividualId().trim();
            String currentId = batch.getSourceIndividualId();
            if (!requestedId.isEmpty() && currentId != null && !currentId.isBlank()
                    && !currentId.equals(requestedId)) {
                throw new BusinessException(409, "该批次已挂来源个体, 请先解除挂载再改挂其它个体")
                        .withCode("SOURCE_INDIVIDUAL_ALREADY_LINKED")
                        .withHint("在批次编辑里点「解除挂载」并填写原因, 然后再挂新的个体")
                        .withHintTarget("sourceIndividualId");
            }
            linkedSourceIndividualId = requireLinkableSourceIndividual(factoryId, request.getSourceIndividualId());
            if (linkedSourceIndividualId == null) {
                throw new BusinessException(400, "来源个体编号不能为空白")
                        .withHintTarget("sourceIndividualId");
            }
        }

        // 更新批次信息
        BigDecimal previousCurrentQuantity = batch.getCurrentQuantity();
        materialBatchMapper.updateEntity(batch, request);
        if (linkedSourceIndividualId != null) {
            batch.setSourceIndividualId(linkedSourceIndividualId);
        }
        batch = materialBatchRepository.save(batch);
        if (batch.getCurrentQuantity().compareTo(previousCurrentQuantity) < 0) {
            publishStockChangedEventIfApplicable(factoryId, batch, "ADJUST");
        }
        log.info("更新原材料批次成功: batchId={}, callerRole={}", batchId, callerRole);
        return materialBatchMapper.toDTO(batch);
    }

    /** 见字段 {@link #sourceIndividualService}: 空 = 不挂个体; 非空必须过 requireLinkable。 */
    private String requireLinkableSourceIndividual(String factoryId, String rawId) {
        if (rawId == null || rawId.isBlank()) {
            return null;
        }
        if (sourceIndividualService == null) {
            throw new IllegalStateException("SourceIndividualService 未注入, 不能校验来源个体");
        }
        return sourceIndividualService.requireLinkable(factoryId, rawId);
    }

    @Override
    @Transactional
    public void deleteMaterialBatch(String factoryId, String batchId) {
        deleteMaterialBatch(factoryId, batchId, null);
    }

    @Override
    @Transactional
    public void deleteMaterialBatch(String factoryId, String batchId, String callerRole) {
        MaterialBatch batch = materialBatchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次", "id", batchId));

        // 验证工厂ID
        if (!batch.getFactoryId().equals(factoryId)) {
            throw new BusinessException(403, "无权操作该批次")
                    .withHint("请联系管理员确认批次归属或切换工厂账号");
        }
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, batch.getCreatedBy(), "material_batches");

        // W4 红线: 删除批次 = 无单据移除库存。纯操作员不可删, 需管理员。
        if (!isPrivilegedInventoryRole(callerRole)) {
            throw new BusinessException(403,
                    "仓管员无权删除批次 (无单据移除库存)")
                    .withHint("误录入批次请联系工厂管理员或仓储主管删除; 库存差异请走盘亏处理");
        }

        // 委外厂手里的料: 刚发料的委外仓批次 current == receipt, 删掉会让委外结存凭空消失、没有损耗记录还能结单 (#1723 复审 低5)。
        com.cretas.aims.service.quality.release.MaterialBatchHoldService.assertNotOutsourceQuantityEdit(batch);

        // 只能删除未使用的批次
        if (!batch.getCurrentQuantity().equals(batch.getReceiptQuantity())) {
            throw new BusinessException(409, "已使用的批次不能删除")
                    .withHint("已部分消耗的批次不可删除, 请联系管理员调整或盘亏处理");
        }

        materialBatchRepository.delete(batch);
        publishStockChangedEventIfApplicable(factoryId, batch, "DELETE");
        log.info("删除原材料批次成功: batchId={}, callerRole={}", batchId, callerRole);
    }

    @Override
    public MaterialBatchDTO getMaterialBatchById(String factoryId, String batchId) {
        MaterialBatch batch = materialBatchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次", "id", batchId));

        // 验证工厂ID
        if (!batch.getFactoryId().equals(factoryId)) {
            throw new BusinessException(403, "无权查看该批次")
                    .withHint("请联系管理员确认批次归属或切换工厂账号");
        }
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, batch.getCreatedBy(), "material_batches");

        return materialBatchMapper.toDTO(batch);
    }

    /**
     * 获取原材料批次列表（分页）
     *
     * <p>根据工厂ID获取原材料批次列表，支持分页、排序和关键词搜索。</p>
     *
     * <h4>功能说明</h4>
     * <ul>
     *   <li>支持分页查询：通过page和size参数控制分页</li>
     *   <li>支持排序：通过sortBy和sortDirection参数自定义排序</li>
     *   <li>支持关键词搜索：如果提供了keyword，会搜索批次号或材料类型名称</li>
     * </ul>
     *
     * <h4>搜索功能</h4>
     * <p>当提供keyword参数时，会在以下字段中搜索：</p>
     * <ul>
     *   <li>批次号（batchNumber）：精确或模糊匹配</li>
     *   <li>材料类型名称（materialType.name）：模糊匹配</li>
     * </ul>
     *
     * @param factoryId 工厂ID（必填，用于数据隔离）
     * @param pageRequest 分页请求对象（包含page、size、sortBy、sortDirection、keyword）
     * @return 分页的批次列表
     */
    @Override
    @Transactional(readOnly = true)
    @DataScope("created_by")  // Sprint 6 W2-B — RBAC 第 2 维 (数据权限) sweep
    public PageResponse<MaterialBatchDTO> getMaterialBatchList(String factoryId, PageRequest pageRequest) {
        return getMaterialBatchList(factoryId, pageRequest, MaterialBatchListFilter.NONE);
    }

    @Override
    @Transactional(readOnly = true)
    @DataScope("created_by")
    public PageResponse<MaterialBatchDTO> getMaterialBatchList(String factoryId, PageRequest pageRequest,
                                                               MaterialBatchListFilter filter) {
        MaterialBatchListFilter extra = filter != null ? filter : MaterialBatchListFilter.NONE;
        if (extra.receiptFrom() != null && extra.receiptTo() != null && extra.receiptFrom().isAfter(extra.receiptTo())) {
            throw new BusinessException(400, String.format(
                    "入库日期范围不成立: 开始 %s 晚于结束 %s", extra.receiptFrom(), extra.receiptTo()))
                    .withHint("请把开始日期改成不晚于结束日期")
                    .withHintTarget("startDate");
        }
        Sort sort = Sort.by(
                pageRequest.getSortDirection().equalsIgnoreCase("DESC") ?
                Sort.Direction.DESC : Sort.Direction.ASC,
                pageRequest.getSortBy()
        );
        // Batches can share a receipt timestamp. Give successive offset pages a stable order.
        if (!"id".equals(pageRequest.getSortBy())) {
            sort = sort.and(Sort.by("id"));
        }

        org.springframework.data.domain.PageRequest pageable =
            org.springframework.data.domain.PageRequest.of(
                pageRequest.getPage() - 1,
                pageRequest.getSize(),
                sort
            );

        // Sprint 6 W2-B: 应用 DataScope chain. CUSTOM 没有已实现的具体成员列表，必须收紧为空。
        List<Long> chain = inventoryCreatorIds(factoryId);
        if (chain != null && chain.isEmpty()) {
            return PageResponse.of(List.of(), pageRequest.getPage(), pageRequest.getSize(), 0L);
        }

        Page<MaterialBatch> batchPage;
        boolean hasKeyword = pageRequest.getKeyword() != null && !pageRequest.getKeyword().trim().isEmpty();
        // ERP-S6-02-STATUS-FILTER-IGNORED-001: status 以前绑定进来却从没用过, 列表与 AI 工具
        // 都在 queryConditions 里回显了 status, 返回的却是全部状态; AI 工具的原料类型 / 入库日期
        // 又是按「当前这一页」事后过滤的。现在所有筛选都在数据库里、分页之前生效;
        // 不认识的状态 400, ⛔ 不静默忽略 (那正是原缺陷的样子)。
        MaterialBatchStatus statusFilter = parseStatusFilter(pageRequest.getStatus());

        if (statusFilter != null || !extra.isEmpty()) {
            String escaped = hasKeyword
                    ? com.cretas.aims.util.SqlLikeEscaper.escape(pageRequest.getKeyword().trim()) : null;
            String materialTypeId = extra.materialTypeId() == null || extra.materialTypeId().isBlank()
                    ? null : extra.materialTypeId().trim();
            if (extra.additionalKeyword() == null || extra.additionalKeyword().isBlank()) {
                batchPage = materialBatchRepository.searchFiltered(
                        factoryId, chain != null, chain != null ? chain : List.of(-1L),
                        statusFilter, materialTypeId, extra.receiptFrom(), extra.receiptTo(), escaped, pageable);
            } else {
                batchPage = materialBatchRepository.searchFiltered(
                        factoryId, chain != null, chain != null ? chain : List.of(-1L),
                        statusFilter, materialTypeId, extra.receiptFrom(), extra.receiptTo(), escaped,
                        com.cretas.aims.util.SqlLikeEscaper.escape(extra.additionalKeyword().trim()), pageable);
            }
        } else if (hasKeyword) {
            // 如果提供了关键词，使用搜索方法；否则使用普通查询
            String escaped = com.cretas.aims.util.SqlLikeEscaper.escape(pageRequest.getKeyword().trim());
            log.debug("搜索原材料批次: factoryId={}, keyword={}", factoryId, pageRequest.getKeyword());
            if (chain != null) {
                batchPage = materialBatchRepository.searchByKeywordAndCreatedByIn(
                        factoryId, escaped, chain, pageable);
            } else {
                batchPage = materialBatchRepository.searchByKeyword(factoryId, escaped, pageable);
            }
        } else if (chain != null) {
            log.debug("DataScope filter for material batches: chain size={}", chain.size());
            batchPage = materialBatchRepository.findByFactoryIdAndCreatedByIn(factoryId, chain, pageable);
        } else {
            batchPage = materialBatchRepository.findByFactoryId(factoryId, pageable);
        }

        List<MaterialBatchDTO> batchDTOs = batchPage.getContent().stream()
                .map(materialBatchMapper::toDTO)
                .collect(Collectors.toList());
        // 与分仓库存查询同一口径: 填未结单预扣, availableQuantity 由 DTO 据此推导。
        Map<String, BigDecimal> unsettledByBatch = getUnsettledConsumptionByBatchIds(
                factoryId, batchDTOs.stream().map(MaterialBatchDTO::getId).collect(Collectors.toList()));
        for (MaterialBatchDTO dto : batchDTOs) {
            // 已查询: 没有未结单预扣的批次预扣量就是 0(不是未知)。
            dto.setUnsettledConsumption(unsettledByBatch.getOrDefault(dto.getId(), BigDecimal.ZERO));
        }

        return PageResponse.of(
                batchDTOs,
                pageRequest.getPage(),
                pageRequest.getSize(),
                batchPage.getTotalElements()
        );
    }

    /** 列表状态筛选: 空 = 不筛; 认不出的值 400 并列出可选值, ⛔ 不当成「不筛」。 */
    private static MaterialBatchStatus parseStatusFilter(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        try {
            return MaterialBatchStatus.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new BusinessException(400, "未知的批次状态: " + raw.trim())
                    .withHint("可选状态: " + java.util.Arrays.stream(MaterialBatchStatus.values())
                            .map(Enum::name).collect(Collectors.joining(", ")))
                    .withHintTarget("status");
        }
    }

    @Override
    @DataScope("created_by")
    public List<MaterialBatchDTO> getMaterialBatchesByStatus(String factoryId, MaterialBatchStatus status) {
        return getMaterialBatchesByStatus(factoryId, status, null, null);
    }

    @Override
    @DataScope("created_by")
    public List<MaterialBatchDTO> getMaterialBatchesByStatus(String factoryId, MaterialBatchStatus status,
                                                              String productTypeId) {
        return getMaterialBatchesByStatus(factoryId, status, productTypeId, null);
    }

    @Override
    @DataScope("created_by")
    public List<MaterialBatchDTO> getMaterialBatchesByStatus(String factoryId, MaterialBatchStatus status,
                                                              String productTypeId, String warehouseId) {
        DataScopeContext scope = inventoryScope(factoryId);
        boolean hasProduct = productTypeId != null && !productTypeId.isBlank();
        boolean hasWarehouse = warehouseId != null && !warehouseId.isBlank();
        List<MaterialBatch> statusBatches;

        if (hasProduct) {
            requireProductionSelectionPermission(factoryId);
            if (status != MaterialBatchStatus.AVAILABLE) {
                throw new AccessDeniedException("生产选料只能选择可用批次");
            }
            // 有合法 ACTIVE/current BOM 时，生产选料允许同厂跨收料人；仍由 factory + BOM + status
            // (以及可选 warehouse) 三个数据库谓词共同限定，绝不因无 BOM 回退到全厂。
            Set<String> bomMaterialTypeIds = new HashSet<>();
            bomRecipeItemRepository.findCurrentByProduct(factoryId, productTypeId.trim())
                    .forEach(item -> {
                        if (item.getMaterialTypeId() != null) {
                            bomMaterialTypeIds.add(item.getMaterialTypeId());
                        }
                    });
            if (bomMaterialTypeIds.isEmpty()) {
                log.debug("BOM 过滤: 产品 {} 无 ACTIVE/current 配方明细, 返回空 {} 批次",
                        productTypeId, status);
                return Collections.emptyList();
            }
            statusBatches = hasWarehouse
                    ? materialBatchRepository.findByFactoryIdAndStatusAndMaterialTypeIdInAndWarehouseId(
                            factoryId, status, bomMaterialTypeIds, warehouseId)
                    : materialBatchRepository.findByFactoryIdAndStatusAndMaterialTypeIdIn(
                            factoryId, status, bomMaterialTypeIds);
        } else {
            requireInventoryReadPermission(factoryId);
            List<Long> creatorIds = inventoryCreatorIds(scope);
            if (creatorIds != null && creatorIds.isEmpty()) {
                return Collections.emptyList();
            }
            if (creatorIds != null) {
                statusBatches = hasWarehouse
                        ? materialBatchRepository.findByFactoryIdAndStatusAndCreatedByInAndWarehouseId(
                                factoryId, status, creatorIds, warehouseId)
                        : materialBatchRepository.findByFactoryIdAndStatusAndCreatedByIn(
                                factoryId, status, creatorIds);
            } else {
                statusBatches = hasWarehouse
                        ? materialBatchRepository.findByFactoryIdAndStatusAndWarehouseId(factoryId, status, warehouseId)
                        : materialBatchRepository.findByFactoryIdAndStatus(factoryId, status);
            }
        }

        return statusBatches.stream().map(materialBatchMapper::toDTO).collect(Collectors.toList());
    }

    @Override
    @DataScope("created_by")
    public List<MaterialBatchDTO> getWipBatches(String factoryId) {
        List<Long> creatorIds = inventoryCreatorIds(factoryId);
        List<MaterialBatch> batches = creatorIds != null
                ? (creatorIds.isEmpty() ? Collections.emptyList()
                        : materialBatchRepository.findByFactoryIdAndStatusAndCreatedByIn(
                                factoryId, MaterialBatchStatus.PRODUCING_RESERVED, creatorIds))
                : materialBatchRepository.findByFactoryIdAndStatus(factoryId, MaterialBatchStatus.PRODUCING_RESERVED);
        return batches
                .stream()
                .map(materialBatchMapper::toDTO)
                .collect(Collectors.toList());
    }

    @Override
    public List<MaterialBatchDTO> getAllWipBatches() {
        return materialBatchRepository.findByStatus(MaterialBatchStatus.PRODUCING_RESERVED)
                .stream()
                .map(materialBatchMapper::toDTO)
                .collect(Collectors.toList());
    }

    @Override
    public List<MaterialBatchDTO> getAvailableBatchesFIFO(String factoryId, String materialTypeId) {
        List<MaterialBatch> batches = materialBatchRepository.findAvailableBatchesFIFO(factoryId, materialTypeId);
        return batches.stream()
                .map(materialBatchMapper::toDTO)
                .collect(Collectors.toList());
    }

    @Override
    @DataScope("created_by")
    public List<MaterialBatchDTO> getExpiringBatches(String factoryId, Integer warningDays) {
        LocalDate warningDate = LocalDate.now().plusDays(warningDays);
        List<Long> creatorIds = inventoryCreatorIds(factoryId);
        List<MaterialBatch> batches = creatorIds != null
                ? (creatorIds.isEmpty() ? Collections.emptyList()
                        : materialBatchRepository.findExpiringBatchesByCreatedByIn(
                                factoryId, warningDate, creatorIds))
                : materialBatchRepository.findExpiringBatches(factoryId, warningDate);
        return batches.stream()
                .map(materialBatchMapper::toDTO)
                .collect(Collectors.toList());
    }

    @Override
    @DataScope("created_by")
    public List<MaterialBatchDTO> getExpiredBatches(String factoryId) {
        LocalDate currentDate = LocalDate.now();
        List<Long> creatorIds = inventoryCreatorIds(factoryId);
        List<MaterialBatch> batches = creatorIds != null
                ? (creatorIds.isEmpty() ? Collections.emptyList()
                        : materialBatchRepository.findExpiredBatchesByCreatedByIn(
                                factoryId, currentDate, creatorIds))
                : materialBatchRepository.findExpiredBatches(factoryId);
        return batches.stream()
                .map(materialBatchMapper::toDTO)
                .collect(Collectors.toList());
    }

    @Override
    public List<MaterialBatchDTO> getMaterialBatchesBySupplier(String factoryId, String supplierId) {
        List<MaterialBatch> batches = materialBatchRepository.findByFactoryIdAndSupplierId(factoryId, supplierId);
        return batches.stream()
                .map(materialBatchMapper::toDTO)
                .collect(Collectors.toList());
    }

    @Override
    @Transactional
    public MaterialBatchDTO applyBatchQuantityDelta(String factoryId, String batchId, BigDecimal adjustmentQuantity, String reason) {
        MaterialBatch batch = materialBatchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次", "id", batchId));

        // 验证工厂ID
        if (!batch.getFactoryId().equals(factoryId)) {
            throw new BusinessException(403, "无权操作该批次")
                    .withHint("请联系管理员确认批次归属或切换工厂账号");
        }
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, batch.getCreatedBy(), "material_batches");
        com.cretas.aims.service.quality.release.MaterialBatchHoldService.assertNotOutsourceQuantityEdit(batch);

        // 计算新数量
        BigDecimal currentQuantity = batch.getCurrentQuantity();
        BigDecimal newQuantity = currentQuantity.add(adjustmentQuantity);
        if (newQuantity.compareTo(BigDecimal.ZERO) < 0) {
            throw new BusinessException(400, "调整后数量不能为负数")
                    .withHint("请检查输入数量, 必须 ≥ 0");
        }

        newQuantity = newQuantity.setScale(6, RoundingMode.HALF_UP);
        BigDecimal stockDelta = newQuantity.subtract(currentQuantity);

        // 记录调整
        MaterialBatchAdjustment adjustment = new MaterialBatchAdjustment();
        adjustment.setId(java.util.UUID.randomUUID().toString());
        adjustment.setMaterialBatchId(batchId);
        adjustment.setAdjustmentType(stockDelta.signum() > 0 ? "increase" : "decrease");
        adjustment.setQuantityBefore(currentQuantity);
        adjustment.setAdjustmentQuantity(stockDelta.abs());
        adjustment.setQuantityAfter(newQuantity);
        adjustment.setReason(reason);
        adjustment.setAdjustmentTime(LocalDateTime.now());
        adjustment.setAdjustedBy(1L); // TODO: 从上下文获取用户ID
        materialBatchAdjustmentRepository.save(adjustment);

        // 更新批次数量
        // 注意: currentQuantity 现在是计算属性 (receiptQuantity - usedQuantity - reservedQuantity)
        // 要调整可用数量，需要调整 receiptQuantity
        batch.setReceiptQuantity(batch.getReceiptQuantity().add(stockDelta));

        if (newQuantity.compareTo(BigDecimal.ZERO) == 0) {
            // 交接单 11-11 二.1: 数量用尽不盖掉质量结论 (不良品/质检中/过期/报废保持原状态)
            batch.setStatus(MaterialBatchStatus.whenExhausted(batch.getStatus(), MaterialBatchStatus.USED_UP));
        }

        batch = materialBatchRepository.save(batch);
        log.info("调整批次数量: batchId={}, adjustment={}, reason={}", batchId, adjustmentQuantity, reason);
        return materialBatchMapper.toDTO(batch);
    }

    @Override
    @Transactional
    public void markBatchAsExpired(String factoryId, String batchId) {
        MaterialBatch batch = materialBatchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次", "id", batchId));

        // 验证工厂ID
        if (!batch.getFactoryId().equals(factoryId)) {
            throw new BusinessException(403, "无权操作该批次")
                    .withHint("请联系管理员确认批次归属或切换工厂账号");
        }
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, batch.getCreatedBy(), "material_batches");

        batch.setStatus(MaterialBatchStatus.EXPIRED);
        materialBatchRepository.save(batch);
        log.info("标记批次过期: batchId={}", batchId);
    }

    @Override
    @Transactional
    public void markBatchAsUsedUp(String factoryId, String batchId) {
        MaterialBatch batch = materialBatchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次", "id", batchId));

        // 验证工厂ID
        if (!batch.getFactoryId().equals(factoryId)) {
            throw new BusinessException(403, "无权操作该批次")
                    .withHint("请联系管理员确认批次归属或切换工厂账号");
        }
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, batch.getCreatedBy(), "material_batches");

        // 交接单 11-11 二.1: 数量用尽不盖掉质量结论 (不良品/质检中/过期/报废保持原状态)
        batch.setStatus(MaterialBatchStatus.whenExhausted(batch.getStatus(), MaterialBatchStatus.USED_UP));
        // 注意: currentQuantity 是计算属性，不能直接设置
        // 标记为用完：设置 usedQuantity = receiptQuantity - reservedQuantity
        batch.setUsedQuantity(batch.getReceiptQuantity().subtract(batch.getReservedQuantity()));
        materialBatchRepository.save(batch);
        publishStockChangedEventIfApplicable(factoryId, batch, "OUT");
        log.info("标记批次用完: batchId={}", batchId);
    }

    @Override
    @Transactional
    public void reserveBatchQuantity(String factoryId, String batchId, BigDecimal quantity) {
        MaterialBatch batch = materialBatchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次", "id", batchId));

        // 验证工厂ID
        if (!batch.getFactoryId().equals(factoryId)) {
            throw new BusinessException(403, "无权操作该批次")
                    .withHint("请联系管理员确认批次归属或切换工厂账号");
        }
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, batch.getCreatedBy(), "material_batches");

        // 检查可用数量
        if (batch.getCurrentQuantity().compareTo(quantity) < 0) {
            throw new BusinessException(409, "批次可用数量不足")
                    .withHint("请刷新批次库存或选择其他批次");
        }

        // 增加预留数量，减少可用库存
        BigDecimal currentReserved = batch.getReservedQuantity() != null ? batch.getReservedQuantity() : BigDecimal.ZERO;
        batch.setReservedQuantity(currentReserved.add(quantity));
        // 🔒 全局兜底: 增加 reservedQuantity 后断言 used+reserved≤receipt, 防超预留 (误伤-proof 后置校验)
        batch.assertConsumptionInvariant();

        materialBatchRepository.save(batch);
        publishStockChangedEventIfApplicable(factoryId, batch, "RESERVE");
        log.info("预留批次数量: batchId={}, quantity={}, reservedTotal={}", batchId, quantity, batch.getReservedQuantity());
    }

    @Override
    @Transactional
    public void releaseBatchQuantity(String factoryId, String batchId, BigDecimal quantity) {
        MaterialBatch batch = materialBatchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次", "id", batchId));

        // 验证工厂ID
        if (!batch.getFactoryId().equals(factoryId)) {
            throw new BusinessException(403, "无权操作该批次")
                    .withHint("请联系管理员确认批次归属或切换工厂账号");
        }
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, batch.getCreatedBy(), "material_batches");

        // 释放预留数量
        BigDecimal currentReserved = batch.getReservedQuantity() != null ? batch.getReservedQuantity() : BigDecimal.ZERO;
        if (currentReserved.compareTo(quantity) < 0) {
            throw new BusinessException(409, "释放数量超过已预留数量")
                    .withHint("请刷新批次预留数据");
        }
        batch.setReservedQuantity(currentReserved.subtract(quantity));

        materialBatchRepository.save(batch);
        log.info("释放批次预留: batchId={}, quantity={}, reservedTotal={}", batchId, quantity, batch.getReservedQuantity());
    }

    @Override
    public void assertToolRecordAccess(String factoryId, String batchId) {
        MaterialBatch batch = materialBatchRepository.findByIdAndFactoryId(batchId, factoryId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次不存在"));
        if (dataScopeResolver == null) {
            throw new BusinessException(503, "数据范围组件未就绪，访问已停止");
        }
        if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes() != null) {
            dataScopeResolver.assertCanAccess(factoryId, batch.getCreatedBy());
            return;
        }
        com.cretas.aims.security.AuthenticatedActor actor =
                com.cretas.aims.security.AuthenticatedActor.fromCurrentExecution().orElse(null);
        // actor 为 null 时 assertActorCanAccess 抛 401: AI 工具都是用户发起的, 没有身份就不出库
        dataScopeResolver.assertActorCanAccess(factoryId, batch.getCreatedBy(), actor);
    }

    @Override
    @Transactional
    public void useBatchQuantity(String factoryId, String batchId, BigDecimal quantity) {
        MaterialBatch batch = materialBatchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次", "id", batchId));

        // 验证工厂ID
        if (!batch.getFactoryId().equals(factoryId)) {
            throw new BusinessException(403, "无权操作该批次")
                    .withHint("请联系管理员确认批次归属或切换工厂账号");
        }
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, batch.getCreatedBy(), "material_batches");
        // #1590 遗留: 通用扣减原语也过状态闸 (调用方目前都先按「可用」筛过, 这里兜住以后直接按 id 调的路径)
        assertMaterialBatchUsable(batch);

        // 检查可用数量是否充足
        if (batch.getCurrentQuantity().compareTo(quantity) < 0) {
            throw new BusinessException(String.format("批次可用数量不足，当前可用: %s, 请求使用: %s",
                    batch.getCurrentQuantity().toPlainString(), quantity.toPlainString()));
        }

        // 使用数量
        // 注意: currentQuantity 是计算属性，通过增加 usedQuantity 来减少 currentQuantity
        batch.setUsedQuantity(batch.getUsedQuantity().add(quantity));
        batch.setLastUsedAt(LocalDateTime.now());
        // 🔒 全局兜底: 增加 usedQuantity 后断言 used+reserved≤receipt, 防超扣 (误伤-proof 后置校验)
        batch.assertConsumptionInvariant();

        if (batch.getCurrentQuantity().compareTo(BigDecimal.ZERO) == 0) {
            // 交接单 11-11 二.1: 数量用尽不盖掉质量结论 (不良品/质检中/过期/报废保持原状态)
            batch.setStatus(MaterialBatchStatus.whenExhausted(batch.getStatus(), MaterialBatchStatus.USED_UP));
        }

        materialBatchRepository.save(batch);
        log.info("使用批次数量: batchId={}, quantity={}", batchId, quantity);

        // F-034: 领料消耗后发布库存变更事件 → 触发低库存双向报警检测
        publishStockChangedEventIfApplicable(factoryId, batch, "OUT");
    }

    @Override
    public BigDecimal calculateInventoryValue(String factoryId) {
        BigDecimal value = materialBatchRepository.calculateInventoryValue(factoryId);
        return value != null ? value : BigDecimal.ZERO;
    }

    @Override
    public Map<String, BigDecimal> getInventoryByMaterialType(String factoryId) {
        List<Object[]> results = materialBatchRepository.sumQuantityByMaterialType(factoryId);
        Map<String, BigDecimal> inventory = new HashMap<>();

        for (Object[] result : results) {
            String materialTypeId = (String) result[0];
            BigDecimal quantity = (BigDecimal) result[1];
            // TODO: 获取原材料类型名称
            inventory.put("MaterialType-" + materialTypeId, quantity);
        }

        return inventory;
    }

    @Override
    @DataScope("created_by")
    public List<Map<String, Object>> getLowStockWarnings(String factoryId) {
        return evaluateLowStock(factoryId, null).warnings();
    }

    @Override
    @DataScope("created_by")
    public LowStockAssessment assessLowStock(String factoryId, String materialCategory) {
        return evaluateLowStock(factoryId, materialCategory);
    }

    private LowStockAssessment evaluateLowStock(String factoryId, String materialCategory) {
        List<Map<String, Object>> warnings = new ArrayList<>();
        List<UnconfiguredMaterial> missingThresholds = new ArrayList<>();
        int visibleMaterialCount = 0;

        DataScopeContext dsCtx = inventoryScope(factoryId);

        Set<String> visibleMaterialTypeIds = null;

        // 1. 获取所有激活的原材料类型（含 minStock 阈值）
        List<com.cretas.aims.entity.RawMaterialType> materialTypes =
                materialTypeRepository.findByFactoryIdAndIsActive(factoryId, true);

        // 2. 获取各原材料类型的当前库存汇总
        Map<String, BigDecimal> stockMap = new HashMap<>();
        if (dsCtx != null && dsCtx.isFiltered()) {
            List<Long> chain = inventoryCreatorIds(dsCtx);
            if (chain == null || chain.isEmpty()) {
                return new LowStockAssessment(0, warnings, missingThresholds);
            }
            visibleMaterialTypeIds = new HashSet<>();
            for (MaterialBatch batch : materialBatchRepository
                    .findByFactoryIdAndCreatedByIn(factoryId, chain, Pageable.unpaged()).getContent()) {
                if (batch.getMaterialTypeId() != null) {
                    visibleMaterialTypeIds.add(batch.getMaterialTypeId());
                }
                if (batch.getStatus() != MaterialBatchStatus.AVAILABLE
                        || (batch.getOwnership() != null
                        && batch.getOwnership() != com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED)) {
                    continue;
                }
                BigDecimal available = valueOrZero(batch.getReceiptQuantity())
                        .subtract(valueOrZero(batch.getUsedQuantity()))
                        .subtract(valueOrZero(batch.getReservedQuantity()));
                stockMap.merge(batch.getMaterialTypeId(), available, BigDecimal::add);
            }
        } else {
            List<Object[]> stockSummary = materialBatchRepository.sumQuantityByMaterialType(factoryId);
            for (Object[] row : stockSummary) {
                stockMap.put((String) row[0], (BigDecimal) row[1]);
            }
        }

        // 3. 对比阈值，生成预警
        for (com.cretas.aims.entity.RawMaterialType mt : materialTypes) {
            if (visibleMaterialTypeIds != null && !visibleMaterialTypeIds.contains(mt.getId())) {
                continue;
            }
            if (materialCategory != null && !materialCategory.isBlank() && !materialCategory.equals(mt.getCategory())) {
                continue;
            }
            visibleMaterialCount++;
            BigDecimal minStock = mt.getMinStock();
            if (minStock == null || minStock.compareTo(BigDecimal.ZERO) <= 0) {
                missingThresholds.add(new UnconfiguredMaterial(mt.getId(), mt.getName()));
                continue;
            }

            BigDecimal currentStock = stockMap.getOrDefault(mt.getId(), BigDecimal.ZERO);
            if (currentStock.compareTo(minStock) < 0) {
                BigDecimal gap = minStock.subtract(currentStock);
                double stockRatio = minStock.compareTo(BigDecimal.ZERO) > 0
                        ? currentStock.doubleValue() / minStock.doubleValue() * 100 : 0;

                String warningLevel;
                if (currentStock.compareTo(BigDecimal.ZERO) == 0) {
                    warningLevel = "CRITICAL";
                } else if (stockRatio < 30) {
                    warningLevel = "CRITICAL";
                } else if (stockRatio < 60) {
                    warningLevel = "WARNING";
                } else {
                    warningLevel = "INFO";
                }

                Map<String, Object> warning = new LinkedHashMap<>();
                warning.put("materialTypeId", mt.getId());
                warning.put("materialName", mt.getName());
                warning.put("materialCode", mt.getCode());
                warning.put("category", mt.getCategory());
                warning.put("currentStock", currentStock);
                warning.put("safetyStock", minStock);
                warning.put("unit", mt.getUnit());
                warning.put("gap", gap);
                warning.put("stockRatio", Math.round(stockRatio));
                warning.put("warningLevel", warningLevel);
                warnings.add(warning);
            }
        }

        // 按严重程度排序：CRITICAL > WARNING > INFO
        warnings.sort((a, b) -> {
            int priority = getLevelPriority((String) a.get("warningLevel"))
                    - getLevelPriority((String) b.get("warningLevel"));
            return priority;
        });

        log.info("低库存预警查询: factoryId={}, 预警数量={}", factoryId, warnings.size());
        return new LowStockAssessment(visibleMaterialCount, warnings, missingThresholds);
    }

    private static BigDecimal valueOrZero(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private int getLevelPriority(String level) {
        if ("CRITICAL".equals(level)) return 0;
        if ("WARNING".equals(level)) return 1;
        return 2;
    }

    /**
     * 🟢 PURE DISPLAY (fool-proof-design Rule 1, 2026-07-05): 批量查未小结报工消耗量,
     * mirror {@code FactoryStocktakeServiceImpl#loadUnsettledByBatch} 同一 SQL / 同一门控口径
     * ({@link com.cretas.aims.repository.MaterialConsumptionRepository#sumUnsettledConsumptionGroupedByBatch}),
     * 只是消费方从"盘点快照"换成"报损/调拨弹窗预警提示"。⛔ 只读聚合, 不修改任何批次/gate。
     * 无待扣的批次不在返回 map 中 (调用方按 0 处理); 空输入短路返回空 map。
     */
    @Override
    public Map<String, BigDecimal> getUnsettledConsumptionByBatchIds(String factoryId, List<String> batchIds) {
        Map<String, BigDecimal> map = new HashMap<>();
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
        for (Object[] row : materialConsumptionRepository.sumUnsettledConsumptionGroupedByBatch(factoryId, ids)) {
            if (row == null || row.length < 2 || row[0] == null) {
                continue;
            }
            Object sum = row[1];
            BigDecimal value = sum instanceof BigDecimal ? (BigDecimal) sum : new BigDecimal(String.valueOf(sum));
            map.put((String) row[0], value);
        }
        return map;
    }

    /**
     * F-034: after stock decreases, delegate minStock checks and deduped event publishing.
     */
    private void publishStockChangedEventIfApplicable(String factoryId, MaterialBatch batch, String changeType) {
        if (batch == null) {
            return;
        }
        inventoryLowStockEventPublisher.publishIfLowStock(factoryId, batch, changeType);
    }

    @Override
    public byte[] exportInventoryReport(String factoryId) {
        return exportInventoryReport(factoryId, null, null, false);
    }

    @Override
    public byte[] exportInventoryReport(String factoryId, LocalDate startDate, LocalDate endDate) {
        return exportInventoryReport(factoryId, startDate, endDate, false);
    }

    /**
     * 批次使用历史 —— 出库消耗 + 库存调整，按时间倒序。
     *
     * <h3>🔴 为什么重写 (2026-08-18 实测)</h3>
     * 这里原来是 {@code // TODO} 加一句 {@code return new ArrayList<>();}，<b>无条件返回空</b>。
     * 而它是唯一接到界面的那个出口：web-admin「调整历史」表
     * （{@code v-if="adjustHistory.length > 0"}）因此<b>永远不显示</b>，
     * RN「批次追溯页」出库记录节点因此<b>永远</b>显示「暂无出库记录」。
     *
     * <p>{@code /adjust} 明明写了完整的 {@code material_batch_adjustments}
     * （谁 / 何时 / 前后量 / 原因），用户却一条都看不到。
     * 判据九要的是「可查」，不是「库里有」。
     *
     * <p>⛔ 查不到操作人名字时写「未知操作人(ID xx)」而不是留空 —— 留空会被读成
     * 「系统自动操作」，那是假信息。
     */
    @Override
    public List<Map<String, Object>> getBatchUsageHistory(String factoryId, String batchId) {
        // 先确认批次属于本厂 —— 否则这个只读接口会变成跨租户探针
        materialBatchRepository.findByIdAndFactoryId(batchId, factoryId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次", "id", batchId));

        List<Map<String, Object>> history = new ArrayList<>();

        for (MaterialConsumption c : materialConsumptionRepository
                .findByFactoryIdAndBatchId(factoryId, batchId)) {
            if (c == null) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("type", "OUT");
            row.put("typeLabel", "出库");
            row.put("sourceType", c.getSourceType());
            row.put("occurredAt", c.getConsumptionTime());
            row.put("quantity", c.getQuantity());
            row.put("operatorId", c.getRecordedBy());
            row.put("operatorName", resolveOperatorName(c.getRecordedBy()));
            row.put("productionPlanId", c.getProductionPlanId());
            row.put("reason", c.getNotes());
            history.add(row);
        }

        for (MaterialBatchAdjustment a : materialBatchAdjustmentRepository
                .findByMaterialBatchIdOrderByAdjustmentTimeDesc(batchId)) {
            if (a == null) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("type", "ADJUST");
            row.put("typeLabel", "库存调整");
            row.put("sourceType", a.getAdjustmentType());
            row.put("occurredAt", a.getAdjustmentTime());
            row.put("quantity", a.getAdjustmentQuantity());
            row.put("quantityBefore", a.getQuantityBefore());
            row.put("quantityAfter", a.getQuantityAfter());
            row.put("operatorId", a.getAdjustedBy());
            row.put("operatorName", resolveOperatorName(a.getAdjustedBy()));
            row.put("reason", firstNonBlankText(a.getReason(), a.getNotes()));
            history.add(row);
        }

        for (com.cretas.aims.entity.quality.QcSampleStockMovement m : sampleMovementRepository == null
                ? java.util.List.<com.cretas.aims.entity.quality.QcSampleStockMovement>of()
                : sampleMovementRepository.findByFactoryIdAndStockTypeAndStockIdOrderByOccurredAtDescIdDesc(factoryId,
                        com.cretas.aims.entity.quality.QcSampleConsumption.StockType.MATERIAL_BATCH, batchId)) {
            boolean consumption = com.cretas.aims.entity.quality.QcSampleStockMovement.CONSUMPTION.equals(m.getMovementType());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("type", consumption ? "OUT" : "ADJUST");
            row.put("typeLabel", consumption ? "抽样消耗" : "抽样冲销");
            row.put("sourceType", m.getMovementType());
            row.put("occurredAt", m.getOccurredAt());
            row.put("quantity", m.getQuantity().abs());
            row.put("quantityBefore", m.getBalanceBefore());
            row.put("quantityAfter", m.getBalanceAfter());
            row.put("operatorId", m.getOperatorId());
            row.put("operatorName", resolveOperatorName(m.getOperatorId()));
            row.put("reason", "抽样登记 #" + m.getConsumptionId());
            history.add(row);
        }

        history.sort((x, y) -> {
            LocalDateTime a = (LocalDateTime) x.get("occurredAt");
            LocalDateTime b = (LocalDateTime) y.get("occurredAt");
            if (a == null && b == null) {
                return 0;
            }
            if (a == null) {
                return 1;   // 时间缺失的排最后, 但不丢
            }
            if (b == null) {
                return -1;
            }
            return b.compareTo(a);
        });
        return history;
    }

    /** ⛔ 查不到就说查不到, 不留空 —— 留空会被读成「系统自动操作」。 */
    private String resolveOperatorName(Long userId) {
        if (userId == null) {
            return "未记录操作人";
        }
        if (userRepository == null) {
            return "未知操作人(ID " + userId + ")";
        }
        return userRepository.findById(userId)
                .map(u -> firstNonBlankText(u.getFullName(), u.getUsername()))
                .filter(n -> n != null && !n.isBlank())
                .orElse("未知操作人(ID " + userId + ")");
    }

    private static String firstNonBlankText(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return b != null && !b.isBlank() ? b : null;
    }

    @Override
    public boolean checkBatchNumberExists(String batchNumber) {
        return materialBatchRepository.existsByBatchNumber(batchNumber);
    }

    @Override
    @Scheduled(cron = "0 0 2 * * ?", zone = "Asia/Shanghai") // 每天东八区凌晨2点执行
    @SchedulerLock(name = "MaterialBatchServiceImpl.autoCheckAndUpdateExpiredBatches", lockAtMostFor = "PT30M", lockAtLeastFor = "PT1M")
    public void autoCheckAndUpdateExpiredBatches() {
        log.info("开始自动检查过期批次");

        // 使用优化查询直接获取过期批次，避免全表扫描后过滤
        // 「今天」取东八区业务日 (InventoryExpiry), 不跟 JVM 默认时区走; 口径 expireDate < today 不变
        List<MaterialBatch> expiredBatches = materialBatchRepository.findAllExpiredAvailableBatches(
                com.cretas.aims.util.InventoryExpiry.today());

        for (MaterialBatch batch : expiredBatches) {
            batch.setStatus(MaterialBatchStatus.EXPIRED);
            materialBatchRepository.save(batch);
            log.info("自动标记批次过期: batchNumber={}", batch.getBatchNumber());
        }

        log.info("完成自动检查过期批次，共处理 {} 个批次", expiredBatches.size());
    }

    @Override
    public byte[] exportInventoryReport(String factoryId, LocalDate startDate, LocalDate endDate,
                                        boolean maskPrice) {
        log.info("开始导出库存报表: factoryId={}, startDate={}, endDate={}, maskPrice={}",
                factoryId, startDate, endDate, maskPrice);

        // 使用分页查询避免内存问题，每页1000条
        org.springframework.data.domain.Pageable pageable = org.springframework.data.domain.PageRequest.of(0, 10000);
        Page<MaterialBatch> batchPage = materialBatchRepository.findByFactoryId(factoryId, pageable);
        List<MaterialBatch> batches = batchPage.getContent();

        // 如果有日期范围，过滤批次
        if (startDate != null || endDate != null) {
            batches = batches.stream()
                    .filter(batch -> {
                        LocalDate receiptDate = batch.getReceiptDate();
                        if (receiptDate == null) return true;
                        if (startDate != null && receiptDate.isBefore(startDate)) return false;
                        if (endDate != null && receiptDate.isAfter(endDate)) return false;
                        return true;
                    })
                    .collect(Collectors.toList());
        }

        // 转换为导出DTO
        List<MaterialBatchExportDTO> exportData = batches.stream()
                .map(this::convertToExportDTO)
                .collect(Collectors.toList());

        log.info("准备导出 {} 条批次记录, maskPrice={}", exportData.size(), maskPrice);

        // RBAC defense-in-depth (P0-C sweep, 2026-05-12): mask purchasePrice + inventoryValue
        // via masked DTO when caller lacks procurement:price:view.
        if (maskPrice) {
            List<com.cretas.aims.dto.material.MaterialBatchMaskedExportDTO> maskedData = exportData.stream()
                    .map(com.cretas.aims.dto.material.MaterialBatchMaskedExportDTO::fromExportDTO)
                    .collect(Collectors.toList());
            return excelUtil.exportToExcel(maskedData,
                    com.cretas.aims.dto.material.MaterialBatchMaskedExportDTO.class, "库存报表");
        }
        return excelUtil.exportToExcel(exportData, MaterialBatchExportDTO.class, "库存报表");
    }

    /**
     * 将MaterialBatch转换为导出DTO
     */
    private MaterialBatchExportDTO convertToExportDTO(MaterialBatch batch) {
        // 获取关联的原材料类型名称（避免N+1，已通过@BatchSize优化）
        String materialTypeName = null;
        if (batch.getMaterialType() != null) {
            materialTypeName = batch.getMaterialType().getName();
        }

        // 获取关联的供应商名称
        String supplierName = null;
        if (batch.getSupplier() != null) {
            supplierName = batch.getSupplier().getName();
        }

        MaterialBatchExportDTO dto = MaterialBatchExportDTO.builder()
                .batchNumber(batch.getBatchNumber())
                .materialTypeName(materialTypeName)
                .supplierName(supplierName)
                .initialQuantity(batch.getInitialQuantity())
                .currentQuantity(batch.getCurrentQuantity())
                .usedQuantity(batch.getUsedQuantity())
                .reservedQuantity(batch.getReservedQuantity())
                .unit(batch.getQuantityUnit())
                .status(batch.getStatus() != null ? batch.getStatus().name() : "UNKNOWN")
                .storageLocation(batch.getStorageLocation())
                .purchasePrice(batch.getUnitPrice())
                .receiveDate(batch.getReceiptDate())
                .expiryDate(batch.getExpireDate())
                .qualityGrade(batch.getQualityCertificate())
                .notes(batch.getNotes())
                .build();

        // 计算库存价值和剩余天数
        dto.calculateInventoryValue();
        dto.calculateRemainingDays();

        return dto;
    }

    @Override
    public List<MaterialBatchDTO> getMaterialBatchesByType(String factoryId, String materialTypeId) {
        List<MaterialBatch> batches = materialBatchRepository.findByFactoryIdAndMaterialTypeId(factoryId, materialTypeId);
        return batches.stream()
                .map(materialBatchMapper::toDTO)
                .collect(Collectors.toList());
    }

    @Override
    public List<MaterialBatchDTO> getFIFOBatches(String factoryId, String materialTypeId, BigDecimal requiredQuantity) {
        List<MaterialBatch> availableBatches = materialBatchRepository.findAvailableBatchesFIFOByStatus(
                factoryId, materialTypeId, MaterialBatchStatus.AVAILABLE);

        List<MaterialBatchDTO> result = new ArrayList<>();
        BigDecimal totalQuantity = BigDecimal.ZERO;

        for (MaterialBatch batch : availableBatches) {
            if (totalQuantity.compareTo(requiredQuantity) >= 0) {
                break;
            }
            result.add(materialBatchMapper.toDTO(batch));
            totalQuantity = totalQuantity.add(batch.getRemainingQuantity());
        }

        return result;
    }

    @Override
    public List<MaterialBatchDTO> getFEFOBatches(String factoryId, String materialTypeId, BigDecimal requiredQuantity) {
        List<MaterialBatch> availableBatches = materialBatchRepository.findAvailableBatchesFEFO(
                factoryId, materialTypeId);

        List<MaterialBatchDTO> result = new ArrayList<>();
        BigDecimal totalQuantity = BigDecimal.ZERO;

        for (MaterialBatch batch : availableBatches) {
            if (totalQuantity.compareTo(requiredQuantity) >= 0) {
                break;
            }
            result.add(materialBatchMapper.toDTO(batch));
            totalQuantity = totalQuantity.add(batch.getRemainingQuantity());
        }

        return result;
    }

    /**
     * C-B2: 校验原料批次可用于生产。
     *
     * <p>食品安全防呆: 已过期/已报废/不良品/质检中的批次即便有剩余量也不可投入生产。
     * DEPLETED/USED_UP 已被剩余量检查挡 (remaining=0); 此处补防"有量但状态坏"的批次。</p>
     *
     * <p>INSPECTING (质检中) = 已收货待质检放行 (ReleaseDecisionTool 把 INSPECTING→AVAILABLE/
     * DEFECTIVE); 未放行前不得投产 (incoming QC gate)。FEFO/available 查询本就过滤 status='AVAILABLE'
     * 已排除 INSPECTING, 此处补防"显式传 INSPECTING batchId"的旁路 (use/consume 直接按 id 取批次)。</p>
     */
    private void assertMaterialBatchUsable(MaterialBatch batch) {
        com.cretas.aims.service.gate.MaterialBatchStateGate.assertUsable(batch);
    }

    /**
     * 排查 2026-11-10 A4/A5: use / reserve / consume 三个兄弟端点 (及走它们的 AI 工具) 共用的归属判断 ——
     * 带计划按计划判 ({@link com.cretas.aims.service.processentry.ProductionInventoryOwnershipGuard#assertMaterialBatchAllowed}),
     * 不带计划时客户所有的料不许领。物料大类取本厂物料类型, 拿不到传 null (守卫按最严格口径)。
     */
    private void assertIssuable(String factoryId, MaterialBatch batch, String productionPlanId) {
        boolean planClaimed = productionPlanId != null && !productionPlanId.isBlank();
        if (planClaimed && productionPlanRepository == null) {
            // ⛔ 拿不到计划就判不了归属 —— 不当「没关联计划」放过去
            throw new IllegalStateException("生产计划仓储未注入, 无法核对领料归属 (排查 A4/A5)");
        }
        com.cretas.aims.entity.ProductionPlan plan = !planClaimed ? null
                : productionPlanRepository.findById(productionPlanId)
                        .filter(p -> factoryId.equals(p.getFactoryId())).orElse(null);
        String mainCategory = batch.getMaterialTypeId() == null || materialTypeRepository == null ? null
                : materialTypeRepository.findById(batch.getMaterialTypeId())
                        .filter(t -> factoryId.equals(t.getFactoryId()))
                        .map(com.cretas.aims.entity.RawMaterialType::getMainCategory).orElse(null);
        com.cretas.aims.service.processentry.ProductionInventoryOwnershipGuard.assertIssuable(
                plan, planClaimed, batch, mainCategory, "batchId");
    }

    @Override
    @Transactional
    public MaterialBatchDTO useBatchMaterial(String factoryId, String batchId, BigDecimal quantity, String productionPlanId, Long operatorId) {
        return useBatchMaterial(factoryId, batchId, quantity, productionPlanId, operatorId, null);
    }

    /**
     * MaterialConsumption.productionPlanId 有外键指向 production_plans。传一个不存在的 ID
     * 会在落库时炸成通用 500 —— 在这里拦成可读的 404。
     *
     * <p>🔴 2026-08-13 接通 /consume 的计划ID 透传时**必须**配这道校验: 那条路以前
     * 恒为 null(controller 参数名走偏, 见该端点注释), 接上之后, 现存唯一的调用方
     * (RN BatchOperationsTestScreen) 传的是硬编码的 {@code 1} —— 不校验就是把一个
     * 静默丢弃直接换成 FK 500。
     */
    private void validateProductionPlanRef(String productionPlanId) {
        if (productionPlanId == null || productionPlanId.isBlank()) {
            return;   // 不关联计划是合法的 (WHOutboundIssueScreen 的领料出库就不传)
        }
        if (productionPlanRepository != null && !productionPlanRepository.existsById(productionPlanId)) {
            throw new BusinessException(404, "生产计划不存在: " + productionPlanId)
                    .withHint("请确认生产计划ID; 不关联计划时请不要传该参数")
                    .withHintTarget("productionPlanId");
        }
    }

    @Override
    @Transactional
    public MaterialBatchDTO useBatchMaterial(String factoryId, String batchId, BigDecimal quantity,
                                             String productionPlanId, Long operatorId, String notes) {
        // AI 工具可能传空串: 当没关联计划, 否则 "" 会写进消耗行的计划外键 (独立审查 L7)
        if (productionPlanId != null && productionPlanId.isBlank()) {
            productionPlanId = null;
        }
        validateProductionPlanRef(productionPlanId);
        MaterialBatch batch = materialBatchRepository.findByIdAndFactoryId(batchId, factoryId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次不存在"));

        // C-B2: 食品安全防呆 — 过期/报废/不良品批次不可投产。
        assertMaterialBatchUsable(batch);

        // 输入边界 (edge-case 审计 2026-06-24): 领料量必须 > 0。否则负数会绕过下面的
        // remaining<quantity 检查, 撞 DB 约束被脱敏成通用 409 "操作未能完成"。与 adjust/disposal/
        // transfer/receive 已有的 quantity<=0→400 守卫一致。
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(400, "领料数量必须大于0")
                    .withHint("请输入大于 0 的领料数量").withHintTarget("quantity");
        }
        // 排查 2026-11-10 A5: 归属与计划级领料同一道守卫 (AI 出库工具也改走本方法)。
        // 带计划按计划判; 不带计划时客户所有的料不许领 —— 领出去就认不出是给哪个客户订单用的。
        assertIssuable(factoryId, batch, productionPlanId);

        if (batch.getRemainingQuantity().compareTo(quantity) < 0) {
            throw new BusinessException(409, "批次剩余数量不足")
                    .withHint("请刷新批次库存或选择其他批次");
        }

        // 更新已使用数量 (remainingQuantity 会自动重新计算)
        batch.setUsedQuantity(batch.getUsedQuantity().add(quantity));
        batch.setLastUsedAt(LocalDateTime.now());
        // 🔒 全局兜底: 增加 usedQuantity 后断言 used+reserved≤receipt, 防超扣 (误伤-proof 后置校验)
        batch.assertConsumptionInvariant();

        // 如果用完了，更新状态
        // 注意: getRemainingQuantity() 现在是计算属性
        if (batch.getRemainingQuantity().compareTo(BigDecimal.ZERO) == 0) {
            batch.setStatus(MaterialBatchStatus.USED_UP);
        }

        // 🔴 2026-08-18: 出库【一律】留痕, 不再只在带生产计划时才记。
        //
        // 原来是 `if (productionPlanId != null)`, 而**工人真实用的那个屏幕从不传计划**
        // (WHOutboundIssueScreen 扫码出库确认页, body 只有 quantity) ⇒ 这个分支永远走不到。
        // 实测(批次 a5e3740e-…, 出库 0.01kg): material_consumptions 零新增、operation_logs 零行;
        // 变的只有 usedQuantity(累计值) 和 lastUsedAt(单个可变字段, 下次出库就被覆盖,
        // **连是谁出的都没记**)。判据: 库存录入/转移/手工出库都要留下可查痕迹。
        //
        // ⚠️ productionPlanId 为 null 是合法的(该列可空; TransferServiceImpl 的 TRANSFER_OUT
        //    行本来就不带计划) —— 不关联计划不等于不留痕。
        if (operatorId == null) {
            // ⛔ 记不下「是谁」的出库不许静默通过 —— 那正是这次要修的东西。
            throw new BusinessException(401, "无法识别操作人，无法记录出库痕迹")
                    .withHint("请重新登录后重试")
                    .withHintTarget("operator");
        }
        // C-B1 fix: 补齐 NOT NULL 字段 (unitPrice/totalCost/recordedBy), 否则 INSERT 失败 (500)。
        // 镜像 FactoryMaterialRequisitionServiceImpl 既有约定: 批次单价兜底 ZERO。
        BigDecimal unitPrice = batch.getUnitPrice() != null ? batch.getUnitPrice() : BigDecimal.ZERO;
        MaterialConsumption consumption = new MaterialConsumption();
        consumption.setFactoryId(factoryId);
        consumption.setProductionPlanId(productionPlanId);
        consumption.setBatchId(batchId);
        consumption.setQuantity(quantity);
        consumption.setUnitPrice(unitPrice);
        consumption.setTotalCost(quantity.multiply(unitPrice));
        consumption.setRecordedBy(operatorId);
        consumption.setConsumptionTime(LocalDateTime.now());
        // 不带计划的手工出库单独标一个来源, 别和报工领用混在一起
        consumption.setSourceType(productionPlanId != null ? "PRODUCTION_ISSUE" : "MANUAL_ISSUE");
        // 2026-08-13: 此前从不写 notes —— 生产库 39 条消耗记录该列全空,
        // 而 UseMaterialBatchRequest 一直对外公布 purpose/notes 两个字段。
        consumption.setNotes(notes);
        materialConsumptionRepository.save(consumption);

        MaterialBatchDTO result = materialBatchMapper.toDTO(materialBatchRepository.save(batch));

        // F-034: 报工领料消耗后发布库存变更事件 → 触发低库存双向报警检测
        publishStockChangedEventIfApplicable(factoryId, batch, "OUT");

        return result;
    }

    @Override
    @Transactional
    public MaterialBatchDTO adjustBatchQuantity(String factoryId, String batchId, BigDecimal newQuantity,
                                                String reason, Long adjustedBy) {
        MaterialBatch batch = materialBatchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次", "id", batchId));

        // 验证工厂ID
        if (!batch.getFactoryId().equals(factoryId)) {
            throw new BusinessException(403, "无权操作该批次")
                    .withHint("请联系管理员确认批次归属或切换工厂账号");
        }
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, batch.getCreatedBy(), "material_batches");
        com.cretas.aims.service.quality.release.MaterialBatchHoldService.assertNotOutsourceQuantityEdit(batch);

        // W-03 defense (Round 7): reject negative newQuantity before it reaches the
        // receipt_quantity arithmetic — otherwise it propagated to a DB constraint
        // and surfaced as a generic 500. Matches the guard in applyBatchQuantityDelta
        // (the 4-arg DELTA overload, renamed T-R5-4 / 2026-05-12).
        if (newQuantity == null || newQuantity.compareTo(BigDecimal.ZERO) < 0) {
            throw new BusinessException(400, "调整后数量不能为负数")
                    .withHint("请检查输入数量, 必须 ≥ 0");
        }

        BigDecimal oldQuantity = batch.getRemainingQuantity();
        BigDecimal targetQuantity = newQuantity.setScale(6, RoundingMode.HALF_UP);
        BigDecimal adjustment = targetQuantity.subtract(oldQuantity);

        // 注意: remainingQuantity 和 totalQuantity 都是计算属性
        // 要调整剩余数量，需要调整 receiptQuantity
        batch.setReceiptQuantity(batch.getReceiptQuantity().add(adjustment));

        // 记录调整
        MaterialBatchAdjustment adjustmentRecord = new MaterialBatchAdjustment();
        adjustmentRecord.setId(java.util.UUID.randomUUID().toString());
        adjustmentRecord.setMaterialBatchId(batchId);
        adjustmentRecord.setAdjustmentType(adjustment.compareTo(BigDecimal.ZERO) > 0 ? "INCREASE" : "DECREASE");
        adjustmentRecord.setQuantityBefore(oldQuantity);
        adjustmentRecord.setQuantityAfter(targetQuantity);
        adjustmentRecord.setAdjustmentQuantity(adjustment.abs());
        adjustmentRecord.setReason(reason);
        adjustmentRecord.setAdjustedBy(adjustedBy.longValue());
        adjustmentRecord.setAdjustmentTime(LocalDateTime.now());
        materialBatchAdjustmentRepository.save(adjustmentRecord);

        batch = materialBatchRepository.save(batch);
        if (adjustment.compareTo(BigDecimal.ZERO) < 0) {
            publishStockChangedEventIfApplicable(factoryId, batch, "ADJUST");
        }
        return materialBatchMapper.toDTO(batch);
    }

    /**
     * 「更正入库日期」的角色闸 —— 与<b>盘点审批</b>同一档。
     *
     * <p>取值与 {@code FactoryStocktakeServiceImpl.STOCKTAKE_APPROVAL_ROLES} 逐字相同, 由
     * {@code MaterialBatchReceiptDateCorrectionContractTest} 钉住两份一致 (形态 D′:
     * 抽不成一份就用闸钉住一致 —— 那个集合是另一个 service 的 private static, 跨类共享它
     * 会把两个模块焊死, 而并发 session 正在改那个文件)。
     *
     * <p><b>为什么是"审批"这一档而不是"发起盘点"那一档</b>: 盘点是四步
     * (发起→录入→提交→审批→生效), 前三步任何仓管都能做, 真正让差异落到库存上的是
     * 审批 + 生效。本动作是<b>单步立即生效、没有审批环节</b>, 所以门槛必须放在
     * "让它生效"的那一档。放在"发起"那一档 = 普通仓管随手就能改日期, 那就是本轮要挡的东西。
     *
     * <p>⚠️ 与 {@link #isPrivilegedInventoryRole} <b>刻意不同</b>: 那个方法把
     * {@code callerRole == null} 当成"内部调用"放行, 而本动作<b>没有任何内部调用方</b> ——
     * 唯一入口是 controller, 它总能从 JWT 拿到 role。这里的 null 只可能是拦截器没跑,
     * 那不是放行的理由。fail-closed。
     */
    private static final java.util.Set<String> RECEIPT_DATE_CORRECTION_ROLES = java.util.Set.of(
            "finance_manager", "factory_super_admin", "platform_admin");

    @Override
    @Transactional
    public MaterialBatchDTO correctReceiptDate(String factoryId, String batchId, LocalDate newReceiptDate,
                                               String reason, Long operatorId, String callerRole) {
        // ⚠️ 入参校验全部排在读批次/写库之前 —— 这样"被拒的请求一次写入都没发生过"是可断言的
        // (与 adjustBatchQuantity 那条 controller guard 同一条纪律)。
        if (newReceiptDate == null) {
            throw new BusinessException(400, "更正后的入库日期不能为空")
                    .withHint("请选择实际的入库日期")
                    .withHintTarget("receiptDate");
        }
        String trimmedReason = reason == null ? "" : reason.trim();
        if (trimmedReason.isEmpty()) {
            throw new BusinessException(400, "更正原因不能为空")
                    .withHint("入库日期更正会写入审计台账, 必须说明为什么改")
                    .withHintTarget("reason");
        }
        // 落库列是 varchar(255), 超长会炸成通用 500 —— 在这里拦成 400。
        // ⛔ 不截断: 审计原因被悄悄砍掉一半比报错更糟 (与 /adjust 的 reason 同一条纪律)。
        if (trimmedReason.length() > CORRECTION_REASON_MAX_LENGTH) {
            throw new BusinessException(400,
                    "更正原因过长(" + trimmedReason.length() + "/" + CORRECTION_REASON_MAX_LENGTH + " 字)")
                    .withHint("原因会原样写入审计台账, 请精简")
                    .withHintTarget("reason");
        }
        // 货不可能在将来收到。允许"今天"。
        if (newReceiptDate.isAfter(LocalDate.now())) {
            throw new BusinessException(400, "入库日期不能晚于今天")
                    .withHint("入库日期是货物实际到仓的日期, 不能填未来")
                    .withHintTarget("receiptDate");
        }

        String normalizedRole = callerRole == null ? "" : callerRole.toLowerCase();
        if (!RECEIPT_DATE_CORRECTION_ROLES.contains(normalizedRole)) {
            throw new BusinessException(403,
                    "更正入库日期需要财务经理或工厂管理员角色，当前角色：" + callerRole)
                    .withHint("入库日期决定先进先出的消耗顺序与期间归属, 与盘点审批同级; "
                            + "请联系财务经理 (finance_manager) 或工厂超管操作")
                    .withHintTarget("receiptDate")
                    .withSeverity("BLOCKING");
        }

        MaterialBatch batch = materialBatchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次", "id", batchId));
        if (!batch.getFactoryId().equals(factoryId)) {
            throw new BusinessException(403, "无权操作该批次")
                    .withHint("请联系管理员确认批次归属或切换工厂账号");
        }
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, batch.getCreatedBy(), "material_batches");

        LocalDate oldReceiptDate = batch.getReceiptDate();
        if (Objects.equals(oldReceiptDate, newReceiptDate)) {
            // 没变就不留痕: 一条 old = new 的审计行是噪声, 会稀释真正的更正
            // (DB 侧 chk_mbdc_changed 也拦这一条, 这里先给出人话)。
            throw new BusinessException(400, "入库日期没有变化")
                    .withHint("当前入库日期已经是 " + oldReceiptDate + ", 无需更正")
                    .withHintTarget("receiptDate");
        }

        // ⛔ 留痕器不在就不许改。required=true 的注入在 Spring 里不会为 null, 这道判断是给
        // "有人把它改成 required=false" 那一天留的 —— 静默不留痕比报错危险得多。
        if (materialBatchDateCorrectionRepository == null) {
            throw new BusinessException(500, "入库日期更正台账不可用, 本次更正未执行")
                    .withHint("留痕写不进去就不允许改动, 请联系技术支持");
        }

        MaterialBatchDateCorrection trace = MaterialBatchDateCorrection.builder()
                .id(java.util.UUID.randomUUID().toString())
                .factoryId(factoryId)
                .materialBatchId(batchId)
                .fieldName(MaterialBatchDateCorrection.FIELD_RECEIPT_DATE)
                .oldValue(oldReceiptDate)
                .newValue(newReceiptDate)
                .reason(trimmedReason)
                .correctedBy(operatorId)
                .correctedByRole(callerRole)
                .correctedAt(LocalDateTime.now())
                .build();
        // 同一个 @Transactional 里: 审计行写不进去(约束/连接失败), 批次的改动一起回滚。
        materialBatchDateCorrectionRepository.save(trace);

        batch.setReceiptDate(newReceiptDate);
        batch = materialBatchRepository.save(batch);

        log.info("更正批次入库日期: factoryId={}, batchId={}, {} → {}, role={}, operatorId={}",
                factoryId, batchId, oldReceiptDate, newReceiptDate, callerRole, operatorId);
        return materialBatchMapper.toDTO(batch);
    }

    /**
     * 解除挂载口径里的「已有消耗」: 返回给用户看的事实描述; 没有消耗返回 null。
     * 三个来源任一命中即算: used_quantity &gt; 0 / 终态或在制占用状态 / 有消耗记录(带 factory_id 查)。
     * ⚠️ 只看 used_quantity 不够: adjustBatchQuantity 的扣减写回 receipt_quantity, 不动 used_quantity。
     * 消耗记录仓储不在 = 不知道有没有消耗 ⇒ 按「已消耗」处理 (fail closed)。
     */
    private String consumptionEvidence(String factoryId, MaterialBatch batch) {
        if (batch.getUsedQuantity() != null && batch.getUsedQuantity().signum() > 0) {
            return "已领用 " + batch.getUsedQuantity().stripTrailingZeros().toPlainString()
                    + (batch.getQuantityUnit() == null ? "" : " " + batch.getQuantityUnit());
        }
        MaterialBatchStatus s = batch.getStatus();
        if (s == MaterialBatchStatus.DEPLETED || s == MaterialBatchStatus.USED_UP
                || s == MaterialBatchStatus.PRODUCING_RESERVED || s == MaterialBatchStatus.SCRAPPED) {
            return "状态为「" + s.getDisplayName() + "」";
        }
        if (materialConsumptionRepository == null) {
            return "消耗记录无法核对";
        }
        long records = materialConsumptionRepository.findByFactoryIdAndBatchIdPaged(
                factoryId, batch.getId(), org.springframework.data.domain.PageRequest.of(0, 1)).getTotalElements();
        if (records > 0) {
            return "已有 " + records + " 条消耗记录";
        }
        return null;
    }

    @Override
    @Transactional
    public MaterialBatchDTO unlinkSourceIndividual(String factoryId, String batchId, String reason,
                                                   Long operatorId, String callerRole) {
        // 入参校验排在读批次/写库之前: 被拒的请求一次写入都没发生过。
        String trimmedReason = reason == null ? "" : reason.trim();
        if (trimmedReason.isEmpty()) {
            throw new BusinessException(400, "解除原因不能为空")
                    .withHint("解除来源个体会改变这批原料的溯源源头, 必须说明为什么解除")
                    .withHintTarget("reason");
        }
        if (trimmedReason.length() > CORRECTION_REASON_MAX_LENGTH) {
            throw new BusinessException(400,
                    "解除原因过长(" + trimmedReason.length() + "/" + CORRECTION_REASON_MAX_LENGTH + " 字)")
                    .withHintTarget("reason");
        }
        MaterialBatch batch = materialBatchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次", "id", batchId));
        if (!factoryId.equals(batch.getFactoryId())) {
            throw new BusinessException(403, "无权操作该批次")
                    .withHint("请联系管理员确认批次归属或切换工厂账号");
        }
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, batch.getCreatedBy(), "material_batches");

        String oldIndividualId = batch.getSourceIndividualId();
        if (oldIndividualId == null || oldIndividualId.isBlank()) {
            throw new BusinessException(409, "该批次没有挂来源个体, 无需解除")
                    .withCode("SOURCE_INDIVIDUAL_NOT_LINKED")
                    .withHint("刷新批次列表查看最新状态");
        }
        // #1968 M-2: 解除已消耗批次会把它和下游移出当前挂载范围，因此另需权限，
        // 按可配置权限码判 (默认仓储主管 + 厂长), ⛔ 不写死岗位, 提示里也不写岗位名; 权限服务缺失一律拒绝。
        String consumption = consumptionEvidence(factoryId, batch);
        if (consumption != null && (permissionService == null || !permissionService.roleHasConfiguredPermission(
                factoryId, callerRole, PermissionService.SOURCE_INDIVIDUAL_UNLINK_CONSUMED_PERMISSION))) {
            throw new BusinessException(409, "该批次" + consumption
                    + "，解除会将批次及其下游移出当前挂载范围，需要「解除已消耗批次挂载」权限")
                    .withCode("SOURCE_INDIVIDUAL_LINK_CONSUMED")
                    .withHint("请联系管理员在权限配置中开通「解除已消耗批次挂载」权限");
        }
        // ⛔ 留痕器不在就不许改 —— 静默不留痕比报错危险。
        if (operationLogRepository == null) {
            throw new BusinessException(500, "操作日志不可用, 本次解除未执行")
                    .withHint("留痕写不进去就不允许改动, 请联系技术支持");
        }

        java.util.Map<String, Object> oldValue = new java.util.HashMap<>();
        oldValue.put("sourceIndividualId", oldIndividualId);
        oldValue.put("batchNumber", batch.getBatchNumber());
        java.util.Map<String, Object> newValue = new java.util.HashMap<>();
        newValue.put("sourceIndividualId", null);
        newValue.put("unlinkReason", trimmedReason);
        java.util.Map<String, Object> diffRow = new java.util.HashMap<>();
        diffRow.put("field", "sourceIndividualId");
        diffRow.put("from", oldIndividualId);
        diffRow.put("to", null);
        com.cretas.aims.entity.datacenter.OperationLog trace = com.cretas.aims.entity.datacenter.OperationLog.builder()
                .factoryId(factoryId)
                .userId(operatorId)
                .module("MATERIAL_BATCH")
                .action("UNLINK_SOURCE_INDIVIDUAL")
                .entityType("MaterialBatch")
                .entityId(batchId)
                .oldValue(oldValue)
                .newValue(newValue)
                .diff(java.util.List.of(diffRow))
                .summary("解除批次 " + batch.getBatchNumber() + " 的来源个体 " + oldIndividualId
                        + "; 原因: " + trimmedReason + "; 角色: " + callerRole)
                .success(Boolean.TRUE)
                .build();
        // 同一个 @Transactional: 日志写不进去, 批次的改动一起回滚。
        operationLogRepository.save(trace);

        batch.setSourceIndividualId(null);
        batch = materialBatchRepository.save(batch);
        log.info("解除批次来源个体: factoryId={}, batchId={}, oldSourceIndividualId={}, role={}, operatorId={}",
                factoryId, batchId, oldIndividualId, callerRole, operatorId);
        return materialBatchMapper.toDTO(batch);
    }

    @Override
    @Transactional
    public MaterialBatchDTO correctUnitPrice(String factoryId, String batchId, BigDecimal newUnitPrice,
                                             String reason, Long operatorId, String callerRole) {
        if (newUnitPrice == null || newUnitPrice.signum() <= 0) {
            throw new BusinessException(400, "批次估值单价必须大于 0")
                    .withHintTarget("unitPrice");
        }
        String trimmedReason = reason == null ? "" : reason.trim();
        if (trimmedReason.isEmpty() || trimmedReason.length() > CORRECTION_REASON_MAX_LENGTH) {
            throw new BusinessException(400, trimmedReason.isEmpty() ? "估值更正原因不能为空" : "估值更正原因不能超过 255 字")
                    .withHintTarget("reason");
        }
        String normalizedRole = callerRole == null ? "" : callerRole.toLowerCase();
        if (!RECEIPT_DATE_CORRECTION_ROLES.contains(normalizedRole)) {
            throw new BusinessException(403, "更正批次估值需要财务经理或工厂管理员角色")
                    .withHint("该动作会改变库存成本与生产成本, 权限与盘点审批同级")
                    .withHintTarget("unitPrice");
        }
        MaterialBatch batch = materialBatchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次", "id", batchId));
        if (!factoryId.equals(batch.getFactoryId())) {
            throw new BusinessException(403, "无权操作该批次");
        }
        BigDecimal old = batch.getUnitPrice();
        if (numericEquals(old, newUnitPrice)) {
            throw new BusinessException(400, "批次估值单价没有变化").withHintTarget("unitPrice");
        }
        com.cretas.aims.entity.material.MaterialBatchCostCorrection trace =
                com.cretas.aims.entity.material.MaterialBatchCostCorrection.builder()
                        .id(java.util.UUID.randomUUID().toString())
                        .factoryId(factoryId)
                        .materialBatchId(batchId)
                        .oldUnitPrice(old)
                        .newUnitPrice(newUnitPrice)
                        .reason(trimmedReason)
                        .correctedBy(operatorId)
                        .correctedByRole(callerRole)
                        .correctedAt(LocalDateTime.now())
                        .build();
        materialBatchCostCorrectionRepository.save(trace);
        batch.setUnitPrice(newUnitPrice);
        batch = materialBatchRepository.save(batch);
        recalculateMovingAvgPrice(batch.getMaterialTypeId(), batch.getCurrentQuantity(), newUnitPrice, batch.getId());
        log.info("更正批次估值: factoryId={}, batchId={}, {} -> {}, role={}, operatorId={}",
                factoryId, batchId, old, newUnitPrice, callerRole, operatorId);
        return materialBatchMapper.toDTO(batch);
    }

    @Override
    @Transactional
    public MaterialBatchDTO updateBatchStatus(String factoryId, String batchId, MaterialBatchStatus status,
                                              com.cretas.aims.service.discipline.MaterialBatchReleaseGuard.ManualChange change) {
        MaterialBatch batch = materialBatchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次", "id", batchId));

        // 验证工厂ID
        if (!batch.getFactoryId().equals(factoryId)) {
            throw new BusinessException(403, "无权操作该批次")
                    .withHint("请联系管理员确认批次归属或切换工厂账号");
        }
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, batch.getCreatedBy(), "material_batches");
        com.cretas.aims.service.quality.release.MaterialBatchHoldService.assertOutsourceManualStatus(batch, status);

        // D-S411-04 M2: 质检放行判了不合格的原料, 仓库页不能改回可用 (与处置放行 / 放行决策工具同一判定)
        com.cretas.aims.service.quality.release.MaterialQcRejectionGuard.assertMayBecome(
                qcReleaseRecordRepository, processTimeLimitEventRepository, batch, status);

        MaterialBatchStatus before = batch.getStatus();
        boolean release = com.cretas.aims.service.discipline.MaterialBatchReleaseGuard.isRelease(before, status);
        if (release) {
            if (materialBatchReleaseGuard == null) {
                throw new IllegalStateException("批次放行闸未装配, 拒绝放行 (纪律排查 A3)");
            }
            materialBatchReleaseGuard.assertManualReleaseAllowed(factoryId, batch, status, change);
        }
        // #1590 遗留 M5: 改成「质检中」= 扣留, 记下原状态; 改成「可用」= 解除扣留, 还原扣留前状态。
        // 与冻结工具 / 质检放行同一个实现 (MaterialBatchHoldService), ⛔ 不在这里直接 setStatus。
        if (status == com.cretas.aims.service.quality.release.MaterialBatchHoldService.HOLD_STATUS) {
            com.cretas.aims.service.quality.release.MaterialBatchHoldService.hold(batch);
        } else {
            batch.setStatus(com.cretas.aims.service.quality.release.MaterialBatchHoldService.releaseTarget(batch, status));
        }
        batch = materialBatchRepository.save(batch);
        if (release) {
            materialBatchReleaseGuard.recordIfRelease(factoryId, batch, before, batch.getStatus(), change.channel(),
                    change.reason(), null, change.operatorId(), change.operatorRole());
        }
        // 仓库页把「质检中」改成「可用」是一次放行, 改成不合格 / 鲜品等是离开质检中: 缺料实例都要跟着刷新,
        // 否则按旧缺口下采购单。与共用翻转同一个发布函数 (D-S411-04 复审 R1), ⛔ 不在这里手写事件。
        com.cretas.aims.service.quality.QualityDispositionInventoryService.publishMaterialStatusChange(
                applicationEventPublisher, this, batch, before);
        return materialBatchMapper.toDTO(batch);
    }

    @Override
    @Transactional
    public void reserveBatchMaterial(String factoryId, String batchId, BigDecimal quantity, String productionPlanId) {
        MaterialBatch batch = materialBatchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次", "id", batchId));

        // 验证工厂ID
        if (!batch.getFactoryId().equals(factoryId)) {
            throw new BusinessException(403, "无权操作该批次")
                    .withHint("请联系管理员确认批次归属或切换工厂账号");
        }
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, batch.getCreatedBy(), "material_batches");

        // 🔴 2026-08-13: 必须挡在「剩余是否够」之前 —— 负数天然满足 remaining >= quantity,
        // 会一路走到 reserved += 负数, 把 reserved 推成负值。而 currentQuantity =
        // receipt − used − reserved, reserved 为负时**可用量会大于实物量**;
        // DB 那道 ck_material_batch_no_overconsume (used+reserved ≤ receipt) 对负 reserved
        // 只会更容易满足, 兜不住。DTO 上的 @DecimalMin("0.01") 因 controller 没写 @Valid 从未生效。
        // 同类的 useBatchMaterial / consumeBatchMaterial 本来就有这道闸, 这里补齐对称。
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(400, "预留数量必须大于0")
                    .withHint("请填写大于 0 的预留数量")
                    .withHintTarget("reservedQuantity");
        }

        // 本方法**新建** ProductionPlanBatchUsage 行, 那张表的 production_plan_id 同样有
        // 外键指向 production_plans —— 传一个不存在的计划会炸成通用 500。与 use/consume
        // 用同一道校验, 免得同样的输入在四个兄弟端点上得到两种错误。
        // (releaseBatchReservation 是【查】已有 usage 行, 查不到只是静默跳过, 不会 500,
        //  在那里加校验属于另一种行为改变, 本次不动。)
        validateProductionPlanRef(productionPlanId);

        // 交接单 11-11 二.1: 预留是为投产占料, 与 use / consume 同一道状态闸。不拦的话, 不良品 / 质检中 / 冻结扣住的
        // 批次被预留满就变成 DEPLETED (结论被数量状态盖掉), 之后 consume 只看 DEPLETED 不挡投产 ⇒ 不合格料进了生产。
        assertMaterialBatchUsable(batch);
        // 排查 2026-11-10 A4: 归属与 use / consume 同一道 (原来预留不查归属, 客户来料能被占给别的计划)
        assertIssuable(factoryId, batch, productionPlanId);

        if (batch.getRemainingQuantity().compareTo(quantity) < 0) {
            throw new BusinessException(409, "批次剩余数量不足以预留")
                    .withHint("请刷新批次库存或减少预留数量");
        }

        // 更新预留数量 (remainingQuantity 会自动重新计算)
        batch.setReservedQuantity(batch.getReservedQuantity().add(quantity));
        // 🔒 全局兜底: 增加 reservedQuantity 后断言 used+reserved≤receipt, 防超预留 (误伤-proof 后置校验)
        batch.assertConsumptionInvariant();

        // 如果剩余量为0，更新状态为DEPLETED
        // 注意: getRemainingQuantity() 现在是计算属性
        batch.setStatus(reservationStatus(batch.getStatus(), batch.getRemainingQuantity(), BigDecimal.ZERO));

        materialBatchRepository.save(batch);
        publishStockChangedEventIfApplicable(factoryId, batch, "RESERVE");
        log.info("预留批次材料成功: batchId={}, quantity={}, remainingAfter={}, reservedTotal={}",
                batchId, quantity, batch.getRemainingQuantity(), batch.getReservedQuantity());

        // 记录批次使用关联
        ProductionPlanBatchUsage usage = new ProductionPlanBatchUsage();
        usage.setId(java.util.UUID.randomUUID().toString());
        usage.setProductionPlanId(productionPlanId);
        usage.setMaterialBatchId(batchId);
        usage.setReservedQuantity(quantity);
        usage.setUsedQuantity(BigDecimal.ZERO);
        usage.setPlannedQuantity(quantity); // 设置计划数量
        productionPlanBatchUsageRepository.save(usage);
    }

    @Override
    @Transactional
    public void releaseBatchReservation(String factoryId, String batchId, BigDecimal quantity, String productionPlanId) {
        MaterialBatch batch = materialBatchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次", "id", batchId));

        // 验证工厂ID
        if (!batch.getFactoryId().equals(factoryId)) {
            throw new BusinessException(403, "无权操作该批次")
                    .withHint("请联系管理员确认批次归属或切换工厂账号");
        }
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, batch.getCreatedBy(), "material_batches");

        // 🔴 2026-08-13: 同 reserveBatchMaterial —— 负数满足「预留够不够」这道比较,
        // 然后 reserved -= 负数 变成**用释放接口做预留**。同样挡在充足性检查之前。
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(400, "释放数量必须大于0")
                    .withHint("请填写大于 0 的释放数量")
                    .withHintTarget("releaseQuantity");
        }

        // 验证预留数量是否充足
        if (batch.getReservedQuantity().compareTo(quantity) < 0) {
            throw new BusinessException(409, "预留数量不足以释放")
                    .withHint("请刷新批次预留数据");
        }

        // 释放预留数量 (remainingQuantity 会自动增加)
        batch.setReservedQuantity(batch.getReservedQuantity().subtract(quantity));

        // 如果之前是DEPLETED状态，恢复为AVAILABLE
        // 注意: getRemainingQuantity() 现在是计算属性
        if (batch.getStatus() == MaterialBatchStatus.DEPLETED &&
            batch.getRemainingQuantity().compareTo(BigDecimal.ZERO) > 0) {
            // 判过不合格的批次释放预留后仍是不良品 (交接单 11-11 二.1)
            batch.setStatus(com.cretas.aims.service.quality.release.MaterialQcRejectionGuard.statusWhenRestored(
                    qcReleaseRecordRepository, processTimeLimitEventRepository, batch));
        }

        materialBatchRepository.save(batch);
        log.info("释放预留材料成功: batchId={}, quantity={}, remainingAfter={}, reservedTotal={}",
                batchId, quantity, batch.getRemainingQuantity(), batch.getReservedQuantity());

        // 更新批次使用关联
        ProductionPlanBatchUsage usage = productionPlanBatchUsageRepository
                .findByProductionPlanIdAndMaterialBatchId(productionPlanId, batchId)
                .orElse(null);

        if (usage != null) {
            usage.setReservedQuantity(usage.getReservedQuantity().subtract(quantity));
            if (usage.getReservedQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                productionPlanBatchUsageRepository.delete(usage);
            } else {
                productionPlanBatchUsageRepository.save(usage);
            }
        }
    }

    @Override
    @Transactional
    public void consumeBatchMaterial(String factoryId, String batchId, BigDecimal quantity, String productionPlanId, Long operatorId) {
        consumeBatchMaterial(factoryId, batchId, quantity, productionPlanId, operatorId, null);
    }

    @Override
    @Transactional
    public void consumeBatchMaterial(String factoryId, String batchId, BigDecimal quantity,
                                     String productionPlanId, Long operatorId, String notes) {
        validateProductionPlanRef(productionPlanId);
        MaterialBatch batch = materialBatchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("原材料批次", "id", batchId));

        if (!batch.getFactoryId().equals(factoryId)) {
            throw new BusinessException(403, "无权操作该批次")
                    .withHint("请联系管理员确认批次归属或切换工厂账号");
        }
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, batch.getCreatedBy(), "material_batches");

        // C-B1 fix: recordedBy 走 FK→users 必须真实操作人, 提前校验避免 INSERT 失败。
        if (operatorId == null) {
            throw new BusinessException(401, "无法识别操作人，无法记录消耗")
                    .withHint("请重新登录后重试");
        }

        // C-B2: 食品安全防呆 — 过期/报废/不良品批次不可投产。
        assertMaterialBatchUsable(batch);

        // 输入边界 (edge-case 审计 2026-06-24, reviewer ISSUE-3): 消耗量必须 > 0。否则负数会绕过下面的
        // reservedQuantity<quantity 检查 (任何正预留 > 负数), 把 usedQuantity/reservedQuantity 向反向写坏账。
        // 与 useBatchMaterial 的同款守卫对称。
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(400, "消耗数量必须大于0")
                    .withHint("请输入大于 0 的消耗数量").withHintTarget("quantity");
        }
        // 排查 2026-11-10 A4: 归属与 use / reserve 同一道 (AI material_batch_consume 也走这里)
        assertIssuable(factoryId, batch, productionPlanId);

        runConfiguredValidation(factoryId, "CONSUME",
                java.util.Map.of("batchId", batchId, "quantity", quantity));

        if (batch.getReservedQuantity().compareTo(quantity) < 0) {
            throw new BusinessException(409, "预留数量不足以消耗")
                    .withHint("请确认预留数量或重新预留");
        }

        batch.setReservedQuantity(batch.getReservedQuantity().subtract(quantity));
        batch.setUsedQuantity(batch.getUsedQuantity().add(quantity));
        batch.setLastUsedAt(LocalDateTime.now());
        // 🔒 全局兜底: 预留转消耗后断言 used+reserved≤receipt (净额不变, 误伤-proof 后置校验)
        batch.assertConsumptionInvariant();

        batch.setStatus(reservationStatus(batch.getStatus(), batch.getRemainingQuantity(), batch.getReservedQuantity()));

        materialBatchRepository.save(batch);
        log.info("消耗批次材料成功: batchId={}, quantity={}, reservedRemaining={}, usedTotal={}",
                batchId, quantity, batch.getReservedQuantity(), batch.getUsedQuantity());

        // C-B1 fix: 补齐 NOT NULL 字段 (unitPrice/totalCost/recordedBy), 否则 INSERT 失败 500。
        // 镜像 FactoryMaterialRequisitionServiceImpl 既有约定: 批次单价兜底 ZERO。recordedBy=真实操作人(上方已校验非空)。
        BigDecimal consumeUnitPrice = consumptionPrice(batch);
        MaterialConsumption consumption = new MaterialConsumption();
        consumption.setFactoryId(factoryId);
        consumption.setProductionPlanId(productionPlanId);
        consumption.setBatchId(batchId);
        consumption.setQuantity(quantity);
        consumption.setUnitPrice(consumeUnitPrice);
        consumption.setTotalCost(quantity.multiply(consumeUnitPrice));
        consumption.setRecordedBy(operatorId);
        consumption.setConsumptionTime(LocalDateTime.now());
        // 🔴 2026-08-27: 与上面 useBatchMaterial 那半对称 —— 此前这里**从不设 sourceType**。
        //
        // 后果不是 500, 是财务侧的静默错误: VoucherConsumptionSourcePolicy 对 null 返回 false
        //   ⇒ 这条领用**不进凭证**, 成本悄悄少算, 而且不会有任何人收到信号。
        //
        // ⚠️ 「生产库当前 0 行 NULL」不是保证 —— 本方法挂在 MaterialBatchController 的活端点上,
        //    还额外挂着 AI 工具 MaterialBatchConsumeTool, 两条路都能写出 NULL 来。
        //
        // ⛔ 不要改成裸 "PRODUCTION_ISSUE": 无计划时它就是手工出库, 与 :1665 用同一个三元判据。
        consumption.setSourceType(productionPlanId != null ? "PRODUCTION_ISSUE" : "MANUAL_ISSUE");
        // 2026-08-13: 同 useBatchMaterial —— ConsumeMaterialBatchRequest.notes 此前无处可去。
        consumption.setNotes(notes);
        materialConsumptionRepository.save(consumption);

        ProductionPlanBatchUsage usage = productionPlanBatchUsageRepository
                .findByProductionPlanIdAndMaterialBatchId(productionPlanId, batchId)
                .orElse(null);
        if (usage != null) {
            usage.setReservedQuantity(usage.getReservedQuantity().subtract(quantity));
            usage.setUsedQuantity(usage.getUsedQuantity().add(quantity));
            productionPlanBatchUsageRepository.save(usage);
        }

        if (applicationEventPublisher != null) {
            try {
                applicationEventPublisher.publishEvent(new com.cretas.aims.event.BatchMaterialConsumedEvent(
                        this, factoryId, batchId, quantity, productionPlanId));
            } catch (Exception e) { log.warn("Publish BatchMaterialConsumedEvent failed: {}", e.getMessage()); }
        }
        publishStockChangedEventIfApplicable(factoryId, batch, "OUT");
    }

    @Override
    public Map<String, Object> getInventoryStatistics(String factoryId) {
        Map<String, Object> statistics = new HashMap<>();

        // 总批次数
        long totalBatches = materialBatchRepository.countByFactoryId(factoryId);
        statistics.put("totalBatches", totalBatches);

        // 可用批次数
        long availableBatches = materialBatchRepository.countByFactoryIdAndStatus(factoryId, MaterialBatchStatus.AVAILABLE);
        statistics.put("availableBatches", availableBatches);

        // 过期批次数
        long expiredBatches = materialBatchRepository.countByFactoryIdAndStatus(factoryId, MaterialBatchStatus.EXPIRED);
        statistics.put("expiredBatches", expiredBatches);

        // 总库存价值
        BigDecimal totalValue = calculateInventoryValue(factoryId);
        statistics.put("totalValue", totalValue);

        // 按材料类型统计
        Map<String, BigDecimal> inventoryByType = getInventoryByMaterialType(factoryId);
        statistics.put("inventoryByType", inventoryByType);

        // 库存总量（跨物料类型汇总数量）
        // Bug fix (headed-audit): web-admin 库存盘点页 KPI 卡片读 statistics.totalQuantity，
        // 本方法之前从未返回该字段 → 卡片一直渲染空白。加法字段，不影响既有消费方。
        BigDecimal totalQuantity = inventoryByType.values().stream()
                .filter(java.util.Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        statistics.put("totalQuantity", totalQuantity);

        // 低库存预警数量（跨物料类型，与 getLowStockWarnings 同口径）
        // Bug fix (headed-audit): 前端 KPI 卡片读 statistics.lowStockCount，本方法之前
        // 从未返回该字段 → 卡片一直渲染空白。
        int lowStockCount = getLowStockWarnings(factoryId).size();
        statistics.put("lowStockCount", lowStockCount);

        // 即将过期批次数（7天内）
        List<MaterialBatch> expiringBatches = materialBatchRepository.findExpiringBatchesByStatus(
                factoryId, LocalDate.now().plusDays(7), MaterialBatchStatus.AVAILABLE);
        statistics.put("expiringBatchesCount", expiringBatches.size());
        // Bug fix (headed-audit): 前端 KPI 卡片读 statistics.expiringCount（别名，与
        // expiringBatchesCount 同值）。保留旧字段名向后兼容，新增 expiringCount 供前端读取。
        statistics.put("expiringCount", expiringBatches.size());

        return statistics;
    }

    @Override
    public BigDecimal getInventoryValuation(String factoryId) {
        return calculateInventoryValue(factoryId);
    }

    @Override
    @Transactional(readOnly = true)
    public List<MaterialStockSummaryDTO> listStockSummary(String factoryId) {
        List<MaterialStockSummaryDTO> summaries = materialBatchRepository.findStockSummaryByFactory(factoryId);
        // avgUnitPrice 在 SQL 之外计算回填: totalValue / totalQuantity (除零保护 → null)。
        // scale=4 + HALF_UP 对齐 moving_avg_price (precision 12 scale 4) 与 recalculateMovingAvgPrice。
        for (MaterialStockSummaryDTO s : summaries) {
            BigDecimal qty = s.getTotalQuantity();
            BigDecimal value = s.getTotalValue();
            if (qty != null && value != null && qty.compareTo(BigDecimal.ZERO) != 0) {
                s.setAvgUnitPrice(value.divide(qty, 4, java.math.RoundingMode.HALF_UP));
            } else {
                s.setAvgUnitPrice(null);
            }
        }
        return summaries;
    }

    @Override
    @Transactional
    public int handleExpiredBatches(String factoryId) {
        List<MaterialBatch> expiredBatches = materialBatchRepository.findExpiredBatchesByDate(
                factoryId, LocalDate.now());

        int count = 0;
        for (MaterialBatch batch : expiredBatches) {
            if (batch.getStatus() != MaterialBatchStatus.EXPIRED) {
                batch.setStatus(MaterialBatchStatus.EXPIRED);
                materialBatchRepository.save(batch);
                count++;
            }
        }

        return count;
    }

    @Override
    @Transactional
    public MaterialBatchDTO convertToFrozen(String factoryId, String batchId, ConvertToFrozenRequest request) {
        log.info("开始转冻品: factoryId={}, batchId={}", factoryId, batchId);

        // 1. 查询原材料批次
        MaterialBatch batch = materialBatchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("批次不存在: " + batchId));

        // 2. 验证工厂ID
        if (!factoryId.equals(batch.getFactoryId())) {
            throw new BusinessException(403, "批次不属于该工厂")
                    .withHint("请联系管理员确认批次归属或切换工厂账号");
        }
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, batch.getCreatedBy(), "material_batches");

        // 3. 验证批次状态（只有鲜品可以转冻品）
        if (batch.getStatus() != MaterialBatchStatus.FRESH) {
            throw new BusinessException(409, "只有鲜品批次可以转为冻品，当前状态: " + batch.getStatus())
                    .withHint("请刷新批次状态或选择鲜品批次");
        }

        // 4. 保存原始存储位置（用于撤销时恢复）
        String originalStorageLocation = batch.getStorageLocation();

        // 5. 更新批次状态和存储位置
        batch.setStatus(MaterialBatchStatus.FROZEN);
        // 受控词表 —— 判据见 WarehouseLocationCatalog。转冻品要落到具体冻位,
        // 不能是「冷冻库」这种描述(2026-08-27 实测 RN 侧就在传这个字面量)。
        //
        // ⚠️ null = **不改动**, ⛔ 不是「清空」: 原写法是无条件 setStorageLocation(...),
        //    调用方不传位置时会把批次已有的位置**抹掉**。转冻品是改状态, 不该顺手
        //    删掉「它在哪」这个信息 —— 原位置只在 notes 里留了一行文本, 抹掉就找不回来了。
        String frozenLocation =
                locationCatalog.requireConfiguredLocation(batch.getFactoryId(), request.getStorageLocation());
        if (frozenLocation != null) {
            batch.setStorageLocation(frozenLocation);
        }

        // 6. 在notes中记录转换信息（包括原始存储位置）
        String existingNotes = batch.getNotes() != null ? batch.getNotes() : "";
        String convertNote = String.format("\n[%s] 转冻品操作 - 操作人ID:%d, 转换日期:%s, 原存储位置:%s",
                LocalDateTime.now().toString(),
                request.getConvertedBy(),
                request.getConvertedDate().toString(),
                originalStorageLocation != null ? originalStorageLocation : "未知");

        if (request.getNotes() != null && !request.getNotes().isEmpty()) {
            convertNote += ", 备注: " + request.getNotes();
        }

        batch.setNotes(existingNotes + convertNote);

        // 6. 保存批次
        MaterialBatch savedBatch = materialBatchRepository.save(batch);

        log.info("转冻品成功: batchId={}, newStatus={}", batchId, savedBatch.getStatus());

        // 7. 转换为DTO返回
        return materialBatchMapper.toDTO(savedBatch);
    }

    @Override
    @Transactional
    public MaterialBatchDTO undoFrozen(String factoryId, String batchId, UndoFrozenRequest request) {
        log.info("开始撤销转冻品: factoryId={}, batchId={}", factoryId, batchId);

        // 1. 查询原材料批次
        MaterialBatch batch = materialBatchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("批次不存在: " + batchId));

        // 2. 验证工厂ID
        if (!factoryId.equals(batch.getFactoryId())) {
            throw new BusinessException(403, "批次不属于该工厂")
                    .withHint("请联系管理员确认批次归属或切换工厂账号");
        }
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, batch.getCreatedBy(), "material_batches");

        // 3. 验证批次状态（只有冻品可以撤销）
        if (batch.getStatus() != MaterialBatchStatus.FROZEN) {
            throw new BusinessException(409, "只有冻品批次可以撤销，当前状态: " + batch.getStatus())
                    .withHint("请刷新批次状态或选择冻品批次");
        }

        // 4. 从notes中解析最后转换时间并验证时间窗口
        String notes = batch.getNotes() != null ? batch.getNotes() : "";
        LocalDateTime convertedTime = extractLastConvertTime(notes);

        if (convertedTime == null) {
            throw new BusinessException(409, "无法找到转换时间记录，无法撤销")
                    .withHint("数据缺失, 请联系管理员手工处理");
        }

        LocalDateTime now = LocalDateTime.now();
        long minutesPassed = java.time.Duration.between(convertedTime, now).toMinutes();

        // 防御性检查：如果时间为负数（转换时间在未来），也视为超时
        if (minutesPassed < 0) {
            throw new BusinessException(
                "转换时间异常（时间戳在未来），无法撤销。请检查系统时间设置。"
            );
        }

        if (minutesPassed > 10) {
            throw new BusinessException(
                String.format("转换已超过10分钟（已过%d分钟），无法撤销", minutesPassed)
            );
        }

        log.info("转换时间: {}, 当前时间: {}, 已过: {}分钟", convertedTime, now, minutesPassed);

        // 5. 恢复为FRESH状态
        batch.setStatus(MaterialBatchStatus.FRESH);

        // 6. 恢复存储位置（优先使用请求中指定的位置，其次从notes中提取原始位置）
        String targetStorageLocation = request.getStorageLocation();
        if (targetStorageLocation == null || targetStorageLocation.isBlank()) {
            targetStorageLocation = extractOriginalStorageLocation(notes);
        }
        if (targetStorageLocation != null && !targetStorageLocation.equals("未知")) {
            // 受控词表 —— 判据见 WarehouseLocationCatalog。
            // ⚠️ 这条是「解冻回滚」从 notes 里恢复旧位置: 旧值可能是历史脏值,
            //    恢复不出来就留 null(未分配), ⛔ 不把一个不是位置的字符串写回去。
            batch.setStorageLocation(
                    locationCatalog.requireConfiguredLocation(batch.getFactoryId(), targetStorageLocation));
            log.info("恢复存储位置: {}", targetStorageLocation);
        }

        // 7. 在notes中记录撤销信息（使用兼容方法获取有效值）
        Integer effectiveOperatorId = request.getEffectiveOperatorId();
        String effectiveReason = request.getEffectiveReason();
        String undoNote = String.format("\n[%s] 撤销转冻品操作 - 操作人ID:%s, 原因: %s",
                LocalDateTime.now().toString(),
                effectiveOperatorId != null ? effectiveOperatorId.toString() : "未知",
                effectiveReason);
        batch.setNotes(notes + undoNote);

        // 7. 保存批次
        MaterialBatch savedBatch = materialBatchRepository.save(batch);
        log.info("撤销转冻品成功: batchId={}, newStatus={}", batchId, savedBatch.getStatus());

        // 8. 转换为DTO返回
        return materialBatchMapper.toDTO(savedBatch);
    }

    /**
     * 从notes中提取最后一次转冻品的时间
     */
    private LocalDateTime extractLastConvertTime(String notes) {
        if (notes == null || notes.isEmpty()) {
            return null;
        }

        try {
            // 查找最后一个转冻品记录的时间戳
            // 格式: [2025-11-20T16:53:39.766951] 转冻品操作 - ...
            String[] lines = notes.split("\n");
            for (int i = lines.length - 1; i >= 0; i--) {
                String line = lines[i];
                if (line.contains("转冻品操作")) {
                    int start = line.indexOf('[');
                    int end = line.indexOf(']');
                    if (start >= 0 && end > start) {
                        String timeStr = line.substring(start + 1, end);
                        return LocalDateTime.parse(timeStr);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("解析转换时间失败: {}", e.getMessage());
        }

        return null;
    }

    /**
     * 从notes中提取原始存储位置
     */
    private String extractOriginalStorageLocation(String notes) {
        if (notes == null || notes.isEmpty()) {
            return null;
        }

        try {
            // 查找最后一个转冻品记录中的原存储位置
            // 格式: [2025-11-20T16:53:39.766951] 转冻品操作 - 操作人ID:1, 转换日期:2025-11-20, 原存储位置:A区-01货架
            String[] lines = notes.split("\n");
            for (int i = lines.length - 1; i >= 0; i--) {
                String line = lines[i];
                if (line.contains("转冻品操作") && line.contains("原存储位置:")) {
                    int start = line.indexOf("原存储位置:") + 6;  // "原存储位置:".length() = 6
                    // 查找下一个逗号或行尾
                    int comma = line.indexOf(",", start);
                    int end = comma > 0 ? comma : line.length();
                    String location = line.substring(start, end).trim();
                    log.info("从notes中提取到原存储位置: {}", location);
                    return location;
                }
            }
        } catch (Exception e) {
            log.warn("解析原存储位置失败: {}", e.getMessage());
        }

        return null;
    }

    /**
     * 一物一码: 复用 EncodingRule (MATERIAL_BATCH) 原子序号生成系统批次号。
     *
     * <p>转录 6.9 行62/68/105: "编码16位=前10位固定段+后段流水号系统生成"、"流水号自动生成
     * 非手填"、"编号自动生成防手敲重码"。EncodingRule.incrementSequence 走 DB UPDATE 原子自增,
     * 跨并发唯一; 配合 {@link #generateUniqueBatchNumber} 的 existsBy 兜底, 保证全局唯一。</p>
     *
     * <p>fail-open: encodingRuleService 缺失 (旧上下文/测试) 或生成异常时回退到
     * MB-{factoryId}-{YYYYMMDD}-{millis%10000} 默认格式, 不阻断入库。</p>
     */
    private String generateMaterialBatchNumber(String factoryId) {
        if (encodingRuleService != null) {
            try {
                String code = encodingRuleService.generateCode(factoryId, "MATERIAL_BATCH");
                if (code != null && !code.isBlank()) {
                    return code;
                }
            } catch (Exception e) {
                log.warn("EncodingRule 生成原料批次号失败, 回退默认格式: {}", e.getMessage());
            }
        }
        String date = java.time.LocalDate.now()
                .format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
        String seq = String.format("%04d", System.currentTimeMillis() % 10000);
        return "MB-" + factoryId + "-" + date + "-" + seq;
    }

    /**
     * 生成唯一批次号 (existsBy 兜底防撞)。baseNumber 为空时用时间戳兜底, 不返 null。
     */
    private String generateUniqueBatchNumber(String baseNumber) {
        String base = (baseNumber != null && !baseNumber.isBlank())
                ? baseNumber
                : "MB-" + System.currentTimeMillis();
        String batchNumber = base;
        int counter = 0;

        while (materialBatchRepository.existsByBatchNumber(batchNumber)) {
            counter++;
            batchNumber = base + "-" + counter;
        }

        return batchNumber;
    }

    @Override
    @Transactional
    public void recalculateMovingAvgPrice(String materialTypeId, java.math.BigDecimal receiptQty,
                                          java.math.BigDecimal receiptPrice, String newBatchId) {
        com.cretas.aims.entity.RawMaterialType materialType =
                materialTypeRepository.findById(materialTypeId).orElse(null);
        if (materialType == null) {
            log.warn("recalculateMovingAvgPrice: materialType {} not found, skip", materialTypeId);
            return;
        }
        updateMovingAvgPrice(materialType, receiptQty, receiptPrice, newBatchId);
    }

    /**
     * 入库时更新物料类型的移动平均价
     * 公式: 新均价 = (现有总量 × 现均价 + 入库数量 × 入库价) / (现有总量 + 入库数量)
     */
    private void updateMovingAvgPrice(com.cretas.aims.entity.RawMaterialType materialType,
                                      java.math.BigDecimal receiptQty, java.math.BigDecimal receiptPrice,
                                      String newBatchId) {
        updateMovingAvgPrice(materialType, receiptQty, receiptPrice, newBatchId, false);
    }

    /**
     * Rebuilds moving average after a receipt. Keyed FREE_GIFT receipts are
     * real zero-cost layers; ordinary callers retain the historical zero-price
     * skip rule.
     */
    private void updateMovingAvgPrice(com.cretas.aims.entity.RawMaterialType materialType,
                                      java.math.BigDecimal receiptQty, java.math.BigDecimal receiptPrice,
                                      String newBatchId, boolean allowZeroPrice) {
        if (receiptQty == null || receiptPrice == null
                || receiptQty.compareTo(java.math.BigDecimal.ZERO) <= 0
                || receiptPrice.compareTo(java.math.BigDecimal.ZERO) < 0
                || (!allowZeroPrice && receiptPrice.compareTo(java.math.BigDecimal.ZERO) == 0)) {
            if (allowZeroPrice) throw new BusinessException(409, "赠品数量或成本层缺失，已停止入库")
                    .withHint("请核对赠品数量、单位和成本层后重试");
            return;
        }
        if (materialMovingAverageCalculator != null) {
            try {
                List<MaterialBatch> allBatches = materialBatchRepository
                        .findByFactoryIdAndMaterialTypeId(materialType.getFactoryId(), materialType.getId());
                List<com.cretas.aims.service.inventory.cost.MaterialMovingAverageCalculator.CostLayer> layers =
                        allBatches.stream()
                                .map(batch -> new com.cretas.aims.service.inventory.cost.MaterialMovingAverageCalculator.CostLayer(
                                        batch.getCurrentQuantity(), batch.getQuantityUnit(), batch.getUnitPrice(), batch.getId()))
                                .toList();
                var result = materialMovingAverageCalculator.calculate(
                        materialType.getId(), materialType.getUnit(), layers);
                if (!result.complete()) {
                    if (allowZeroPrice) throw new BusinessException(409,
                            "赠品入库成本重建失败，已停止入库；请先核对历史成本和单位换算")
                            .withHint("请补齐历史成本层或单位换算配置后重试赠品入库");
                    log.warn("Moving-average rebuild skipped for materialType={}: {}",
                            materialType.getId(), result.issues());
                    return;
                }
                materialType.setMovingAvgPrice(result.averagePrice());
                materialTypeRepository.save(materialType);
                log.info("Moving-average rebuilt: materialType={}, normalizedQty={} {}, totalValue={}, newAvg={}",
                        materialType.getName(), result.normalizedQuantity(), materialType.getUnit(),
                        result.totalValue(), result.averagePrice());
            } catch (Exception e) {
                if (allowZeroPrice) throw new BusinessException(409,
                        "赠品入库成本重建失败，整笔入库已停止，请核对历史成本与单位后重试", e)
                        .withHint("请核对历史成本层与单位配置后重试赠品入库");
                log.warn("Moving-average rebuild failed without blocking receipt: materialType={}, error={}",
                        materialType.getId(), e.getMessage());
            }
            return;
        }
        if (allowZeroPrice) throw new BusinessException(503, "赠品入库成本计算服务不可用，已停止入库");
        try {
            // 直接用增量公式: newAvg = (existingQty * currentAvg + receiptQty * receiptPrice) / (existingQty + receiptQty)
            // 不依赖 findAvailableBatchesFEFO 查询（该查询有 enum 状态匹配问题）
            java.math.BigDecimal currentAvg = materialType.getMovingAvgPrice();
            List<MaterialBatch> allBatches = materialBatchRepository
                    .findByFactoryIdAndMaterialTypeId(
                            materialType.getFactoryId(), materialType.getId());
            java.math.BigDecimal existingQty = allBatches.stream()
                    .filter(b -> b.getId() == null || !b.getId().equals(newBatchId))
                    .map(b -> b.getCurrentQuantity() != null ? b.getCurrentQuantity() : java.math.BigDecimal.ZERO)
                    .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);
            if (currentAvg == null) {
                // Existing stock with unknown cost must remain unknown rather
                // than being silently valued at zero.
                if (existingQty.compareTo(java.math.BigDecimal.ZERO) > 0) {
                    return;
                }
                currentAvg = java.math.BigDecimal.ZERO;
            }

            java.math.BigDecimal totalValue = existingQty.multiply(currentAvg)
                    .add(receiptQty.multiply(receiptPrice));
            java.math.BigDecimal totalQty = existingQty.add(receiptQty);

            if (totalQty.compareTo(java.math.BigDecimal.ZERO) > 0) {
                java.math.BigDecimal newAvg = totalValue.divide(totalQty, 4, java.math.RoundingMode.HALF_UP);
                materialType.setMovingAvgPrice(newAvg);
                materialTypeRepository.save(materialType);
                log.info("更新移动均价: materialType={}, 现有量={}, 入库量={}, 新均价={}",
                        materialType.getName(), existingQty, receiptQty, newAvg);
            }
        } catch (Exception e) {
            log.warn("更新移动均价失败(不影响入库): materialType={}, error={}",
                    materialType.getId(), e.getMessage());
        }
    }
}

package com.cretas.aims.service.yield.impl;

import com.cretas.aims.service.yield.costview.ByproductCostAllocation;
import com.cretas.aims.service.yield.costview.ByproductCostAllocation.Weight;
import static com.cretas.aims.service.yield.costview.ByproductCostAllocation.Reason.MISSING_MAIN_WEIGHT;

import com.cretas.aims.dto.FactorySettingsDTO;
import com.cretas.aims.service.yield.balance.MaterialBalanceCalculator;
import com.cretas.aims.service.yield.balance.MaterialBalanceThresholdProvider;
import com.cretas.aims.dto.yield.BatchYieldDTO;
import com.cretas.aims.dto.yield.CostReconcileResult;
import com.cretas.aims.dto.yield.MaterialBatchRef;
import com.cretas.aims.dto.yield.MaterialInputRequest;
import com.cretas.aims.dto.yield.OrderYieldSummaryDTO;
import com.cretas.aims.dto.yield.WipRowDTO;
import com.cretas.aims.dto.yield.YieldLimitsDTO;
import com.cretas.aims.dto.yield.YieldReportRequest;
import com.cretas.aims.dto.processentry.ProcessSheetRowRequest;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductWorkProcess;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.ProductionReport;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.entity.SemiFinishedInventoryTransaction;
import com.cretas.aims.entity.WorkProcess;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.processentry.ProcessSheetRow;
import com.cretas.aims.entity.workprocess.WorkProcessTask;
import com.cretas.aims.entity.workprocess.ProcessParamCheck;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.repository.ProcessSheetRowRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;
import com.cretas.aims.repository.SemiFinishedInventoryTransactionRepository;
import com.cretas.aims.repository.WorkProcessRepository;
import com.cretas.aims.entity.recipe.ProcessMaterialRecipe;
import com.cretas.aims.repository.lineage.BatchLineageEdgeRepository;
import com.cretas.aims.repository.ProductWorkProcessAssigneeRepository;
import com.cretas.aims.repository.recipe.ProcessMaterialRecipeRepository;
import com.cretas.aims.repository.workprocess.WorkProcessTaskRepository;
import com.cretas.aims.repository.workflow.WorkflowTaskPortRepository;
import com.cretas.aims.entity.workflow.WorkflowTaskPort;
import com.cretas.aims.service.ProcessingService;
import com.cretas.aims.service.wip.WipInventoryService;
import com.cretas.aims.service.workprocess.WorkProcessTaskService;
import com.cretas.aims.service.yield.CostReconcileService;
import com.cretas.aims.service.yield.YieldCalculationService;
import com.cretas.aims.service.yield.YieldReportService;
import com.cretas.aims.utils.ReportAuthGuard;
import com.cretas.aims.util.BackdateWindowValidator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.cretas.aims.dto.yield.StepYieldDTO;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class YieldReportServiceImpl implements YieldReportService {

    private static final String YIELD = "YIELD";
    private static final BigDecimal DEFAULT_TOLERANCE = new BigDecimal("0.30");
    private static final BigDecimal BD_60 = BigDecimal.valueOf(60);

    private record BatchCloseReadiness(
            boolean ready,
            String message,
            int incompleteTaskCount,
            List<String> incompleteTaskSummary) {
    }

    private final ProductionReportRepository reportRepo;
    private final WorkProcessTaskRepository taskRepo;
    private final WorkProcessRepository processRepo;
    private final YieldCalculationService calcSvc;
    private final ProcessingService processingService;
    private final FactorySettingsRepository factorySettingsRepo;
    private final MaterialBatchRepository materialBatchRepository;
    private final ProductTypeRepository productTypeRepository;
    private final ProductionBatchRepository productionBatchRepository;
    private final ProductionPlanRepository productionPlanRepository;
    private final SemiFinishedInventoryRepository wipRepo;
    private final BatchLineageEdgeRepository lineageEdgeRepo;
    private final ObjectMapper objectMapper;
    private final ProcessMaterialRecipeRepository recipeRepository;
    private final WipInventoryService wipInventoryService;
    private final ProductWorkProcessAssigneeRepository pwpAssigneeRepository;
    private final com.cretas.aims.repository.ProductWorkProcessRepository productWorkProcessRepository;
    private final CostReconcileService costReconcileService;
    private final ProcessSheetRowRepository processSheetRowRepository;
    private final EntityManager entityManager;

    @Autowired
    private com.cretas.aims.service.quality.QualityDefectItemService defectItemService;

    @Autowired
    private WorkflowTaskPortRepository workflowTaskPortRepository;

    @Autowired(required = false)
    private com.cretas.aims.service.processentry.WorkflowTaskProgressWriter workflowTaskProgressWriter;

    /** 工艺参数产品标准: 取本任务所属运行时实例(=计划锁定的工艺版本快照)里的画布参数; 未注入 = 旧行为。 */
    @Autowired(required = false)
    private com.cretas.aims.repository.workflow.ProductionWorkflowInstanceRepository workflowInstanceRepo;

    @Autowired
    private com.cretas.aims.service.production.TaskMaterialBatchPickerService taskMaterialBatchPickerService;

    @Autowired
    private SemiFinishedInventoryTransactionRepository wipTransactionRepository;

    /** C-074/C-075/X-10: 补录时效锁 (optional, fail-open 向后兼容). */
    /** 缺口 16 跨客户领料: 字段注入只为既有单测装配; 领用时没有它 ⇒ 500, 不放行。 */
    @Autowired(required = false)
    private com.cretas.aims.service.processentry.IntermediateOwnershipGuard intermediateOwnershipGuard;

    /** 工序间 / 投料时限 (缺口 14)。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.foodsafety.timelimit.ProcessTimeLimitService processTimeLimitService;

    @Autowired(required = false)
    private BackdateWindowValidator backdateWindowValidator;

    /** 迁移 P5 R36 的「现在」; 测试可替换。 */
    private java.time.Clock clock = java.time.Clock.systemUTC();

    void setClock(java.time.Clock clock) { this.clock = clock; }

    /** Process-parameter deviation case hook; optional for old constructor-based unit fixtures. */
    @Autowired(required = false)
    private com.cretas.aims.service.shortage.ProcessParamDeviationCaseService processParamDeviationCaseService;

    /**
     * 生产仓「报工即占用」——{@code material_batches.reserved_quantity} 的唯一写入方。
     *
     * <p>本类<b>两处</b>建带 {@code materialBatchRefs} 的报工 ({@code submitReport} /
     * {@code recordMaterialInput}), 两处都要占, 否则「谁占了料」这件事在两条提交路径上不一致。
     *
     * <p>Required wiring: a report carrying raw-material references may never
     * bypass reservation. Missing manual wiring is rejected before cost/save.
     */
    @Autowired
    private com.cretas.aims.service.production.WorkshopReportReservationService workshopReservationService;

    /**
     * RAW_TO_PRODUCTION 血缘边接线点 (App 报工领料)。字段注入 (required=false) 不改构造器 ——
     * 与 ClerkProcessEntryServiceImpl 同款, 见 LineageEdgeWiringContractTest。
     */
    @Autowired(required = false)
    private com.cretas.aims.service.lineage.LineageEdgeRecorder lineageEdgeRecorder;

    /** 按工艺图解锁 (缺口 04)。字段注入 (required=false) 不改构造器, 见 WorkflowStepUnlockWiringContractTest。 */
    @Autowired(required = false)
    private com.cretas.aims.service.workprocess.WorkflowStepUnlockGuard unlockGuard;

    /** 工序首检闸 (V20261115_62), 与工序任务完工同一判据。required=false 不改构造器; 没注入 = 不查首检。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.quality.firstarticle.FirstArticleGate firstArticleGate;

    /** 返工计划的来源半成品: 报工时算占用、超量, 投料下拉里给出来 (D-S315-01)。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.production.SecondaryPlanFeedService secondaryPlanFeedService;

    /** 缺口 06 汇合配比校验。字段注入 (required=false) 不改构造器, 见 BlendRatioWiringContractTest。 */
    @Autowired(required = false)
    private com.cretas.aims.service.workflow.BlendRatioCheck blendRatioCheck;

    /** 缺口 03 回料比例上限 (App 领用回料半成品)。字段注入 (required=false) 不改构造器。 */
    @Autowired(required = false)
    private com.cretas.aims.service.workflow.ReworkRatioCheck reworkRatioCheck;

    /**
     * App 报工 {@code material_batch_refs} → RAW_TO_PRODUCTION 边。本类建带领料引用报工的
     * <b>两处</b> (submitReport / recordMaterialInput) 都调这里。
     *
     * <p>🔴 2026-10-24 prod 实测: 近 60 天 14 个投入元素只有 1 个有边 —— 这条路从来没写过。
     *
     * <p>时机 = 提交 (与「提交即进账/占用」同一时机, 见 WorkshopReportReservationService)。
     * 「每个批次用了多少」⛔ 不在这里另算: 取 {@code reservationOf} (占用与三条释放共用的唯一口径,
     * 同报工同批次多条引用已求和, 0/负数/非数字不计)。单位: 该批次所有引用单位一致才写, 否则 null (不知道)。
     * 幂等键 report:&lt;id&gt;:material:&lt;批次&gt;, 与回填同一个键。
     *
     * <p>⚠️ 已知限制: 边表 append-only, 报工之后被驳回/冲销时这条边不会撤回 (meta 带 reportId 可回查状态)。
     */
    private void recordReportMaterialLineage(String factoryId, ProductionReport saved, Long workerId, String origin) {
        if (lineageEdgeRecorder == null || saved == null || saved.getBatchId() == null) {
            return;
        }
        Map<String, BigDecimal> byBatch =
                com.cretas.aims.service.production.WorkshopReportReservationService.reservationOf(saved);
        for (Map.Entry<String, BigDecimal> e : byBatch.entrySet()) {
            Map<String, Object> meta = new HashMap<>();
            meta.put("origin", origin);
            meta.put("reportId", saved.getId());
            if (saved.getWorkProcessTaskId() != null) {
                meta.put("workProcessTaskId", saved.getWorkProcessTaskId());
            }
            lineageEdgeRecorder.recordRawToProduction(factoryId, e.getKey(), saved.getBatchId(),
                    e.getValue(), uniformRefUnit(saved, e.getKey()), workerId,
                    com.cretas.aims.service.lineage.LineageEdgeRecorder.reportMaterialRefKey(saved.getId(), e.getKey()),
                    meta);
        }
    }

    /** 某批次在本报工所有引用上的单位；不一致或缺失 ⇒ null (未知), ⛔ 不挑一个。 */
    private static String uniformRefUnit(ProductionReport report, String materialBatchId) {
        String unit = null;
        for (Map<String, Object> ref : report.getMaterialBatchRefs()) {
            if (ref == null || ref.get("materialBatchId") == null
                    || !materialBatchId.equals(ref.get("materialBatchId").toString().trim())) {
                continue;
            }
            Object u = ref.get("unit");
            String s = u == null ? null : u.toString().trim();
            if (s == null || s.isEmpty() || (unit != null && !unit.equals(s))) {
                return null;
            }
            unit = s;
        }
        return unit;
    }

    /**
     * A-F1/F2: 报工/领料前校验批次已开工。
     *
     * <p>六扇门需求 (requirements-catalog 行288/289): "开工前先看匹配工序和负责人再开工; 开工后批次工序
     * 自动下发到对应人手机APP, 登录账号后可选择报工" —— <b>开工(开始生产)是报工的前置步骤</b>。
     * {@code ProcessingServiceImpl.startProduction} 把批次置 IN_PROGRESS, 系统其它操作 (line 168/204/2393)
     * 都已校验 IN_PROGRESS, 唯独报工/领料漏了 → PLANNED 批次也能报工 (批次状态停在"计划中"但报工照过)。</p>
     *
     * <p>放行: IN_PROGRESS / PRODUCING / PAUSED。拦: PLANNED/PLANNING (尚未开工) + COMPLETED/CANCELLED (终态)。
     * 批次不存在 (旧数据/边界) → 不在此拦, 交下游处理 (向后兼容)。</p>
     */
    private ProductionBatch assertBatchStartedForReport(String factoryId, Long batchId, String action) {
        if (batchId == null) {
            return null;
        }
        ProductionBatch pb;
        try {
            pb = productionBatchRepository.findByIdAndFactoryId(batchId, factoryId).orElse(null);
        } catch (RuntimeException e) {
            // fail-open: 读不到批次状态 (DB 瞬时故障) 不阻塞报工; report 真存不下时下游 save 会失败。
            // 与本服务既有 fail-soft 哲学一致 (rollup/lineage 写入失败也不阻塞)。
            log.warn("批次开工状态校验读取失败 (fail-open 放行): batchId={}, err={}", batchId, e.getMessage());
            return null;
        }
        if (pb == null) {
            return null;
        }
        if (isWorkflowReport(pb)) {
            // 整单撤回和 Workflow 逐道录入先锁计划，再锁批次。
            String planId = pb.getProductionPlanId();
            productionPlanRepository.findByIdAndFactoryId(planId, factoryId)
                    .flatMap(plan -> productionPlanRepository.findByIdForUpdate(planId))
                    .filter(plan -> factoryId.equals(plan.getFactoryId()))
                    .orElseThrow(() -> new BusinessException(409, "生产计划状态已变化，请刷新后重试")
                            .withCode("PRODUCTION_PLAN_CONFLICT")
                            .withHint("请刷新后重新打开该计划，确认状态再报工"));
        }
        // A locking query can reuse the managed instance from the initial read.
        entityManager.detach(pb);
        ProductionBatch lockedBatch = productionBatchRepository.findByIdAndFactoryIdForUpdate(batchId, factoryId)
                .filter(batch -> batch.getDeletedAt() == null)
                .orElseThrow(this::archivedReportBatch);
        ProductionBatchStatus st = lockedBatch.getStatus();
        if (st == ProductionBatchStatus.PLANNED || st == ProductionBatchStatus.PLANNING) {
            throw new BusinessException(409, "批次尚未开始生产，无法" + action)
                    .withHint("请先由主管在该批次点击「开始生产」后再" + action);
        }
        if (st == ProductionBatchStatus.COMPLETED || st == ProductionBatchStatus.CANCELLED) {
            throw new BusinessException(409, "批次已" + st.getDescription() + "，不可再" + action)
                    .withHint("如需调整请走撤回/重开流程");
        }
        return lockedBatch;
    }

    private BusinessException archivedReportBatch() {
        return new BusinessException(409, "生产批次已转历史，请刷新后重试")
                .withCode("PRODUCTION_REPORT_BATCH_ARCHIVED")
                .withHint("请刷新生产计划，从新批次重新打开报工");
    }

    private static boolean isWorkflowReport(ProductionBatch batch) {
        return batch != null && batch.getProductionPlanId() != null
                && batch.getWorkflowSelectionMode() == ProductionBatch.WorkflowSelectionMode.WORKFLOW;
    }

    @Override
    @Transactional
    public Map<String, Object> submitReport(String factoryId, Long batchId, Long workerId, YieldReportRequest req) {
        // ── 幂等: 同一次点击的重试不许再扣一次料 ──
        //
        // 2026-08-17 生产实测: 提交两次【完全相同】的领用报工(间隔 37ms), 两次都 200、
        // 产生两条报工、库存 consumed 0.00 → 1.00 —— 领 0.5 扣了 1.0。
        // 防护此前只在前端(disabled={submitting}), 网络重试/离线重发/进程重开/API 直调
        // 全都绕得过去; 而报工改成【提交即入账】之后, 重复提交 = 库存立刻被多扣。
        //
        // ⛔ 不用时间窗去重: 报工是合法高频动作(分段报工/领两批料/多人分报),
        //    时间窗会误拦正当操作, 而会误拦的闸最后一定被绕开或关掉。
        // 设计卡 docs/decisions/2026-08-17-报工幂等用客户端请求号而非时间窗.md
        String clientRequestId = req.getClientRequestId();
        if (clientRequestId != null && !clientRequestId.isBlank()) {
            // ⚠️ 作用域必须含【工序】: 2026-08-17 对抗审计第 2 轮实测, 只按 (工厂, 号) 查重时
            //    用第②道的号提交第③道 → 第③道被静默吞掉(返回第②道的 reportId),
            //    工人报了、系统说成功、其实什么都没记 —— 比双扣更隐蔽。
            //    幂等守的是「同一次点击的重试」, 而一次点击必然属于某一道工序。
            Optional<ProductionReport> dup = reportRepo
                    .findFirstByFactoryIdAndWorkProcessTaskIdAndClientRequestIdAndDeletedAtIsNull(
                            factoryId, req.getWorkProcessTaskId(), clientRequestId);
            if (dup.isPresent()) {
                log.info("[幂等] 同号重复提交, 返回原报工: factoryId={} clientRequestId={} reportId={}",
                        factoryId, clientRequestId, dup.get().getId());
                Map<String, Object> replay = new HashMap<>();
                replay.put("reportId", dup.get().getId());
                replay.put("idempotentReplay", true);
                return replay;   // ⛔ 不新建、不报错 —— 重试就该拿到第一次的结果
            }
        }

        // C-074/C-075/X-10: 补录时效锁 — 报工业务日期不得早于 T-maxDays (默认 T-2)
        if (backdateWindowValidator != null) {
            backdateWindowValidator.assertWithinWindow(factoryId, req.getBusinessDate(), "报工");
        }
        // 迁移 P5: 皮重 ≥ 0 且净重不为负; R36 称重起止时间不晚于现在 5 分钟以上 (前端字段旁也提示, 这里兜底)
        com.cretas.aims.service.yield.WeighingEntryRules.assertTare(req.getTareWeight(), req.getOutputQuantity(),
                req.getTareWeight() == null || com.cretas.aims.service.unit.impl.UnitContractServiceImpl
                        .describeBuiltIn(req.getOutputUnit())
                        .map(u -> u.dimension() == com.cretas.aims.service.unit.UnitDimension.MASS)
                        .orElse(false));
        com.cretas.aims.service.yield.WeighingEntryRules.assertNotLaterThanNow(
                req.getBusinessDate(), req.getLaborSegments(), clock);
        com.cretas.aims.service.yield.WeighingEntryRules.assertSegmentsStartBeforeEnd(req.getLaborSegments());
        // 复审 M4: 不良总量跟产出单位走; 分摊行单位一致才比合计, 不一致不比并标出 (UNIT_MISMATCH)
        String defectBreakdownCheck = com.cretas.aims.service.yield.WeighingEntryRules.assertDefectBreakdown(
                req.getDefectQuantity(), req.getOutputUnit(), req.getDefectBreakdown());
        if (req.getWorkProcessTaskId() == null) {
            throw new BusinessException(400, "缺少必填字段: workProcessTaskId")
                    .withHint("请选择工序任务").withHintTarget("workProcessTaskId");
        }
        // A-F1/F2: 批次须已开工 (开工→报工 是六扇门明确需求顺序)。
        ProductionBatch reportBatch = assertBatchStartedForReport(factoryId, batchId, "报工");
        boolean workflowReport = isWorkflowReport(reportBatch);
        // 三阶段报工 (单元1): 阶段标记 INPUT/SEGMENT/OUTPUT; null = 旧式整合报工 (向后兼容)。
        String reportKind = normalizeReportKind(req.getReportKind());
        boolean isInput = "INPUT".equals(reportKind);
        boolean isSegment = "SEGMENT".equals(reportKind);
        boolean isOutput = "OUTPUT".equals(reportKind);
        boolean isLegacy = reportKind == null;
        boolean hasSourceWip = req.getSourceWipNo() != null && !req.getSourceWipNo().isBlank();
        // outputQuantity 必填仅在产出阶段 (OUTPUT) 或旧式整合报工 (legacy); INPUT/SEGMENT 阶段无产出。
        if ((isLegacy || isOutput) && req.getOutputQuantity() == null) {
            throw new BusinessException(400, "缺少必填字段: outputQuantity")
                    .withHint("请填写本道产出量").withHintTarget("outputQuantity");
        }
        WorkProcessTask t = (workflowReport
                ? taskRepo.findByFactoryIdAndIdForUpdate(factoryId, req.getWorkProcessTaskId())
                : taskRepo.findByFactoryIdAndId(factoryId, req.getWorkProcessTaskId()))
                .orElseThrow(() -> new BusinessException(404, "工序任务不存在: " + req.getWorkProcessTaskId()));
        if (!Objects.equals(batchId, t.getProductionBatchId())) {
            throw new BusinessException(409, "工序任务不属于当前生产批次")
                    .withHint("请从该工序任务所属的生产批次重新打开报工，核对批次与任务后再提交");
        }
        // 缺口 04: 按工艺图解锁 —— 上游产出的料还没到, 这一道不能报 (领料 / 工时段 / 产出都算)。
        // 写在任何落库之前; 幂等重放已在上面提前返回, 不受影响。
        if (unlockGuard != null) {
            unlockGuard.assertUnlocked(factoryId, t);
        }
        // 工序首检 (工厂开关 = 拦截): 这次报工会把任务记成完成 (产出 / 旧式整合报工 且没选「续报」) 而首检没合格 → 409。
        // 写在任何落库之前; 部分产出续报 (markComplete=false)、领料、工时段不拦。开关关 / 提示时只问一次开关。
        if (firstArticleGate != null && (isOutput || isLegacy) && !Boolean.FALSE.equals(req.getMarkComplete())) {
            firstArticleGate.assertCanComplete(factoryId, t);
        }

        // 工序成本配置继承: 报工未传成本字段时, 从工序定义(ProductWorkProcess)继承默认值
        // (防呆: 操作员不手填会计类别/包装明细; 生产铺开一次性配置, 真实报工自动带出)。req 显式传值优先。
        // costCategory/auxAllocMethod 用"首个非 null"聚合(幂等), 任意阶段继承安全;
        // packagingDetail 是"跨报工拼接"(累加), 多阶段/多次报工各自继承会重复计 → 仅首条报工继承 (见下方 isFirstReportForTask 处)。
        String effCostCategory = req.getCostCategory();
        List<Map<String, Object>> effPackagingDetail = req.getPackagingDetail();
        String effAuxAllocMethod = req.getAuxAllocMethod();
        com.cretas.aims.entity.ProductWorkProcess pwpConfig = null;
        if (t.getProductWorkProcessId() != null
                && (effCostCategory == null || effPackagingDetail == null || effAuxAllocMethod == null)) {
            pwpConfig = productWorkProcessRepository
                    .findByFactoryIdAndId(factoryId, t.getProductWorkProcessId()).orElse(null);
            if (pwpConfig != null) {
                if (effCostCategory == null) effCostCategory = pwpConfig.getDefaultCostCategory();
                if (effAuxAllocMethod == null) effAuxAllocMethod = pwpConfig.getAuxAllocMethod();
                // packagingDetail 不在此继承; 延后到 isFirstReportForTask 已知处, 防多报工拼接重复计成本
            }
        }

        // T121 归属鉴权 — 操作员必须是工序 join 表中的负责人之一 (或兜底 responsible_worker_id); 主管可代报任意任务。
        boolean isSupervisor = ReportAuthGuard.isSupervisor(ReportAuthGuard.currentRole());
        if (t.getProductWorkProcessId() != null) {
            // T121: load multi-assignee set from join table (fallback to assigned_to for old tasks)
            java.util.List<Long> joinAssigneeIds = pwpAssigneeRepository
                    .findByProductWorkProcessId(t.getProductWorkProcessId())
                    .stream()
                    .map(a -> a.getWorkerId())
                    .collect(java.util.stream.Collectors.toList());
            // Determine the responsible_worker_id from the PWP row (task.assignedTo is the primary)
            ReportAuthGuard.assertCanReport(t.getAssignedTo(), joinAssigneeIds, workerId, isSupervisor);
        } else {
            // Legacy path: no productWorkProcessId → single-value check
            ReportAuthGuard.assertCanReport(t.getAssignedTo(), workerId, isSupervisor);
        }

        // 三阶段字段隔离 (防御: 防止误填的非本阶段字段污染同 task 跨报工累加)。
        // "生效值": 阶段决定哪些请求字段被采纳, 其余强制 null。legacy (null) 全采纳 (行为完全不变)。
        //   INPUT  : 留 input/inputUnit/materialBatchRefs/sourceWipNo/evidenceImages; output/segment/byproduct/waste/sample 强制 null。
        //   SEGMENT: 留 laborSegments(单段回退 workerCount/workMinutes)/evidenceImages; input/output/material/byproduct/waste/sample 强制 null。
        //   OUTPUT : 留 output/outputUnit/byproducts/waste/sample/evidenceImages; input/segment 强制 null。
        BigDecimal effInput = (isSegment || isOutput) ? null : req.getInputQuantity();
        String effInputUnit = (isSegment || isOutput) ? null : req.getInputUnit();
        BigDecimal effOutput = (isInput || isSegment) ? null : req.getOutputQuantity();
        String effOutputUnit = (isInput || isSegment) ? null : req.getOutputUnit();
        var defectAllocations = req.getDefectItems() == null || req.getDefectItems().isEmpty()
                ? List.<com.cretas.aims.service.quality.QualityDefectItemService.Allocation>of()
                : defectItemService.validateAllocations(factoryId, t.getWorkProcessId(),
                        req.getDefectQuantity(), !isInput && !isSegment, req.getDefectItems());
        List<YieldReportRequest.LaborSegment> effSegs = (isInput || isOutput) ? null : req.getLaborSegments();
        List<MaterialBatchRef> effMaterialRefs = (isSegment || isOutput) ? null : req.getMaterialBatchRefs();
        validateWorkflowRequestUnits(factoryId, t, effInput, effInputUnit, effOutput, effOutputUnit, effMaterialRefs);
        BigDecimal rawTaskQuantity = validateReportMaterialRefs(factoryId, batchId, t, effMaterialRefs);
        BigDecimal effSourceWipQuantity = (isSegment || isOutput || !hasSourceWip) ? null : sourceWipQuantity(req, effInput);
        validateMaterialQuantityBasis(t, rawTaskQuantity, effInput, effSourceWipQuantity);
        List<YieldReportRequest.Byproduct> effByproducts = (isInput || isSegment) ? null : req.getByproducts();
        BigDecimal effWaste = (isInput || isSegment) ? null : req.getWasteQuantity();
        Integer effSampleRetain = (isInput || isSegment) ? null : req.getSampleRetainQuantity();
        // 单段 workerCount/workMinutes (旧路径回退): SEGMENT/legacy 计工时; INPUT/OUTPUT 不计。
        Integer effReqWorkMinutes = (isInput || isOutput) ? null : req.getWorkMinutes();
        Integer effReqWorkerCount = (isInput || isOutput) ? null : req.getWorkerCount();

        // M3: targetWorkerId (代报) 仅主管可用; 操作员传则忽略, 强制为登录者。
        Long effectiveWorker = (isSupervisor && req.getTargetWorkerId() != null) ? req.getTargetWorkerId() : workerId;

        // — G7 部分领用防呆 (Rule 1): 报工带 sourceWipNo 时, 校验 inputQuantity ≤ 源 WIP 可申领余额 —
        // 可申领余额 = 库存余额 - 待审批占用; 校验在保存前, 通过 WipInventoryService 保持两条报工栈口径一致。
        // sourceWipNo=null → 走旧路径 (首道领原料 / 老批次, 向后兼容, 不查 WIP)。
        // 三阶段 (单元1): 领料发生在 INPUT 阶段 (或 legacy); SEGMENT/OUTPUT 阶段不消耗源 WIP (input 已被隔离为 null)。
        SemiFinishedInventory sourceWip = null;
        if ((isInput || isLegacy) && hasSourceWip) {
            // 缺口 16: 领用方 = 本批次的计划; 代工客户的半成品只能领进同一客户的计划
            if (intermediateOwnershipGuard == null) {
                throw new BusinessException(500, "半成品归属校验服务未就绪, 不能领用半成品");
            }
            // 返工计划领自己的来源 (D-S315-01): 开工占用的部分不看余额, 超量在 coveredByHold 里拦。
            BigDecimal coveredByHold = secondaryPlanFeedService == null ? BigDecimal.ZERO
                    : secondaryPlanFeedService.coveredByHold(
                            factoryId, batchId, req.getSourceWipNo(), effSourceWipQuantity, null);
            sourceWip = wipInventoryService.validateSourceWip(
                    factoryId, intermediateOwnershipGuard.ofProductionBatch(factoryId, batchId),
                    req.getSourceWipNo(),
                    effSourceWipQuantity == null ? null : effSourceWipQuantity.subtract(coveredByHold),
                    effInputUnit, null);
            // 缺口 14: 工序间时限 —— 报工这一刻就是投料; 审批过账时不再判, 否则合法投料会事后失败
            if (processTimeLimitService != null) {
                processTimeLimitService.assertSemiFeedForTask(factoryId, t, sourceWip, effSourceWipQuantity, workerId);
            }
        }

        // 前置查该 task 已有 YIELD 报工: 决定是否首条 + 作双写求和基数
        List<ProductionReport> existingTaskReports = reportRepo.findYieldReportsByTask(factoryId, t.getId());
        boolean isFirstReportForTask = existingTaskReports.isEmpty();

        // 副产品限产品目录 (服务端兜底, 不只靠前端)
        assertByproductsInCatalog(factoryId, effByproducts);

        // 包装模板继承: 仅首条报工继承 (packagingDetail 跨报工拼接累加, 多阶段/多次报工各自继承会重复计成本)。
        // req 显式传值优先; 仅当本次未传且为该 task 首条报工时, 从工序定义继承一次。
        if (effPackagingDetail == null && isFirstReportForTask && pwpConfig != null) {
            effPackagingDetail = pwpConfig.getPackagingTemplate();
        }

        // — A.4/A.5: 逐道成本 (人工 + 材料), 诚实 null 传播 (缺输入则该项 null, 绝不默认 0) —
        // 人工成本依赖本道 WorkProcess.standardHourlyRate; sourceWip 已在上方解析 (G7 路径)。
        // 三阶段 (单元1): 材料成本算在 INPUT 阶段 (effMaterialRefs 仅 INPUT/legacy 非空), 人工成本算在 SEGMENT 阶段
        //   (effSegs/effReqWork* 仅 SEGMENT/legacy 非空); OUTPUT 阶段两者均 null (成本在 INPUT/SEGMENT 报工上)。
        WorkProcess costWp = processRepo.findById(t.getWorkProcessId()).orElse(null);
        BigDecimal hourlyRate = costWp == null ? null : costWp.getStandardHourlyRate();
        // 适配单元3: 优先多段工时 person-hours; 段为空退回单一 workerCount/workMinutes (back-compat)
        List<YieldReportRequest.LaborSegment> segs = effSegs;
        BigDecimal laborCost = computeLaborCost(segs, effReqWorkerCount, effReqWorkMinutes, hourlyRate);
        BigDecimal materialCost = computeMaterialCost(effMaterialRefs,
                sourceWip, effSourceWipQuantity, effInput,
                factoryId, t.getWorkProcessId(), effOutput);

        // 适配单元3: 多段工时时, totalWorkMinutes = Σ段时长, totalWorkers = MAX headcount (峰值, 修 M2);
        // 段为空时退回单一 req.getWorkMinutes()/getWorkerCount() (零回归)。
        Integer effectiveWorkMinutes = effReqWorkMinutes;
        Integer effectiveWorkers = effReqWorkerCount;
        boolean hasSegs = segs != null && !segs.isEmpty();
        if (hasSegs) {
            Integer sumMinutes = null;
            Integer maxHead = null;
            for (YieldReportRequest.LaborSegment s : segs) {
                Integer dur = segmentMinutes(s);
                if (dur != null) sumMinutes = (sumMinutes == null ? 0 : sumMinutes) + dur;
                if (s.getHeadcount() != null) {
                    maxHead = (maxHead == null ? s.getHeadcount() : Math.max(maxHead, s.getHeadcount()));
                }
            }
            effectiveWorkMinutes = sumMinutes;
            effectiveWorkers = maxHead;   // 峰值人数 (非 SUM) — 修 M2 inflation
        }

        // 工艺参数 (App 产出报工录入): 与 web 工序表同口径 —— 未配置的键 400, 超标不拦, 服务端按当时标准留快照。
        Map<String, Object> processParams = processParamsForReport(req, reportKind, costWp);
        List<Map<String, Object>> paramChecks = processParams == null ? null
                : ProcessParamCheck.evaluate(standardsSchema(factoryId, costWp, t), processParams);

        com.cretas.aims.service.attachment.AttachmentObjectScope.requireYieldEvidenceOwner(
                factoryId, workerId, req.getEvidenceImages(), null);
        ProductionReport r = ProductionReport.builder()
                .factoryId(factoryId).batchId(batchId).reportType(YIELD)
                .reportKind(reportKind)                   // 三阶段 (单元1): INPUT/SEGMENT/OUTPUT; null=旧式整合
                .workerId(effectiveWorker).reporterName(req.getReporterName())
                // 幂等键: 落库才能让下一次重试查得到 (见方法开头的查重)
                .clientRequestId(clientRequestId)
                // C-074/C-075/X-10: 客户传 businessDate 时采用 (补录场景); null 则取今天 (正常实时)
                .reportDate(req.getBusinessDate() != null ? req.getBusinessDate() : LocalDate.now())
                .workProcessTaskId(t.getId()).processOrder(t.getProcessOrder())
                .productTypeId(t.getProductTypeId())
                .inputQuantity(effInput).inputUnit(effInputUnit)
                .outputQuantity(effOutput).outputUnit(effOutputUnit)
                // 不良品数 (质量账)。null 原样传 null —— ⛔ 不兜底成 0。
                .defectQuantity(req.getDefectQuantity())
                // 迁移 P5: 皮重单独留痕; 产出阶段才有良品, INPUT/SEGMENT 不收
                .tareWeight((isInput || isSegment) ? null : req.getTareWeight())
                // 良品数只有在<b>有人清点过不良品</b>时才是真读数。没清点就是不知道 —— ⛔ 不许用产出量顶替。
                //
                // 见 V20260826_05/06 与 GoodQuantityIsNotFabricatedContractTest:
                //   「每一个非空的 good_quantity 都是代码填的, 没有一条代表某个人说了这批零不良」。
                // 无条件 .goodQuantity(effOutput) 就是在另一个实体 (ProductionReport) 上把同一个动作
                //   再做一遍: F006 现在 43 张报工单一张都没填过不良品, 那样每张 OUTPUT 报工都会带
                //   good_quantity = output_quantity, 汇进人效导出的「合格数量」列
                //   ⇒ 每个工人每天「合格数量 = 产出数量、不良率 0.00%」, 而没有任何一个人清点过。
                //   比原来那一列的 0 更危险 —— 0 看得出不对, 这个数看起来权威。
                // ⚠️ defectQuantity 明确填 0 也算清点过 (「没清点」≠「确认零不良」), 所以判据是 != null。
                .goodQuantity(req.getDefectQuantity() != null ? effOutput : null)
                .totalWorkMinutes(effectiveWorkMinutes)   // 适配单元3: 多段=Σ段时长, 单段=effReqWorkMinutes
                .totalWorkers(effectiveWorkers)           // 适配单元3: 多段=MAX headcount (修 M2), 单段=effReqWorkerCount
                .laborCost(laborCost)                 // A.4: 本道人工成本 (null=缺输入); 三阶段: 仅 SEGMENT/legacy
                .materialCost(materialCost)           // A.5: 本道材料成本 (null=无价); 三阶段: 仅 INPUT/legacy
                .sourceBatchRefs(req.getSourceBatchRefs())
                // A2b: 领料批次引用直接挂在报工单上 (不再单独调用 recordMaterialInput); 三阶段: 仅 INPUT/legacy
                .materialBatchRefs(toMaterialBatchRefMaps(effMaterialRefs))
                // 适配单元3: 传统报工证据/工时段/副产物/损耗/留样 (各报工携带自身明细, 聚合时合并)
                .photos(req.getEvidenceImages())          // 证据图片各阶段都可带 (按 reportKind 分组到 input/outputPhotos)
                .photoAnnotations(toPhotoAnnotationMaps(req.getPhotoAnnotations()))  // T161 per-photo annotation
                .laborSegments(toLaborSegmentMaps(segs))
                .byproducts(toByproductMaps(effByproducts))
                .wasteQuantity(effWaste)
                .sampleRetainQuantity(effSampleRetain)
                .costCategory(effCostCategory)         // CALC-003: 成本类别 (req优先, 否则继承工序配置; null=启发式)
                .packagingDetail(effPackagingDetail)   // AUDIT-002: 包装明细 (req优先, 否则继承工序模板)
                .auxPotNo(req.getAuxPotNo())                 // AUDIT-004: 共享锅(运行时锅号, 不继承)
                .auxPotTotalCost(req.getAuxPotTotalCost())
                .auxAllocMethod(effAuxAllocMethod)     // AUDIT-004: 分摊方式 (req优先, 否则继承工序配置)
                .customFields(withProcessParams(
                        buildYieldCustomFields(reportKind, sourceWip == null ? null : effSourceWipQuantity,
                                req.getMarkComplete()),
                        processParams, paramChecks))
                // 工序批次号是任务级: 仅首条报工生成, 后续条 null (避免 uq_pr_intermediate_batch_no 冲突)
                .intermediateBatchNo(isFirstReportForTask ? generateBatchNo(t, batchId) : null)
                // G7: 本道领用的源 WIP 工序批次号 (向后兼容: null 走旧路径); 三阶段: 仅 INPUT/legacy 消耗
                .sourceWipNo((isInput || isLegacy) ? req.getSourceWipNo() : null)
                // ==================== SP1 双产出字段 ====================
                // null = 旧式报工 (向后兼容零回归); postApprovedOutput 按 outputKind 分支处理
                .outputKind(req.getOutputKind())
                .semiOutputQuantity(req.getSemiOutputQuantity())
                .semiOutputUnit(req.getSemiOutputUnit())
                .semiCode(req.getSemiCode())
                // 画布 1 进 N 出: 与旧的单个 semiCode/semiOutputQuantity 并存, 非空时以本字段为准
                .semiOutputs(toSemiOutputMaps(req.getSemiOutputs()))
                .status(ProductionReport.Status.SUBMITTED)
                .build();

        // carryover = 上道总产出 - 本道投入 (单批记录值, 不进库存); 三阶段: 仅 INPUT/legacy 有投入
        r.setCarryoverQuantity(computeCarryover(factoryId, batchId, t, effInput));

        // — 超收检查 (A4) —
        // 基准量 = 本道投入 × WorkProcess.standardYieldMax。
        // 三阶段 (单元1): 超收针对"产出"判定, 仅在有产出 (OUTPUT/legacy) 且本道有投入基准时检查。
        //   投入基准: OUTPUT 阶段本报工 effInput 为 null, 取该 task 历史 INPUT 报工的 Σ inputQuantity (跨阶段);
        //   legacy 直接用本报工 effInput。INPUT/SEGMENT 阶段无产出 → effOutput null → 跳过。
        BigDecimal inputQty = isOutput
                ? existingTaskReports.stream()
                        .map(ProductionReport::getInputQuantity)
                        .filter(Objects::nonNull)
                        .reduce(BigDecimal.ZERO, BigDecimal::add)
                : effInput;
        if (effOutput != null && inputQty != null && inputQty.compareTo(BigDecimal.ZERO) > 0) {
            Optional<WorkProcess> wpOpt = processRepo.findById(t.getWorkProcessId());
            BigDecimal syMax = wpOpt.map(WorkProcess::getStandardYieldMax).orElse(null);
            if (syMax != null) {
                YieldUnitResolver.Projection projection = unitProjection(factoryId, t, wpOpt.orElse(null),
                        req.getInputUnit(), req.getOutputUnit());
                if (!projection.valid()) throw new BusinessException(409, projection.error())
                        .withHint("请核对当前任务冻结的投入/产出单位和换算依据；快照不完整时联系主管处理当前任务版本");
                BigDecimal target = inputQty.multiply(syMax).multiply(projection.inputToOutputFactor());
                if (target.compareTo(BigDecimal.ZERO) > 0) {
                    BigDecimal tolerance = getToleranceForFactory(factoryId);
                    BigDecimal maxAllowed = target.multiply(BigDecimal.ONE.add(tolerance));

                    BigDecimal alreadyReported = existingTaskReports.stream()
                            .map(ProductionReport::getOutputQuantity)
                            .filter(Objects::nonNull)
                            .reduce(BigDecimal.ZERO, BigDecimal::add);
                    BigDecimal cumulative = alreadyReported.add(effOutput);

                    if (cumulative.compareTo(maxAllowed) > 0) {
                        boolean force = Boolean.TRUE.equals(req.getForceSubmit());
                        if (!force) {
                            String unit = projection.outputUnit();
                            String actionHint = String.format(
                                    "已报 %.2f %s, 目标 %.2f %s (投入 %.2f × 标准上限 %.0f%%), 含 %.0f%% 超收容差最多可报 %.2f %s",
                                    alreadyReported, unit,
                                    target, unit,
                                    inputQty, syMax.multiply(BigDecimal.valueOf(100)),
                                    tolerance.multiply(BigDecimal.valueOf(100)),
                                    maxAllowed.setScale(2, RoundingMode.HALF_UP), unit);
                            throw new BusinessException(409, "产出量超过超收容差上限")
                                    .withCode("OVER_RECEIPT")
                                    .withHint(actionHint)
                                    .withSeverity("BLOCKING");
                        }
                        // 纪律排查 A10: 强制提交必须写原因并留痕 (同配比偏离 / 回料超限), 只有一个布尔值不算数
                        Map<String, Object> fields = r.getCustomFields() == null
                                ? new LinkedHashMap<>() : new LinkedHashMap<>(r.getCustomFields());
                        fields.put("overReceipt", com.cretas.aims.service.yield.OverReceiptForceReason.auditOrRefuse(
                                req.getForceSubmitReason(), target, maxAllowed, cumulative, projection.outputUnit()));
                        r.setCustomFields(fields);
                        String forceReason = req.getForceSubmitReason().strip();
                        log.warn("[A4-超收] factory={} batch={} task={} target={} cumulative={} maxAllowed={} force=true reason={}",
                                factoryId, batchId, t.getId(), target, cumulative, maxAllowed, forceReason);
                    }
                }
            }
        }

        if (req.getDefectBreakdown() != null && !req.getDefectBreakdown().isEmpty() && !isInput && !isSegment) {
            Map<String, Object> fields = r.getCustomFields() == null
                    ? new LinkedHashMap<>() : new LinkedHashMap<>(r.getCustomFields());
            fields.put("defectBreakdown", req.getDefectBreakdown().stream().map(d -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("defectId", d.getDefectId().trim());
                m.put("quantity", d.effectiveQuantity());
                m.put("unit", d.effectiveUnit());
                return m;
            }).collect(Collectors.toList()));
            fields.put("defectBreakdownCheck", defectBreakdownCheck);
            r.setCustomFields(fields);
        }

        // 缺口 06: 多主料按份额汇合时, 偏差 >±2pp 必须带原因; 快照并入 customFields.blendRatio。
        if (blendRatioCheck != null) {
            blendRatioCheck.enforceYieldReport(factoryId, t, effMaterialRefs, req.getBlendRatio(), r);
        }
        // 缺口 03: 领用的源半成品是回料且占比超过本道产品上限 ⇒ 必须带原因 (同 web 工序表 ReworkRatioCheck)
        if (reworkRatioCheck != null && sourceWip != null) {
            reworkRatioCheck.enforceYieldReport(factoryId, t, sourceWip, effSourceWipQuantity, effInput,
                    req.getReworkRatio(), r);
        }
        ProductionReport saved = reportRepo.save(r);
        if (!defectAllocations.isEmpty()) {
            defectItemService.saveAllocations(saved, defectAllocations);
        }

        // Keep the report and its ordinary LOW/HIGH deviation case in the same transaction.
        // The service is feature-gated off during the compatibility rollout.
        if (processParamDeviationCaseService != null) {
            processParamDeviationCaseService.recordReport(saved, costWp == null ? null : costWp.getProcessName());
        }

        // 🔴 生产仓占用 (占用点 1/2): 提交即把引用量记进 material_batches.reserved_quantity,
        //    让「可用 = 在手 − 已提交报工引用量」在同一事务内成立 —— 否则同一批料能被别的计划再领一次。
        //    释放由同一个 service 的三条路负责 (驳回 / 冲销 / 结单扣减), ⛔ 不许在这里各写各的。
        if (saved.getMaterialBatchRefs() != null && !saved.getMaterialBatchRefs().isEmpty()) {
            workshopReservationService.reserveForReport(factoryId, saved);
            recordReportMaterialLineage(factoryId, saved, workerId, "APP_YIELD_REPORT");
        }

        // A2b: 报工单保存后, 对每个关联批次独立检查自动结清 (order: save → settle); 三阶段: 仅 INPUT/legacy 有领料
        if (effMaterialRefs != null) {
            for (MaterialBatchRef ref : effMaterialRefs) {
                if (ref.getMaterialBatchId() != null) {
                    checkAndAutoSettle(factoryId, batchId, ref.getMaterialBatchId());
                }
            }
        }

        // M2 SP9: 每次报工后增量回写 ProductionBatch.laborCost = Σ YIELD 报工人工成本聚合。
        // fail-soft: 不影响主线报工。standard_hourly_rate 未配时 laborCost=null → null 诚实传播。
        rollupLaborCostToBatch(factoryId, batchId);

        // 双写 WorkProcessTask.actualQuantity = Σ该任务 YIELD output (权威=YIELD, 老字段保兼容)
        // 已有报工产出 + 本次 (显式加本次, 不依赖 JPQL flush 时序)
        BigDecimal taskTotal = existingTaskReports.stream()
                .filter(report -> !workflowReport || !"REJECTED".equalsIgnoreCase(report.getApprovalStatus()))
                .map(ProductionReport::getOutputQuantity)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (saved.getOutputQuantity() != null) {
            taskTotal = taskTotal.add(saved.getOutputQuantity());
        }
        t.setActualQuantity(workflowReport && workflowTaskProgressWriter != null
                ? workflowTaskProgressWriter.quantityAfterAppReport(factoryId, reportBatch.getProductionPlanId(), t)
                : taskTotal);
        // 同单未完结续报 (部分产出/继续产出): OUTPUT/Legacy 报工后是否置任务 COMPLETED 由 markComplete 决定。
        //   markComplete == null  → 向后兼容: 立即 COMPLETED (历史行为, 零回归)。
        //   markComplete == TRUE  → 显式完工: 累加产出后 COMPLETED (出成率锁定)。
        //   markComplete == FALSE → 部分产出留单继续: 累加产出, 任务保持 IN_PROGRESS, 可后续再报。
        // 注意: 不引入内层 @Transactional, 直接 set 后 save, 与上面 actualQuantity 同一 save 合并。
        //
        // 🔴 2026-08-21 客户实报「手机上报工了，电脑上看没有变化，仍然是待开工」修复:
        // 三阶段报工 (INPUT 领料 / SEGMENT 工时段 / OUTPUT 产出) 里, 此前只有 isOutput||isLegacy
        // 分支会碰 t.setStatus —— INPUT/SEGMENT 报工完全不碰 status, 而它们同样是真实持久化的
        // 报工动作 (production_reports 落库 + 物料占用 + WIP 过账)。工人报了领料/工时段, 主管在
        // web-admin 批次详情看到的 WorkProcessTask.status 却原地不动, 仍是 PENDING/"待开工"。
        // 实测复现 (prod F006, task 1805): INPUT 报工 13:55 + SEGMENT 报工 13:59 均未推进 status,
        // 直到 14:00 OUTPUT 报工才转 IN_PROGRESS —— 中间 5 分钟 web-admin 显示与工人已报工的事实脱节。
        // ⇒ 任意阶段的第一条报工都算「已经在干这道工序」, 只要任务还停在初始 PENDING 就该推进到
        //   IN_PROGRESS。免工序的领料任务只收 INPUT，领料提交后需要完结以解锁同批的产出任务。
        if (t.getStatus() == WorkProcessTask.Status.PENDING) {
            t.setStatus(WorkProcessTask.Status.IN_PROGRESS);
        }
        boolean markComplete = !Boolean.FALSE.equals(req.getMarkComplete());  // null/true → 完工; false → 续报
        boolean taskCompleted = false;
        boolean sentinelInput = isInput && WorkProcessTaskService.SENTINEL_MATERIAL_INPUT.equals(t.getWorkProcessId());
        if (isOutput || isLegacy || sentinelInput) {
            if (markComplete) {
                t.setStatus(WorkProcessTask.Status.COMPLETED);
                t.setCompletedBy(effectiveWorker);
                t.setCompletedAt(LocalDateTime.now());
                taskCompleted = true;
            }
            // markComplete == false (部分产出留单继续): 上面已经把 PENDING 推进到 IN_PROGRESS,
            // 若任务本来就是 IN_PROGRESS/其它非终态则保持不变, 这里不需要重复处理。
        }
        taskRepo.save(t);

        // ── 2026-08-16 实时入库: WIP 消耗/产出在【提交时】同事务过账 ──
        //
        // 此前是「Web 审批通过后」才过账, 而领用在提交时就已即时扣 —— 这个不对称造成:
        // 第②道报完工, 料已经扣了、产出还没进库, 【第③道永远领不到】。
        // 客户把它描述成「上工序不报工, 下工序就没有库存」, 而 2026-08-16 F006 受控走查
        // 实测表明: 就算他不漏报也一样领不到。
        //
        // ⛔ 这里不新建过账逻辑 —— postApprovedOutput 本身已是完整事务(消耗源 WIP + 产出入 SFI),
        //    且读 customFields.wipPosted 幂等, 重复调用是 no-op。只是把【调用点】搬过来。
        //
        // 设计: docs/superpowers/specs/2026-08-16-工序报工实时入库-design.md §四
        // 闸:   RealtimeWipPostingContractTest (钉住过账只出现在本提交路径上)
        wipInventoryService.postApprovedOutput(factoryId, saved, t, workerId);

        Map<String, Object> out = new HashMap<>();
        out.put("reportId", saved.getId());
        // 同单未完结续报: 回传任务是否已完工 + 累计产出 (供 RN "已产出 X, 可继续产出" 防呆提示)。
        // 仅在有产出阶段 (OUTPUT/legacy) 附带; INPUT/SEGMENT 不涉及完工语义。
        if (isOutput || isLegacy) {
            out.put("taskCompleted", taskCompleted);
            out.put("cumulativeOutput", taskTotal);  // Σ该任务全部 OUTPUT 产出 (含本次)
        }

        // yieldRate: 单报工内即时出成率 (需同报工带可比 input+output → 仅 legacy 整合报工有意义)。
        // 三阶段 INPUT/SEGMENT/OUTPUT 各只带单边量, 单报工 yieldRate 为 null (整道出成率经 calculateSteps 跨阶段算)。
        BigDecimal yieldRate = null;
        if (effInputUnit != null && effInputUnit.equals(effOutputUnit)
                && effInput != null && effInput.compareTo(BigDecimal.ZERO) > 0
                && effOutput != null) {
            yieldRate = effOutput.divide(effInput, 4, RoundingMode.HALF_UP);
        }
        out.put("yieldRate", yieldRate);
        String alert = yieldAlert(t.getWorkProcessId(), yieldRate);
        if (alert != null) out.put("alert", alert);
        // 适配单元3 (Part C): 守恒软校验 (非阻塞), 仅偏差 > 15% 且单位可比时附 balanceWarning。
        // legacy: 同一报工带 input+output, 直接校验。
        // F2 OUTPUT 阶段: 聚合该 task 所有 INPUT 报工的 Σ inputQuantity 对比本次产出 (跨阶段守恒)。
        if (isLegacy) {
            String balanceWarning = computeBalanceWarning(factoryId, req);
            if (balanceWarning != null) out.put("balanceWarning", balanceWarning);
        } else if (isOutput) {
            // F2: Σ 该 task 历史 INPUT 报工的 inputQuantity (含本次 save 前的存量)
            BigDecimal sumInput = existingTaskReports.stream()
                    .filter(x -> "INPUT".equals(x.getReportKind()))
                    .map(ProductionReport::getInputQuantity)
                    .filter(Objects::nonNull)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            // 取历史 INPUT 报工的 inputUnit (首个非 null)
            String sumInputUnit = existingTaskReports.stream()
                    .filter(x -> "INPUT".equals(x.getReportKind()))
                    .map(ProductionReport::getInputUnit)
                    .filter(Objects::nonNull)
                    .findFirst().orElse(null);
            String balanceWarning = computeBalanceWarningForOutput(
                    factoryId, sumInput, effOutput, sumInputUnit, effOutputUnit,
                    effByproducts, effWaste, effSampleRetain);
            if (balanceWarning != null) out.put("balanceWarning", balanceWarning);
        }

        // 产出(良品+不良+副产品)大于投入: 已定「不硬拦, 只提示」(加调味料/加水的工序产出本就可以大于投入),
        // 照常保存, 回给前端一个明确字段; 不改数。
        // 复审 M6: 投入 / 产出都按本道累计、同一口径 (良品 + 不良 + 全部副产品, 此前各笔与本笔一样算);
        // 任何一项单位与投入不同 ⇒ 不比不提示, 回 outputInputCheck=UNIT_MISMATCH。
        if (isLegacy || isOutput) {
            List<com.cretas.aims.service.yield.WeighingEntryRules.Qty> hintInputs = new ArrayList<>();
            List<com.cretas.aims.service.yield.WeighingEntryRules.Qty> hintProduced = new ArrayList<>();
            if (isLegacy) {
                hintInputs.add(new com.cretas.aims.service.yield.WeighingEntryRules.Qty(effInput, effInputUnit));
            } else {
                for (ProductionReport pr : existingTaskReports) {
                    if (pr.getReportKind() == null || "INPUT".equals(pr.getReportKind())) {
                        hintInputs.add(new com.cretas.aims.service.yield.WeighingEntryRules.Qty(
                                pr.getInputQuantity(), pr.getInputUnit()));
                    }
                    if (pr.getReportKind() == null || "OUTPUT".equals(pr.getReportKind())) {
                        hintProduced.addAll(producedQuantities(pr.getOutputQuantity(), pr.getOutputUnit(),
                                pr.getDefectQuantity(), pr.getByproducts()));
                    }
                }
            }
            hintProduced.addAll(producedQuantities(effOutput, effOutputUnit, req.getDefectQuantity(),
                    toByproductMaps(effByproducts)));
            Map<String, Object> exceeds = com.cretas.aims.service.yield.WeighingEntryRules.outputExceedsInputHint(
                    hintInputs, hintProduced);
            if (exceeds != null) out.putAll(exceeds);
        }
        if (defectBreakdownCheck != null && !isInput && !isSegment) {
            out.put("defectBreakdownCheck", defectBreakdownCheck);
        }

        // 2026-08-17: 未配「半成品产出编号」时必须出声, ⛔ 不许静默。
        // 设计卡 docs/decisions/2026-08-17-未配半成品产出编号必须出声.md
        String semiGap = semiOutputNotConfiguredWarning(factoryId, t, saved);
        if (semiGap != null) out.put("semiOutputNotConfigured", semiGap);

        return out;
    }

    /**
     * 本道有产出、后面还有未完成的工序，而本道<b>没配半成品产出编号</b> —— 必须出声。
     *
     * <h3>为什么</h3>
     *
     * <p>2026-08-17 F006 走查实测：批次 {@code 10759} 三道工序<b>一道都没配</b>
     * （全厂 42/186 配了）。后果链是静默的：
     * {@code output-options} 返回空 → RN 报工屏<b>不显示</b>半成品产出栏 →
     * 工人报完返回 200 → {@code postSemiOutputLedger} 静默跳过（DEBUG 级）→
     * <b>下一道领不到料，没有任何人被告知</b>。
     * 这就是客户「上工序报工、下工序没库存」的直接成因之一。
     *
     * <h3>为什么是警告不是拒绝</h3>
     *
     * <p>拒绝会把只报工时的合法场景一起挡死，且 144 道未配工序会瞬间全部报不了工
     * —— 那是一道当天被关掉的闸。静默则是最坏的（用户以为成功了）。
     * ⇒ 做完，但明说做了一半，并指出下一步。与 {@code balanceWarning} 同一档。
     *
     * <h3>⚠️ 判据必须窄</h3>
     *
     * <p>只在「后面还有未完成的工序」时出声 —— <b>末道产出的是成品，本来就不该进半成品库</b>，
     * 对它报警是误报，而一道天天误报的提示最终会被无视，那时它的覆盖率归零。
     *
     * <h3>🔴 2026-08-17 当晚订正：第一版判据量错了东西</h3>
     *
     * <p>第一版问的是「工序上配没配 {@code semiFinishedOutputCode}」，而它想说的是
     * 「产出进没进半成品库」。两者不等价：{@code outputKind} 为 null 的 legacy/FINISHED 路径
     * （{@code WipInventoryServiceImpl} 的注释里明写 <b>F006 实际数据全走此路径</b>）
     * 在没配编号时会自己派生一个编号照样入库。
     *
     * <p>生产实测（同一次报工，同一时刻）：界面弹「产出没有进入半成品库，下一道领不到料」，
     * 而 {@code /wip} 有那一行、第③道 {@code wipAvailable = 2.5 kg} —— <b>下一道领得到</b>。
     * 对这些租户是 100% 误报，而它的行动指引是「重新报工」，照做就是把同一批产出报两遍。
     *
     * <p>⇒ 改成直接问库存：这一道的产出有没有变成下一道领得到的东西。
     * 判据与它宣称的那句话变成同一件事，「配了没有」不再参与判断（配置与现实会漂，
     * 而漂的时候用户看到的是一句假话）。
     */
    private String semiOutputNotConfiguredWarning(String factoryId, WorkProcessTask task,
                                                  ProductionReport saved) {
        if (task == null || saved == null) {
            return null;
        }
        // 本次没有产出 → 无所谓
        BigDecimal produced = saved.getOutputQuantity() != null
                ? saved.getOutputQuantity() : saved.getSemiOutputQuantity();
        if (produced == null || produced.compareTo(BigDecimal.ZERO) <= 0) {
            return null;
        }
        // ⛔ 判据是「产出到底进没进半成品库」, 不是「工序上配没配编号」—— 见方法注释里的订正。
        //    这一句必须排在 postApprovedOutput 之后 (调用点在本方法之前), 否则读到的是过账前的状态。
        boolean landedInWip = Optional.ofNullable(task.getProductionBatchId())
                .map(batchId -> wipRepo.findByFactoryIdAndBatchIdAndDeletedAtIsNull(factoryId, batchId))
                .orElse(List.of())
                .stream()
                .anyMatch(w -> Objects.equals(w.getSourceWorkProcessTaskId(), task.getId())
                        && w.getProducedQuantity() != null
                        && w.getProducedQuantity().compareTo(BigDecimal.ZERO) > 0);
        if (landedInWip) {
            return null;
        }
        // 后面没有未完成的工序(末道) → 安静
        List<WorkProcessTask> siblings = Optional.ofNullable(
                taskRepo.findByFactoryIdAndProductionBatchIdOrderByProcessOrderAsc(
                        factoryId, task.getProductionBatchId())).orElse(List.of());
        Integer myOrder = task.getProcessOrder();
        boolean hasDownstreamPending = myOrder != null && siblings.stream().anyMatch(s ->
                s.getProcessOrder() != null && s.getProcessOrder() > myOrder
                        && s.getStatus() != WorkProcessTask.Status.COMPLETED
                        && s.getStatus() != WorkProcessTask.Status.SKIPPED
                        && s.getStatus() != WorkProcessTask.Status.CANCELLED);
        if (!hasDownstreamPending) {
            return null;
        }
        // ⛔ 不要写「请重新报工」—— 产出已经记在本次报工里了, 再报一次就是把同一批产出报两遍。
        return "本道产出没有进入半成品库，下一道领不到料。"
                + "本次报工已记下，⛔ 不要重复报工；请联系管理员补配本工序的半成品产出配置。";
    }

    private String yieldAlert(String workProcessId, BigDecimal yieldRate) {
        if (yieldRate == null || workProcessId == null) return null;
        Optional<WorkProcess> wpOpt = processRepo.findById(workProcessId);
        if (wpOpt.isEmpty()) return null;
        WorkProcess wp = wpOpt.get();
        if (wp.getStandardYieldMin() != null && yieldRate.compareTo(wp.getStandardYieldMin()) < 0) return "BELOW_MIN";
        if (wp.getStandardYieldMax() != null && yieldRate.compareTo(wp.getStandardYieldMax()) > 0) return "ABOVE_MAX";
        return null;
    }

    /**
     * A4: 读取工厂级超收容差. 无配置或解析失败时回落到 {@link #DEFAULT_TOLERANCE}.
     * 使用 {@code findProductionSettingsByFactoryId} 投影查询 (仅读 TEXT 列, 不加载完整实体).
     *
     * <p>⛔ 本方法的返回值是【全系统唯一】的出成超收容差来源: 它经
     * {@code YieldLimitsDTO.toleranceRate} 出到前端, RN 的"可投上限"提示与文案里的
     * 百分比都从它插值。任何一端再写死 0.30 / 1.3 / "30%" 都会在工厂改配置后变成假话
     * —— 这正是 2026-08-25 收敛掉的那份漂移。⛔ 文档里也不要复述具体数字, 写常量名。</p>
     *
     * <p>注意: {@code BusinessException.withCode} 的 errorCode 通过 ApiResponse.errorWithCode 对外暴露,
     * 但 hintTarget 不经该路径传播.</p>
     */
    private BigDecimal getToleranceForFactory(String factoryId) {
        try {
            String json = factorySettingsRepo.findProductionSettingsByFactoryId(factoryId);
            if (json == null) return DEFAULT_TOLERANCE;
            FactorySettingsDTO.ProductionSettings ps =
                    objectMapper.readValue(json, FactorySettingsDTO.ProductionSettings.class);
            return ps.getYieldOverReceiptTolerance() != null
                    ? ps.getYieldOverReceiptTolerance()
                    : DEFAULT_TOLERANCE;
        } catch (Exception e) {
            log.warn("[A4] 读取容差设置失败, 回落到默认容差 {}", DEFAULT_TOLERANCE, e);
            return DEFAULT_TOLERANCE;
        }
    }

    @Override
    public YieldLimitsDTO getLimits(String factoryId, Long batchId, Long workProcessTaskId, BigDecimal inputQuantity) {
        WorkProcessTask t = taskRepo.findByFactoryIdAndId(factoryId, workProcessTaskId)
                .orElseThrow(() -> new BusinessException(404, "工序任务不存在: " + workProcessTaskId));
        if (!Objects.equals(batchId, t.getProductionBatchId())) {
            throw new BusinessException(409, "工序任务不属于当前生产批次")
                    .withHint("请从该工序任务所属的生产批次重新打开报工，核对批次与任务后再提交");
        }

        String workProcessId = t.getWorkProcessId();
        Optional<WorkProcess> wpOpt = processRepo.findById(workProcessId);
        BigDecimal syMax = wpOpt.map(WorkProcess::getStandardYieldMax).orElse(null);
        YieldUnitResolver.Projection projection = unitProjection(factoryId, t, wpOpt.orElse(null), null, null);
        if (!projection.valid()) throw new BusinessException(409, projection.error())
                .withHint("请核对当前任务冻结的投入/产出单位和换算依据；快照不完整时联系主管处理当前任务版本");
        String unit = projection.outputUnit();

        BigDecimal alreadyReported = reportRepo.findYieldReportsByTask(factoryId, t.getId()).stream()
                .map(ProductionReport::getOutputQuantity)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        BigDecimal toleranceRate = getToleranceForFactory(factoryId);

        // Compute target / maxAllowed / remaining only when we have a valid base
        BigDecimal targetQuantity = null;
        BigDecimal maxAllowed = null;
        BigDecimal remaining = null;
        String message;

        boolean hasInput = inputQuantity != null && inputQuantity.compareTo(BigDecimal.ZERO) > 0;
        if (!hasInput) {
            message = "未填投入量, 无超收告警";
        } else if (syMax == null) {
            message = "该工序未配置标准出成上限, 无超收告警";
        } else {
            if (!projection.valid()) throw new BusinessException(409, projection.error())
                    .withHint("请核对当前任务冻结的投入/产出单位和换算依据；快照不完整时联系主管处理当前任务版本");
            targetQuantity = inputQuantity.multiply(syMax).multiply(projection.inputToOutputFactor());
            if (targetQuantity.compareTo(BigDecimal.ZERO) > 0) {
                maxAllowed = targetQuantity.multiply(BigDecimal.ONE.add(toleranceRate))
                        .setScale(4, RoundingMode.HALF_UP);
                remaining = maxAllowed.subtract(alreadyReported);
                message = String.format("已报 %.2f %s / 目标 %.2f %s / 含 %.0f%% 超收容差最多可报 %.2f %s",
                        alreadyReported, unit,
                        targetQuantity, unit,
                        toleranceRate.multiply(BigDecimal.valueOf(100)),
                        maxAllowed, unit);
            } else {
                message = "投入量为零, 无超收告警";
            }
        }

        // G7 防呆 Rule 1: 本道可领的源 WIP 余额 = Σ 上道工序产出的 AVAILABLE WIP available_quantity。
        // 首道 (processOrder<=1 或上道无 WIP 行) → null (领原料, 不受 WIP 约束)。
        // 缺口 04: 源 WIP 取工艺图上真正的上游 (并行分支的上游不是前一道); 无图 / 只吃原料回落前一道
        java.util.Set<Integer> sourceOrders = sourceProcessOrders(factoryId, t);
        BigDecimal wipAvailable = resolveSourceWipAvailable(factoryId, batchId, t.getProcessOrder(), sourceOrders);
        // G7 跨单位防呆: 源 WIP 余额的真实单位 (= 上道 outputUnit), RN banner/:max 用它而非本道 unit。
        String wipAvailableUnit = resolveSourceWipUnit(factoryId, batchId, t.getProcessOrder(), sourceOrders);
        // G7 Wave 4: 上道恰有一笔可领 WIP → 回显其工序批次号, RN 报工直接带 sourceWipNo。
        String sourceWipNo = resolveSourceWipNo(factoryId, batchId, t.getProcessOrder(), sourceOrders);

        // D-S315-01: 接料工序的可领量是本返工计划的来源, 不是批次自己的上道 WIP (批次里根本没有)。
        java.util.Optional<com.cretas.aims.service.production.SecondaryPlanFeedService.Source> secondarySource =
                secondarySourceReceivedBy(factoryId, t);
        if (secondarySource.isPresent()) {
            wipAvailable = secondaryPlanFeedService.remainingForPlan(factoryId, secondarySource.get());
            wipAvailableUnit = secondarySource.get().unit();
            sourceWipNo = secondarySource.get().batchNo();
        }

        return YieldLimitsDTO.builder()
                .workProcessTaskId(workProcessTaskId)
                .targetQuantity(targetQuantity)
                .standardYieldMax(syMax)
                .unit(unit)
                .inputUnit(projection.inputUnit())
                .outputUnit(projection.outputUnit())
                .alreadyReported(alreadyReported)
                .toleranceRate(toleranceRate)
                .maxAllowed(maxAllowed)
                .remaining(remaining)
                .wipAvailable(wipAvailable)
                .wipAvailableUnit(wipAvailableUnit)
                .sourceWipNo(sourceWipNo)
                .message(message)
                .build();
    }

    private YieldUnitResolver.Projection unitProjection(String factoryId, WorkProcessTask task,
                                                         WorkProcess legacy, String input, String output) {
        List<WorkflowTaskPort> ports = task.getWorkflowInstanceId() == null || workflowTaskPortRepository == null
                ? List.of()
                : workflowTaskPortRepository.findByFactoryIdAndWorkflowInstanceId(factoryId, task.getWorkflowInstanceId());
        if (task.getWorkflowInstanceId() != null && ports.stream().noneMatch(p -> task.getId().equals(p.getTaskId()))) {
            return new YieldUnitResolver.Projection(null, null, null, "工作流实例缺少当前任务端口快照");
        }
        return YieldUnitResolver.resolve(task, legacy, ports, input, output);
    }

    private void validateWorkflowRequestUnits(String factoryId, WorkProcessTask task,
                                              BigDecimal inputQuantity, String inputUnit,
                                              BigDecimal outputQuantity, String outputUnit,
                                              List<MaterialBatchRef> materialRefs) {
        if (task.getWorkflowInstanceId() == null) return;
        if (workflowTaskPortRepository == null) throw new BusinessException(503, "工艺快照读取暂不可用，请稍后重试");
        List<WorkflowTaskPort> ports = workflowTaskPortRepository
                .findByFactoryIdAndWorkflowInstanceId(factoryId, task.getWorkflowInstanceId()).stream()
                .filter(port -> Objects.equals(task.getId(), port.getTaskId())).toList();
        if (ports.isEmpty()) throw new BusinessException(409, "工作流实例缺少当前任务端口快照")
                .withHint("请联系主管核对当前任务的冻结端口快照和来源版本，确认后重新打开正确任务");
        validateQuantityUnit(ports, WorkflowTaskPort.Direction.INPUT, inputQuantity, inputUnit);
        validateQuantityUnit(ports, WorkflowTaskPort.Direction.OUTPUT, outputQuantity, outputUnit);
        if (inputQuantity != null && inputQuantity.signum() > 0
                && ports.stream().anyMatch(port -> port.getDirection() == WorkflowTaskPort.Direction.INPUT
                        && "RAW_MATERIAL".equals(port.getMaterialKind()) && !Boolean.FALSE.equals(port.getRequired()))
                && (materialRefs == null || materialRefs.isEmpty())) {
            throw new BusinessException(400, "当前工序需要选择实际领料批次，请选择后再提交");
        }
    }

    private void validateQuantityUnit(List<WorkflowTaskPort> ports, WorkflowTaskPort.Direction direction,
                                      BigDecimal quantity, String unit) {
        if (quantity == null) return;
        List<WorkflowTaskPort> directionPorts = ports.stream()
                .filter(port -> port.getDirection() == direction).toList();
        if (unit == null || unit.isBlank() || "unitless".equalsIgnoreCase(unit.trim())
                || directionPorts.isEmpty()
                || directionPorts.stream().map(YieldUnitResolver::canonicalPortUnit).distinct().count() != 1
                || directionPorts.stream().noneMatch(port -> YieldUnitResolver.matchesUnit(port, unit))
                || directionPorts.stream()
                .anyMatch(port -> port.getUnit() == null || port.getUnit().isBlank()
                        || "unitless".equalsIgnoreCase(port.getUnit().trim()))) {
            throw new BusinessException(409, "报工" + (direction == WorkflowTaskPort.Direction.INPUT ? "投入" : "产出")
                    + "单位与任务快照不一致，请重新打开当前工序核对单位")
                    .withHint("请保留本次数量，重新打开正确任务核对冻结的投入/产出单位；快照异常请联系主管处理当前任务版本");
        }
    }

    private BigDecimal validateReportMaterialRefs(String factoryId, Long batchId, WorkProcessTask task,
                                            List<MaterialBatchRef> refs) {
        if (refs == null || refs.isEmpty()) return null;
        if (workshopReservationService == null) {
            throw new BusinessException(503, "原料占用服务暂不可用，请稍后重试");
        }
        if (task.getWorkflowInstanceId() != null) {
            if (taskMaterialBatchPickerService == null) {
                throw new BusinessException(503, "任务原料校验暂不可用，请稍后重试");
            }
            return taskMaterialBatchPickerService.validateMaterialBatchRefs(factoryId, batchId, task.getId(), refs);
        }
        // Old tasks have no immutable material ports. Preserve that legacy scope,
        // but never allow a foreign/dangling batch to reach cost calculation/save.
        for (MaterialBatchRef ref : refs) {
            if (ref == null || ref.getMaterialBatchId() == null || ref.getMaterialBatchId().isBlank()
                    || ref.getQuantity() == null || ref.getQuantity().signum() <= 0) {
                throw new BusinessException(400, "领料引用必须包含有效批次和正数数量");
            }
            materialBatchRepository.findByIdAndFactoryId(ref.getMaterialBatchId(), factoryId)
                    .orElseThrow(() -> new BusinessException(403, "所选原料批次不属于当前工厂或已不可用"));
        }
        return null;
    }

    private void validateMaterialQuantityBasis(WorkProcessTask task, BigDecimal rawTaskQuantity,
                                                BigDecimal totalQuantity, BigDecimal sourceWipQuantity) {
        if (task.getWorkflowInstanceId() == null || rawTaskQuantity == null) return;
        BigDecimal expected = rawTaskQuantity.add(sourceWipQuantity == null ? BigDecimal.ZERO : sourceWipQuantity);
        if (totalQuantity == null || totalQuantity.signum() <= 0
                || sourceWipQuantity != null && sourceWipQuantity.signum() < 0
                || expected.compareTo(totalQuantity) != 0) {
            throw new BusinessException(409, "领料批次数量与本次投入/出库总量不一致，请核对单位和数量")
                    .withHint("请核对所选原料批次、源半成品的数量和单位，使其合计与本次对应的投入或出库总量一致");
        }
    }

    /**
     * G7: 计算本道 (processOrder) 可领的源 WIP 余额 = 上道 (processOrder-1) 全部 AVAILABLE WIP 的
     * Σ available_quantity。供 RN 领用 input 的 {@code :max} 防呆。
     *
     * <p>首道 (processOrder=null 或 ≤1) 或上道无 WIP 行 → null (领原料, 不受 WIP 余额约束)。
     * 上道有 WIP 行但已领空 → 0。</p>
     */
    private BigDecimal resolveSourceWipAvailable(String factoryId, Long batchId, Integer processOrder,
                                            java.util.Set<Integer> sourceOrders) {
        if (processOrder == null || processOrder <= 1 || batchId == null) {
            return null;  // 首道领原料, 无源 WIP
        }
        List<SemiFinishedInventory> wips =
                wipRepo.findByFactoryIdAndBatchIdAndDeletedAtIsNull(factoryId, batchId);
        List<SemiFinishedInventory> prev = wips.stream()
                .filter(w -> w.getProcessOrder() != null && sourceOrders.contains(w.getProcessOrder()))
                .filter(w -> !SemiFinishedInventory.Status.RETURNED.equals(w.getStatus()))
                .collect(Collectors.toList());
        if (prev.isEmpty()) {
            return null;  // 上道还没产出 WIP (例如本道是非 WIP 路径), 不约束
        }
        // 可领 = 余额 − 待检数量 (缺口 11): 与后端领用闸 QcInspectionGuard 同一口径 (drawableBalance),
        // 原来用 availableQuantity 不扣待检, 横幅显示偏高, 操作员照着填会被闸 409 打回。
        return prev.stream()
                .map(SemiFinishedInventory::drawableBalance)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * G7 跨单位防呆: 解析本道 (processOrder) 源 WIP 余额的单位 (= 上道 outputUnit)。
     * 取上道 (processOrder-1) 非 RETURNED WIP 行的首个非空单位 (同道工序产出单位一致)。
     *
     * <p>供 RN 报工 banner / input {@code :max} 用源 WIP 真实单位 (而非本道 WorkProcess.unit),
     * 避免跨单位 (kg→份) 场景下 :max 显示错误单位误导操作员。
     * 与 {@link #resolveSourceWipAvailable} 同口径过滤 (首道 / 上道无 WIP → null)。</p>
     */
    private String resolveSourceWipUnit(String factoryId, Long batchId, Integer processOrder,
                                            java.util.Set<Integer> sourceOrders) {
        if (processOrder == null || processOrder <= 1 || batchId == null) {
            return null;  // 首道领原料, 无源 WIP
        }
        return wipRepo.findByFactoryIdAndBatchIdAndDeletedAtIsNull(factoryId, batchId).stream()
                .filter(w -> w.getProcessOrder() != null && sourceOrders.contains(w.getProcessOrder()))
                .filter(w -> !SemiFinishedInventory.Status.RETURNED.equals(w.getStatus()))
                .map(SemiFinishedInventory::getUnit)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
    }

    /**
     * G7 Wave 4: 解析本道 (processOrder) 应领用的源 WIP 工序批次号。
     *
     * <p>仅当上道 (processOrder-1) <b>恰有一笔</b> AVAILABLE 且 available_quantity &gt; 0 的 WIP 行时,
     * 回显其 {@code intermediate_batch_no} (RN 报工 req 直接带它)。零笔或多笔 (歧义) → null:
     * 首道领原料无源 WIP; 多笔时不自动猜, 由前端经 {@code GET /wip} 显式选择。</p>
     */
    private String resolveSourceWipNo(String factoryId, Long batchId, Integer processOrder,
                                            java.util.Set<Integer> sourceOrders) {
        if (processOrder == null || processOrder <= 1 || batchId == null) {
            return null;  // 首道领原料, 无源 WIP
        }
        List<SemiFinishedInventory> available = wipRepo
                .findByFactoryIdAndBatchIdAndDeletedAtIsNull(factoryId, batchId).stream()
                .filter(w -> w.getProcessOrder() != null && sourceOrders.contains(w.getProcessOrder()))
                .filter(w -> SemiFinishedInventory.Status.AVAILABLE.equals(w.getStatus()))
                .filter(w -> nz(w.getAvailableQuantity()).compareTo(BigDecimal.ZERO) > 0)
                .collect(Collectors.toList());
        if (available.size() != 1) {
            return null;  // 0 笔 (无可领) 或 多笔 (歧义, 前端经 GET /wip 显式选)
        }
        return available.get(0).getIntermediateBatchNo();
    }

    /**
     * 本道源 WIP 来自哪几道: 按工艺图的上游 (WorkflowStepUnlockGuard#upstreamProcessOrders);
     * 无工艺图 / 只吃原料 / guard 未注入 → 前一道 (processOrder-1), 与原口径一致。
     */
    private java.util.Set<Integer> sourceProcessOrders(String factoryId, WorkProcessTask t) {
        if (t.getProcessOrder() == null) {
            return java.util.Set.of();
        }
        if (unlockGuard != null) {
            java.util.Set<Integer> graph = unlockGuard.upstreamProcessOrders(factoryId, t);
            if (!graph.isEmpty()) {
                return graph;
            }
        }
        return java.util.Set.of(t.getProcessOrder() - 1);
    }

    /** 这道工序是不是接返工计划来源半成品的那道。 */
    private java.util.Optional<com.cretas.aims.service.production.SecondaryPlanFeedService.Source> secondarySourceReceivedBy(
            String factoryId, WorkProcessTask t) {
        if (secondaryPlanFeedService == null) {
            return java.util.Optional.empty();
        }
        return secondaryPlanFeedService.forBatch(factoryId, t.getProductionBatchId())
                .filter(source -> secondaryPlanFeedService.receives(factoryId, source, t));
    }

    private BigDecimal computeCarryover(String factoryId, Long batchId, WorkProcessTask t, BigDecimal thisInput) {
        if (t.getProcessOrder() == null || t.getProcessOrder() <= 1 || thisInput == null) return null;
        List<ProductionReport> all = reportRepo.findYieldReportsByBatch(factoryId, batchId);
        BigDecimal prevOutput = all.stream()
                .filter(x -> x.getProcessOrder() != null && x.getProcessOrder() == t.getProcessOrder() - 1)
                .map(ProductionReport::getOutputQuantity)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (prevOutput.compareTo(BigDecimal.ZERO) == 0) return null;
        return prevOutput.subtract(thisInput);
    }

    private String generateBatchNo(WorkProcessTask t, Long batchId) {
        // {产品码}-B{批次}-S{工序序}-{taskId} 人易读 + 跨 SKU 唯一 (张权 A6)
        return String.format("%s-B%d-S%d-%d",
                t.getProductTypeId() == null ? "NA" : t.getProductTypeId(),
                batchId, t.getProcessOrder() == null ? 0 : t.getProcessOrder(), t.getId());
    }

    // ==================== G6/G7 WIP (Wave 2) — 已移除, 见下 ====================
    //
    // 2026-08-18 (PR#2870 follow-up): 这里曾经有一份完整的 WIP 过账拷贝 —— upsertProducedWip
    // (两个重载) / consumeSourceWip / recordWipLineageEdge。它是【形态 D: 同一个东西有两份】的教科书
    // 例子, 而且是最坏的那一种: 两份【不会同时漂】, 因为其中一份根本没人调。
    //
    // 取证 (删之前先量): 这三个方法全是 private, 所以调用点只可能在本文件里。全文件搜下来,
    // upsertProducedWip 的 4 参重载【零调用点】-> 它调的 6 参重载因此也零调用点;
    // consumeSourceWip 零调用点 -> 它调的 recordWipLineageEdge 因此也零调用点。整簇不可达。
    //
    // 为什么会这样: 过账早就收敛到 WipInventoryService 了 —— 见本类 submitReport 里那句
    // wipInventoryService.postApprovedOutput(...), 旁边还留着一条注释「⛔ 这里不新建过账逻辑」。
    // 迁移做了, 旧拷贝没删。
    //
    // 为什么必须删而不是「抽成一份共用」: 抽取解决的是「两份都在跑、会漂」; 这里只有一份在跑,
    // 另一份是【看起来像权威的死代码】。它的危害不是行为不一致, 是【误导】—— 谁来修 WIP 记账,
    // 都可能改到这一份上, 然后做完 TDD + 变异全绿而生产上一行都没变
    // (本仓记过这个形状: 「交接件说已定位到层, 实测链条根本到不了」)。
    //
    // 权威出口现在只有一处: WipInventoryServiceImpl.postApprovedOutput
    //   -> upsertProducedWip / postSemiOutputLedger (IN 流水)  +  consumeSourceWip (OUT 流水),
    //   流水行本身由纯函数 WipLedgerEntries 构造。
    // 由 WipLedgerSingleAuthorityContractTest 钉住「不许再长出第二份」。

    /** null-safe BigDecimal: null → ZERO. */
    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    /**
     * 三阶段报工 (单元1): 规范化 reportKind 入参。
     * <p>trim + 大写; 空白 → null (旧式整合报工); 非法值 (非 INPUT/SEGMENT/OUTPUT) → 400 拒绝
     * (防呆: 误传未知阶段不静默当 legacy 处理, 避免字段隔离失效)。</p>
     */
    private static String normalizeReportKind(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String k = raw.trim().toUpperCase();
        if (!"INPUT".equals(k) && !"SEGMENT".equals(k) && !"OUTPUT".equals(k)) {
            throw new BusinessException(400, "非法报工阶段: " + raw)
                    .withHint("reportKind 仅支持 INPUT/SEGMENT/OUTPUT (或留空走旧式整合报工)")
                    .withHintTarget("reportKind");
        }
        return k;
    }

    /**
     * null-safe 加和 (成本专用): 全部 null → null; 否则把 null 视为 0 求和。
     * <p>绝不默认 0 — 全无数据时保持 null 诚实显示"无成本数据"。</p>
     */
    private static BigDecimal nullSafeAdd(BigDecimal... vals) {
        BigDecimal sum = null;
        for (BigDecimal v : vals) {
            if (v != null) {
                sum = (sum == null ? BigDecimal.ZERO : sum).add(v);
            }
        }
        return sum;
    }

    // ==================== A.4/A.5 逐道成本计算 ====================

    /**
     * A.4 人工成本 = workerCount × (workMinutes / 60) × standardHourlyRate。
     *
     * <p>诚实 null 传播: workerCount / workMinutes / standardHourlyRate 任一为 null → 返回 null
     * (绝不默认 0)。final scale 2 ROUND_HALF_UP。</p>
     */
    private BigDecimal computeLaborCost(Integer workerCount, Integer workMinutes, BigDecimal hourlyRate) {
        if (workerCount == null || workMinutes == null || hourlyRate == null) {
            return null;
        }
        BigDecimal hours = BigDecimal.valueOf(workMinutes)
                .divide(BigDecimal.valueOf(60), 6, RoundingMode.HALF_UP);
        return BigDecimal.valueOf(workerCount).multiply(hours).multiply(hourlyRate)
                .setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * 适配单元3: 多段工时人工成本 = Σ (段时长 × 段人数) person-min / 60 × rate。
     *
     * <p>优先用 {@code laborSegments} (张权 多段开工/收工); 段为空则退回单一
     * {@code workerCount}/{@code workMinutes} 旧路径 (back-compat, 零回归)。</p>
     *
     * <p>诚实 null 传播: rate==null → null (绝不默认 0)。段全部无效 (时长/人数缺失) 或 person-min=0
     * → null。 final scale 2 ROUND_HALF_UP。</p>
     */
    private BigDecimal computeLaborCost(List<YieldReportRequest.LaborSegment> segs,
                                        Integer workerCount, Integer workMinutes, BigDecimal rate) {
        if (rate == null) return null;
        if (segs != null && !segs.isEmpty()) {
            BigDecimal personMin = BigDecimal.ZERO;
            boolean any = false;
            for (YieldReportRequest.LaborSegment s : segs) {
                Integer dur = segmentMinutes(s);
                if (dur == null || s.getHeadcount() == null) continue;
                personMin = personMin.add(BigDecimal.valueOf((long) dur * s.getHeadcount()));
                any = true;
            }
            if (!any || personMin.signum() == 0) return null;
            return personMin.divide(BD_60, 6, RoundingMode.HALF_UP).multiply(rate)
                    .setScale(2, RoundingMode.HALF_UP);
        }
        // fallback: 单一 workerCount/workMinutes 旧路径 (保持既有行为)
        return computeLaborCost(workerCount, workMinutes, rate);
    }

    /**
     * 适配单元3: 解析单段工时分钟数 (startTime/endTime "HH:mm" 差)。
     *
     * <p>end &lt; start → 跨夜 (+1440)。任一端不可解析 / 为空 → null (整段不计入)。</p>
     */
    private static Integer segmentMinutes(YieldReportRequest.LaborSegment s) {
        if (s == null) return null;
        LocalTime start = parseHHmm(s.getStartTime());
        LocalTime end = parseHHmm(s.getEndTime());
        if (start == null || end == null) return null;
        int startMin = start.getHour() * 60 + start.getMinute();
        int endMin = end.getHour() * 60 + end.getMinute();
        int diff = endMin - startMin;
        if (diff < 0) diff += 1440;   // 跨夜
        return diff;
    }

    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    /** 解析 "HH:mm"; 不可解析 → null (不抛, 让上层视为整段无效)。 */
    private static LocalTime parseHHmm(String v) {
        if (v == null || v.isBlank()) return null;
        try {
            return LocalTime.parse(v.trim(), HHMM);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 适配单元3: 把 List&lt;DTO&gt; 转 List&lt;Map&gt; 用于 jsonb 序列化 (镜像 toMaterialBatchRefMaps)。
     * null/empty → null (back-compat)。
     */
    private List<Map<String, Object>> toLaborSegmentMaps(List<YieldReportRequest.LaborSegment> segs) {
        if (segs == null || segs.isEmpty()) return null;
        return segs.stream().map(s -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("startTime", s.getStartTime());
            m.put("endTime", s.getEndTime());
            m.put("headcount", s.getHeadcount());
            if (s.getNote() != null) m.put("note", s.getNote());
            if (s.getProcessedQuantity() != null) m.put("processedQuantity", s.getProcessedQuantity());
            if (s.getProcessedUnit() != null && !s.getProcessedUnit().isBlank()) {
                m.put("processedUnit", s.getProcessedUnit());
            }
            if (s.getStageOutputQuantity() != null) m.put("stageOutputQuantity", s.getStageOutputQuantity());
            if (s.getStageOutputUnit() != null && !s.getStageOutputUnit().isBlank()) {
                m.put("stageOutputUnit", s.getStageOutputUnit());
            }
            if (s.getSegmentWasteQuantity() != null) m.put("segmentWasteQuantity", s.getSegmentWasteQuantity());
            if (s.getSegmentWasteUnit() != null && !s.getSegmentWasteUnit().isBlank()) {
                m.put("segmentWasteUnit", s.getSegmentWasteUnit());
            }
            List<Map<String, Object>> byproductMaps = toByproductMaps(s.getByproducts());
            if (byproductMaps != null) m.put("byproducts", byproductMaps);
            return m;
        }).collect(Collectors.toList());
    }

    /**
     * 判超标用的 schema: 工序 customFieldSchema + 本任务所属运行时实例(计划锁定的产品工艺版本)里该工序节点的
     * 画布参数标准覆盖; 画布没配、找不到实例/节点 → 原 schema(旧行为)。
     */
    private List<Map<String, Object>> standardsSchema(String factoryId, WorkProcess wp, WorkProcessTask task) {
        List<Map<String, Object>> schema = wp == null ? null : wp.getCustomFieldSchema();
        if (schema == null || workflowInstanceRepo == null
                || task == null || task.getWorkflowInstanceId() == null) {
            return schema;
        }
        // 带 factory_id 且按本任务所属批次查, 再核对就是任务指向的那个实例: 不信一个裸 id
        return workflowInstanceRepo.findByFactoryIdAndProductionBatchId(factoryId, task.getProductionBatchId())
                .filter(inst -> task.getWorkflowInstanceId().equals(inst.getId()))
                .map(inst -> com.cretas.aims.entity.workprocess.ProcessParamStandards.overlay(schema,
                        com.cretas.aims.entity.workprocess.ProcessParamStandards.paramsOf(
                                inst.getNodesJson(), task.getWorkflowNodeId(), task.getWorkProcessId())))
                .orElse(schema);
    }

    /**
     * 本次报工带的工艺参数; 没带返回 null。只在产出报工 (OUTPUT / 旧式整合) 上收 —— 参数描述的是「这一锅」,
     * 领料 / 工时段报工上没有对应的那一锅。键必须是本道工序配置过的字段 (没配置过任何字段也算未配置)。
     */
    private Map<String, Object> processParamsForReport(YieldReportRequest req, String reportKind, WorkProcess wp) {
        Map<String, Object> submitted = req.getCustomFields();
        if (submitted == null || submitted.isEmpty()) {
            return null;
        }
        if (submitted.containsKey(ProductionReport.CLERK_QUANTITY_LEDGER_KEY)) {
            throw new BusinessException(400, "工艺参数包含系统保留字段")
                    .withHintTarget("customFields");
        }
        if (!("OUTPUT".equals(reportKind) || reportKind == null)) {
            throw new BusinessException(400, "工艺参数只在产出报工时填写")
                    .withHint("请在产出报工里填写这一锅的工艺参数")
                    .withHintTarget("customFields");
        }
        String processName = wp == null ? "本道工序" : wp.getProcessName();
        List<Map<String, Object>> schema = wp == null ? null : wp.getCustomFieldSchema();
        if (schema == null || schema.isEmpty()) {
            throw new BusinessException(400, "工序「" + processName + "」没有配置工艺参数")
                    .withHint("请先在工序设置里添加参数字段, 再报工")
                    .withHintTarget("customFields");
        }
        com.cretas.aims.service.processentry.impl.ProcessCustomFieldValidation
                .checkKeys(schema, submitted.keySet(), processName);
        return new LinkedHashMap<>(submitted);
    }

    /** 与 web 工序表同一命名空间与形状 (clerkCustomFields / paramChecks), 下游读者无需区分来源。 */
    private static Map<String, Object> withProcessParams(Map<String, Object> fields, Map<String, Object> processParams,
                                                         List<Map<String, Object>> paramChecks) {
        if (processParams != null) {
            fields.put("clerkCustomFields", processParams);
        }
        if (paramChecks != null && !paramChecks.isEmpty()) {
            fields.put("paramChecks", paramChecks);
        }
        return fields;
    }

    private Map<String, Object> buildYieldCustomFields(String reportKind, BigDecimal sourceWipQuantity,
                                                        Boolean markComplete) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("reportStack", "YIELD");
        fields.put("wipPostingMode", "APPROVAL");
        if (reportKind != null) {
            fields.put("reportKind", reportKind);
        }
        if (sourceWipQuantity != null) {
            fields.put("sourceWipQuantity", sourceWipQuantity);
        }
        if ("OUTPUT".equals(reportKind) && markComplete != null) {
            fields.put("markComplete", markComplete);
        }
        return fields;
    }

    private BigDecimal sourceWipQuantity(YieldReportRequest req, BigDecimal fallbackInputQuantity) {
        BigDecimal qty = req.getSourceWipQuantity() != null ? req.getSourceWipQuantity() : fallbackInputQuantity;
        if (qty != null && qty.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(409, "半成品领用数量必须大于 0")
                    .withCode("WIP_INPUT_REQUIRED")
                    .withHint("请填写实际领用的半成品数量")
                    .withSeverity("BLOCKING")
                    .withHintTarget("sourceWipQuantity");
        }
        if (qty != null && fallbackInputQuantity != null && qty.compareTo(fallbackInputQuantity) > 0) {
            throw new BusinessException(409, "半成品领用数量不能超过本次总投入量")
                    .withCode("WIP_INPUT_EXCEEDS_TOTAL")
                    .withHint("请核对原料领用量和半成品领用量；总投入量必须等于两者合计")
                    .withSeverity("BLOCKING")
                    .withHintTarget("sourceWipQuantity");
        }
        return qty;
    }

    /**
     * 适配单元3: 把 List&lt;Byproduct&gt; 转 List&lt;Map&gt; 用于 jsonb 序列化 (镜像 toMaterialBatchRefMaps)。
     * null/empty → null (back-compat)。
     */
    private List<Map<String, Object>> toByproductMaps(List<YieldReportRequest.Byproduct> bps) {
        if (bps == null || bps.isEmpty()) return null;
        return bps.stream().map(b -> {
            Map<String, Object> m = new LinkedHashMap<>();
            if (b.getProductTypeId() != null && !b.getProductTypeId().isBlank()) {
                m.put("productTypeId", b.getProductTypeId().trim());
            }
            m.put("name", b.getName());
            m.put("quantity", b.getQuantity());
            if (b.getUnit() != null) m.put("unit", b.getUnit());
            return m;
        }).collect(Collectors.toList());
    }

    /**
     * 多产出填报值 POJO → jsonb。null/空 原样返回 null ——
     * ⛔ 不要返回空 List: 空 List 与 null 在 {@code WipSemiOutputPlan.postableEntries} 里
     * 行为相同, 但落库后前者是 {@code []} 后者是 {@code NULL}, 而「旧式报工」的判据是 NULL。
     * 写成 [] 会让存量报表分不清「旧式单产出」和「多产出但一条都没填」。
     */
    private static List<Map<String, Object>> toSemiOutputMaps(
            List<YieldReportRequest.SemiOutput> outputs) {
        if (outputs == null || outputs.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> maps = new ArrayList<>(outputs.size());
        for (YieldReportRequest.SemiOutput o : outputs) {
            if (o == null || o.getSemiCode() == null || o.getSemiCode().isBlank()) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("semiCode", o.getSemiCode().trim());
            m.put("quantity", o.getQuantity());          // 可能是 null, 原样落 —— 由 postableEntries 判可入账
            m.put("isRework", Boolean.TRUE.equals(o.getIsRework()));
            maps.add(m);
        }
        return maps.isEmpty() ? null : maps;
    }

    /**
     * T161: 把 List&lt;PhotoAnnotation&gt; 转 List&lt;Map&gt; 用于 jsonb 序列化。
     * null/empty → null (back-compat: 旧记录无标注)。
     */
    private List<Map<String, Object>> toPhotoAnnotationMaps(
            List<YieldReportRequest.PhotoAnnotation> annotations) {
        if (annotations == null || annotations.isEmpty()) return null;
        return annotations.stream().map(a -> {
            Map<String, Object> m = new LinkedHashMap<>();
            if (a.getUrl() != null) m.put("url", a.getUrl());
            if (a.getLabel() != null) m.put("label", a.getLabel());
            if (a.getNote() != null) m.put("note", a.getNote());
            return m;
        }).collect(Collectors.toList());
    }

    /**
     * 适配单元3 守恒软校验 (Part C): 计算物料平衡告警 (非阻塞)。
     *
     * <p>balance = input − output − Σ副产物 − 损耗 (null 视 0)。仅当 input!=null 且 inputUnit==outputUnit
     * (单位可比) 且 input&gt;0 时计算。|balance|/input &gt; 15% → 返回告警串; 否则 null。
     * 跨单位 / input null / input≤0 → null (不告警)。</p>
     *
     * <p>per fool-proof 4 位一体: 含具体数字 + next-action ("请核对, 系统不阻塞")。</p>
     */
    private String computeBalanceWarning(String factoryId, YieldReportRequest req) {
        return balanceWarningText(factoryId, req.getInputQuantity(), req.getInputUnit(), req.getOutputQuantity(),
                req.getOutputUnit(), req.getByproducts(), req.getWasteQuantity(), req.getSampleRetainQuantity());
    }

    /**
     * 缺口 #07: 公式只在 {@link MaterialBalanceCalculator} 一份, App 报工 / web 逐道报工 / web 平衡表共用。
     * 这里只负责把 App 的请求形状翻成它的入参; 超过本厂红色阈值 (默认 15%) 才出声, 系统不阻塞。
     */
    private String balanceWarningText(String factoryId, BigDecimal input, String inUnit, BigDecimal output,
                                      String outUnit, List<YieldReportRequest.Byproduct> byproducts,
                                      BigDecimal waste, Integer sample) {
        if (input == null || input.compareTo(BigDecimal.ZERO) <= 0) return null;
        // 旧口径: App 报工没填输出单位 = 单位不可比不告警 (保持原行为, 不把缺失当同单位)
        if (inUnit == null || outUnit == null) return null;
        List<MaterialBalanceCalculator.Qty> byp = new java.util.ArrayList<>();
        if (byproducts != null) {
            for (YieldReportRequest.Byproduct b : byproducts) {
                if (b != null) byp.add(new MaterialBalanceCalculator.Qty(b.getQuantity(), b.getUnit()));
            }
        }
        MaterialBalanceCalculator.Thresholds t = balanceThresholds == null
                ? MaterialBalanceCalculator.Thresholds.DEFAULT : balanceThresholds.forFactory(factoryId);
        MaterialBalanceCalculator.Result r = MaterialBalanceCalculator.compute(input, inUnit, output, outUnit,
                byp, waste, sample == null ? null : new BigDecimal(sample), t);
        return MaterialBalanceCalculator.warningText(r, inUnit);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private MaterialBalanceThresholdProvider balanceThresholds;

    /**
     * F2 三阶段 OUTPUT 守恒软校验: 使用跨报工汇聚的投入量 (Σ INPUT 报工) 与本次 OUTPUT 产出比对。
     *
     * <p>参数语义与 {@link #computeBalanceWarning(String, YieldReportRequest)} 相同, 但 input/output/unit
     * 均为调用方计算后的聚合值 (不来自单一 req 对象)。</p>
     *
     * @param totalInput   该 task 历史所有 INPUT 报工 Σ inputQuantity (跨阶段汇聚)
     * @param totalOutput  本次 OUTPUT 报工 outputQuantity
     * @param inUnit       投入单位 (取历史 INPUT 报工的 inputUnit)
     * @param outUnit      产出单位 (本次 OUTPUT 报工的 outputUnit)
     * @param byproducts   副产物列表 (来自 OUTPUT 报工)
     * @param wasteQty     损耗 (来自 OUTPUT 报工)
     * @param sampleRetain 留样件数 (来自 OUTPUT 报工)
     */
    private String computeBalanceWarningForOutput(String factoryId, BigDecimal totalInput, BigDecimal totalOutput,
                                                  String inUnit, String outUnit,
                                                  List<YieldReportRequest.Byproduct> byproducts,
                                                  BigDecimal wasteQty, Integer sampleRetain) {
        return balanceWarningText(factoryId, totalInput, inUnit, totalOutput, outUnit, byproducts, wasteQty,
                sampleRetain);
    }

    /**
     * A.5 材料成本 = Σ 本道领用:
     * <ul>
     *   <li>原料领用: Σ (ref.quantity × MaterialBatch.unitPrice) — 用每个 ref 自带的 quantity
     *       (MaterialBatchRef 携带 per-ref quantity, 无需按 inputQuantity 摊分)。</li>
     *   <li>半成品领用 (sourceWip 非 null): consumedQty (= 本道 inputQuantity) × sourceWip.unitCost。</li>
     * </ul>
     *
     * <p><b>诚实 null 传播</b>: 若所有计入项都无价 (每个 materialBatch.unitPrice 均 null 且无定价 WIP)
     * → 返回 null。若部分有价部分无价 → 仅求有价项之和 (无价项视为 0 贡献, 但因至少一项有价故非 null)。
     * final scale 2 ROUND_HALF_UP。</p>
     *
     * <p><b>不重复计材料</b>: 原料 ref 与 WIP 是同一道的两种领用来源 (首道领原料 / 后续道领 WIP),
     * 但本方法两路都累加 — 若某道既带原料 ref 又领 WIP (理论少见, e.g. 补料), 两者都是真实成本投入,
     * 应当都计入 (非重复计同一物料)。</p>
     */
    /**
     * P5 扩展版: 原有原料/WIP 成本基础上叠加调料 (SEASONING) 和包材 (PACKAGING) 配方成本。
     *
     * <p><b>叠加逻辑</b> (不与原有成本重复):
     * <ul>
     *   <li>原料 ref 成本 (领料折价) — 不变</li>
     *   <li>WIP 成本 (sourceWip.unitCost × inputQuantity) — 不变</li>
     *   <li>调料 (SEASONING): recipe.unitCost (元/kg投入) × inputQuantity — 新增</li>
     *   <li>包材 (PACKAGING): recipe.unitCost (元/盒产出) × outputQuantity — 新增</li>
     * </ul>
     *
     * <p><b>诚实 null 传播</b>: 任何来源只要有值就累加。全部无价 → null。
     * 调料/包材 recipe 未配置 (factoryId/workProcessId 为 null, 或无 active recipe) → 该项 0 贡献不影响其他项。
     */
    private BigDecimal computeMaterialCost(List<MaterialBatchRef> refs,
                                           SemiFinishedInventory sourceWip, BigDecimal sourceWipQuantity,
                                           BigDecimal recipeInputQuantity,
                                           String factoryId, String workProcessId, BigDecimal outputQuantity) {
        BigDecimal cost = null;  // null = 至今无任何有价项
        boolean unknownCost = false;
        // 1) 原料领用: 每个 ref 的 quantity × 批次 unitPrice (unitPrice 可能被脱敏为 null)
        if (refs != null) {
            for (MaterialBatchRef ref : refs) {
                if (ref == null || ref.getMaterialBatchId() == null || ref.getQuantity() == null) continue;
                if (ref.getQuantity().compareTo(BigDecimal.ZERO) <= 0) continue;
                MaterialBatch mb = materialBatchRepository.findByIdAndFactoryId(ref.getMaterialBatchId(), factoryId).orElse(null);
                if (mb == null || mb.getUnitPrice() == null) {
                    unknownCost = true;
                    continue;
                }
                BigDecimal line = ref.getQuantity().multiply(mb.getUnitPrice());
                cost = (cost == null ? BigDecimal.ZERO : cost).add(line);
            }
        }
        // 2) 半成品领用: consumedQty (= 本道 inputQuantity) × sourceWip.unitCost
        if (sourceWip != null && sourceWipQuantity != null) {
            if (sourceWip.getUnitCost() == null) {
                unknownCost = true;
            } else {
                BigDecimal line = sourceWipQuantity.multiply(sourceWip.getUnitCost());
                cost = (cost == null ? BigDecimal.ZERO : cost).add(line);
            }
        }
        // 3) P5: 调料/包材配方成本 (叠加, 不与原料/WIP 重复)
        if (factoryId != null && workProcessId != null) {
            List<ProcessMaterialRecipe> recipes =
                    recipeRepository.findActiveByFactoryIdAndWorkProcessId(factoryId, workProcessId);
            for (ProcessMaterialRecipe recipe : recipes) {
                if (recipe.getUnitCost() == null || !Boolean.TRUE.equals(recipe.getIsActive())) continue;
                BigDecimal line = null;
                if (recipe.getRecipeType() == ProcessMaterialRecipe.RecipeType.SEASONING
                        && recipeInputQuantity != null) {
                    // 调料: 元/kg投入 × 本道投入量
                    line = recipe.getUnitCost().multiply(recipeInputQuantity);
                } else if (recipe.getRecipeType() == ProcessMaterialRecipe.RecipeType.PACKAGING
                        && outputQuantity != null) {
                    // 包材: 元/盒产出 × 本道产出量 (盒)
                    line = recipe.getUnitCost().multiply(outputQuantity);
                }
                if (line != null) {
                    cost = (cost == null ? BigDecimal.ZERO : cost).add(line);
                }
            }
        }
        if (unknownCost) {
            return null;
        }
        return cost == null ? null : cost.setScale(2, RoundingMode.HALF_UP);
    }

    @Override
    @Transactional
    public Map<String, Object> recordMaterialInput(String factoryId, Long batchId, Long workerId, MaterialInputRequest req) {
        // F4 补录时效锁 — 领料业务日期不得早于 T-maxDays (对称 submitReport 的同一校验)
        if (backdateWindowValidator != null) {
            backdateWindowValidator.assertWithinWindow(factoryId, req.getBusinessDate(), "领料");
        }
        if (req.getWorkProcessTaskId() == null) {
            throw new BusinessException(400, "缺少必填字段: workProcessTaskId")
                    .withHint("请选择首道工序任务").withHintTarget("workProcessTaskId");
        }
        // A-F1/F2: 批次须已开工 (开工→领料 是六扇门明确需求顺序)。
        assertBatchStartedForReport(factoryId, batchId, "领料");
        WorkProcessTask t = taskRepo.findByFactoryIdAndId(factoryId, req.getWorkProcessTaskId())
                .orElseThrow(() -> new BusinessException(404, "工序任务不存在: " + req.getWorkProcessTaskId()));

        // M3: 归属鉴权 — 操作员只能投料到自己被指派的工序任务; 主管不受限制。
        if (!Objects.equals(batchId, t.getProductionBatchId())) {
            throw new BusinessException(409, "工序任务不属于当前生产批次")
                    .withHint("请从该工序任务所属的生产批次重新打开报工，核对批次与任务后再提交");
        }
        ReportAuthGuard.assertCanReport(t.getAssignedTo(), workerId,
                ReportAuthGuard.isSupervisor(ReportAuthGuard.currentRole()));
        // Warehouse withdrawal and actual feed-in are separate facts, but both use the task input unit.
        validateWorkflowRequestUnits(factoryId, t, req.getWarehouseOutQuantity(),
                req.getInputUnit(), null, null, req.getMaterialBatchRefs());
        validateWorkflowRequestUnits(factoryId, t, req.getFeedInQuantity(),
                req.getInputUnit(), null, null, req.getMaterialBatchRefs());
        BigDecimal rawTaskQuantity = validateReportMaterialRefs(factoryId, batchId, t, req.getMaterialBatchRefs());
        validateMaterialQuantityBasis(t, rawTaskQuantity, req.getWarehouseOutQuantity(), null);

        ProductionReport r = ProductionReport.builder()
                .factoryId(factoryId).batchId(batchId).reportType(YIELD)
                .workerId(workerId).reportDate(LocalDate.now())
                .workProcessTaskId(t.getId()).processOrder(t.getProcessOrder())
                .productTypeId(t.getProductTypeId())
                .warehouseOutQuantity(req.getWarehouseOutQuantity())
                .feedInQuantity(req.getFeedInQuantity())
                .inputQuantity(req.getFeedInQuantity())   // 投料量落首道 input
                .inputUnit(req.getInputUnit())
                .materialBatchRefs(toMaterialBatchRefMaps(req.getMaterialBatchRefs()))  // A2b: 链接领料批次列表
                .status(ProductionReport.Status.SUBMITTED)
                .build();
        ProductionReport saved = reportRepo.save(r);

        // 🔴 生产仓占用 (占用点 2/2): 与 submitReport 同一口径, 见那一处的说明。
        //    这条路 (recordMaterialInput) 是纯领料单, materialBatchRefs 恒来自请求。
        if (saved.getMaterialBatchRefs() != null && !saved.getMaterialBatchRefs().isEmpty()) {
            workshopReservationService.reserveForReport(factoryId, saved);
            recordReportMaterialLineage(factoryId, saved, workerId, "APP_MATERIAL_INPUT");
        }

        // A2b: 保存后对每个关联批次独立检查自动结清
        if (req.getMaterialBatchRefs() != null) {
            for (MaterialBatchRef ref : req.getMaterialBatchRefs()) {
                if (ref.getMaterialBatchId() != null) {
                    checkAndAutoSettle(factoryId, batchId, ref.getMaterialBatchId());
                }
            }
        }

        Map<String, Object> out = new HashMap<>();
        out.put("reportId", saved.getId());
        return out;
    }

    private BatchCloseReadiness batchCloseReadiness(String factoryId, Long batchId, BatchYieldDTO batchYield) {
        List<WorkProcessTask> tasks = Optional.ofNullable(
                taskRepo.findByFactoryIdAndProductionBatchIdOrderByProcessOrderAsc(factoryId, batchId)
        ).orElse(List.of());
        if (!tasks.isEmpty()) {
            List<WorkProcessTask> incompleteTasks = tasks.stream()
                    .filter(task -> task.getStatus() != WorkProcessTask.Status.COMPLETED
                            && task.getStatus() != WorkProcessTask.Status.SKIPPED
                            && task.getStatus() != WorkProcessTask.Status.CANCELLED)
                    .toList();
            if (!incompleteTasks.isEmpty()) {
                List<String> summary = incompleteTasks.stream()
                        .limit(5)
                        .map(task -> String.format("%s/%s/%s",
                                task.getProductTypeId(),
                                task.getProcessOrder(),
                                task.getStatus()))
                        .toList();
                return new BatchCloseReadiness(
                        false,
                        String.format("还有 %d 个SKU/工序未完成，今日结清已保存，但不能关单",
                                incompleteTasks.size()),
                        incompleteTasks.size(),
                        summary);
            }
        }
        if (!Boolean.TRUE.equals(batchYield.getComplete())) {
            return new BatchCloseReadiness(
                    false,
                    "逐道报工未全部完成，今日结清已保存，但不能关单",
                    0,
                    List.of());
        }
        return new BatchCloseReadiness(true, null, 0, List.of());
    }

    /**
     * A2b: 将 List<MaterialBatchRef> 转为 List<Map<String,Object>> 用于 jsonb 序列化.
     * null/empty → null (backward-compatible: 仓管员不填则无自动结清路径).
     */
    private List<Map<String, Object>> toMaterialBatchRefMaps(List<MaterialBatchRef> refs) {
        if (refs == null || refs.isEmpty()) return null;
        return refs.stream().map(r -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("materialBatchId", r.getMaterialBatchId());
            m.put("quantity", r.getQuantity());
            if (r.getUnit() != null) m.put("unit", r.getUnit());
            return m;
        }).collect(Collectors.toList());
    }

    /**
     * A2b: 检查触发批次是否 USED_UP, 若是则查找关联本批次 (batchId) 的未结清 YIELD 报工,
     * 对每条候选报工检查其 material_batch_refs 中全部 materialBatchId 是否均 USED_UP,
     * 全部满足才打 settled=true (all-or-nothing 语义).
     *
     * @return 本次实际结清的报工条数 (0 表示未结清任何报工)
     */
    private int checkAndAutoSettle(String factoryId, Long batchId, String materialBatchId) {
        // 1. 查触发批次状态
        Optional<MaterialBatch> batchOpt = materialBatchRepository.findById(materialBatchId);
        if (batchOpt.isEmpty()) return 0;
        MaterialBatch mb = batchOpt.get();
        // "原料用完" = status 是 USED_UP (权威信号). 排除 EXPIRED/DEFECTIVE/SCRAPPED 等 remaining=0 但非正常耗尽的状态.
        if (mb.getStatus() != MaterialBatchStatus.USED_UP) {
            return 0;  // 触发批次未用完，不触发
        }
        // 2. 找到 material_batch_refs 包含此 materialBatchId 的所有未结清 YIELD 报工
        // materialBatchId is a String (VARCHAR PK) → must be quoted in JSON
        String refJson = "[{\"materialBatchId\":\"" + materialBatchId + "\"}]";
        List<ProductionReport> candidates = reportRepo.findUnsettledYieldContainingMaterialBatch(
                factoryId, batchId, refJson);
        if (candidates.isEmpty()) return 0;
        // 3. 对每条候选报工: 检查其 material_batch_refs 中所有 materialBatchId 是否全部 USED_UP
        LocalDateTime now = LocalDateTime.now();
        List<ProductionReport> toSettle = new ArrayList<>();
        for (ProductionReport candidate : candidates) {
            if (allRefsUsedUp(candidate.getMaterialBatchRefs())) {
                candidate.setSettled(true);
                candidate.setSettledAt(now);
                toSettle.add(candidate);
            }
        }
        if (!toSettle.isEmpty()) {
            reportRepo.saveAll(toSettle);
            log.info("A2b 自动结清: factoryId={}, batchId={}, triggerMaterialBatchId={}, settledCount={}",
                    factoryId, batchId, materialBatchId, toSettle.size());
        }
        return toSettle.size();
    }

    /**
     * A2b: 检查 materialBatchRefs 列表中所有 materialBatchId 是否全部 USED_UP.
     * null/empty → false (无关联批次不触发自动结清).
     */
    private boolean allRefsUsedUp(List<Map<String, Object>> refs) {
        if (refs == null || refs.isEmpty()) return false;
        for (Map<String, Object> ref : refs) {
            Object mbIdObj = ref.get("materialBatchId");
            if (mbIdObj == null) continue;
            // materialBatchId is a String (VARCHAR PK); jsonb deserializes it as String directly.
            String mbId = mbIdObj.toString();
            Optional<MaterialBatch> mb = materialBatchRepository.findById(mbId);
            if (mb.isEmpty()) continue;  // 找不到批次视为忽略
            // 仅 USED_UP 视为"原料用完". EXPIRED/DEFECTIVE 等状态即使 remaining=0 也不触发结清.
            if (mb.get().getStatus() != MaterialBatchStatus.USED_UP) {
                return false;  // 至少一个非 USED_UP → 不结清
            }
        }
        return true;
    }

    @Override
    @Transactional
    public Map<String, Object> autoSettleByMaterialBatch(String factoryId, Long batchId, String materialBatchId) {
        int settled = checkAndAutoSettle(factoryId, batchId, materialBatchId);
        Map<String, Object> out = new HashMap<>();
        out.put("settledCount", settled);
        return out;
    }

    @Override
    @Transactional(readOnly = true)
    public BatchYieldDTO getYield(String factoryId, Long batchId) {
        return getYield(factoryId, batchId, false);
    }

    @Override
    public BatchYieldDTO getYieldForAnalysis(String factoryId, Long batchId) {
        return getYield(factoryId, batchId, true);
    }

    private BatchYieldDTO getYield(String factoryId, Long batchId, boolean analysis) {
        List<ProductionReport> reports = reportRepo.findYieldReportsByBatch(factoryId, batchId);
        // P0-2: 解析末道产品标准克重, 打通 kg↔份 折算 (跨单位且无克重时 cumulative 保持 null, 诚实)
        ProductionBatch batch = productionBatchRepository.findByIdAndFactoryId(batchId, factoryId).orElse(null);
        YieldUnitConversion conversion = resolvePinnedUnitConversion(factoryId, batch);
        BatchYieldDTO dto = calcSvc.calculateBatchYield(reports, null);
        if (batch != null) {
            dto.setBatchId(batch.getId());
            dto.setBatchNumber(batch.getBatchNumber());
        }
        boolean fromSheet = enrichFromProcessSheetRows(factoryId, batchId, dto);
        if (analysis && !fromSheet && batch != null) {
            Integer finalOrder = taskRepo.findByFactoryIdAndProductionBatchIdOrderByProcessOrderAsc(factoryId, batchId)
                    .stream()
                    .filter(task -> task.getProductTypeId() == null
                            || Objects.equals(task.getProductTypeId(), batch.getProductTypeId()))
                    .map(WorkProcessTask::getProcessOrder).filter(Objects::nonNull).max(Integer::compareTo)
                    .orElse(null);
            if (finalOrder != null) {
                dto.setAnalysisMainWeight(analysisWeightAtStep(dto.getSteps(), finalOrder));
            }
        }
        netTransferredWipCost(factoryId, reports, dto);
        applyPinnedUnitConversion(dto, conversion);
        // Process-sheet enrichment can replace the sparse report steps. Resolve names afterwards
        // so workflow-based clerk rows also receive their configured process names.
        enrichProcessNames(factoryId, batchId, dto);
        // G8 Wave 3 (C): 进行中标注 — 算在制 WIP 总量 + 批次完工判定
        enrichInProgressAnnotation(factoryId, batchId, dto);
        return dto;
    }

    static Weight analysisWeightAtStep(List<StepYieldDTO> steps, int finalOrder) {
        return steps.stream().filter(step -> Objects.equals(step.getProcessOrder(), finalOrder))
                .map(StepYieldDTO::getAnalysisMainWeight).filter(Objects::nonNull)
                .reduce(ByproductCostAllocation::sum).orElse(null);
    }

    /**
     * A transfer from the preceding WIP step is part of that step's cost, not new material for
     * this batch. Keep each report and immutable ledger row unchanged; only net the transfer
     * snapshot out of the yield display before summing the step and batch totals.
     */
    private void netTransferredWipCost(String factoryId, List<ProductionReport> reports, BatchYieldDTO dto) {
        if (dto.getSteps() == null || reports == null || reports.isEmpty()) return;
        Map<Long, BigDecimal> transferByTask = new HashMap<>();
        Set<Long> unknownTasks = new HashSet<>();
        for (ProductionReport report : reports) {
            if (report.getSourceWipNo() == null || report.getSourceWipNo().isBlank()) continue;
            Long taskId = report.getWorkProcessTaskId();
            if (taskId == null || report.getId() == null) {
                if (taskId != null) unknownTasks.add(taskId);
                continue;
            }
            List<SemiFinishedInventoryTransaction> transfers = wipTransactionRepository
                    .findByFactoryIdAndReportId(factoryId, report.getId()).stream()
                    .filter(t -> SemiFinishedInventoryTransaction.TxnType.OUT.equals(t.getTxnType())
                            && SemiFinishedInventoryTransaction.SourceType.SECONDARY_CONSUME.equals(t.getSourceType()))
                    .toList();
            if (transfers.size() != 1 || transfers.get(0).getQuantity() == null
                    || transfers.get(0).getUnitCostAtTxn() == null) {
                unknownTasks.add(taskId);
                continue;
            }
            SemiFinishedInventoryTransaction transfer = transfers.get(0);
            transferByTask.merge(taskId,
                    transfer.getQuantity().abs().multiply(transfer.getUnitCostAtTxn()), BigDecimal::add);
        }
        if (transferByTask.isEmpty() && unknownTasks.isEmpty()) return;
        boolean unknownBatchCost = false;
        for (StepYieldDTO step : dto.getSteps()) {
            Long taskId = step.getWorkProcessTaskId();
            if (taskId == null) continue;
            if (unknownTasks.contains(taskId)) {
                step.setMaterialCost(null);
                step.setStepCost(null);
                unknownBatchCost = true;
                continue;
            }
            BigDecimal transferred = transferByTask.get(taskId);
            if (transferred == null) continue;
            BigDecimal material = step.getMaterialCost();
            if (material == null || material.compareTo(transferred) < 0) {
                step.setMaterialCost(null);
                step.setStepCost(null);
                unknownBatchCost = true;
                log.warn("[yield] transferred WIP exceeds reported material or material is unknown: factory={} task={}",
                        factoryId, taskId);
                continue;
            }
            step.setMaterialCost(material.subtract(transferred));
            step.setStepCost(step.getLaborCost() == null
                    ? step.getMaterialCost() : step.getLaborCost().add(step.getMaterialCost()));
        }
        if (unknownBatchCost) {
            dto.setTotalMaterialCost(null);
            dto.setTotalCost(null);
        } else {
            BigDecimal netMaterial = dto.getSteps().stream().map(StepYieldDTO::getMaterialCost)
                    .filter(Objects::nonNull).reduce(BigDecimal::add).orElse(null);
            dto.setTotalMaterialCost(netMaterial);
            dto.setTotalCost(netMaterial == null ? dto.getTotalLaborCost()
                    : dto.getTotalLaborCost() == null ? netMaterial : netMaterial.add(dto.getTotalLaborCost()));
        }
    }

    /**
     * SP-C: 按批次号查出成率 (存货生产无订单号场景).
     * findByFactoryIdAndBatchNumber 是 factory-scoped — 跨租户安全。
     */
    @Override
    @Transactional(readOnly = true)
    public BatchYieldDTO getBatchYieldByNumber(String factoryId, String batchNumber) {
        com.cretas.aims.entity.ProductionBatch batch = productionBatchRepository
                .findByFactoryIdAndBatchNumber(factoryId, batchNumber)
                .orElseThrow(() -> new BusinessException(404, "生产批次不存在: " + batchNumber));
        return getYield(factoryId, batch.getId());
    }

    /**
     * 段2(B): 按批次号辅料标准单价双锚点投料-产出对账。
     *
     * <p>标准侧 = (产品×工序) 配置的 standardYieldRate/auxUnitPrice/auxBasis;
     * 实际侧 = {@link #getYield} 逐道报工步骤 (已 enrich 工序名 + 跨单位折算)。
     * 折算系数取批次产品的 gramsPerUnit; 份数 N = 末道产出量; 阈值工厂可配 (默认 5%)。只读。</p>
     */
    @Override
    @Transactional(readOnly = true)
    public CostReconcileResult getBatchReconcile(String factoryId, String batchNumber) {
        ProductionBatch batch = productionBatchRepository
                .findByFactoryIdAndBatchNumber(factoryId, batchNumber)
                .orElseThrow(() -> new BusinessException(404, "生产批次不存在: " + batchNumber));
        BatchYieldDTO yield = getYield(factoryId, batch.getId());   // steps: 工序名 + 逐道实际投入/产出

        List<ProductWorkProcess> configs = batch.getProductTypeId() == null
                ? java.util.Collections.emptyList()
                : productWorkProcessRepository
                        .findByFactoryIdAndProductTypeIdOrderByProcessOrderAsc(factoryId, batch.getProductTypeId());

        BigDecimal gramsPerUnit = batch.getProductTypeId() == null ? null
                : productTypeRepository.findByIdAndFactoryId(batch.getProductTypeId(), factoryId)
                        .map(ProductType::getGramsPerUnit).orElse(null);

        BigDecimal portionCount = yield.getLastStepOutput();   // N = 末道产出数量 (份/盒/kg)
        BigDecimal threshold = resolveAuxThreshold(factoryId);

        return costReconcileService.reconcile(yield.getSteps(), configs, gramsPerUnit, portionCount, threshold);
    }

    /**
     * 段2(B): 读取工厂级辅料多投预警阈值 (镜像 {@link #getToleranceForFactory})。
     * ProductionSettings.auxVarianceThreshold (JSON, 无需迁移); 无配置/解析失败 → 默认 5%。
     */
    private BigDecimal resolveAuxThreshold(String factoryId) {
        try {
            String json = factorySettingsRepo.findProductionSettingsByFactoryId(factoryId);
            if (json == null) return CostReconcileService.DEFAULT_THRESHOLD;
            FactorySettingsDTO.ProductionSettings ps =
                    objectMapper.readValue(json, FactorySettingsDTO.ProductionSettings.class);
            return ps.getAuxVarianceThreshold() != null
                    ? ps.getAuxVarianceThreshold()
                    : CostReconcileService.DEFAULT_THRESHOLD;
        } catch (Exception e) {
            log.warn("[辅料对账] 读取阈值设置失败, 使用默认 5%", e);
            return CostReconcileService.DEFAULT_THRESHOLD;
        }
    }

    /**
     * 单元 F (F006 REQ-21): 分订单出成率聚合。
     *
     * <p>orderId → 计划 (source_order_id) → 批次 (production_plan_id IN 计划ids) → 每批 {@link #getYield}。
     * 总投入/总产出/整体出成率仅在所有批次单位一致时计算 (诚实, 不混算不可比单位);
     * 成本 null-safe 累加 (全 null → null, 绝不默认 0)。无计划/批次 → 空 batches + batchCount 0。</p>
     */
    @Override
    @Transactional(readOnly = true)
    public OrderYieldSummaryDTO getOrderYieldSummary(String factoryId, String orderId) {
        // 1) 订单 → 生产计划 ids
        List<String> planIds = productionPlanRepository
                .findByFactoryIdAndSourceOrderId(factoryId, orderId).stream()
                .map(com.cretas.aims.entity.ProductionPlan::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        if (planIds.isEmpty()) {
            return emptyOrderSummary(orderId);  // 诚实空态: 该订单无生产计划
        }

        // 2) 计划 ids → 批次 → 每批 getYield (复用逐道工序链 + 累计出成率)
        List<ProductionBatch> batches =
                productionBatchRepository.findByFactoryIdAndProductionPlanIdIn(factoryId, planIds);
        if (batches.isEmpty()) {
            return emptyOrderSummary(orderId);  // 诚实空态: 计划下无批次
        }
        List<BatchYieldDTO> batchYields = batches.stream()
                .map(b -> getYield(factoryId, b.getId()))
                .collect(Collectors.toList());

        // 3) 单位一致性判定 (首道投入单位 / 末道产出单位 各自全等才聚合)
        String firstInputUnit = commonUnit(batchYields, BatchYieldDTO::getFirstStepInputUnit);
        String lastOutputUnit = commonUnit(batchYields, BatchYieldDTO::getLastStepOutputUnit);

        BigDecimal totalFirstInput = firstInputUnit == null ? null
                : sumNonNull(batchYields, BatchYieldDTO::getFirstStepInput);
        BigDecimal totalLastOutput = lastOutputUnit == null ? null
                : sumNonNull(batchYields, BatchYieldDTO::getLastStepOutput);

        boolean everyBatchConverted = firstInputUnit != null && batchYields.stream()
                .allMatch(batch -> batch.getLastStepOutputInFirstUnit() != null);
        BigDecimal convertedLastOutput = everyBatchConverted
                ? sumNonNull(batchYields, BatchYieldDTO::getLastStepOutputInFirstUnit)
                : null;

        // 整体出成率 = 总产出 / 总投入 (scale 4 HALF_UP); 单位不可比或总投入 ≤ 0 → null
        BigDecimal overallYieldRate = null;
        if (totalFirstInput != null && convertedLastOutput != null
                && totalFirstInput.signum() > 0) {
            overallYieldRate = convertedLastOutput.divide(totalFirstInput, 4, RoundingMode.HALF_UP);
        }

        // 成本 null-safe 累加 (全 null → null, 绝不默认 0)
        BigDecimal totalLaborCost = sumNullSafe(batchYields, BatchYieldDTO::getTotalLaborCost);
        BigDecimal totalMaterialCost = sumNullSafe(batchYields, BatchYieldDTO::getTotalMaterialCost);
        BigDecimal totalCost = nullSafeAdd(totalLaborCost, totalMaterialCost);

        return OrderYieldSummaryDTO.builder()
                .orderId(orderId)
                .batches(batchYields)
                .totalFirstInput(totalFirstInput)
                .totalLastOutput(totalLastOutput)
                .convertedLastOutput(convertedLastOutput)
                .yieldConversionStatus(everyBatchConverted ? "COMPLETE" : "UNAVAILABLE")
                .overallYieldRate(overallYieldRate)
                .firstInputUnit(firstInputUnit)
                .lastOutputUnit(lastOutputUnit)
                .totalLaborCost(totalLaborCost)
                .totalMaterialCost(totalMaterialCost)
                .totalCost(totalCost)
                .batchCount(batchYields.size())
                .build();
    }

    /** 单元 F: 诚实空态 (无计划/批次) — 空 batches + batchCount 0 + 全 null 聚合。 */
    private OrderYieldSummaryDTO emptyOrderSummary(String orderId) {
        return OrderYieldSummaryDTO.builder()
                .orderId(orderId)
                .batches(new ArrayList<>())
                .batchCount(0)
                .build();
    }

    /**
     * 单元 F: 取所有批次某单位字段的共同值 — 全部非空且相等 → 该单位; 否则 null (不可比, 不混算)。
     * 任一为 null 或存在不同单位 → null。
     */
    private String commonUnit(List<BatchYieldDTO> batches,
                              java.util.function.Function<BatchYieldDTO, String> unitGetter) {
        String common = null;
        for (BatchYieldDTO b : batches) {
            String u = unitGetter.apply(b);
            if (u == null) return null;          // 缺单位 → 不可比
            if (common == null) {
                common = u;
            } else if (!common.equals(u)) {
                return null;                     // 单位不一致 → 不可比
            }
        }
        return common;
    }

    /** 单元 F: Σ 字段, 把 null 视为 0 (调用方已确认单位可比, totalInput/Output 必有值)。 */
    private BigDecimal sumNonNull(List<BatchYieldDTO> batches,
                                  java.util.function.Function<BatchYieldDTO, BigDecimal> getter) {
        BigDecimal sum = BigDecimal.ZERO;
        for (BatchYieldDTO b : batches) {
            sum = sum.add(nz(getter.apply(b)));
        }
        return sum;
    }

    /** 单元 F: 成本 null-safe Σ — 全 null → null; 任一非 null → 该项视 0 求和 (绝不默认 0)。 */
    private BigDecimal sumNullSafe(List<BatchYieldDTO> batches,
                                   java.util.function.Function<BatchYieldDTO, BigDecimal> getter) {
        BigDecimal sum = null;
        for (BatchYieldDTO b : batches) {
            BigDecimal v = getter.apply(b);
            if (v != null) {
                sum = (sum == null ? BigDecimal.ZERO : sum).add(v);
            }
        }
        return sum;
    }

    @Override
    @Transactional(readOnly = true)
    public List<WipRowDTO> listWip(String factoryId, Long batchId) {
        List<WipRowDTO> rows = new ArrayList<>(listWipRows(factoryId, batchId));
        rows.addAll(secondarySourceRow(factoryId, batchId));
        return rows;
    }

    private List<WipRowDTO> secondarySourceRow(String factoryId, Long batchId) {
        if (secondaryPlanFeedService == null) {
            return List.of();
        }
        return secondaryPlanFeedService.forBatch(factoryId, batchId)
                .map(source -> List.of(WipRowDTO.builder()
                        .intermediateBatchNo(source.batchNo())
                        .productTypeId(source.productTypeId())
                        .availableQuantity(secondaryPlanFeedService.remainingForPlan(factoryId, source))
                        .unit(source.unit())
                        .status(SemiFinishedInventory.Status.AVAILABLE)
                        .build()))
                .orElse(List.of());
    }

    private List<WipRowDTO> listWipRows(String factoryId, Long batchId) {
        if (batchId == null) {
            return new ArrayList<>();
        }
        List<SemiFinishedInventory> wips =
                wipRepo.findByFactoryIdAndBatchIdAndDeletedAtIsNull(factoryId, batchId);
        if (wips.isEmpty()) {
            return new ArrayList<>();  // 诚实空态 (前端显空态 / 隐藏 WIP 区)
        }
        // 批量 join task→work_process→processName 回填 (避免 N+1; 查不到留 null, 前端 fallback)
        Set<Long> taskIds = wips.stream()
                .map(SemiFinishedInventory::getSourceWorkProcessTaskId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, String> processNameByTask = new HashMap<>();
        if (!taskIds.isEmpty()) {
            Map<Long, String> taskToProcessId = taskRepo.findByFactoryIdAndIdIn(factoryId, taskIds).stream()
                    .filter(t -> t.getWorkProcessId() != null)
                    .collect(Collectors.toMap(WorkProcessTask::getId, WorkProcessTask::getWorkProcessId, (a, b) -> a));
            Map<String, String> processIdToName = processRepo.findAllById(new HashSet<>(taskToProcessId.values())).stream()
                    .collect(Collectors.toMap(WorkProcess::getId, WorkProcess::getProcessName, (a, b) -> a));
            taskToProcessId.forEach((tid, pid) -> {
                String name = processIdToName.get(pid);
                if (name != null) processNameByTask.put(tid, name);
            });
        }
        // 双出成率: 从 BatchYieldDTO steps 按 workProcessTaskId 匹配 stepYieldRate / cumulativeYieldRate。
        // getYield 已含 standardGramsPerUnit 折算 + calculateBatchYield 二次 pass 填 cumulativeYieldRate。
        // 查不到 step → null (诚实, 不臆造)。失败不影响 WIP 列表主功能。
        Map<Long, StepYieldDTO> stepByTaskId = new HashMap<>();
        try {
            BatchYieldDTO batchYieldForRates = getYield(factoryId, batchId);
            if (batchYieldForRates != null && batchYieldForRates.getSteps() != null) {
                for (StepYieldDTO step : batchYieldForRates.getSteps()) {
                    if (step.getWorkProcessTaskId() != null) {
                        stepByTaskId.put(step.getWorkProcessTaskId(), step);
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("listWip: getYield failed for batchId={}, dual yield rates will be null: {}",
                    batchId, ex.getMessage());
        }

        return wips.stream()
                .sorted((a, b) -> {
                    int ao = a.getProcessOrder() == null ? Integer.MAX_VALUE : a.getProcessOrder();
                    int bo = b.getProcessOrder() == null ? Integer.MAX_VALUE : b.getProcessOrder();
                    return Integer.compare(ao, bo);
                })
                .map(w -> {
                    StepYieldDTO step = stepByTaskId.get(w.getSourceWorkProcessTaskId());
                    return WipRowDTO.builder()
                            .intermediateBatchNo(w.getIntermediateBatchNo())
                            .sourceWorkProcessTaskId(w.getSourceWorkProcessTaskId())
                            .processOrder(w.getProcessOrder())
                            .processName(processNameByTask.get(w.getSourceWorkProcessTaskId()))
                            .productTypeId(w.getProductTypeId())
                            .producedQuantity(w.getProducedQuantity())
                            .consumedQuantity(w.getConsumedQuantity())
                            .availableQuantity(w.getAvailableQuantity())
                            .unit(w.getUnit())
                            .status(w.getStatus())
                            .inspectionStatus(w.getInspectionStatus())
                            .inspectionPendingQuantity(w.pendingInspectionQuantity())
                            .stepYieldRate(step != null ? step.getYieldRate() : null)
                            .cumulativeYieldRate(step != null ? step.getCumulativeYieldRate() : null)
                            .build();
                })
                .collect(Collectors.toList());
    }

    /**
     * G8 Wave 3 (C): 填充进行中标注字段 (展示层防呆, 拍板 A 主算法 + C 标注)。
     *
     * <p><b>inProgress 判定</b> = 批次未完工 (status ≠ COMPLETED/CANCELLED) <b>或</b> 仍有在制 WIP 余额
     * (Σ AVAILABLE.availableQuantity &gt; 0)。完工 (COMPLETED) 且 WIP 全清零 → inProgress=false, 数字锁定。</p>
     *
     * <p><b>wipInProgressQuantity</b> = Σ 该批次所有 AVAILABLE WIP 行的 available_quantity
     * (尚未变成成品的中间品总量)。inProgress=false 时为 ZERO。</p>
     *
     * <p><b>cumulativeYieldRate 不变</b>: 始终是 A 完工口径 (calc 算的末道÷首道)。本方法只加展示标注,
     * 不改算法 (per 设计章一 ★推荐)。asOfYieldRate 当前与 A 口径同源, 仅语义标注。</p>
     */
    private void enrichInProgressAnnotation(String factoryId, Long batchId, BatchYieldDTO dto) {
        if (batchId == null) {
            return;  // 无批次上下文 (理论不达; 防御): 不标注
        }
        // 1) 该批次在制 WIP 总量 = Σ AVAILABLE.available_quantity (RETURNED/DEPLETED 不计)
        List<SemiFinishedInventory> wips =
                wipRepo.findByFactoryIdAndBatchIdAndDeletedAtIsNull(factoryId, batchId);
        BigDecimal wipPending = BigDecimal.ZERO;
        String wipUnit = null;
        for (SemiFinishedInventory w : wips) {
            if (!SemiFinishedInventory.Status.AVAILABLE.equals(w.getStatus())) continue;
            BigDecimal avail = nz(w.getAvailableQuantity());
            if (avail.compareTo(BigDecimal.ZERO) <= 0) continue;
            wipPending = wipPending.add(avail);
            if (wipUnit == null && w.getUnit() != null) wipUnit = w.getUnit();
        }
        boolean hasWipPending = wipPending.compareTo(BigDecimal.ZERO) > 0;

        // 2) 批次完工判定: COMPLETED/CANCELLED 视为已完工 (终态), 其余 (PLANNED/IN_PROGRESS/PAUSED) 视为进行中
        ProductionBatch pb = productionBatchRepository.findByIdAndFactoryId(batchId, factoryId).orElse(null);
        boolean batchFinished = pb != null
                && (pb.getStatus() == ProductionBatchStatus.COMPLETED
                    || pb.getStatus() == ProductionBatchStatus.CANCELLED);

        // 进行中 = 批次未完工 OR 仍有在制 WIP 余额
        boolean inProgress = !batchFinished || hasWipPending;

        dto.setInProgress(inProgress);
        dto.setWipInProgressQuantity(inProgress ? wipPending : BigDecimal.ZERO);
        dto.setWipInProgressUnit(hasWipPending ? wipUnit : null);
        // asOfYieldRate: 进行中参考数, 当前与 A 口径同源 (末道总产出/首道总投入)
        dto.setAsOfYieldRate(dto.getCumulativeYieldRate());
    }

    /**
     * Clerk process-sheet rows are the source of truth for mixed-SKU / mixed-step entry.
     * A finished batch may only have a sparse final ProductionReport, so the summary API
     * must fill units and cumulative yield from the saved sheet rows for the same plan/SKU.
     */
    private boolean enrichFromProcessSheetRows(String factoryId, Long batchId, BatchYieldDTO dto) {
        if (batchId == null || dto == null) {
            return false;
        }
        ProductionBatch batch = productionBatchRepository.findByIdAndFactoryId(batchId, factoryId).orElse(null);
        if (batch == null || batch.getProductionPlanId() == null || batch.getProductTypeId() == null) {
            return false;
        }
        List<ProcessSheetRow> rows = processSheetRowRepository
                .findByFactoryIdAndPlanId(factoryId, batch.getProductionPlanId());
        if (rows == null || rows.isEmpty()) {
            return false;
        }

        List<SheetYieldRow> allSheetRows = rows.stream()
                .map(row -> toSheetYieldRow(row, batch))
                .filter(Objects::nonNull)
                .sorted((a, b) -> {
                    int orderCompare = Integer.compare(orderOrMax(a.processOrder()), orderOrMax(b.processOrder()));
                    if (orderCompare != 0) return orderCompare;
                    return Long.compare(idOrMax(a.rowId()), idOrMax(b.rowId()));
                })
                .toList();
        SheetYieldRow exactTarget = allSheetRows.stream()
                .filter(row -> Objects.equals(row.batchId(), batchId))
                .findFirst()
                .orElse(null);
        List<SheetYieldRow> sheetRows = exactTarget == null
                ? allSheetRows.stream()
                        .filter(row -> Objects.equals(row.productTypeId(), batch.getProductTypeId()))
                        .toList()
                : collectLineageRows(allSheetRows, exactTarget);
        if (sheetRows.isEmpty()) {
            return false;
        }

        SheetYieldRow first = sheetRows.stream()
                .filter(row -> positive(row.inputQuantity()))
                .findFirst()
                .orElse(null);
        SheetYieldRow target = exactTarget != null ? exactTarget : sheetRows.get(sheetRows.size() - 1);

        dto.setBatchId(batch.getId());
        dto.setBatchNumber(batch.getBatchNumber());
        if (first != null) {
            dto.setFirstStepInput(first.inputQuantity());
            dto.setFirstStepInputUnit(first.inputUnit());
        }
        dto.setLastStepOutput(target.outputQuantity());
        dto.setLastStepOutputUnit(target.outputUnit());
        // The ordinary yield summary can fall back to planned batch quantity.
        // Only the exact batch row with explicit recorded output supplies analysis evidence.
        dto.setAnalysisMainWeight(exactTarget == null ? null : exactTarget.analysisMainWeight());

        Map<Integer, StepYieldDTO> reportStepsByOrder = dto.getSteps() == null ? Map.of()
                : dto.getSteps().stream()
                        .filter(step -> step.getProcessOrder() != null)
                        .collect(Collectors.toMap(StepYieldDTO::getProcessOrder, step -> step, (left, right) -> left));
        // dto.steps 来自目标批次(末道)自己的 YIELD 报工; Workflow 逐道录入时每道是**各自的批次**
        // (CLK-W-…), 它们的人工金额记在各自批次的 YIELD 报工上。只按目标批次合并 ⇒ 上游道 laborCost
        // 恒 null ⇒ 成本明细判 LABOR_COST_UNKNOWN, 多道工艺图 costComplete 永远 false
        // (F006【演示L1】计划 836010b8, 2026-10-24: 四道报工 labor_cost 104/273/78/208 都在, 前三道判未知)。
        Map<Long, List<ProductionReport>> upstreamReportsByBatch = new HashMap<>();
        dto.setSteps(sheetRows.stream()
                .map(row -> {
                    StepYieldDTO step = mergeStepAudit(
                            toStepYield(row), reportStepsByOrder.get(row.processOrder()));
                    if (step.getLaborCost() == null && row.batchId() != null
                            && !Objects.equals(row.batchId(), batchId)) {
                        step.setLaborCost(upstreamRowLaborCost(factoryId, row, upstreamReportsByBatch));
                    }
                    return step;
                })
                .toList());
        dto.setComplete(sheetRows.stream()
                .allMatch(row -> positive(row.inputQuantity()) && row.outputQuantity() != null));
        return true;
    }

    /**
     * 上游行自己批次上的 YIELD 报工人工合计。⛔ 一条都没有金额时返回 null(未知), 不兜 0 ——
     * 0 会被成本明细当成「已采集的零人工」。
     */
    private BigDecimal upstreamRowLaborCost(String factoryId, SheetYieldRow row,
                                            Map<Long, List<ProductionReport>> cache) {
        List<ProductionReport> reports = cache.computeIfAbsent(row.batchId(),
                id -> reportRepo.findYieldReportsByBatch(factoryId, id));
        if (reports == null) {
            return null;
        }
        BigDecimal total = null;
        for (ProductionReport report : reports) {
            if (report.getLaborCost() == null) continue;
            if (row.processOrder() != null && report.getProcessOrder() != null
                    && !row.processOrder().equals(report.getProcessOrder())) continue;
            total = total == null ? report.getLaborCost() : total.add(report.getLaborCost());
        }
        return total;
    }

    /**
     * Follow persisted upstream batch references backwards from the requested output batch.
     * This keeps shared upstream rows even when every step produces a different SKU, while
     * excluding sibling fan-out rows that do not contribute to this output.
     */
    private List<SheetYieldRow> collectLineageRows(List<SheetYieldRow> allRows, SheetYieldRow target) {
        Map<String, SheetYieldRow> byBatchNumber = allRows.stream()
                .filter(row -> row.batchNumber() != null && !row.batchNumber().isBlank())
                .collect(Collectors.toMap(SheetYieldRow::batchNumber, row -> row, (left, right) -> right));
        Set<Long> selectedRowIds = new HashSet<>();
        Deque<SheetYieldRow> pending = new ArrayDeque<>();
        pending.add(target);
        while (!pending.isEmpty()) {
            SheetYieldRow current = pending.removeFirst();
            if (current.rowId() != null && !selectedRowIds.add(current.rowId())) {
                continue;
            }
            for (String sourceBatchNumber : current.sourceBatchNumbers()) {
                SheetYieldRow upstream = byBatchNumber.get(sourceBatchNumber);
                if (upstream != null) {
                    pending.addLast(upstream);
                }
            }
        }
        return allRows.stream()
                .filter(row -> row.rowId() != null && selectedRowIds.contains(row.rowId()))
                .toList();
    }

    private SheetYieldRow toSheetYieldRow(ProcessSheetRow row, ProductionBatch targetBatch) {
        ProcessSheetRowRequest req = deserializeProcessSheetPayload(row.getRowPayload());
        if (req == null) {
            return null;
        }
        boolean isTargetBatch = Objects.equals(row.getBatchId(), targetBatch.getId());
        BigDecimal output = firstPositiveOrNull(req.getOutputQuantity(),
                isTargetBatch ? targetBatch.getActualQuantity() : null,
                isTargetBatch ? targetBatch.getQuantity() : null);
        String inputUnit = firstNonBlank(req.getInputUnit(), req.getUnit());
        String outputUnit = firstNonBlank(req.getOutputUnit(), req.getUnit(),
                isTargetBatch ? targetBatch.getUnit() : null);
        List<ProcessSheetRowRequest.UpstreamRef> upstreamRefs = new ArrayList<>();
        if (req.getUpstreamSources() != null) {
            upstreamRefs.addAll(req.getUpstreamSources());
        }
        // Fan-out creates one synthesized output row per target SKU and preserves the shared
        // input lineage in inputLineageUpstreamSources instead of upstreamSources.
        if (req.getInputLineageUpstreamSources() != null) {
            upstreamRefs.addAll(req.getInputLineageUpstreamSources());
        }
        List<String> sourceBatchNumbers = upstreamRefs.stream()
                .filter(Objects::nonNull)
                .map(ProcessSheetRowRequest.UpstreamRef::getSourceBatchNumber)
                .filter(value -> value != null && !value.isBlank())
                .distinct()
                .toList();
        return new SheetYieldRow(
                row.getId(),
                row.getBatchId(),
                row.getBatchNumber(),
                req.getProductTypeId(),
                req.getProcessOrder(),
                req.getProcessName(),
                req.getInputQuantity(),
                output,
                Weight.measured(req.getOutputQuantity(), firstNonBlank(req.getOutputUnit(), req.getUnit()),
                        MISSING_MAIN_WEIGHT),
                inputUnit,
                outputUnit,
                sourceBatchNumbers,
                convertByproducts(req.getByproducts()),
                req.getSampleRetainQuantity(),
                req.getPackagingDetail(),
                toProcessSheetLaborSegmentMaps(req.getLaborSegments()),
                processSheetLaborMinutes(req.getLaborSegments()),
                processSheetWorkerCount(req.getLaborSegments()));
    }

    private ProcessSheetRowRequest deserializeProcessSheetPayload(String json) {
        if (json == null) {
            return null;
        }
        try {
            return objectMapper.readValue(json, ProcessSheetRowRequest.class);
        } catch (JsonProcessingException e) {
            log.warn("process sheet row payload deserialize failed while enriching yield summary: {}", e.getMessage());
            return null;
        }
    }

    private StepYieldDTO toStepYield(SheetYieldRow row) {
        return StepYieldDTO.builder()
                .processOrder(row.processOrder())
                .processName(row.processName())
                .totalInput(row.inputQuantity())
                .totalOutput(row.outputQuantity())
                .inputUnit(row.inputUnit())
                .outputUnit(row.outputUnit())
                .yieldRate(null)
                .unitComparable(false)
                .cumulativeYieldRate(null)
                .byproducts(row.byproducts())
                .sampleRetainQuantity(row.sampleRetainQuantity())
                .packagingDetail(row.packagingDetail())
                .laborSegments(row.laborSegments())
                .totalWorkMinutes(row.totalWorkMinutes())
                .totalWorkers(row.totalWorkers())
                .build();
    }

    private StepYieldDTO mergeStepAudit(StepYieldDTO quantityStep, StepYieldDTO reportStep) {
        if (reportStep == null) return quantityStep;
        quantityStep.setWorkProcessTaskId(reportStep.getWorkProcessTaskId());
        if (quantityStep.getProcessName() == null) quantityStep.setProcessName(reportStep.getProcessName());
        if (reportStep.getTotalWorkMinutes() != null) {
            quantityStep.setTotalWorkMinutes(reportStep.getTotalWorkMinutes());
        }
        if (reportStep.getTotalWorkers() != null) {
            quantityStep.setTotalWorkers(reportStep.getTotalWorkers());
        }
        if (reportStep.getLaborCost() != null) {
            quantityStep.setLaborCost(reportStep.getLaborCost());
        }
        if (reportStep.getMaterialCost() != null) {
            quantityStep.setMaterialCost(reportStep.getMaterialCost());
        }
        if (reportStep.getStepCost() != null) {
            quantityStep.setStepCost(reportStep.getStepCost());
        }
        quantityStep.setPhotos(reportStep.getPhotos());
        if (reportStep.getLaborSegments() != null) {
            quantityStep.setLaborSegments(reportStep.getLaborSegments());
        }
        quantityStep.setInputPhotos(reportStep.getInputPhotos());
        quantityStep.setOutputPhotos(reportStep.getOutputPhotos());
        quantityStep.setInputPhotoAnnotations(reportStep.getInputPhotoAnnotations());
        quantityStep.setOutputPhotoAnnotations(reportStep.getOutputPhotoAnnotations());
        quantityStep.setCostCategory(reportStep.getCostCategory());
        if (quantityStep.getPackagingDetail() == null) {
            quantityStep.setPackagingDetail(reportStep.getPackagingDetail());
        }
        quantityStep.setAuxPotNo(reportStep.getAuxPotNo());
        quantityStep.setAuxPotTotalCost(reportStep.getAuxPotTotalCost());
        quantityStep.setAuxAllocMethod(reportStep.getAuxAllocMethod());
        quantityStep.setPhase(reportStep.getPhase());
        return quantityStep;
    }

    /** Process-sheet labor uses workerCount; cost audit consumes the persisted headcount shape. */
    private List<Map<String, Object>> toProcessSheetLaborSegmentMaps(
            List<com.cretas.aims.dto.processentry.LaborSegment> segments) {
        if (segments == null || segments.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> mappedSegments = segments.stream().filter(Objects::nonNull).map(segment -> {
            Map<String, Object> mapped = new LinkedHashMap<>();
            mapped.put("startTime", segment.getStartTime());
            mapped.put("endTime", segment.getEndTime());
            mapped.put("headcount", segment.getWorkerCount());
            return mapped;
        }).collect(Collectors.toList());
        return mappedSegments.isEmpty() ? null : mappedSegments;
    }

    /** Null means no verifiable duration was persisted; a valid zero-length segment remains zero. */
    private Integer processSheetLaborMinutes(
            List<com.cretas.aims.dto.processentry.LaborSegment> segments) {
        if (segments == null || segments.isEmpty()) {
            return null;
        }
        int total = 0;
        boolean anyValid = false;
        for (com.cretas.aims.dto.processentry.LaborSegment segment : segments) {
            if (segment == null) {
                continue;
            }
            Integer minutes = processSheetSegmentMinutes(segment);
            if (minutes != null) {
                total += minutes;
                anyValid = true;
            }
        }
        return anyValid ? total : null;
    }

    /** Null means worker count was not supplied; explicit zero remains zero. */
    private Integer processSheetWorkerCount(
            List<com.cretas.aims.dto.processentry.LaborSegment> segments) {
        if (segments == null || segments.isEmpty()) {
            return null;
        }
        Integer maxWorkers = null;
        for (com.cretas.aims.dto.processentry.LaborSegment segment : segments) {
            if (segment != null && segment.getWorkerCount() != null) {
                maxWorkers = maxWorkers == null
                        ? segment.getWorkerCount()
                        : Math.max(maxWorkers, segment.getWorkerCount());
            }
        }
        return maxWorkers;
    }

    private static Integer processSheetSegmentMinutes(
            com.cretas.aims.dto.processentry.LaborSegment segment) {
        LocalTime start = parseHHmm(segment.getStartTime());
        LocalTime end = parseHHmm(segment.getEndTime());
        if (start == null || end == null) {
            return null;
        }
        int startMinutes = start.getHour() * 60 + start.getMinute();
        int endMinutes = end.getHour() * 60 + end.getMinute();
        int duration = endMinutes - startMinutes;
        return duration < 0 ? duration + 1440 : duration;
    }

    private List<Map<String, Object>> convertByproducts(
            List<com.cretas.aims.dto.processentry.ProcessChainEntryRequest.Byproduct> byproducts) {
        if (byproducts == null || byproducts.isEmpty()) {
            return null;
        }
        return byproducts.stream()
                .map(item -> objectMapper.convertValue(item, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {}))
                .toList();
    }

    private YieldUnitConversion resolvePinnedUnitConversion(String factoryId, ProductionBatch batch) {
        if (batch == null || batch.getProductionPlanId() == null) {
            return null;
        }
        ProductionPlan plan = productionPlanRepository
                .findByIdAndFactoryId(batch.getProductionPlanId(), factoryId)
                .orElse(null);
        if (plan == null) {
            return null;
        }
        return new YieldUnitConversion(plan.getPlannedUnit(), plan.getPlannedNetWeightGrams(),
                plan.getId(), plan.getSelectedWorkflowId(), plan.getSelectedWorkflowVersion());
    }

    /** Recalculate every rate using only the production plan's historical unit authority. */
    private void applyPinnedUnitConversion(BatchYieldDTO dto, YieldUnitConversion conversion) {
        if (dto == null) return;
        dto.setPinnedOutputUnit(conversion == null ? null : conversion.countUnit());
        dto.setPinnedNetWeightGrams(conversion == null ? null : conversion.gramsPerUnit());
        List<StepYieldDTO> steps = dto.getSteps() == null ? List.of() : dto.getSteps();
        BigDecimal firstInput = dto.getFirstStepInput();
        String firstUnit = dto.getFirstStepInputUnit();
        for (StepYieldDTO step : steps) {
            BigDecimal convertedStepOutput = convertQuantity(
                    step.getTotalOutput(), step.getOutputUnit(), step.getInputUnit(), conversion);
            boolean comparable = positive(step.getTotalInput()) && convertedStepOutput != null;
            step.setUnitComparable(comparable);
            step.setYieldRate(comparable
                    ? convertedStepOutput.divide(step.getTotalInput(), 4, RoundingMode.HALF_UP)
                    : null);
            BigDecimal convertedCumulativeOutput = convertQuantity(
                    step.getTotalOutput(), step.getOutputUnit(), firstUnit, conversion);
            step.setCumulativeYieldRate(positive(firstInput) && convertedCumulativeOutput != null
                    ? convertedCumulativeOutput.divide(firstInput, 4, RoundingMode.HALF_UP)
                    : null);
        }
        BigDecimal convertedLast = convertQuantity(dto.getLastStepOutput(), dto.getLastStepOutputUnit(),
                firstUnit, conversion);
        dto.setLastStepOutputInFirstUnit(convertedLast);
        dto.setCumulativeYieldRate(positive(firstInput) && convertedLast != null
                ? convertedLast.divide(firstInput, 4, RoundingMode.HALF_UP)
                : null);

        String from = normalizeUnit(dto.getLastStepOutputUnit());
        String to = normalizeUnit(firstUnit);
        if (convertedLast == null) {
            dto.setYieldConversionStatus("MISSING_PINNED_CONVERSION");
            dto.setYieldConversionBasis(null);
        } else if (Objects.equals(from, to)) {
            dto.setYieldConversionStatus("DIRECT");
            dto.setYieldConversionBasis(dto.getLastStepOutput() + " " + dto.getLastStepOutputUnit());
        } else {
            dto.setYieldConversionStatus("CONVERTED_WITH_PLAN_PIN");
            dto.setYieldConversionBasis(dto.getLastStepOutput() + " " + dto.getLastStepOutputUnit()
                    + " x " + conversion.gramsPerUnit() + " g/" + conversion.countUnit()
                    + " = " + convertedLast.stripTrailingZeros().toPlainString() + " " + firstUnit);
        }
    }

    private BigDecimal convertQuantity(BigDecimal quantity, String fromUnit, String toUnit,
                                       YieldUnitConversion conversion) {
        if (quantity == null) return null;
        String from = normalizeUnit(fromUnit);
        String to = normalizeUnit(toUnit);
        if (from == null || to == null) return null;
        if (from.equals(to)) return quantity;
        BigDecimal kilograms = toKilograms(quantity, from, conversion);
        if (kilograms == null) return null;
        if ("kg".equals(to)) return kilograms;
        if ("g".equals(to)) return kilograms.multiply(BigDecimal.valueOf(1000));
        if (conversion == null || conversion.gramsPerUnit() == null
                || conversion.gramsPerUnit().signum() <= 0
                || !to.equals(normalizeUnit(conversion.countUnit()))) {
            return null;
        }
        return kilograms.multiply(BigDecimal.valueOf(1000))
                .divide(conversion.gramsPerUnit(), 4, RoundingMode.HALF_UP);
    }

    private BigDecimal toKilograms(BigDecimal quantity, String unit, YieldUnitConversion conversion) {
        if ("kg".equals(unit)) return quantity;
        if ("g".equals(unit)) return quantity.divide(BigDecimal.valueOf(1000), 4, RoundingMode.HALF_UP);
        if (conversion == null || conversion.gramsPerUnit() == null
                || conversion.gramsPerUnit().signum() <= 0
                || !unit.equals(normalizeUnit(conversion.countUnit()))) {
            return null;
        }
        return quantity.multiply(conversion.gramsPerUnit())
                .divide(BigDecimal.valueOf(1000), 4, RoundingMode.HALF_UP);
    }

    /**
     * 出成率换算的单位归一 —— 走权威表的<b>跨语言</b>归一, 不再自己维护一张 5 组的私有表。
     *
     * <p>原表只认 kg/g/盒/箱/片, 于是「袋」与「bag」被判成两种单位 → {@code convertQuantity}
     * 返回 null → 累计出成率算不出, 前端显示<b>「跨单位不可比, 需配产品标准克重」</b> ——
     * 而这两个本就是同一个单位, 用户照着去配标准克重也修不好, 提示反而把人引去做无用功。</p>
     *
     * <p>用 {@code crossLanguageCode} 而非 {@code canonicalCodeOrRaw}: 后者会把 只/个/件
     * 并成 pcs, 违反 #1976「一只 ≠ 一件」。</p>
     */
    private static String normalizeUnit(String unit) {
        if (unit == null || unit.isBlank()) return null;
        return com.cretas.aims.service.unit.impl.UnitContractServiceImpl.crossLanguageCode(unit);
    }

    private record YieldUnitConversion(String countUnit, BigDecimal gramsPerUnit,
                                       String planId, Long workflowId, Integer workflowVersion) {
    }

    private BigDecimal firstPositiveOrNull(BigDecimal... values) {
        for (BigDecimal value : values) {
            if (positive(value)) {
                return value;
            }
        }
        return null;
    }

    private boolean positive(BigDecimal value) {
        return value != null && value.compareTo(BigDecimal.ZERO) > 0;
    }

    private int orderOrMax(Integer value) {
        return value == null ? Integer.MAX_VALUE : value;
    }

    private long idOrMax(Long value) {
        return value == null ? Long.MAX_VALUE : value;
    }

    private String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private record SheetYieldRow(
            Long rowId,
            Long batchId,
            String batchNumber,
            String productTypeId,
            Integer processOrder,
            String processName,
            BigDecimal inputQuantity,
            BigDecimal outputQuantity,
            Weight analysisMainWeight,
            String inputUnit,
            String outputUnit,
            List<String> sourceBatchNumbers,
            List<Map<String, Object>> byproducts,
            Integer sampleRetainQuantity,
            List<Map<String, Object>> packagingDetail,
            List<Map<String, Object>> laborSegments,
            Integer totalWorkMinutes,
            Integer totalWorkers) {
    }

    /** audit YIELD-4: 批量查 task→work_process→processName 回填 steps (避免 N+1). 查不到留 null, 前端 fallback. */
    private void enrichProcessNames(String factoryId, Long batchId, BatchYieldDTO dto) {
        if (dto.getSteps() == null || dto.getSteps().isEmpty()) {
            return;
        }
        // 1) 操作员报工 (有 taskId): taskId → WorkProcessTask → WorkProcess.processName
        Set<Long> taskIds = dto.getSteps().stream()
                .map(StepYieldDTO::getWorkProcessTaskId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (!taskIds.isEmpty()) {
            Map<Long, String> taskToProcessId = taskRepo.findByFactoryIdAndIdIn(factoryId, taskIds).stream()
                    .filter(t -> t.getWorkProcessId() != null)
                    .collect(Collectors.toMap(WorkProcessTask::getId, WorkProcessTask::getWorkProcessId, (a, b) -> a));
            Set<String> processIds = new HashSet<>(taskToProcessId.values());
            Map<String, String> processIdToName = processRepo.findAllById(processIds).stream()
                    .collect(Collectors.toMap(WorkProcess::getId, WorkProcess::getProcessName, (a, b) -> a));
            for (StepYieldDTO step : dto.getSteps()) {
                String pid = taskToProcessId.get(step.getWorkProcessTaskId());
                if (pid != null) {
                    step.setProcessName(processIdToName.get(pid));
                }
            }
        }
        // 2) Workflow 文员逐道录入 (step taskId=null): 最终生产批次仍持有生成的任务，
        //    优先按 processOrder → WorkProcessTask → WorkProcess 回填名称。
        boolean anyMissing = dto.getSteps().stream().anyMatch(s -> s.getProcessName() == null);
        if (anyMissing && batchId != null) {
            List<WorkProcessTask> batchTasks = taskRepo
                    .findByFactoryIdAndProductionBatchIdOrderByProcessOrderAsc(factoryId, batchId);
            Set<String> workflowProcessIds = batchTasks.stream()
                    .map(WorkProcessTask::getWorkProcessId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());
            Map<String, String> workflowProcessNames = processRepo.findAllById(workflowProcessIds).stream()
                    .collect(Collectors.toMap(WorkProcess::getId, WorkProcess::getProcessName, (a, b) -> a));
            Map<Integer, String> workflowOrderToName = new HashMap<>();
            for (WorkProcessTask task : batchTasks) {
                String name = workflowProcessNames.get(task.getWorkProcessId());
                if (task.getProcessOrder() != null && name != null) {
                    workflowOrderToName.putIfAbsent(task.getProcessOrder(), name);
                }
            }
            for (StepYieldDTO step : dto.getSteps()) {
                if (step.getProcessName() == null && step.getProcessOrder() != null) {
                    step.setProcessName(workflowOrderToName.get(step.getProcessOrder()));
                }
            }
        }

        // 3) Legacy 文员逐道录入: ProductWorkProcess processOrder → processName。
        //    Workflow-only 产品没有该模板，因此这里只作为回退。
        anyMissing = dto.getSteps().stream().anyMatch(s -> s.getProcessName() == null);
        if (anyMissing && batchId != null) {
            productionBatchRepository.findByIdAndFactoryId(batchId, factoryId).ifPresent(pb -> {
                List<com.cretas.aims.entity.ProductWorkProcess> pwps = productWorkProcessRepository
                        .findByFactoryIdAndProductTypeIdOrderByProcessOrderAsc(factoryId, pb.getProductTypeId());
                // ProductWorkProcess 无 processName, 经 workProcessId join WorkProcess.processName (同 task 路径)
                Set<String> wpIds = pwps.stream()
                        .map(com.cretas.aims.entity.ProductWorkProcess::getWorkProcessId)
                        .filter(Objects::nonNull).collect(Collectors.toSet());
                Map<String, String> wpName = processRepo.findAllById(wpIds).stream()
                        .collect(Collectors.toMap(WorkProcess::getId, WorkProcess::getProcessName, (a, b) -> a));
                Map<Integer, String> orderToName = new HashMap<>();
                for (com.cretas.aims.entity.ProductWorkProcess p : pwps) {
                    if (p.getProcessOrder() != null && p.getWorkProcessId() != null) {
                        String name = wpName.get(p.getWorkProcessId());
                        if (name != null) orderToName.putIfAbsent(p.getProcessOrder(), name);
                    }
                }
                for (StepYieldDTO step : dto.getSteps()) {
                    if (step.getProcessName() == null && step.getProcessOrder() != null) {
                        step.setProcessName(orderToName.get(step.getProcessOrder()));
                    }
                }
            });
        }
    }

    /** 一笔报工的产出构成: 良品、不良 (同产出单位)、每一行副产品 (各自单位)。 */
    private static List<com.cretas.aims.service.yield.WeighingEntryRules.Qty> producedQuantities(
            BigDecimal output, String outputUnit, BigDecimal defect, List<Map<String, Object>> byproducts) {
        List<com.cretas.aims.service.yield.WeighingEntryRules.Qty> out = new ArrayList<>();
        out.add(new com.cretas.aims.service.yield.WeighingEntryRules.Qty(output, outputUnit));
        out.add(new com.cretas.aims.service.yield.WeighingEntryRules.Qty(defect, outputUnit));
        if (byproducts != null) {
            for (Map<String, Object> b : byproducts) {
                if (b == null || b.get("quantity") == null) continue;
                Object u = b.get("unit");
                out.add(new com.cretas.aims.service.yield.WeighingEntryRules.Qty(
                        new BigDecimal(b.get("quantity").toString()), u == null ? null : u.toString()));
            }
        }
        return out;
    }

    /** 副产品行带 productTypeId 时必须是本厂启用中的产品 (限产品目录)。 */
    private void assertByproductsInCatalog(String factoryId, List<YieldReportRequest.Byproduct> byproducts) {
        if (byproducts == null || byproducts.isEmpty()) return;
        java.util.Set<String> ids = new java.util.LinkedHashSet<>();
        for (YieldReportRequest.Byproduct b : byproducts) {
            if (b != null && b.getProductTypeId() != null && !b.getProductTypeId().isBlank()) {
                ids.add(b.getProductTypeId().trim());
            }
        }
        if (ids.isEmpty()) return;
        Map<String, com.cretas.aims.entity.ProductType> found = new HashMap<>();
        for (com.cretas.aims.entity.ProductType pt : productTypeRepository.findByFactoryIdAndIdIn(factoryId, ids)) {
            found.put(pt.getId(), pt);
        }
        for (String id : ids) {
            com.cretas.aims.entity.ProductType pt = found.get(id);
            if (pt == null || Boolean.FALSE.equals(pt.getIsActive())) {
                throw new BusinessException(400, "副产品不在产品目录里: " + id)
                        .withCode("BYPRODUCT_NOT_IN_CATALOG")
                        .withHint("副产品只能从本厂启用中的产品目录里选；目录里没有请先到产品管理新增")
                        .withHintTarget("byproducts");
            }
        }
    }

    /**
     * M2 SP9: 聚合该批次全部 YIELD 报工的人工成本, 回写到 ProductionBatch.laborCost。
     *
     * <p>语义: laborCost = Σ production_reports.labor_cost (reportType=YIELD, 未删除)。
     * 诚实 null 传播: 若所有报工的 laborCost 均为 null (standard_hourly_rate 未配) → 批次 laborCost 保持 null;
     * 若至少一笔有值 → 累加 (null 视 0 贡献, 最终 > 0 则写回)。
     * fail-soft: 任何异常仅记 WARN, 不阻塞调用方事务。</p>
     *
     * <p><b>per-batch 隔离保证 (2026-07-02 follow-up C 调查结论)</b>:
     * 聚合源 {@code findYieldReportsByBatch(factoryId, batchId)} 硬性按 batchId 作用域
     * (JPQL {@code WHERE factoryId AND batchId AND reportType='YIELD' AND deletedAt IS NULL}),
     * 且此处是 {@code setLaborCost(重算 Σ)} <b>覆盖</b>而非累加 —— 即使多线程并发对同产品/同日的
     * <b>不同批次</b>并发报工, 各批各算, <b>不存在跨批人工串账的 scoping bug</b>
     * (回归护栏见 {@code YieldLaborBatchScopeTest} + {@code ProductionReportRepositoryBatchScopeTest})。
     * 曾观察到并发下某瞬显示异常人工值、隔离重试自愈 —— 属并发写入过程中的<b>瞬时读</b>
     * (mid-write read), 权威 batch-scoped 重算给出正确值, 非作用域错误。
     * 若未来要根除瞬时读窗口, 可考虑对 rollup 的 read-modify-write 加悲观锁 / {@code @Version}
     * 乐观锁, 但那是<b>独立决定</b>: 当前 set-覆盖语义下并发重算的<b>最终值仍正确</b>, 无需为此改动。</p>
     */
    private void rollupLaborCostToBatch(String factoryId, Long batchId) {
        try {
            List<ProductionReport> reports = reportRepo.findYieldReportsByBatch(factoryId, batchId);
            BigDecimal total = null;
            for (ProductionReport rpt : reports) {
                if (rpt.getLaborCost() != null) {
                    total = (total == null ? BigDecimal.ZERO : total).add(rpt.getLaborCost());
                }
            }
            if (total == null) {
                // 全部 null: 保持现有批次 laborCost 不动 (可能来自其他路径)
                return;
            }
            ProductionBatch pb = productionBatchRepository.findByIdAndFactoryId(batchId, factoryId).orElse(null);
            if (pb == null) return;
            pb.setLaborCost(total);
            pb.calculateMetrics(); // 重算 totalCost
            productionBatchRepository.save(pb);
            log.debug("[M2] batch={} laborCost rollup → {}", batchId, total);
        } catch (Exception e) {
            log.warn("[M2] 批次人工成本回写失败 (fail-soft): factoryId={} batchId={} err={}",
                    factoryId, batchId, e.getMessage());
        }
    }

    @Override
    @Transactional
    public Map<String, Object> settleDay(String factoryId, Long batchId, Long workerId, LocalDate date, boolean triggerComplete) {
        LocalDate d = date != null ? date : LocalDate.now();
        List<ProductionReport> unsettled = reportRepo.findUnsettledYieldReports(factoryId, batchId, d);
        for (ProductionReport r : unsettled) {
            r.setSettled(true);
            r.setSettledAt(LocalDateTime.now());
        }
        reportRepo.saveAll(unsettled);

        // M2 SP9: 结清时也同步回写批次人工成本聚合 (确保完工口径准确)
        rollupLaborCostToBatch(factoryId, batchId);

        Map<String, Object> out = new HashMap<>();
        out.put("settledCount", unsettled.size());
        BatchYieldDTO batchYield = getYield(factoryId, batchId);
        out.put("batchYield", batchYield);

        boolean completed = false;
        String completeError = null;
        if (triggerComplete && batchYield.getLastStepOutput() != null
                && batchYield.getLastStepOutput().compareTo(BigDecimal.ZERO) > 0) {
            BatchCloseReadiness readiness = batchCloseReadiness(factoryId, batchId, batchYield);
            if (!readiness.ready()) {
                completeError = readiness.message();
                out.put("incompleteTaskCount", readiness.incompleteTaskCount());
                out.put("incompleteTaskSummary", readiness.incompleteTaskSummary());
                log.warn("[完工入库] settle-day 触发完工跳过 (结清已成功不回滚): batch={} reason={}",
                        batchId, completeError);
                out.put("completed", false);
                out.put("completeError", completeError);
                return out;
            }
            // P1-1: 完工前预校验批次状态. completeProduction 仅允许 IN_PROGRESS/PAUSED, 否则抛 409
            // → 会污染本结清事务(settled 标记随回滚丢失). 先查状态, 仅可完工才调, 否则 completed=false
            // + completeError 透传前端(诚实提示"批次未开始生产"), 不抛异常.
            ProductionBatch pb = productionBatchRepository.findByIdAndFactoryId(batchId, factoryId).orElse(null);
            boolean canComplete = pb != null
                    && (pb.getStatus() == ProductionBatchStatus.IN_PROGRESS
                        || pb.getStatus() == ProductionBatchStatus.PAUSED);
            if (canComplete) {
                BigDecimal lastOutput = batchYield.getLastStepOutput();
                // P0-2: 成品按"末道产出单位"(份/盒) 入库, 份数原值入库 (订单达成率"份对份")
                String finishedUnit = batchYield.getLastStepOutputUnit();
                processingService.completeProduction(factoryId, String.valueOf(batchId),
                        lastOutput, lastOutput, BigDecimal.ZERO, finishedUnit);
                completed = true;
            } else {
                completeError = pb == null
                        ? "批次不存在"
                        : ("批次状态 " + pb.getStatus() + " 不允许完工 (需先开始生产)");
                log.warn("[完工入库] settle-day 触发完工跳过 (结清已成功不回滚): batch={} reason={}",
                        batchId, completeError);
            }
        }
        out.put("completed", completed);
        if (completeError != null) out.put("completeError", completeError);

        // D3 (Wave 3): 完工时若该批次仍有在制半成品结余 (WIP available > 0), 加诚实提示 (不阻塞完工)。
        // per 设计章三表 + fool-proof Rule 5: 提示退回总仓建调拨单, 给 next-action, 不 dead-end。
        if (completed) {
            addWipRemainingHint(factoryId, batchId, out);
        }
        return out;
    }

    /**
     * D3 (Wave 3): 完工后若批次仍有在制 WIP 结余 → 加 {@code wipRemainingHint} 诚实提示 (不阻塞完工)。
     *
     * <p>per 设计章三 + fool-proof Rule 5 (dead-end 改导航): 提示"结余 Xkg 半成品待退回总仓",
     * 让用户知道还有未消耗的中间品该处理 (退回总仓建调拨单)。仅提示, 不自动建单、不拦截完工。</p>
     *
     * <p>fail-soft: 查询/拼装失败不影响完工结果, 只记 WARN。</p>
     */
    private void addWipRemainingHint(String factoryId, Long batchId, Map<String, Object> out) {
        try {
            List<SemiFinishedInventory> remaining = wipRepo.findRemainingWip(factoryId, batchId);
            if (remaining == null || remaining.isEmpty()) return;
            BigDecimal total = BigDecimal.ZERO;
            String unit = null;
            for (SemiFinishedInventory w : remaining) {
                BigDecimal avail = nz(w.getAvailableQuantity());
                if (avail.compareTo(BigDecimal.ZERO) <= 0) continue;
                total = total.add(avail);
                if (unit == null && w.getUnit() != null) unit = w.getUnit();
            }
            if (total.compareTo(BigDecimal.ZERO) <= 0) return;
            String u = unit == null ? "" : unit;
            out.put("wipRemaining", total);
            out.put("wipRemainingUnit", unit);
            out.put("wipRemainingHint", String.format(
                    "结余 %s %s 半成品待退回总仓 (建调拨单退库), 完工不受影响",
                    total.stripTrailingZeros().toPlainString(), u));
        } catch (Exception e) {
            log.warn("[D3] 余料退回提示拼装失败 (fail-soft, 不影响完工): batch={}", batchId, e);
        }
    }
}

package com.cretas.aims.service.workprocess.impl;

import com.cretas.aims.dto.WorkProcessTaskDTO;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.WorkProcess;
import com.cretas.aims.entity.workprocess.WorkProcessTask;
import com.cretas.aims.entity.workprocess.WorkProcessTask.Status;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.ResourceNotFoundException;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.WorkProcessRepository;
import com.cretas.aims.repository.workprocess.WorkProcessTaskRepository;
import com.cretas.aims.service.workprocess.WorkProcessTaskService;
import com.cretas.aims.service.workflow.ProductProcessWorkflowRuntimeService;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import com.cretas.aims.util.WorkProcessTaskOverdue;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 工序任务 Service 实现 (Track D2 — M-WP-1/2).
 *
 * <p>状态机由 {@link #assertTransition(Status, Status)} 集中校验, 非法转换抛
 * BusinessException 携带 actionHint, 前端 Alert 提示。
 */
@Service
@RequiredArgsConstructor
public class WorkProcessTaskServiceImpl implements WorkProcessTaskService {

    private static final Logger log = LoggerFactory.getLogger(WorkProcessTaskServiceImpl.class);

    private final WorkProcessTaskRepository taskRepository;
    private final WorkProcessRepository workProcessRepository;
    private final UserRepository userRepository;
    private final ProductionBatchRepository productionBatchRepository;
    private final ProductTypeRepository productTypeRepository;
    private final ProductProcessWorkflowRuntimeService workflowRuntimeService;

    /**
     * Fable 审计修复 (2026-06-11 — 问题2): retry spawn 路径 (HTTP / AI) 需读计划的 skipProcessReporting,
     * 才能与计划模式一致地 spawn (两点 or 逐道)。field 注入 (required=false) 避免改动构造器与既有单测 @InjectMocks 装配;
     * 不注入 / 查不到计划 → 兜底 false (逐道, 安全默认)。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.ProductionPlanRepository productionPlanRepository;

    /**
     * 预期副产声明的唯一入口 (BOM 第四类优先, 工序上的历史自由文本声明回落)。
     *
     * <p>沿用上面那条同样的 field 注入 (required=false) 理由: 避免改动构造器打断既有单测装配 ——
     * 本仓 2026-07-31 刚因 {@code ProcessSheetController} 新增第三个构造参数, 两个既有测试仍按
     * 两参构造, testCompile 失败导致整个 java-build-test 挂掉、那条分支根本产不出 jar。</p>
     *
     * <p>不注入时回落 {@code definition.getExpectedByproducts()} = 本次改动前的行为。</p>
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.bom.ByproductDeclarationResolver byproductDeclarationResolver;

    /**
     * Legacy 工序的 outputUnit 仍来自已废弃的 WorkProcess 字段；用单位契约拦住历史脏值继续
     * 传播到报工和 WIP。required=false 保持既有手工构造测试兼容，非 Spring 路径只认内置单位。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private UnitContractService unitContractService;

    /**
     * 按工艺图解锁 (缺口 04)。开工前拦, 列表上标「能不能报」。
     * required=false 与上面几条同理 (不改构造器); Spring 里它是 @Component, 一定注得进来。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.workprocess.WorkflowStepUnlockGuard unlockGuard;

    /**
     * 工序多负责人表 (T121), 「本人可报」用 —— 与 RN 报工 {@code YieldReportServiceImpl} 读的是同一张表。
     * required=false 同上 (不改构造器); 没注入时只按任务负责人判, 只会更严。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.ProductWorkProcessAssigneeRepository pwpAssigneeRepository;

    /**
     * 工序首检闸 (V20261115_62)。工厂开关默认关: 关时只查一次开关就返回, 开工/完工与没有首检时一样。
     * required=false 同上 (不改构造器、不打断既有 @InjectMocks 单测); 没注入 = 不查首检。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.quality.firstarticle.FirstArticleGate firstArticleGate;

    // ==================== T142: batch assignedToName helper ====================

    /**
     * 批量加载 assignedTo user IDs → 姓名映射 (单次查询, 无 N+1).
     * 镜像 T135 ProductWorkProcessServiceImpl.listByProduct 中的 workerNameMap 模式。
     * fullName 优先, 无 fullName 时 fallback 到 username.
     */
    private Map<Long, String> loadAssigneeNames(List<WorkProcessTask> tasks) {
        Set<Long> ids = tasks.stream()
                .map(WorkProcessTask::getAssignedTo)
                .filter(id -> id != null)
                .collect(Collectors.toSet());
        if (ids.isEmpty()) return Map.of();
        return userRepository.findByIdIn(ids).stream()
                .collect(Collectors.toMap(
                        User::getId,
                        u -> u.getFullName() != null && !u.getFullName().isBlank()
                                ? u.getFullName() : u.getUsername()
                ));
    }

    // ==================== T157: batch batchNumber / productTypeName helpers ====================

    /**
     * 批量加载 productionBatchId → batchNumber 映射 (单次查询, 无 N+1).
     * 镜像 loadAssigneeNames 的 batch-resolve 模式。null/缺失批次不进 map → toDTO 取 null (禁假数据).
     */
    private Map<Long, String> loadBatchNumbers(List<WorkProcessTask> tasks) {
        Set<Long> ids = tasks.stream()
                .map(WorkProcessTask::getProductionBatchId)
                .filter(id -> id != null)
                .collect(Collectors.toSet());
        if (ids.isEmpty()) return Map.of();
        return productionBatchRepository.findByIdIn(ids).stream()
                .filter(b -> b.getBatchNumber() != null)
                .collect(Collectors.toMap(
                        com.cretas.aims.entity.ProductionBatch::getId,
                        com.cretas.aims.entity.ProductionBatch::getBatchNumber
                ));
    }

    /**
     * 批量加载 productTypeId → productTypeName 映射 (单次查询, 无 N+1).
     * null/缺失产品不进 map → toDTO 取 null (禁假数据).
     */
    private Map<String, String> loadProductTypeNames(List<WorkProcessTask> tasks) {
        Set<String> ids = tasks.stream()
                .map(WorkProcessTask::getProductTypeId)
                .filter(id -> id != null && !id.isBlank())
                .collect(Collectors.toSet());
        if (ids.isEmpty()) return Map.of();
        return productTypeRepository.findByIdIn(ids).stream()
                .filter(p -> p.getName() != null)
                .collect(Collectors.toMap(
                        com.cretas.aims.entity.ProductType::getId,
                        com.cretas.aims.entity.ProductType::getName
                ));
    }

    @Override
    @Transactional
    public List<WorkProcessTaskDTO> spawnTasks(
            String factoryId,
            Long productionBatchId,
            String productTypeId) {
        // 向后兼容: 旧 3-arg 入口委托新方法, skip=false (逐道). 现有 controller / Tool / 计划转批次
        // 调用方在未感知免工序报工时走原逐道路径, 行为完全不变。
        return spawnTasks(factoryId, productionBatchId, productTypeId, Boolean.FALSE, null, null);
    }

    @Override
    @Transactional
    public List<WorkProcessTaskDTO> spawnTasksForBatch(
            String factoryId,
            Long productionBatchId,
            String productTypeId) {
        // Fable 审计修复 (问题2): retry spawn 路径尊重计划模式。
        // 从批次解析其生产计划, 读 skipProcessReporting + 头尾责任人 (= assignedSupervisorId, 一人兼,
        // 与 createBatchFromPlan 主路径一致)。解析不到 → 兜底逐道 (false, 安全默认)。
        Boolean skip = Boolean.FALSE;
        Long responsibleId = null;
        try {
            if (productionBatchId != null && productionPlanRepository != null) {
                com.cretas.aims.entity.ProductionBatch batch =
                        productionBatchRepository.findById(productionBatchId).orElse(null);
                if (batch != null && batch.getProductionPlanId() != null
                        && !batch.getProductionPlanId().isBlank()) {
                    com.cretas.aims.entity.ProductionPlan plan =
                            productionPlanRepository.findById(batch.getProductionPlanId()).orElse(null);
                    if (plan != null) {
                        skip = Boolean.TRUE.equals(plan.getSkipProcessReporting());
                        responsibleId = plan.getAssignedSupervisorId();
                    }
                }
            }
        } catch (Exception e) {
            log.warn("retry spawn 解析计划模式失败, 兜底逐道 (false): batchId={}, err={}",
                    productionBatchId, e.getMessage());
            skip = Boolean.FALSE;
            responsibleId = null;
        }
        log.info("retry spawn (计划模式感知): batchId={}, productTypeId={}, skipProcessReporting={}",
                productionBatchId, productTypeId, skip);
        return spawnTasks(factoryId, productionBatchId, productTypeId, skip, responsibleId, responsibleId);
    }

    @Override
    @Transactional
    public List<WorkProcessTaskDTO> spawnTasks(
            String factoryId,
            Long productionBatchId,
            String productTypeId,
            Boolean skipProcessReporting,
            Long materialResponsibleId,
            Long outputResponsibleId) {

        if (productionBatchId == null) {
            throw new BusinessException(400, "productionBatchId 不能为空");
        }
        if (productTypeId == null || productTypeId.isBlank()) {
            throw new BusinessException(400, "productTypeId 不能为空")
                    .withHint("生产批次必须先绑定产品类型才能 spawn 工序任务");
        }

        // Serialize both task creation paths with settlement batch archival. The locked
        // read excludes a batch that was soft-deleted while this request was waiting.
        var batch = productionBatchRepository.findByIdAndFactoryIdForUpdate(productionBatchId, factoryId)
                .orElseThrow(() -> new BusinessException(404,
                        ErrorMessages.text("workProcessTask.runtimeBatchMissing"))
                        .withCode("WORKFLOW_RUNTIME_BATCH_NOT_FOUND"));
        if (taskRepository.existsByFactoryIdAndProductionBatchIdAndProductTypeId(
                factoryId, productionBatchId, productTypeId)) {
            log.info("批次 {} 工序任务已 spawn, 跳过", productionBatchId);
            return listByBatch(factoryId, productionBatchId).stream()
                    .filter(task -> productTypeId.equals(task.getProductTypeId()))
                    .collect(Collectors.toList());
        }

        if (Boolean.TRUE.equals(skipProcessReporting)) {
            return spawnBatchLevelTwoPointTasks(
                    factoryId, productionBatchId, productTypeId, batch.getUnit(),
                    materialResponsibleId, outputResponsibleId, false);
        }

        java.util.Optional<List<WorkProcessTaskDTO>> workflow =
                workflowRuntimeService.materializeIfActive(
                        factoryId, productionBatchId, productTypeId);
        if (workflow.isPresent()) {
            return workflow.get();
        }

        // 🔴 2026-08-09 (Steve 拍板): 老路(LEGACY)整条下架。
        //
        // 这里原本有两级回落: 先按 product_work_processes 工序模板逐道 spawn, 模板为空再退到
        // 批次级两点哨兵任务。两级都是画布之前的老路, 一并删除。画布没能物化出任务 =
        // 这个批次没有可执行的工艺, 当场 fail closed —— 而不是悄悄换一套规则继续跑
        // (那正是本仓最常见的「两处口径打架」的来源)。
        //
        // ⚠️ 上面**显式**选择的免工序报工(skipProcessReporting=true)保留 —— 那是用户主动的
        //    报工粒度选择, 不是"找不到工艺时的回落"。
        throw new BusinessException(409, "该批次没有可用的生产工艺，无法生成报工任务")
                .withCode("WORKFLOW_REQUIRED")
                .withHint("请先为该产品在「产品工艺画布」建立工艺，发布并启用后再生成批次")
                .withSeverity("BLOCKING");
    }

    /**
     * 批次级两点报工 spawn (免工序报工模式, 六扇门 Wave2 升级 V20261017_01).
     *
     * <p>生成恰好 2 个批次级哨兵任务 (无 WorkProcess 定义, 无 PWP 模板):
     * <ol>
     *   <li>领料报工 task: work_process_id={@link WorkProcessTaskService#SENTINEL_MATERIAL_INPUT},
     *       process_order=0, assigned_to=materialResponsibleId。供操作员 INPUT 报工 (领料量+投入照)。</li>
     *   <li>产出报工 task: work_process_id={@link WorkProcessTaskService#SENTINEL_FINAL_OUTPUT},
     *       process_order={@link WorkProcessTaskService#SENTINEL_OUTPUT_ORDER} (末位),
     *       assigned_to=outputResponsibleId。供 OUTPUT 报工 (产出量+副产品+成品照)。</li>
     * </ol>
     *
     * <p>两点出成率/成本由现有 report-driven 链算 (calculateBatchYield):
     * cumulative=lastOutput(产出)/firstInput(领料); 人工不报 → laborCost null (诚实, 登下一期)。
     *
     * <p>product_work_process_id 用哨兵 {@link WorkProcessTaskService#SENTINEL_PWP_ID} (列 NOT NULL);
     * submitReport 的 T121 归属鉴权对哨兵 PWP 查 join 表返空 → 回退 assigned_to 校验 (安全)。
     *
     * @param zeroProcessFallback true=因产品 0 工序强制走两点 (日志区分); false=显式 skip 选择
     */
    private List<WorkProcessTaskDTO> spawnBatchLevelTwoPointTasks(
            String factoryId,
            Long productionBatchId,
            String productTypeId,
            String unit,
            Long materialResponsibleId,
            Long outputResponsibleId,
            boolean zeroProcessFallback) {

        LocalDateTime now = LocalDateTime.now();
        String batchUnit = java.util.Optional.ofNullable(unit)
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .orElseThrow(() -> new BusinessException(422,
                        "生产批次未配置单位: " + productionBatchId)
                        .withCode("PRODUCTION_UNIT_NOT_CONFIGURED")
                        .withHint("请先配置计划/批次单位，再生成领料与产出任务"));

        WorkProcessTask materialTask = WorkProcessTask.builder()
                .factoryId(factoryId)
                .productionBatchId(productionBatchId)
                .productWorkProcessId(WorkProcessTaskService.SENTINEL_PWP_ID)
                .workProcessId(WorkProcessTaskService.SENTINEL_MATERIAL_INPUT)
                .productTypeId(productTypeId)
                .processOrder(0)
                .status(Status.PENDING)
                .plannedUnit(batchUnit)
                .assignedTo(materialResponsibleId)
                .createdAt(now)
                .updatedAt(now)
                .build();

        WorkProcessTask outputTask = WorkProcessTask.builder()
                .factoryId(factoryId)
                .productionBatchId(productionBatchId)
                .productWorkProcessId(WorkProcessTaskService.SENTINEL_PWP_ID)
                .workProcessId(WorkProcessTaskService.SENTINEL_FINAL_OUTPUT)
                .productTypeId(productTypeId)
                .processOrder(WorkProcessTaskService.SENTINEL_OUTPUT_ORDER)
                .status(Status.PENDING)
                .plannedUnit(batchUnit)
                .assignedTo(outputResponsibleId)
                .createdAt(now)
                .updatedAt(now)
                .build();

        List<WorkProcessTask> saved = taskRepository.saveAll(List.of(materialTask, outputTask));
        log.info("批次 {} 免工序报工 spawn 2 批次级任务 (领料+产出, productType={}, zeroProcessFallback={})",
                productionBatchId, productTypeId, zeroProcessFallback);

        // 哨兵任务无 WorkProcess 定义 → toDTO definition=null; 核心 toDTO 已注入友好 processName (领料/产出报工)。
        Map<Long, String> nameMap = loadAssigneeNames(saved);
        return saved.stream()
                .map(t -> toDTO(t, null,
                        t.getAssignedTo() != null ? nameMap.get(t.getAssignedTo()) : null))
                .collect(Collectors.toList());
    }


    /** 哨兵 work_process_id → 友好报工名 (RN/web 展示); 非哨兵返 null。 */
    private String sentinelProcessName(String workProcessId) {
        if (WorkProcessTaskService.SENTINEL_MATERIAL_INPUT.equals(workProcessId)) return "领料报工";
        if (WorkProcessTaskService.SENTINEL_FINAL_OUTPUT.equals(workProcessId)) return "产出报工";
        return null;
    }

    @Override
    public PageResponse<WorkProcessTaskDTO> list(
            String factoryId,
            Status status,
            Long productionBatchId,
            Long assignedTo,
            Pageable pageable) {

        Page<WorkProcessTask> page = taskRepository.findByFilters(
                factoryId, status, productionBatchId, assignedTo, pageable);
        Map<String, WorkProcess> defs = loadDefinitionsForTasks(factoryId, page.getContent());
        // T142: batch-load assignee names (no N+1); null-safe lookup (assignedTo may be null)
        Map<Long, String> nameMap = loadAssigneeNames(page.getContent());
        // T157: batch-load batchNumber / productTypeName (no N+1); null when not resolvable
        Map<Long, String> batchNumberMap = loadBatchNumbers(page.getContent());
        Map<String, String> productNameMap = loadProductTypeNames(page.getContent());

        List<WorkProcessTaskDTO> content = page.getContent().stream()
                .map(t -> toDTO(t, defs.get(t.getWorkProcessId()),
                        t.getAssignedTo() != null ? nameMap.get(t.getAssignedTo()) : null,
                        batchNumberMap, productNameMap))
                .collect(Collectors.toList());
        applyReadiness(factoryId, page.getContent(), content);
        return PageResponse.of(content, page.getNumber() + 1, page.getSize(), page.getTotalElements());
    }

    @Override
    public List<WorkProcessTaskDTO> listByBatch(String factoryId, Long productionBatchId, Long assignedTo) {
        List<WorkProcessTask> tasks = taskRepository
                .findByFactoryIdAndProductionBatchIdOrderByProcessOrderAsc(factoryId, productionBatchId);

        // M1 兜底: 该批工序全未指派 (assigned_to 全 null) → 不过滤, 返回全部
        // 防止未配默认责任人的老批次把任何人锁死
        boolean anyAssigned = tasks.stream().anyMatch(t -> t.getAssignedTo() != null);
        if (assignedTo != null && anyAssigned) {
            tasks = tasks.stream()
                    .filter(t -> t.getAssignedTo() == null || t.getAssignedTo().equals(assignedTo))
                    .collect(Collectors.toList());
        }
        // assignedTo == null → 主管视图, 不过滤 (返回全部)

        Map<String, WorkProcess> defs = loadDefinitionsForTasks(factoryId, tasks);
        // T142: batch-load assignee names (no N+1); null-safe lookup (assignedTo may be null)
        Map<Long, String> nameMap = loadAssigneeNames(tasks);
        // T157: batch-load batchNumber / productTypeName (no N+1); null when not resolvable
        Map<Long, String> batchNumberMap = loadBatchNumbers(tasks);
        Map<String, String> productNameMap = loadProductTypeNames(tasks);
        List<WorkProcessTaskDTO> dtos = tasks.stream()
                .map(t -> toDTO(t, defs.get(t.getWorkProcessId()),
                        t.getAssignedTo() != null ? nameMap.get(t.getAssignedTo()) : null,
                        batchNumberMap, productNameMap))
                .collect(Collectors.toList());
        applyReadiness(factoryId, tasks, dtos);
        return dtos;
    }

    /**
     * 列表上标「能不能报」(缺口 04)。只算非终态任务; 终态任务 unlocked 留 null。
     * tasks 与 dtos 下标一一对应 (上面都是同一次 stream map 出来的)。
     */
    private void applyReadiness(String factoryId, List<WorkProcessTask> tasks, List<WorkProcessTaskDTO> dtos) {
        if (unlockGuard == null || tasks.isEmpty()) {
            return;
        }
        List<WorkProcessTask> open = tasks.stream()
                .filter(t -> t.getStatus() == null || !t.getStatus().isTerminal())
                .collect(Collectors.toList());
        Map<Long, com.cretas.aims.service.workprocess.WorkflowStepUnlockGuard.Readiness> readiness =
                unlockGuard.evaluateAll(factoryId, open);
        for (int i = 0; i < tasks.size(); i++) {
            com.cretas.aims.service.workprocess.WorkflowStepUnlockGuard.Readiness r =
                    readiness.get(tasks.get(i).getId());
            if (r != null) {
                dtos.get(i).setUnlocked(r.unlocked());
                dtos.get(i).setBlockedReason(r.blockedReason());
            }
        }
    }

    @Override
    public WorkProcessTaskDTO getById(String factoryId, Long id) {
        WorkProcessTask task = taskRepository.findByFactoryIdAndId(factoryId, id)
                .orElseThrow(() -> new ResourceNotFoundException("WorkProcessTask", "id", String.valueOf(id)));
        WorkProcess def = workProcessRepository
                .findByFactoryIdAndId(factoryId, task.getWorkProcessId())
                .orElse(null);
        WorkProcessTaskDTO dto = toDTO(task, def);
        // 单条读取也带上批次号 / 产品名 (此前只有列表路径带): AI 确认卡读的就是 getById,
        // 缺了这两个名字, 卡片只能退回显示内部编号 (UUID / 「#10805」) —— 2026-10-06 prod 实测。
        // 与列表路径同一对 loader, 查不到仍为 null (禁假数据)。
        List<WorkProcessTask> one = List.of(task);
        Map<Long, String> batchNumberMap = loadBatchNumbers(one);
        Map<String, String> productNameMap = loadProductTypeNames(one);
        if (task.getProductionBatchId() != null) {
            dto.setBatchNumber(batchNumberMap.get(task.getProductionBatchId()));
        }
        if (task.getProductTypeId() != null) {
            dto.setProductTypeName(productNameMap.get(task.getProductTypeId()));
        }
        // AI 开工预览读的就是 getById —— 带上「能不能报」, 预览才能和写路径同一个结论。
        applyReadiness(factoryId, one, List.of(dto));
        return dto;
    }

    @Override
    @Transactional
    public WorkProcessTaskDTO start(String factoryId, Long id, Long operatorUserId) {
        WorkProcessTask task = loadOrThrow(factoryId, id);
        assertNotOutsourced(task);
        assertTransition(task.getStatus(), Status.IN_PROGRESS);
        // 缺口 04: 上游产出的料还没到, 不许开工 (409 WORKFLOW_UPSTREAM_NOT_READY, 写明等哪一道)
        if (unlockGuard != null) {
            unlockGuard.assertUnlocked(factoryId, task);
        }

        task.setStatus(Status.IN_PROGRESS);
        task.setActualStartAt(LocalDateTime.now());
        if (task.getAssignedTo() == null && operatorUserId != null) {
            task.setAssignedTo(operatorUserId);
        }
        WorkProcessTask saved = taskRepository.save(task);
        log.info("工序任务 {} 开始 (operator={})", id, operatorUserId);
        return withFirstArticleNotice(factoryId, saved, toDTO(saved, lookupDefinition(factoryId, saved.getWorkProcessId())));
    }

    @Override
    @Transactional
    public WorkProcessTaskDTO complete(
            String factoryId,
            Long id,
            Long operatorUserId,
            WorkProcessTaskDTO.CompleteRequest request) {

        if (request == null || request.getActualQuantity() == null) {
            throw new BusinessException(400, "actualQuantity 不能为空")
                    .withHint("请输入实际产量");
        }
        // 负数不是产量。0 是合法值 (一道工序可以什么都没产出), 所以只拦 < 0。
        // AI 预览 (WorkProcessTaskTransitionPreview#complete) 镜像这一条, 两处必须同改。
        if (request.getActualQuantity().signum() < 0) {
            throw new BusinessException(400, "实际产量不能是负数")
                    .withHint("请输入大于或等于 0 的实际产量");
        }

        WorkProcessTask task = loadOrThrow(factoryId, id);
        // 本人可报 (先于状态判断: 别人的工序连状态也不透出)。AI 预览 (WorkProcessTaskTransitionPreview#complete) 同序。
        checkCanComplete(factoryId, task.getFactoryId(), task.getAssignedTo(),
                task.getProductWorkProcessId(), operatorUserId);
        assertNotOutsourced(task);
        assertTransition(task.getStatus(), Status.COMPLETED);
        // 工序首检: 工厂开关 = 拦截且首检没合格 → 409; 关 / 提示 → 放行 (AI 预览经 assertFirstArticleAllowsComplete 同判据)
        if (firstArticleGate != null) {
            firstArticleGate.assertCanComplete(factoryId, task);
        }

        LocalDateTime now = LocalDateTime.now();
        task.setStatus(Status.COMPLETED);
        task.setActualQuantity(request.getActualQuantity());
        task.setActualEndAt(now);
        task.setCompletedAt(now);
        task.setCompletedBy(operatorUserId);
        if (request.getNotes() != null) {
            task.setNotes(request.getNotes());
        }
        if (task.getActualStartAt() != null) {
            long minutes = Duration.between(task.getActualStartAt(), now).toMinutes();
            task.setActualMinutes((int) Math.max(0, minutes));
        }

        WorkProcessTask saved = taskRepository.save(task);
        log.info("工序任务 {} 完成 actualQuantity={} actualMinutes={}",
                id, request.getActualQuantity(), saved.getActualMinutes());
        return withFirstArticleNotice(factoryId, saved, toDTO(saved, lookupDefinition(factoryId, saved.getWorkProcessId())));
    }

    @Override
    @Transactional
    public WorkProcessTaskDTO skip(
            String factoryId,
            Long id,
            Long operatorUserId,
            WorkProcessTaskDTO.SkipRequest request) {

        if (request == null || request.getNotes() == null || request.getNotes().isBlank()) {
            throw new BusinessException(400, "跳过工序必须填写原因")
                    .withHint("跳过工序需主管审批, 请填写原因 (notes)");
        }
        WorkProcessTask task = loadOrThrow(factoryId, id);
        assertTransition(task.getStatus(), Status.SKIPPED);

        task.setStatus(Status.SKIPPED);
        task.setNotes(request.getNotes());
        task.setCompletedBy(operatorUserId);
        task.setCompletedAt(LocalDateTime.now());

        WorkProcessTask saved = taskRepository.save(task);
        log.info("工序任务 {} 跳过 (operator={}, 原因={})", id, operatorUserId, request.getNotes());
        return toDTO(saved, lookupDefinition(factoryId, saved.getWorkProcessId()));
    }

    @Override
    @Transactional
    public WorkProcessTaskDTO updatePlan(
            String factoryId,
            Long id,
            WorkProcessTaskDTO.UpdatePlanRequest request) {

        if (request == null) {
            throw new BusinessException(400, "请求体不能为空");
        }
        WorkProcessTask task = loadOrThrow(factoryId, id);
        if (task.getStatus().isTerminal()) {
            throw new BusinessException(
                    409,
                    "工序任务已处于终态 (" + task.getStatus() + "), 不可修改计划")
                    .withHint("已完成 / 跳过 / 取消的任务无法再调整计划");
        }

        if (request.getPlannedStartAt() != null) task.setPlannedStartAt(request.getPlannedStartAt());
        if (request.getPlannedEndAt() != null) task.setPlannedEndAt(request.getPlannedEndAt());
        if (request.getPlannedQuantity() != null) task.setPlannedQuantity(request.getPlannedQuantity());
        if (request.getPlannedUnit() != null) task.setPlannedUnit(request.getPlannedUnit());
        if (request.getEstimatedMinutes() != null) task.setEstimatedMinutes(request.getEstimatedMinutes());
        // 🔴 指派是排他的(后端 403 + App 列表过滤两处), 所以必须有一条退回「未指派」的路。
        //    assignedTo 传 null 只表示「本次不改」, 清不掉 —— 用显式的 clearAssignee。
        if (Boolean.TRUE.equals(request.getClearAssignee())) {
            task.setAssignedTo(null);
        } else if (request.getAssignedTo() != null) {
            task.setAssignedTo(request.getAssignedTo());
        }
        if (request.getNotes() != null) task.setNotes(request.getNotes());

        WorkProcessTask saved = taskRepository.save(task);
        return toDTO(saved, lookupDefinition(factoryId, saved.getWorkProcessId()));
    }

    @Override
    @Transactional
    public void delete(String factoryId, Long id) {
        WorkProcessTask task = loadOrThrow(factoryId, id);
        taskRepository.delete(task); // BaseEntity @SQLDelete → 软删
        log.info("工序任务 {} 软删", id);
    }

    @Override
    public void assertCanComplete(String factoryId, WorkProcessTaskDTO task, Long operatorUserId) {
        if (task == null) {
            return;
        }
        checkCanComplete(factoryId, task.getFactoryId(), task.getAssignedTo(),
                task.getProductWorkProcessId(), operatorUserId);
    }

    @Override
    public void assertFirstArticleAllowsComplete(String factoryId, Long taskId) {
        if (firstArticleGate == null || taskId == null) {
            return;
        }
        taskRepository.findByFactoryIdAndId(factoryId, taskId)
                .ifPresent(task -> firstArticleGate.assertCanComplete(factoryId, task));
    }

    /** 工厂开关 = 提示 / 拦截且这道工序首检没合格时, 返回里带一句提示; 开关关 → DTO 原样 (字段为 null 不序列化)。 */
    private WorkProcessTaskDTO withFirstArticleNotice(String factoryId, WorkProcessTask task, WorkProcessTaskDTO dto) {
        if (firstArticleGate != null && dto != null) {
            dto.setFirstArticleNotice(firstArticleGate.noticeFor(factoryId, task));
        }
        return dto;
    }

    @Override
    public boolean isCompletionSupervisor(String factoryId, Long operatorUserId) {
        return com.cretas.aims.security.AuthenticatedActor.fromCurrentExecution()
                .filter(a -> a.type() == com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER)
                .filter(a -> a.id().equals(operatorUserId))
                .filter(a -> factoryId != null && factoryId.equals(a.factoryId()))
                .map(a -> com.cretas.aims.utils.ReportAuthGuard.isSupervisor(a.role()))
                .orElse(false);
    }

    /**
     * 本人可报 —— 口径见 {@link WorkProcessTaskService#assertCanComplete}。允许集合与 RN 报工同一份
     * ({@code ReportAuthGuard#buildPermittedSet}: 多负责人表有人就用它, 没有就用任务负责人; 都空 = 未指派, 谁都能报)。
     */
    private void checkCanComplete(String factoryId, String taskFactoryId, Long assignedTo,
                                  Long productWorkProcessId, Long operatorUserId) {
        Optional<com.cretas.aims.security.AuthenticatedActor> actor =
                com.cretas.aims.security.AuthenticatedActor.fromCurrentExecution();
        boolean factoryUserOfOtherFactory = actor
                .filter(a -> a.type() == com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER)
                .map(a -> a.factoryId() != null && !a.factoryId().equals(factoryId))
                .orElse(false);
        if ((taskFactoryId != null && !taskFactoryId.equals(factoryId)) || factoryUserOfOtherFactory) {
            throw new BusinessException(403, "这道工序不是本厂的，不能报完工")
                    .withHint("请在自己工厂里报工");
        }
        if (isCompletionSupervisor(factoryId, operatorUserId)) {
            return;
        }
        Set<Long> permitted = com.cretas.aims.utils.ReportAuthGuard.buildPermittedSet(
                assignedTo, joinTableAssignees(productWorkProcessId));
        if (permitted.isEmpty()) {
            return; // 未指派: 谁都能报 (与 RN 报工、列表「我的 + 未指派」同口径)
        }
        // 平台账号的 id 不是 users.id, 不拿它去比负责人 (撞号会误放行)
        boolean comparableIdentity = actor.map(a -> a.type() == com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER)
                .orElse(true);
        if (comparableIdentity && operatorUserId != null && permitted.contains(operatorUserId)) {
            return;
        }
        throw new BusinessException(403, "这道工序不是派给您的，不能替别人报完工")
                .withHint("请报派给自己的工序；需要替别人报，请找车间主管");
    }

    private List<Long> joinTableAssignees(Long productWorkProcessId) {
        // 不注入时 (手工构造的单测) 只按任务负责人判: 比读了多负责人表更严, 不会多放行
        if (productWorkProcessId == null || pwpAssigneeRepository == null) {
            return List.of();
        }
        return pwpAssigneeRepository.findByProductWorkProcessId(productWorkProcessId).stream()
                .map(com.cretas.aims.entity.ProductWorkProcessAssignee::getWorkerId)
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.toList());
    }

    // ==================== Helpers ====================

    /**
     * 委外工序的状态只由委外单推进 (发料 → 进行中, 结单 → 完成; 产量 = 委外实收合格数)。
     * 从报工入口开工 / 完工会让工序状态和委外厂的实际收发分叉。
     */
    static void assertNotOutsourced(WorkProcessTask task) {
        if (Boolean.TRUE.equals(task.getIsOutsourced())) {
            throw new BusinessException(409, "这道工序已委外, 由委外收货完成")
                    .withCode("WORK_PROCESS_TASK_OUTSOURCED")
                    .withHint("请到「生产管理 › 委外单」收货; 委外单结单后工序自动完成")
                    .withSeverity("BLOCKING");
        }
    }

    private WorkProcessTask loadOrThrow(String factoryId, Long id) {
        // Serialize direct task writes with settlement reversal archiving the same rows.
        return taskRepository.findByFactoryIdAndIdForUpdate(factoryId, id)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "WorkProcessTask", "id", String.valueOf(id)));
    }

    private WorkProcess lookupDefinition(String factoryId, String workProcessId) {
        return workProcessRepository.findByFactoryIdAndId(factoryId, workProcessId).orElse(null);
    }

    private Map<String, WorkProcess> loadDefinitionsForTasks(
            String factoryId, List<WorkProcessTask> tasks) {
        if (tasks.isEmpty()) return new HashMap<>();
        List<String> ids = tasks.stream()
                .map(WorkProcessTask::getWorkProcessId)
                .distinct()
                .collect(Collectors.toList());
        return workProcessRepository.findByFactoryIdAndIdIn(factoryId, ids).stream()
                .collect(Collectors.toMap(WorkProcess::getId, wp -> wp));
    }

    /**
     * 状态机校验. 非法转换抛 BusinessException + actionHint.
     */
    private void assertTransition(Status from, Status to) {
        // 转换表只有一份, 在接口上 —— AI 预览读的也是它 (见 WorkProcessTaskService#isTransitionAllowed)。
        boolean ok = WorkProcessTaskService.isTransitionAllowed(from, to);
        if (!ok) {
            throw new BusinessException(
                    409,
                    "工序任务状态 " + from + " 不可转换为 " + to)
                    .withHint(actionHintFor(from, to));
        }
    }

    private String actionHintFor(Status from, Status to) {
        if (to == Status.IN_PROGRESS && from != Status.PENDING) {
            return from.isTerminal()
                    ? "任务已处于终态 (" + from + "), 不可重新开始"
                    : "请先确认上一道工序状态, 当前为 " + from;
        }
        if (to == Status.COMPLETED && from != Status.IN_PROGRESS) {
            return from == Status.PENDING ? "请先点击'开始'再完成" : "任务已处于 " + from + ", 不可完成";
        }
        return "非法状态转换 " + from + " → " + to;
    }

    /** Single-task overload used by mutating endpoints (start/complete/skip/updatePlan/getById). */
    private WorkProcessTaskDTO toDTO(WorkProcessTask task, WorkProcess definition) {
        // T142: single-task path → look up user name in isolation (1 user query max, never N+1 on lists).
        String assignedToName = null;
        if (task.getAssignedTo() != null) {
            assignedToName = userRepository.findByIdIn(List.of(task.getAssignedTo()))
                    .stream()
                    .findFirst()
                    .map(u -> u.getFullName() != null && !u.getFullName().isBlank()
                            ? u.getFullName() : u.getUsername())
                    .orElse(null);
        }
        return toDTO(task, definition, assignedToName);
    }

    /**
     * T157 list-path overload — enriches batchNumber + productTypeName from pre-loaded maps (no N+1).
     * null when batch/product not resolvable (禁假数据).
     */
    private WorkProcessTaskDTO toDTO(WorkProcessTask task, WorkProcess definition, String assignedToName,
            Map<Long, String> batchNumberMap, Map<String, String> productNameMap) {
        WorkProcessTaskDTO dto = toDTO(task, definition, assignedToName);
        if (task.getProductionBatchId() != null && batchNumberMap != null) {
            dto.setBatchNumber(batchNumberMap.get(task.getProductionBatchId()));
        }
        if (task.getProductTypeId() != null && productNameMap != null) {
            dto.setProductTypeName(productNameMap.get(task.getProductTypeId()));
        }
        return dto;
    }

    /**
     * Core toDTO — used by list paths (passes pre-loaded nameMap to avoid N+1).
     *
     * @param assignedToName pre-resolved name (null = not assigned or not found)
     */
    private WorkProcessTaskDTO toDTO(WorkProcessTask task, WorkProcess definition, String assignedToName) {
        WorkProcessTaskDTO dto = WorkProcessTaskDTO.builder()
                .id(task.getId())
                .factoryId(task.getFactoryId())
                .productionBatchId(task.getProductionBatchId())
                .productWorkProcessId(task.getProductWorkProcessId())
                .workProcessId(task.getWorkProcessId())
                .productTypeId(task.getProductTypeId())
                .processOrder(task.getProcessOrder())
                .status(task.getStatus())
                .plannedQuantity(task.getPlannedQuantity())
                .plannedUnit(task.getPlannedUnit())
                .plannedStartAt(task.getPlannedStartAt())
                .plannedEndAt(task.getPlannedEndAt())
                // 三态: true / false / null(没设 plannedEndAt = 判不了)。
                // ⛔ 不许在任何一层兜底成 false —— 「没排期」不是「按期」。
                .overdue(WorkProcessTaskOverdue.of(task))
                .estimatedMinutes(task.getEstimatedMinutes())
                .actualQuantity(task.getActualQuantity())
                .actualStartAt(task.getActualStartAt())
                .actualEndAt(task.getActualEndAt())
                .actualMinutes(task.getActualMinutes())
                .assignedTo(task.getAssignedTo())
                .assignedToName(assignedToName)  // T142: enriched name
                .completedBy(task.getCompletedBy())
                .completedAt(task.getCompletedAt())
                .notes(task.getNotes())
                .createdAt(task.getCreatedAt())
                .updatedAt(task.getUpdatedAt())
                .build();
        if (definition != null) {
            dto.setProcessName(definition.getProcessName());
            dto.setProcessCategory(definition.getProcessCategory());
            dto.setCustomFieldSchema(definition.getCustomFieldSchema());
            dto.setStandardYieldMin(definition.getStandardYieldMin());
            dto.setStandardYieldMax(definition.getStandardYieldMax());
            dto.setOutputUnit(resolveLegacyOutputUnit(task, definition));
            // 防呆 Rule 3: OUTPUT 阶段预填。副产声明线上有两处(工序自由文本 / BOM 第四类 SKU),
            // 优先级定死在 ByproductDeclarationResolver 里, 不在这里再判一次。
            dto.setExpectedByproducts(byproductDeclarationResolver == null
                    ? definition.getExpectedByproducts()
                    : byproductDeclarationResolver.resolve(
                            task.getFactoryId(), task.getProductTypeId(),
                            definition.getExpectedByproducts()));
        } else {
            // 免工序报工模式哨兵任务无 WorkProcess 定义 → 用友好报工名 (list/getById 路径也生效);
            // 标准出成/副产物预填留 null (诚实, 哨兵无标准)。非哨兵 workProcessId → null (不变)。
            String sentinelName = sentinelProcessName(task.getWorkProcessId());
            if (sentinelName != null) {
                dto.setProcessName(sentinelName);
            }
        }
        return dto;
    }

    private String resolveLegacyOutputUnit(WorkProcessTask task, WorkProcess definition) {
        String configured = definition.getOutputUnit();
        if (configured == null || configured.isBlank()) {
            return configured;
        }
        boolean recognized = unitContractService != null
                ? unitContractService.normalize(task.getFactoryId(), configured).recognized()
                : UnitContractServiceImpl.describeBuiltIn(configured).isPresent();
        if (recognized) {
            return configured;
        }
        log.warn("[LEGACY_OUTPUT_UNIT_FALLBACK] 工序 {} 的产出单位 '{}' 无法识别，任务 {} 回落计划单位 '{}'",
                definition.getId(), configured, task.getId(), task.getPlannedUnit());
        return task.getPlannedUnit();
    }
}

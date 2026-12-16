package com.cretas.aims.controller.workflow;

import com.cretas.aims.service.workflow.ApprovalNodeAccess;
import com.cretas.aims.config.RequireRole;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.workflow.RestartWorkflowBindingRequest;
import com.cretas.aims.dto.workflow.WorkflowInstancePendingDTO;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.ApprovalWorkflow;
import com.cretas.aims.entity.config.ApprovalWorkflowNode;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.service.ApprovalWorkflowService;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.workflow.WorkflowEngineService;
import com.cretas.aims.service.workflow.OaActionIdempotencyService;
import com.cretas.aims.service.workflow.OaModuleLabelResolver;
import com.cretas.aims.service.inventory.PurchaseService;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.service.inventory.TransferService;
import com.cretas.aims.service.factory.FactoryStocktakeService;
import com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction;
import com.cretas.aims.utils.TokenUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 工作流实例查询 controller — issue #20 (Phase 1 final closure for ADR-001 AC-3).
 *
 * <p>提供 "我待审" widget 数据源 — 给 finance_manager / quality_manager / 等
 * 审批角色登录 admin.cretaceousfuture.com 后, Dashboard 顶部 banner 列出他们
 * 待审的 RUNNING workflow 实例.
 *
 * <p>Wave 1 #13 修了 finance_mgr 调 {@code /approve} 不再 403, 但**没 UI 知道有
 * PO 待审** — 需 admin 通知去找 PO ID. Issue #20 关上这个 UX gap.
 *
 * <p>Base path: {@code /api/mobile/{factoryId}/workflow/instances}
 *
 * @since 2026-05-18 (issue #20)
 */
@Slf4j
@RestController
@RequestMapping("/api/mobile/{factoryId}/workflow/instances")
@RequiredArgsConstructor
@Validated
@Tag(name = "工作流实例查询",
     description = "查 RUNNING workflow 实例 — Dashboard '我待审' widget (issue #20).")
public class WorkflowInstanceController {
    @Autowired(required = false)
    private com.cretas.aims.security.InsightPriceAccess salesAccess;


    @Autowired
    private com.cretas.aims.service.finance.PendingFinishedCostService finishedCosts;

    @Autowired
    private com.cretas.aims.service.finance.PendingSemiCostService semiCosts;

    private final WorkflowEngineService workflowEngine;
    private final ApprovalWorkflowService approvalWorkflowService;
    private final UserRepository userRepository;
    private final MobileService mobileService;
    private final PurchaseService purchaseService;
    private final SalesService salesService;
    private final TransferService transferService;
    private final FactoryStocktakeService stocktakeService;

    /**
     * The demo approval endpoint is fail-closed on the primary service.  Only
     * the explicitly enabled isolated sandbox node may use the self-approval
     * exception; ordinary OA actions do not consult this switch.
     */
    @Value("${cretas.demo-sandbox.node.enabled:false}")
    private boolean demoSandboxNodeEnabled;
    @Value("${cretas.demo-sandbox.node.factory-id:F006}")
    private String demoFactoryId = "F006";
    @Value("${cretas.demo-sandbox.node.actor-id:1309}")
    private long demoActorId = 1309L;

    @Autowired(required = false)
    private com.cretas.aims.service.ProductionReportCorrectionService productionReportCorrectionService;

    /** 1551-11: 强制插单画布审批的业务适配器。 */
    @Autowired(required = false)
    private com.cretas.aims.service.UrgentInsertService urgentInsertService;

    /** 业务类型中文名解析 — 权威表在 DecisionTypeMetadataRegistry, 前端不再维护第二份。 */
    @Autowired(required = false)
    private OaModuleLabelResolver oaModuleLabelResolver;

    /** 🔒 BUDGET(会计期间结账) 的 OA 动作适配 — APPROVE 会执行月度关账。 */
    @Autowired(required = false)
    private com.cretas.aims.service.finance.AccountingPeriodService accountingPeriodService;

    /** Optional — 用于 hydrate PURCHASE_ORDER businessSummary. */
    @Autowired(required = false)
    private PurchaseOrderRepository purchaseOrderRepository;

    @Autowired(required = false)
    private SalesOrderRepository salesOrderRepository;

    /**
     * Optional — 把 INVENTORY_ADJUSTMENT 待办上的业务实体 UUID 换成盘点单号。
     *
     * 🔴 2026-08-25 prod 实测: 厂长在待办里看到的是
     * {@code INVENTORY_ADJUSTMENT 5a5f4e93-a8ac-461d-8e03-53f14952edae}, 点「详情」得到
     * 「暂未接入单据详情页」, 通过前的确认框里业务单号还是那串 UUID、往来单位与金额都是「—」。
     * 也就是**要求审批人在完全看不到批了什么的情况下批准一次库存调整**。
     */
    @Autowired(required = false)
    private com.cretas.aims.repository.factory.FactoryStocktakeRepository factoryStocktakeRepository;

    @Autowired(required = false)
    private OaActionIdempotencyService oaActionIdempotencyService;

    /** Optional — 用于把调拨摘要里的仓库 UUID 换成仓库名。 */
    @Autowired(required = false)
    private FactoryWarehouseRepository factoryWarehouseRepository;

    /**
     * 查当前用户角色的"我待审"列表.
     *
     * <p>过滤规则 (mirror {@link WorkflowEngineService#findPendingForRole}):
     * <ul>
     *   <li>status=RUNNING</li>
     *   <li>factory_id = pathvar factoryId</li>
     *   <li>moduleCode 可选过滤</li>
     *   <li>active approval node 的 approverRoles 含 user.roleCode</li>
     *   <li>factory_super_admin 看全部 (兜底)</li>
     * </ul>
     *
     * <p>businessSummary hydrate:
     * <ul>
     *   <li>PURCHASE_ORDER → 批量 fetch PO → "PO-20260518-0123 ¥40000 (供应商甲)"</li>
     *   <li>SALES_ORDER → "SO-{businessEntityId}" fallback (Phase 2 加)</li>
     *   <li>其他 → moduleCode + businessEntityId</li>
     * </ul>
     *
     * @param factoryId path 上的工厂 id (跟 JWT 中 factoryId 应匹配, 由 jwtAuthInterceptor 校验)
     * @param authorization Bearer JWT
     * @param moduleCode 可选过滤 (e.g. "PURCHASE_ORDER")
     * @param page 1-based (跟项目其他 API 一致)
     * @param size 默认 20, 上限 100
     */
    @GetMapping("/pending")
    @Operation(summary = "我待审列表 — Dashboard widget 数据源 (issue #20)")
    public ApiResponse<PageResponse<WorkflowInstancePendingDTO>> getPendingForUser(
            @PathVariable @NotBlank String factoryId,
            @RequestHeader("Authorization") String authorization,
            @RequestParam(required = false) String moduleCode,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String approverRole,
            @RequestParam(required = false) String initiator,
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {

        // 1. 解析 user
        User user = resolveCurrentUser(factoryId, authorization);
        if (user == null) {
            throw new BusinessException(401, "未授权 — JWT 解析失败");
        }
        String userRole = user.getRoleCode();
        if (userRole == null || userRole.isBlank()) {
            // 无角色 — 返空 page (而非 403, 因为该 endpoint 应该对所有登录用户友好)
            log.debug("getPendingForUser: user {} 无 roleCode, 返空", user.getId());
            return ApiResponse.success(PageResponse.of(List.of(), page, size, 0L));
        }

        // 2. 查 pending instances (Spring Data 0-based pageable, 但暴露给前端用 1-based)
        boolean scan = hasTextFilter(keyword, approverRole, initiator);
        Pageable pageable = scan ? PageRequest.of(0, FILTER_SCAN_CAP) : PageRequest.of(page - 1, size);
        Page<ApprovalWorkflowInstance> instances = workflowEngine.findPendingForRole(
                factoryId, userRole, moduleCode, pageable);

        // 3. 批量 hydrate businessSummary (避免 1+N)
        Map<String, WorkflowInstancePendingDTO> partial = new HashMap<>();
        Set<String> poIds = new HashSet<>();
        Set<String> soIds = new HashSet<>();
        Set<String> stocktakeIds = new HashSet<>();
        for (ApprovalWorkflowInstance inst : instances.getContent()) {
            WorkflowInstancePendingDTO dto = WorkflowInstancePendingDTO.builder()
                    .instanceId(inst.getId())
                    .moduleCode(inst.getModuleCode())
                    .businessEntityId(inst.getBusinessEntityId())
                    .initiatedAt(inst.getInitiatedAt())
                    .build();
            partial.put(inst.getId(), dto);
            if ("PURCHASE_ORDER".equals(inst.getModuleCode()) && inst.getBusinessEntityId() != null) {
                poIds.add(inst.getBusinessEntityId());
            }
            if ("SALES_ORDER".equals(inst.getModuleCode()) && inst.getBusinessEntityId() != null) {
                soIds.add(inst.getBusinessEntityId());
            }
            if ("INVENTORY_ADJUSTMENT".equals(inst.getModuleCode()) && inst.getBusinessEntityId() != null) {
                stocktakeIds.add(inst.getBusinessEntityId());
            }
        }

        // 3a. PURCHASE_ORDER 批量 fetch
        Map<String, PurchaseOrder> poById = new HashMap<>();
        if (!poIds.isEmpty() && purchaseOrderRepository != null) {
            try {
                purchaseOrderRepository.findAllById(poIds).forEach(po -> poById.put(po.getId(), po));
            } catch (Exception e) {
                log.warn("批量加载 PO 失败 (businessSummary 退化为 fallback): {}", e.getMessage());
            }
        }
        Map<String, SalesOrder> soById = loadSalesOrders(soIds);
        Map<String, com.cretas.aims.entity.factory.FactoryStocktake> stocktakeById = loadStocktakes(stocktakeIds);

        // 3b. 用户名 hydrate (initiatedBy)
        Map<Long, String> usernameById = new HashMap<>();
        Set<Long> initiatorIds = new HashSet<>();
        for (ApprovalWorkflowInstance inst : instances.getContent()) {
            if (inst.getInitiatedBy() != null) initiatorIds.add(inst.getInitiatedBy());
        }
        if (!initiatorIds.isEmpty()) {
            try {
                // SEC-APPROVAL-NODE-1201 R3: 仅取发起人显示名, 不参与权限判断; 编号来自本厂审批实例
                // B672 r2: 与 AI 工具 approval_pending_query 同一查询, 只认本厂账号 (别厂同号不显示名字);
                // 这也是该工具发起人姓名在 App 里的开放读面 (GatedDataToolAiPathPermissionTest 按方法比对)
                userRepository.findByFactoryIdAndIdIn(factoryId, initiatorIds).forEach(
                        u -> usernameById.put(u.getId(), u.getUsername()));
            } catch (Exception e) {
                log.warn("批量加载 initiator username 失败: {}", e.getMessage());
            }
        }

        // 3c. workflow nodes hydrate (currentNodeLabel) — 缓存按 workflowId
        Map<String, Map<String, ApprovalWorkflowNode>> wfNodesCache = new HashMap<>();

        // 3d. 仓库名 hydrate — 调拨摘要不能把 UUID 甩给审批人
        Map<String, String> warehouseNameById = loadWarehouseNames(factoryId);

        Map<String, Map<String, Object>> corrById = correctionSummaries(factoryId, instances.getContent());

        boolean canViewPrices = !poIds.isEmpty() && priceVisibility != null
                && priceVisibility.canView(user, com.cretas.aims.security.PriceSensitive.PURCHASE_PRICE);
        // 4. 构造 final DTO list
        List<WorkflowInstancePendingDTO> dtos = new ArrayList<>();
        for (ApprovalWorkflowInstance inst : instances.getContent()) {
            WorkflowInstancePendingDTO dto = partial.get(inst.getId());

            Map<String, ApprovalWorkflowNode> byId = inst.getCurrentNodeIds() == null
                    || inst.getCurrentNodeIds().isEmpty() ? Map.of()
                    : wfNodesCache.computeIfAbsent(inst.getWorkflowId(), wid -> loadNodes(factoryId, wid));
            boolean purchase = "PURCHASE_ORDER".equals(inst.getModuleCode());
            boolean show = purchase && ApprovalNodeAccess.showPurchaseAmounts(inst,
                    factoryId.equals(user.getFactoryId()) ? user.getId() : null, userRole,
                    canViewPrices, wfNodesCache, approvalWorkflowService);
            dto.setBusinessSummary(buildBusinessSummary(inst, poById, soById, warehouseNameById, stocktakeById, show, corrById));
            if (purchase && !show) {
                dto.setBusinessSummary(dto.getBusinessSummary() + " 按权限不显示");
            }

            // M-12: 除了那句拼好的摘要, 再把单号/金额/往来单位**分开**下发。
            // 前端要拆成三列(金额得能右对齐+排序), ⛔ 不许它从 businessSummary 正则反解。
            fillStructuredBusinessFields(dto, inst, poById, soById, stocktakeById, warehouseNameById, show);
            fillReportCorrectionDetails(dto, inst, factoryId, corrById);

            // currentNodeId + label
            if (inst.getCurrentNodeIds() != null && !inst.getCurrentNodeIds().isEmpty()) {
                String nodeId = inst.getCurrentNodeIds().get(0);
                dto.setCurrentNodeId(nodeId);

                ApprovalWorkflowNode node = byId.get(nodeId);
                if (node != null) {
                    dto.setCurrentNodeLabel(node.getLabel() != null
                            ? node.getLabel() : node.getId());
                    Object configuredRoles = node.getConfig() == null
                            ? null : node.getConfig().get("approverRoles");
                    if (configuredRoles instanceof Iterable<?> iterable) {
                        List<String> approverRoles = new ArrayList<>();
                        iterable.forEach(value -> approverRoles.add(String.valueOf(value)));
                        dto.setApproverRoles(approverRoles);
                    }
                }
            }

            // 业务类型中文名 — 解析不出时留 null 由前端兜底, 后端不编造
            if (oaModuleLabelResolver != null) {
                dto.setModuleLabel(oaModuleLabelResolver.resolve(
                        inst.getModuleCode(), inst.getContextJson()));
            }

            // initiated by
            // 判据用 initiatedBy 而非 username 是否为空: 用户被删同样会让 username 为空,
            // 那种情况该显示「—」, 不是「系统自动发起」。
            dto.setSystemInitiated(inst.getInitiatedBy() == null);
            if (inst.getInitiatedBy() != null) {
                dto.setInitiatedByUsername(usernameById.get(inst.getInitiatedBy()));
            }

            dtos.add(dto);
        }

        if (scan) {
            boolean truncated = warnIfScanTruncated("pending", instances);
            return ApiResponse.success(sliceFiltered(
                    applyTextFilters(dtos, keyword, approverRole, initiator), page, size, truncated));
        }
        PageResponse<WorkflowInstancePendingDTO> response = PageResponse.of(
                dtos, page, size, instances.getTotalElements());
        return ApiResponse.success(response);
    }

    /** 兼容旧调用点 (无附加筛选)。 */
    public ApiResponse<PageResponse<WorkflowInstancePendingDTO>> getPendingForUser(
            String factoryId, String authorization, String moduleCode, int page, int size) {
        return getPendingForUser(factoryId, authorization, moduleCode, null, null, null, page, size);
    }

    // ───── 筛选 (G9, 2026-11-18) ─────
    // 筛选是后端真实过滤 (不是前端本地筛): 先扫描最多 FILTER_SCAN_CAP 条再筛再分页,
    // 否则「第 1 页 20 条里本地筛」会漏掉其它页的命中。超过上限只告警, 不静默当全量。
    private static final int FILTER_SCAN_CAP = 2000;

    /** 一次批量取出本批实例的报工修正审批摘要, 避免带筛选扫描 2000 条时逐条查库 (M4)。 */
    private Map<String, Map<String, Object>> correctionSummaries(
            String factoryId, List<ApprovalWorkflowInstance> instances) {
        if (productionReportCorrectionService == null) return Map.of();
        Set<String> ids = new HashSet<>();
        for (ApprovalWorkflowInstance i : instances) {
            if ("PRODUCTION_REPORT_CORRECTION".equals(i.getModuleCode()) && i.getBusinessEntityId() != null) {
                ids.add(i.getBusinessEntityId());
            }
        }
        if (ids.isEmpty()) return Map.of();
        Map<String, Map<String, Object>> m = productionReportCorrectionService.approvalSummaries(factoryId, ids);
        return m == null ? Map.of() : m;
    }

    /** 批量结果里没有就退回逐条查 (保持旧行为: 记录不存在照旧抛 404)。 */
    private Map<String, Object> correctionSummary(
            String factoryId, String id, Map<String, Map<String, Object>> corrById) {
        Map<String, Object> hit = corrById == null ? null : corrById.get(id);
        return hit != null ? hit : productionReportCorrectionService.approvalSummary(factoryId, id);
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    private static boolean hasTextFilter(String keyword, String approverRole, String initiator) {
        return hasText(keyword) || hasText(approverRole) || hasText(initiator);
    }

    /** 扫描是否被上限截断; 截断时除了服务端告警, 还要在响应里标 truncated, 让前端提示「仅在最近 N 条中筛选」。 */
    private boolean warnIfScanTruncated(String view, Page<?> scanned) {
        if (scanned.getTotalElements() > FILTER_SCAN_CAP) {
            log.warn("OA {} 带筛选只扫描前 {} 条, 实际共 {} 条, 结果可能不全",
                    view, FILTER_SCAN_CAP, scanned.getTotalElements());
            return true;
        }
        return false;
    }

    private static boolean containsIgnoreCase(String hay, String needle) {
        return hay != null && hay.toLowerCase(java.util.Locale.ROOT)
                .contains(needle.trim().toLowerCase(java.util.Locale.ROOT));
    }

    static List<WorkflowInstancePendingDTO> applyTextFilters(
            List<WorkflowInstancePendingDTO> in, String keyword, String approverRole, String initiator) {
        List<WorkflowInstancePendingDTO> out = new ArrayList<>();
        for (WorkflowInstancePendingDTO d : in) {
            if (hasText(approverRole)
                    && (d.getApproverRoles() == null || !d.getApproverRoles().contains(approverRole.trim()))) {
                continue;
            }
            if (hasText(initiator) && !containsIgnoreCase(d.getInitiatedByUsername(), initiator)) {
                continue;
            }
            if (hasText(keyword)
                    && !(containsIgnoreCase(d.getBusinessSummary(), keyword)
                    || containsIgnoreCase(d.getBusinessCode(), keyword)
                    || containsIgnoreCase(d.getBusinessEntityId(), keyword)
                    || containsIgnoreCase(d.getCounterpartyName(), keyword)
                    || containsIgnoreCase(d.getModuleLabel(), keyword)
                    || containsIgnoreCase(d.getCurrentNodeLabel(), keyword)
                    || containsIgnoreCase(d.getInitiatedByUsername(), keyword))) {
                continue;
            }
            out.add(d);
        }
        return out;
    }

    static PageResponse<WorkflowInstancePendingDTO> sliceFiltered(
            List<WorkflowInstancePendingDTO> filtered, int page, int size) {
        return sliceFiltered(filtered, page, size, false);
    }

    static PageResponse<WorkflowInstancePendingDTO> sliceFiltered(
            List<WorkflowInstancePendingDTO> filtered, int page, int size, boolean truncated) {
        int total = filtered.size();
        int from = (int) Math.min((long) (page - 1) * size, total);
        int to = Math.min(from + size, total);
        PageResponse<WorkflowInstancePendingDTO> r =
                PageResponse.of(new ArrayList<>(filtered.subList(from, to)), page, size, (long) total);
        if (truncated) {
            r.setTruncated(true);
            r.setScanLimit(FILTER_SCAN_CAP);
        }
        return r;
    }

    /** 个人视图 (我发起/已处理/抄送我) 的统一筛选分页: 无筛选走原分页, 有筛选先扫描再筛再分页。 */
    private ApiResponse<PageResponse<WorkflowInstancePendingDTO>> personalView(
            String view, int page, int size,
            String moduleCode, String keyword, String approverRole, String initiator,
            java.util.function.Function<Pageable, Page<ApprovalWorkflowInstance>> fetch,
            java.util.function.Function<List<ApprovalWorkflowInstance>, List<WorkflowInstancePendingDTO>> hydrate) {
        boolean scan = hasText(moduleCode) || hasTextFilter(keyword, approverRole, initiator);
        if (!scan) {
            Page<ApprovalWorkflowInstance> instances = fetch.apply(PageRequest.of(page - 1, size));
            return ApiResponse.success(PageResponse.of(
                    hydrate.apply(instances.getContent()), page, size, instances.getTotalElements()));
        }
        Page<ApprovalWorkflowInstance> scanned = fetch.apply(PageRequest.of(0, FILTER_SCAN_CAP));
        boolean truncated = warnIfScanTruncated(view, scanned);
        List<ApprovalWorkflowInstance> content = scanned.getContent();
        if (hasText(moduleCode)) {
            content = content.stream()
                    .filter(i -> moduleCode.trim().equals(i.getModuleCode()))
                    .toList();
        }
        return ApiResponse.success(sliceFiltered(
                applyTextFilters(hydrate.apply(content), keyword, approverRole, initiator), page, size, truncated));
    }

    /**
     * Unified OA action boundary.  Business detail pages are read-only; they link here
     * instead of maintaining a second approve/reject state machine.
     */
    @PostMapping("/{instanceId}/actions")
    @Operation(summary = "在 OA 审批中心处理当前节点")
    public ApiResponse<Map<String, Object>> executeAction(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String instanceId,
            @RequestHeader("Authorization") String authorization,
            @RequestBody WorkflowActionRequest request) {
        User user = resolveCurrentUser(factoryId, authorization);
        if (user == null) throw new BusinessException(401, "未授权 — JWT 解析失败");
        ApprovalWorkflowInstance instance = workflowEngine.getInstance(factoryId, instanceId)
                .orElseThrow(() -> new BusinessException(404, "OA 审批实例不存在"));
        if (request == null || request.idempotencyKey() == null || request.idempotencyKey().isBlank()) {
            throw new BusinessException(400, "OA 审批动作缺少幂等键")
                    .withCode("OA_IDEMPOTENCY_KEY_REQUIRED").withHintTarget("idempotencyKey");
        }
        if (request.idempotencyKey().length() > 128) {
            throw new BusinessException(400, "OA 审批幂等键不能超过 128 个字符")
                    .withCode("OA_IDEMPOTENCY_KEY_TOO_LONG").withHintTarget("idempotencyKey");
        }
        if (request.expectedNodeId() == null || request.expectedNodeId().isBlank()) {
            throw new BusinessException(400, "OA 审批动作缺少预期节点")
                    .withCode("OA_EXPECTED_NODE_REQUIRED").withHintTarget("expectedNodeId");
        }
        if (instance.getStatus() == ApprovalWorkflowInstance.InstanceStatus.RUNNING
                && (instance.getCurrentNodeIds() == null
                || !instance.getCurrentNodeIds().contains(request.expectedNodeId()))) {
            throw new BusinessException(409, "审批节点已变化，请刷新待办后重试")
                    .withCode("OA_TASK_NODE_CHANGED");
        }
        if (instance.getStatus() == ApprovalWorkflowInstance.InstanceStatus.RUNNING
                && !workflowEngine.canTransition(instance, user)) {
            // 审批权限码 (如盘点差异审批) 只管「能不能批」; OA 流程里谁处理哪个节点仍由审批流模板决定。
            // 给新岗位授了审批权限后, 还要把它加进审批流模板的这个节点 (#1580 复核 2)。
            throw new BusinessException(403, "您不属于当前审批节点的处理角色")
                    .withCode("OA_TASK_FORBIDDEN")
                    .withHint("请工厂管理员在审批流模板里把你的岗位加入当前审批节点; 只在「谁能审批」里授权还不够");
        }
        HistoryAction action;
        try {
            action = HistoryAction.valueOf(request.action().trim().toUpperCase());
        } catch (Exception invalid) {
            throw new BusinessException(400, "不支持的审批动作").withHintTarget("action");
        }
        if (action != HistoryAction.APPROVE && action != HistoryAction.REJECT) {
            throw new BusinessException(400, "当前入口只支持审批通过或驳回")
                    .withHintTarget("action");
        }
        if (oaActionIdempotencyService == null) {
            throw new BusinessException(503, "OA 审批幂等服务暂不可用，请稍后重试")
                    .withCode("OA_IDEMPOTENCY_SERVICE_UNAVAILABLE");
        }
        OaActionIdempotencyService.ActionContext actionContext =
                new OaActionIdempotencyService.ActionContext(
                        factoryId,
                        instanceId,
                        request.idempotencyKey(),
                        request.expectedNodeId(),
                        action.name(),
                        user.getId(),
                        user.getRoleCode(),
                        request.notes());
        Map<String, Object> result = oaActionIdempotencyService.execute(
                actionContext,
                () -> executeDomainAction(factoryId, instanceId, instance, user, action, request.notes(),
                        request.expectedNodeId()));
        return ApiResponse.success(result);
    }

    /**
     * Isolated demonstration approval boundary. This is intentionally a
     * separate path: the normal OA action remains subject to self-approval
     * policy, while this marked, single-tenant demo flow may self-approve.
     */
    @PostMapping("/{instanceId}/demo-actions")
    @Operation(summary = "F006 演示审批通过（专用入口）")
    public ApiResponse<Map<String, Object>> executeDemoAction(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String instanceId,
            @RequestHeader("Authorization") String authorization,
            @RequestBody WorkflowActionRequest request) {
        User user = resolveCurrentUser(factoryId, authorization);
        if (user == null) {
            throw new BusinessException(401, "未授权 — JWT 解析失败");
        }
        if (!demoSandboxNodeEnabled) {
            throw new BusinessException(403, "演示审批隔离 Node 未启用")
                    .withCode("F006_DEMO_SANDBOX_DISABLED");
        }
        if (!Long.valueOf(demoActorId).equals(user.getId())) {
            throw new BusinessException(403, "演示审批仅限绑定演示账号")
                    .withCode("F006_DEMO_ACTOR_REQUIRED");
        }
        if (!demoFactoryId.equals(factoryId) || !demoFactoryId.equals(user.getFactoryId())) {
            throw new BusinessException(403, "演示审批仅限当前隔离沙盒工厂")
                    .withCode("F006_DEMO_TENANT_REQUIRED");
        }
        if (!"factory_super_admin".equals(user.getRoleCode())) {
            throw new BusinessException(403, "演示审批仅限工厂超级管理员")
                    .withCode("F006_DEMO_ROLE_REQUIRED");
        }
        if (request == null || request.action() == null
                || !"APPROVE".equalsIgnoreCase(request.action().trim())) {
            throw new BusinessException(400, "演示审批入口只支持通过")
                    .withCode("F006_DEMO_APPROVE_ONLY").withHintTarget("action");
        }
        if (request.idempotencyKey() == null || request.idempotencyKey().isBlank()) {
            throw new BusinessException(400, "OA 审批动作缺少幂等键")
                    .withCode("OA_IDEMPOTENCY_KEY_REQUIRED").withHintTarget("idempotencyKey");
        }
        if (request.idempotencyKey().length() > 128) {
            throw new BusinessException(400, "OA 审批幂等键不能超过 128 个字符")
                    .withCode("OA_IDEMPOTENCY_KEY_TOO_LONG").withHintTarget("idempotencyKey");
        }
        if (request.expectedNodeId() == null || request.expectedNodeId().isBlank()) {
            throw new BusinessException(400, "OA 审批动作缺少预期节点")
                    .withCode("OA_EXPECTED_NODE_REQUIRED").withHintTarget("expectedNodeId");
        }
        ApprovalWorkflowInstance instance = workflowEngine.getInstance(factoryId, instanceId)
                .orElseThrow(() -> new BusinessException(404, "OA 审批实例不存在"));
        if (!"PURCHASE_ORDER".equals(instance.getModuleCode())) {
            throw new BusinessException(400, "演示审批实例必须是采购订单")
                    .withCode("F006_DEMO_PURCHASE_REQUIRED");
        }
        if (instance.getStatus() == ApprovalWorkflowInstance.InstanceStatus.RUNNING
                && (instance.getCurrentNodeIds() == null
                || instance.getCurrentNodeIds().isEmpty()
                || !request.expectedNodeId().equals(instance.getCurrentNodeIds().get(0)))) {
            throw new BusinessException(409, "审批节点已变化，请刷新待办后重试")
                    .withCode("OA_TASK_NODE_CHANGED");
        }
        if (instance.getStatus() == ApprovalWorkflowInstance.InstanceStatus.RUNNING
                && !workflowEngine.canTransition(instance, user)) {
            // 审批权限码 (如盘点差异审批) 只管「能不能批」; OA 流程里谁处理哪个节点仍由审批流模板决定。
            // 给新岗位授了审批权限后, 还要把它加进审批流模板的这个节点 (#1580 复核 2)。
            throw new BusinessException(403, "您不属于当前审批节点的处理角色")
                    .withCode("OA_TASK_FORBIDDEN")
                    .withHint("请工厂管理员在审批流模板里把你的岗位加入当前审批节点; 只在「谁能审批」里授权还不够");
        }
        if (purchaseOrderRepository == null) {
            throw new BusinessException(503, "演示订单校验服务不可用")
                    .withCode("F006_DEMO_ORDER_VALIDATION_UNAVAILABLE");
        }
        PurchaseOrder order = purchaseOrderRepository
                .findByIdAndFactoryId(instance.getBusinessEntityId(), factoryId)
                .orElseThrow(() -> new BusinessException(404, "演示采购订单不存在"));
        if (!factoryId.equals(order.getFactoryId())
                || !user.getId().equals(order.getCreatedBy())
                || order.getRemark() == null
                || !order.getRemark().startsWith("DEMO-" + factoryId + "-FLOW-20261105")) {
            throw new BusinessException(403, "采购单不是当前工厂的演示订单")
                    .withCode("F006_DEMO_MARKER_REQUIRED");
        }
        if (oaActionIdempotencyService == null) {
            throw new BusinessException(503, "OA 审批幂等服务暂不可用，请稍后重试")
                    .withCode("OA_IDEMPOTENCY_SERVICE_UNAVAILABLE");
        }
        OaActionIdempotencyService.ActionContext actionContext =
                new OaActionIdempotencyService.ActionContext(
                        factoryId, instanceId, request.idempotencyKey(), request.expectedNodeId(),
                        HistoryAction.APPROVE.name(), user.getId(), user.getRoleCode(), request.notes());
        Map<String, Object> result = oaActionIdempotencyService.execute(
                actionContext,
                () -> executeDemoDomainAction(factoryId, instanceId, instance, user,
                        request.expectedNodeId(), request.notes()));
        return ApiResponse.success(result);
    }

    private Map<String, Object> executeDemoDomainAction(
            String factoryId,
            String instanceId,
            ApprovalWorkflowInstance instance,
            User user,
            String expectedNodeId,
            String notes) {
        PurchaseOrder order = purchaseService.applyDemoApproveAction(
                factoryId,
                instance.getBusinessEntityId(),
                instanceId,
                user.getId(),
                user.getRoleCode(),
                expectedNodeId,
                HistoryAction.APPROVE,
                notes);
        ApprovalWorkflowInstance updated = workflowEngine.getLatestInstance(
                factoryId, instance.getModuleCode(), instance.getBusinessEntityId())
                .orElse(instance);
        return Map.of(
                "instanceId", updated.getId(),
                "workflowStatus", updated.getStatus().name(),
                "businessEntityId", order.getId(),
                "businessStatus", order.getStatus().name());
    }

    private Map<String, Object> executeDomainAction(
            String factoryId,
            String instanceId,
            ApprovalWorkflowInstance instance,
            User user,
            HistoryAction action,
            String notes,
            String expectedNodeId) {
        String businessEntityId;
        String businessStatus;
        Map<String, Object> extra = null;
        // SEC-APPROVAL-NODE-1201 R1: 上面 executeAction 里的节点核对在业务单锁外, 只是快速失败。
        // 两人并发批同一节点 a1 时, 后到的人拿到锁时实例已推进到 a2; 若他对 a2 也有权限, 旧路径会把 a2
        // 一起批掉。采购/销售/调拨/盘点/报工修正都走 applyWorkflowActionAtNode (采购/销售与 AI 审批工具同一个方法):
        // 锁住业务单 (报工修正锁原报工行) 后由引擎
        // transitionNode(…, expectedNodeId) 再核对, 节点已变 409 OA_TASK_NODE_CHANGED, 已结束 409
        // OA_TASK_ALREADY_ENDED (规则只在业务服务 + 引擎里一份, 这里不另写)。
        if ("PURCHASE_ORDER".equals(instance.getModuleCode())) {
            PurchaseOrder order = purchaseService.applyWorkflowActionAtNode(
                    factoryId,
                    instance.getBusinessEntityId(),
                    instanceId,
                    user.getId(),
                    user.getRoleCode(),
                    expectedNodeId,
                    action,
                    notes);
            businessEntityId = order.getId();
            businessStatus = order.getStatus().name();
        } else if ("SALES_ORDER".equals(instance.getModuleCode())) {
            SalesOrder order = salesService.applyWorkflowActionAtNode(
                    factoryId,
                    instance.getBusinessEntityId(),
                    instanceId,
                    user.getId(),
                    user.getRoleCode(),
                    expectedNodeId,
                    action,
                    notes);
            businessEntityId = order.getId();
            businessStatus = order.getStatus().name();
        } else if ("INVENTORY_TRANSFER".equals(instance.getModuleCode())) {
            com.cretas.aims.entity.inventory.InternalTransfer transfer =
                    transferService.applyWorkflowActionAtNode(
                            factoryId,
                            instance.getBusinessEntityId(),
                            instanceId,
                            user.getId(),
                            user.getRoleCode(),
                            expectedNodeId,
                            action,
                            notes);
            businessEntityId = transfer.getId();
            businessStatus = transfer.getStatus().name();
        } else if ("INVENTORY_ADJUSTMENT".equals(instance.getModuleCode())
                && instance.getBusinessEntityId() != null && instance.getBusinessEntityId().startsWith("FC-")
                && "FINISHED_COST_ADJUSTMENT".equals(instance.getContextJson().get("requestType"))) {
            finishedCosts.decide(instance,user.getId(),action,user.getRoleCode(),notes,expectedNodeId);
            businessEntityId = instance.getBusinessEntityId();
            businessStatus = workflowEngine.getInstance(factoryId,instanceId).orElseThrow().getStatus().name();
        } else if ("INVENTORY_ADJUSTMENT".equals(instance.getModuleCode())
                && instance.getBusinessEntityId() != null && instance.getBusinessEntityId().startsWith("SC-")
                && "SEMI_COST_ADJUSTMENT".equals(instance.getContextJson().get("requestType"))) {
            if (user.getId().equals(instance.getInitiatedBy())) {
                throw new BusinessException(403, com.cretas.aims.i18n.ErrorMessages.text("semiCost.denied"))
                        .withCode("SEMI_COST_SELF_APPROVAL");
            }
            String entry = instance.getBusinessEntityId();
            var decision = workflowEngine.transitionNode(instanceId, user.getId(), user.getRoleCode(),
                    action, notes, expectedNodeId);
            businessEntityId = instance.getBusinessEntityId();
            businessStatus = decision.getStatus().name();
            if ("APPROVED".equals(businessStatus)) {
                semiCosts.approve(factoryId,entry,instanceId,instance.getInitiatedBy(),user.getId());
            }
        } else if ("INVENTORY_ADJUSTMENT".equals(instance.getModuleCode())) {
            com.cretas.aims.entity.factory.FactoryStocktake stocktake = stocktakeService.applyWorkflowActionAtNode(
                    factoryId, instance.getBusinessEntityId(), instanceId, user.getId(), user.getRoleCode(),
                    expectedNodeId, action, notes);
            businessEntityId = stocktake.getId();
            businessStatus = stocktake.getStatus().name();
        } else if ("BUDGET".equals(instance.getModuleCode())) {
            // 🔒 APPROVE 走月度关账(期间转 CLOSED + 库存台账快照 + 凭证进 20 天调整窗口)。
            // 此前 BUDGET 没有分支, 待办里只能看不能点 —— 那其实忠实反映了当时的现状:
            // OA 实例是孤儿, requestClose 启动它但批不批都不影响期间。
            if (accountingPeriodService == null) {
                throw new BusinessException(503, "会计期间服务暂不可用，请稍后重试")
                        .withCode("OA_ACCOUNTING_PERIOD_SERVICE_UNAVAILABLE");
            }
            com.cretas.aims.entity.finance.AccountingPeriod period =
                    accountingPeriodService.applyWorkflowAction(
                            factoryId, instance.getBusinessEntityId(),
                            user.getId(), action, notes);
            businessEntityId = period.getId();
            businessStatus = period.getStatus().name();
        } else if ("PRODUCTION_REPORT_CORRECTION".equals(instance.getModuleCode())) {
            if (productionReportCorrectionService == null) {
                throw new BusinessException(503, "报工修正服务暂不可用，请稍后重试")
                        .withCode("OA_REPORT_CORRECTION_SERVICE_UNAVAILABLE");
            }
            com.cretas.aims.dto.production.ProductionReportCorrectionDTO correction =
                    productionReportCorrectionService.applyWorkflowActionAtNode(
                            factoryId, instance.getBusinessEntityId(), instanceId,
                            user.getId(), user.getRoleCode(), expectedNodeId, action, notes);
            businessEntityId = correction.getId();
            businessStatus = correction.getStatus();
        } else if ("FORCE_INSERT".equals(instance.getModuleCode())) {
            if (urgentInsertService == null) {
                throw new BusinessException(503, "插单服务暂不可用，请稍后重试")
                        .withCode("OA_URGENT_INSERT_SERVICE_UNAVAILABLE");
            }
            com.cretas.aims.dto.production.ProductionPlanDTO plan = urgentInsertService.applyWorkflowAction(
                    factoryId, instance.getBusinessEntityId(), instanceId,
                    user.getId(), user.getRoleCode(), expectedNodeId, action, notes);
            businessEntityId = instance.getBusinessEntityId();
            businessStatus = plan.getApprovalStatus() != null ? String.valueOf(plan.getApprovalStatus())
                    : plan.getStatus() == null ? "UNKNOWN" : String.valueOf(plan.getStatus());
            // 批准走完画布那一刻才真正排入: 把排进哪条线、哪天、挤了谁带回给审批人 (之前被这里丢掉了)
            extra = new java.util.LinkedHashMap<>();
            if (plan.getScheduleOutcome() != null) {
                extra.put("scheduleOutcome", jsonSafe(plan.getScheduleOutcome()));
                extra.put("productionLineId", plan.getSuggestedProductionLineId());
                extra.put("productionLineName", plan.getSuggestedProductionLineName());
                extra.put("planNumber", plan.getPlanNumber());
                extra.put("uncheckedWarnings", jsonSafe(plan.getUncheckedWarnings()));
            }
        } else {
            throw new BusinessException(422, "该业务域尚未迁移到统一 OA 动作适配器")
                    .withCode("OA_DOMAIN_ADAPTER_REQUIRED");
        }
        ApprovalWorkflowInstance updated = workflowEngine.getLatestInstance(
                factoryId, instance.getModuleCode(), instance.getBusinessEntityId())
                .orElse(instance);
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("instanceId", updated.getId());
        result.put("workflowStatus", updated.getStatus().name());
        result.put("businessEntityId", businessEntityId);
        result.put("businessStatus", businessStatus);
        if (extra != null) {
            extra.values().removeIf(java.util.Objects::isNull);
            result.putAll(extra);
        }
        return result;
    }

    /**
     * 动作结果会原样写进幂等账本的 JSON 列, 那里的序列化器不一定认 java.time —— 日期一律转成 ISO 字符串,
     * 否则「审批已通过但账本写不进去」会把整次审批回滚。
     */
    static Object jsonSafe(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            map.forEach((k, v) -> out.put(String.valueOf(k), jsonSafe(v)));
            return out;
        }
        if (value instanceof java.util.Collection<?> items) {
            return items.stream().map(WorkflowInstanceController::jsonSafe).collect(java.util.stream.Collectors.toList());
        }
        if (value instanceof java.time.temporal.TemporalAccessor || value instanceof java.time.Duration) {
            return value.toString();
        }
        return value;
    }

    public record WorkflowActionRequest(
            String action,
            String notes,
            String idempotencyKey,
            String expectedNodeId) {}

    /**
     * Sprint 5 Track A — "我创建的工作流" 列表 (personal view).
     *
     * <p>HJ ERP 工作流 6 sub-menu 之一. 列出当前 user 作为 initiator 的 workflow
     * 实例 (跨 status 跨 module). 用户可看自己起的 RUNNING / APPROVED / REJECTED /
     * CANCELLED 全状态历史. UI 按 status 显示不同 tag.
     *
     * <p>差异 vs {@code /pending}: pending 按 role 过滤 (审批人视角); my-created 按
     * initiator 过滤 (发起人视角). 同一 user 可能同时是 initiator + approver.
     *
     * @param factoryId 工厂 id
     * @param authorization Bearer JWT
     * @param page 1-based 页码
     * @param size 默认 20, 上限 100
     * @return Page of WorkflowInstancePendingDTO (复用 DTO, status/completedAt 后续 phase 扩)
     * @since 2026-05-19 (Sprint 5 Track A — C-MENU-PERSONAL-VIEW)
     */
    @GetMapping("/my-created")
    @Operation(summary = "我创建的工作流 — Sprint 5 Track A personal view")
    public ApiResponse<PageResponse<WorkflowInstancePendingDTO>> getMyCreated(
            @PathVariable @NotBlank String factoryId,
            @RequestHeader("Authorization") String authorization,
            @RequestParam(required = false) String moduleCode,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String approverRole,
            @RequestParam(required = false) String initiator,
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {

        User user = resolveCurrentUser(factoryId, authorization);
        if (user == null) {
            throw new BusinessException(401, "未授权 — JWT 解析失败");
        }

        return personalView("my-created", page, size, moduleCode, keyword, approverRole, initiator,
                pageable -> workflowEngine.findCreatedBy(factoryId, user.getId(), pageable),
                content -> hydrateInstances(factoryId, content, user));
    }

    /** 兼容旧调用点 (无附加筛选)。 */
    public ApiResponse<PageResponse<WorkflowInstancePendingDTO>> getMyCreated(
            String factoryId, String authorization, int page, int size) {
        return getMyCreated(factoryId, authorization, null, null, null, null, page, size);
    }

    /**
     * Sprint 5 Track A — "我参与的工作流" 列表 (personal view).
     *
     * <p>HJ ERP 工作流 6 sub-menu 之一. 列出当前 user 发起或作为 actor 处理过的 workflow
     * 实例 (通过 ApprovalHistory). distinct 因同一 user 可能多次操作同一实例.
     *
     * <p>差异 vs {@code /my-created}: my-created 只按 initiator 过滤; my-participated
     * 同时包含我发起及我作为 actor 处理过的实例 (含已完成).
     *
     * @param factoryId 工厂 id
     * @param authorization Bearer JWT
     * @param page 1-based 页码
     * @param size 默认 20, 上限 100
     * @return Page of WorkflowInstancePendingDTO
     * @since 2026-05-19 (Sprint 5 Track A — C-MENU-PERSONAL-VIEW)
     */
    @GetMapping("/my-participated")
    @Operation(summary = "我参与的工作流 — Sprint 5 Track A personal view")
    public ApiResponse<PageResponse<WorkflowInstancePendingDTO>> getMyParticipated(
            @PathVariable @NotBlank String factoryId,
            @RequestHeader("Authorization") String authorization,
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {

        User user = resolveCurrentUser(factoryId, authorization);
        if (user == null) {
            throw new BusinessException(401, "未授权 — JWT 解析失败");
        }

        Pageable pageable = PageRequest.of(page - 1, size);
        Page<ApprovalWorkflowInstance> instances = workflowEngine.findParticipatedBy(
                factoryId, user.getId(), pageable);

        List<WorkflowInstancePendingDTO> dtos = hydrateInstances(factoryId, instances.getContent(), user);

        PageResponse<WorkflowInstancePendingDTO> response = PageResponse.of(
                dtos, page, size, instances.getTotalElements());
        return ApiResponse.success(response);
    }

    /** Personal OA "已处理": only instances on which the current user acted. */
    @GetMapping("/acted")
    @Operation(summary = "已处理审批 — 当前用户实际执行过审批动作的实例")
    public ApiResponse<PageResponse<WorkflowInstancePendingDTO>> getActed(
            @PathVariable @NotBlank String factoryId,
            @RequestHeader("Authorization") String authorization,
            @RequestParam(required = false) String moduleCode,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String approverRole,
            @RequestParam(required = false) String initiator,
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        User user = resolveCurrentUser(factoryId, authorization);
        if (user == null) {
            throw new BusinessException(401, "未授权 — JWT 解析失败");
        }
        return personalView("acted", page, size, moduleCode, keyword, approverRole, initiator,
                pageable -> workflowEngine.findActedBy(factoryId, user.getId(), pageable),
                content -> hydrateInstances(factoryId, content, user));
    }

    /** 兼容旧调用点 (无附加筛选)。 */
    public ApiResponse<PageResponse<WorkflowInstancePendingDTO>> getActed(
            String factoryId, String authorization, int page, int size) {
        return getActed(factoryId, authorization, null, null, null, null, page, size);
    }

    /**
     * Personal OA "抄送我的". The read model is derived from persisted notify-node
     * history and the node's explicit recipients/notifyRoles configuration.
     */
    @GetMapping("/copied")
    @Operation(summary = "抄送我的 — 通知节点按用户或角色匹配的审批实例")
    public ApiResponse<PageResponse<WorkflowInstancePendingDTO>> getCopied(
            @PathVariable @NotBlank String factoryId,
            @RequestHeader("Authorization") String authorization,
            @RequestParam(required = false) String moduleCode,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String approverRole,
            @RequestParam(required = false) String initiator,
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        User user = resolveCurrentUser(factoryId, authorization);
        if (user == null) {
            throw new BusinessException(401, "未授权 — JWT 解析失败");
        }
        String role = user.getRoleCode() == null ? "" : user.getRoleCode();
        return personalView("copied", page, size, moduleCode, keyword, approverRole, initiator,
                pageable -> workflowEngine.findCopiedTo(factoryId, user.getId(), role, pageable),
                content -> hydrateInstances(factoryId, content, user));
    }

    /** 兼容旧调用点 (无附加筛选)。 */
    public ApiResponse<PageResponse<WorkflowInstancePendingDTO>> getCopied(
            String factoryId, String authorization, int page, int size) {
        return getCopied(factoryId, authorization, null, null, null, null, page, size);
    }

    /**
     * Sprint 6 W1-B — "工作流处理" admin view (super-admin only).
     *
     * <p>HJ ERP 工作流 6 sub-menu 之一. 列出当前 factory 下所有 RUNNING workflow
     * 实例 — 跨 module 跨 initiator 跨 role. 给 super-admin / platform_admin 看全局
     * 视角, 用于排查卡住的流程、跨部门协调、bulk admin 操作 (W4+ 加 force-cancel /
     * delegate).
     *
     * <p>差异 vs {@code /pending} (按 role 过滤) / {@code /my-created} (按 initiator
     * 过滤) / {@code /my-participated} (按 actor 过滤): 此 endpoint <b>无过滤</b>,
     * 返 factory 下全部 RUNNING. 因此必须用 {@code @RequireRole} 守门.
     *
     * <p>RBAC: 仅 {@code factory_super_admin} 和 {@code platform_admin} 可访问.
     * 普通审批角色 (finance_manager / quality_manager / ...) 应去 {@code /pending}.
     *
     * @param factoryId 工厂 id
     * @param authorization Bearer JWT (用于 hydrateInstances, 不做 user-level 过滤)
     * @param page 1-based 页码
     * @param size 默认 20, 上限 100
     * @return Page of RUNNING WorkflowInstancePendingDTO
     * @since 2026-05-19 (Sprint 6 W1-B)
     */
    @GetMapping("/admin-running")
    @RequireRole({"factory_super_admin", "platform_admin"})
    @Operation(summary = "工作流处理 admin 全局视图 — Sprint 6 W1-B (super-admin only)")
    public ApiResponse<PageResponse<WorkflowInstancePendingDTO>> getAdminRunning(
            @PathVariable @NotBlank String factoryId,
            @RequestHeader("Authorization") String authorization,
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {

        // resolve user 仅用于审计日志, 不做过滤 (RBAC 在 @RequireRole 拦了非 admin)
        User user = resolveCurrentUser(factoryId, authorization);
        if (user == null) {
            throw new BusinessException(401, "未授权 — JWT 解析失败");
        }
        log.info("admin-running 查询: factoryId={}, admin user={}, page={}, size={}",
                factoryId, user.getUsername(), page, size);

        Pageable pageable = PageRequest.of(page - 1, size);
        Page<ApprovalWorkflowInstance> instances = workflowEngine.listAllRunning(
                factoryId, pageable);

        List<WorkflowInstancePendingDTO> dtos = hydrateInstances(factoryId, instances.getContent(), user);

        PageResponse<WorkflowInstancePendingDTO> response = PageResponse.of(
                dtos, page, size, instances.getTotalElements());
        return ApiResponse.success(response);
    }

    /**
     * 缺陷 27 恢复入口 — 把「绑定的审批流已被改过」而卡死的在途实例作废并按当前定义重开.
     *
     * <p><b>为什么必须有它</b>: 改一次已发布的审批定义, 该链上所有在途单据的
     * 「通过」和「驳回」<b>两条路同时 409</b>({@code WORKFLOW_BOUND_DEFINITION_CHANGED}),
     * 而在此之前产品内没有任何解卡路径 —— LIUSHANMEN 生产上已实证卡死一张真实采购单。
     * 且摘要含节点 {@code position} ⇒ 画布上挪一个节点再保存就会触发, 是日常操作。
     *
     * <p><b>语义是「作废并重开」而不是「重绑」</b>: 审批从头重走一遍, 所以结构上不可能
     * 把已经走过的审批悄悄跳过去。换绑这件事在新实例 contextJson 的
     * {@code approvalRebind} 里留痕(原实例 / 前后摘要 / 丢弃了几条审批 / 操作人 / 原因)。
     *
     * <p>RBAC 与 {@code /admin-running} 同档 — 它就是从那个「卡住的流程」列表点进来的动作。
     *
     * @since 2026-09-01 (缺陷 27)
     */
    @PostMapping("/{instanceId}/restart-binding")
    @RequireRole({"factory_super_admin", "platform_admin"})
    @Operation(summary = "按当前审批流重新发起 — 恢复因定义变更卡死的在途实例 (super-admin only)")
    public ApiResponse<WorkflowInstancePendingDTO> restartBinding(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String instanceId,
            @RequestHeader("Authorization") String authorization,
            @Valid @RequestBody RestartWorkflowBindingRequest request) {
        User user = resolveCurrentUser(factoryId, authorization);
        if (user == null) {
            throw new BusinessException(401, "未授权 — JWT 解析失败");
        }
        // 1551-11: 强制插单的新实例可能在创建时就结束, 要投影回计划与排程, 走插单适配器
        boolean forceInsert = urgentInsertService != null && workflowEngine.getInstance(factoryId, instanceId)
                .map(i -> "FORCE_INSERT".equals(i.getModuleCode())).orElse(false);
        ApprovalWorkflowInstance restarted = forceInsert
                ? urgentInsertService.restartWorkflowBinding(factoryId, instanceId, user.getId(), request.getReason())
                : workflowEngine.restartWithCurrentDefinition(factoryId, instanceId, user.getId(), request.getReason());
        log.warn("按当前审批流重开: factoryId={}, previousInstanceId={}, newInstanceId={}, operator={}",
                factoryId, instanceId, restarted.getId(), user.getUsername());
        List<WorkflowInstancePendingDTO> hydrated = hydrateInstances(factoryId, List.of(restarted), user);
        return ApiResponse.success("已按当前审批流重新发起，请通知审批人重新处理",
                hydrated.isEmpty() ? null : hydrated.get(0));
    }

    // ==================== internal helpers ====================

    /**
     * 批量 hydrate instance → DTO. 抽取自 {@link #getPendingForUser} 给 Sprint 5
     * Track A personal view endpoints 复用 (DRY — 避免 PO/user/node label 重复加载逻辑).
     */
    /**
     * 已办与发起、参与、抄送、管理员视图统一按查看者的采购价权限判定。
     */
    private List<WorkflowInstancePendingDTO> hydrateInstances(
            String factoryId, List<ApprovalWorkflowInstance> instances, User viewer) {
        return hydrateInstances(factoryId, instances, viewer != null && priceVisibility != null
                && priceVisibility.canView(viewer, com.cretas.aims.security.PriceSensitive.PURCHASE));
    }

    /** 没有这个 bean 时一律不给采购金额 (fail closed)。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.security.PriceVisibility priceVisibility;

    private List<WorkflowInstancePendingDTO> hydrateInstances(
            String factoryId, List<ApprovalWorkflowInstance> instances, boolean showPurchaseAmounts) {
        if (instances.isEmpty()) return List.of();

        // 1. 收 PO ids + initiator ids
        Set<String> poIds = new HashSet<>();
        Set<String> soIds = new HashSet<>();
        Set<String> stocktakeIds = new HashSet<>();
        Set<Long> initiatorIds = new HashSet<>();
        for (ApprovalWorkflowInstance inst : instances) {
            if ("PURCHASE_ORDER".equals(inst.getModuleCode()) && inst.getBusinessEntityId() != null) {
                poIds.add(inst.getBusinessEntityId());
            }
            if ("SALES_ORDER".equals(inst.getModuleCode()) && inst.getBusinessEntityId() != null) {
                soIds.add(inst.getBusinessEntityId());
            }
            if ("INVENTORY_ADJUSTMENT".equals(inst.getModuleCode()) && inst.getBusinessEntityId() != null) {
                stocktakeIds.add(inst.getBusinessEntityId());
            }
            if (inst.getInitiatedBy() != null) initiatorIds.add(inst.getInitiatedBy());
        }

        // 2. 批量 fetch PO
        Map<String, PurchaseOrder> poById = new HashMap<>();
        if (!poIds.isEmpty() && purchaseOrderRepository != null) {
            try {
                purchaseOrderRepository.findAllById(poIds).forEach(po -> poById.put(po.getId(), po));
            } catch (Exception e) {
                log.warn("批量加载 PO 失败 (businessSummary 退化为 fallback): {}", e.getMessage());
            }
        }
        Map<String, SalesOrder> soById = loadSalesOrders(soIds);
        Map<String, com.cretas.aims.entity.factory.FactoryStocktake> stocktakeById = loadStocktakes(stocktakeIds);

        // 3. 批量 fetch usernames
        Map<Long, String> usernameById = new HashMap<>();
        if (!initiatorIds.isEmpty()) {
            try {
                // SEC-APPROVAL-NODE-1201 R3: 仅取发起人显示名, 不参与权限判断; 编号来自本厂审批实例
                userRepository.findAllById(initiatorIds).forEach(
                        u -> usernameById.put(u.getId(), u.getUsername()));
            } catch (Exception e) {
                log.warn("批量加载 initiator username 失败: {}", e.getMessage());
            }
        }

        // 4. workflow nodes hydrate (currentNodeLabel) — 缓存按 workflowId
        Map<String, Map<String, ApprovalWorkflowNode>> wfNodesCache = new HashMap<>();

        // 5. 构造 DTO list
        Map<String, Map<String, Object>> corrById = correctionSummaries(factoryId, instances);
        Map<String, String> warehouseNameById = loadWarehouseNames(factoryId);
        List<WorkflowInstancePendingDTO> dtos = new ArrayList<>();
        for (ApprovalWorkflowInstance inst : instances) {
            WorkflowInstancePendingDTO dto = WorkflowInstancePendingDTO.builder()
                    .instanceId(inst.getId())
                    .moduleCode(inst.getModuleCode())
                    .businessEntityId(inst.getBusinessEntityId())
                    .initiatedAt(inst.getInitiatedAt())
                    .businessSummary(buildBusinessSummary(inst, poById, soById, warehouseNameById, stocktakeById, showPurchaseAmounts, corrById))
                    .status(inst.getStatus().name())
                    .completedAt(inst.getCompletedAt())
                    .build();
            fillReportCorrectionDetails(dto, inst, factoryId, corrById);
            if (oaModuleLabelResolver != null) {
                dto.setModuleLabel(oaModuleLabelResolver.resolve(
                        inst.getModuleCode(), inst.getContextJson()));
            }

            // currentNodeId + label
            if (inst.getCurrentNodeIds() != null && !inst.getCurrentNodeIds().isEmpty()) {
                String nodeId = inst.getCurrentNodeIds().get(0);
                dto.setCurrentNodeId(nodeId);
                Map<String, ApprovalWorkflowNode> byId = wfNodesCache.computeIfAbsent(
                        inst.getWorkflowId(),
                        wid -> loadNodes(factoryId, wid));
                ApprovalWorkflowNode node = byId.get(nodeId);
                if (node != null) {
                    dto.setCurrentNodeLabel(node.getLabel() != null
                            ? node.getLabel() : node.getId());
                    Object configuredRoles = node.getConfig() == null
                            ? null : node.getConfig().get("approverRoles");
                    if (configuredRoles instanceof Iterable<?> iterable) {
                        List<String> approverRoles = new ArrayList<>();
                        iterable.forEach(value -> approverRoles.add(String.valueOf(value)));
                        dto.setApproverRoles(approverRoles);
                    }
                }
            }

            // initiator username
            if (inst.getInitiatedBy() != null) {
                dto.setInitiatedByUsername(usernameById.get(inst.getInitiatedBy()));
            }

            dtos.add(dto);
        }

        return dtos;
    }

    /**
     * 仓库 UUID → 仓库名。查不到时回落显示原值而不是空白 —— 待办列表里一个空的
     * "→" 比一串 UUID 更难排查。
     */
    private String warehouseLabel(Object warehouseId, Map<String, String> warehouseNameById) {
        if (warehouseId == null) return "-";
        String id = String.valueOf(warehouseId);
        String name = warehouseNameById.get(id);
        return name == null || name.isBlank() ? id : name;
    }

    /**
     * 批量取本工厂仓库名, 避免每条待办各查一次。
     * 仓库数量是工厂级常量(个位数), 一次全量取比按 ID 拼 IN 更简单也更省。
     */
    /** 批量取盘点单, 用来把 INVENTORY_ADJUSTMENT 待办上的 UUID 换成盘点单号。⛔ 不做逐条查(1+N)。 */
    private Map<String, com.cretas.aims.entity.factory.FactoryStocktake> loadStocktakes(java.util.Set<String> ids) {
        Map<String, com.cretas.aims.entity.factory.FactoryStocktake> byId = new HashMap<>();
        if (ids.isEmpty() || factoryStocktakeRepository == null) return byId;
        try {
            factoryStocktakeRepository.findAllById(ids).forEach(st -> byId.put(st.getId(), st));
        } catch (Exception e) {
            log.warn("批量加载盘点单失败, OA 摘要降级为业务实体 ID: {}", e.getMessage());
        }
        return byId;
    }

    private Map<String, String> loadWarehouseNames(String factoryId) {
        Map<String, String> byId = new HashMap<>();
        if (factoryWarehouseRepository == null) return byId;
        try {
            factoryWarehouseRepository.findByFactoryIdAndDeletedAtIsNullOrderByCodeAsc(factoryId)
                    .forEach(warehouse -> byId.put(warehouse.getId(), warehouse.getName()));
        } catch (Exception e) {
            log.warn("批量加载仓库名失败，OA 摘要降级为仓库 ID: {}", e.getMessage());
        }
        return byId;
    }

    /**
     * M-12: 把单号 / 金额 / 往来单位<b>分开</b>填进 DTO。
     *
     * <p>🔴 2026-08-20 财务主管实测: 审批列表原来只有一句拼好的
     * {@code businessSummary}（"PO-20260820-0002 ¥35000.00 (北京飞熊)"），
     * 财务看着这一句就得点「通过 / 驳回」。拼成一句话还让<b>金额不能右对齐、不能排序</b>,
     * 而按金额排序恰恰是审批的人最想做的事。
     *
     * <p>⛔ 前端<b>不许</b>从 {@code businessSummary} 正则反解这三个值 ——
     * 格式一改就崩。⇒ 在这里结构化下发。
     *
     * <p>⚠️ 刻意复用 {@link #buildBusinessSummary} 用的<b>同一份</b>
     * {@code poById} / {@code soById}, ⛔ 不再单独查库 ——
     * 同一个值取两次就会漂(形态 D), 而且会把已经避开的 1+N 又引回来。
     *
     * <p>无金额概念的模块(如库存调拨)留 {@code null}, 前端显示「—」;
     * ⛔ 不要兜底成 0 —— 那会把「这单没有金额」显示成「这单 0 元」。
     */
    private void fillStructuredBusinessFields(WorkflowInstancePendingDTO dto,
                                              ApprovalWorkflowInstance inst,
                                              Map<String, PurchaseOrder> poById,
                                              Map<String, SalesOrder> soById,
                                              Map<String, com.cretas.aims.entity.factory.FactoryStocktake> stocktakeById,
                                              Map<String, String> warehouseNameById,
                                              boolean showPurchaseAmounts) {
        String moduleCode = inst.getModuleCode();
        String bizId = inst.getBusinessEntityId();
        if ("PURCHASE_ORDER".equals(moduleCode)) {
            PurchaseOrder po = poById.get(bizId);
            if (po != null) {
                dto.setBusinessCode(po.getOrderNumber());
                dto.setCounterpartyName(po.getSupplierName());
                if (!showPurchaseAmounts) {
                    return;   // 金额保持 null, 前端显示「—」(⛔ 不是 0)
                }
                dto.setBusinessAmount(po.getTotalAmount());
                // 缺陷 30 续: 下发税额, 前端才拼得出含税总额(owner 裁定的口径: 含税领先)。
                // ⛔ 不在这里做加法算含税 —— "未税 + 税额" 这个算法只写一处, 交给前端复用
                // (pending.vue 的 amountOf/taxAmountOf), 后端下发的是原始分量。
                dto.setBusinessTaxAmount(po.getTaxAmount());
                dto.setCounterpartyName(po.getSupplierName());
            }
            return;
        }
        if ("SALES_ORDER".equals(moduleCode)) {
            SalesOrder so = soById.get(bizId);
            if (so != null) {
                dto.setBusinessCode(so.getOrderNumber());
                if (salesAccess != null && salesAccess.currentSales(so.getFactoryId())) {
                    dto.setBusinessAmount(so.getTotalAmount());
                }
                dto.setCounterpartyName(so.getCustomerName());
            }
        }
        if ("INVENTORY_ADJUSTMENT".equals(moduleCode)) {
            com.cretas.aims.entity.factory.FactoryStocktake stocktake = stocktakeById.get(bizId);
            if (stocktake != null) {
                // 单号 —— 审批人认得的是 ST-202608-C20566F3, 不是业务实体 UUID。
                dto.setBusinessCode(stocktake.getStocktakeNo());
                // 「往来单位」这一列对盘点没有交易对手概念, 借它显示**仓库** ——
                // 那正是审批人判断这单该不该批时要看的第二个信息。
                String warehouse = warehouseNameById.get(stocktake.getWarehouseId());
                dto.setCounterpartyName(warehouse != null ? warehouse : stocktake.getWarehouseId());
            }
            // ⛔ businessAmount 保持 null: 盘点差异是**数量**不是金额,
            //    兜底成 0 会让审批人以为这是一张零元单(与本方法开头那条注释同一条纪律)。
            return;
        }
        // 其余模块暂无结构化来源 —— 三个字段保持 null,
        // 前端回落到 businessSummary 显示原来那句话(⛔ 不能变空白)。
    }

    private String buildBusinessSummary(ApprovalWorkflowInstance inst,
                                        Map<String, PurchaseOrder> poById,
                                        Map<String, SalesOrder> soById,
                                        Map<String, String> warehouseNameById,
                                        Map<String, com.cretas.aims.entity.factory.FactoryStocktake> stocktakeById,
                                        boolean showPurchaseAmounts,
                                        Map<String, Map<String, Object>> corrById) {
        String moduleCode = inst.getModuleCode();
        String bizId = inst.getBusinessEntityId();
        if ("PRODUCTION_REPORT_CORRECTION".equals(moduleCode)
                && productionReportCorrectionService != null) {
            Map<String, Object> details = correctionSummary(inst.getFactoryId(), bizId, corrById);
            return "报工 #" + details.get("reportId") + " 修正"
                    + (details.get("processCategory") == null ? "" : "（" + details.get("processCategory") + "）");
        }
        if ("PURCHASE_ORDER".equals(moduleCode)) {
            PurchaseOrder po = poById.get(bizId);
            if (po != null) {
                StringBuilder sb = new StringBuilder();
                sb.append(po.getOrderNumber() != null ? po.getOrderNumber() : bizId);
                // 缺陷 24 (2026-09-01, LIUSHANMEN 生产): 这里原来只 append 一个不带口径的
                // `¥{totalAmount}` —— 而 totalAmount 是**未税**额。审批人看到
                // `PO-20260901-0001 ¥0.09` 会读成「这单要付 0.09」, 实际付的是含税 ¥0.10。
                //
                // ▎口径是从源码确证的, ⛔ 不是推的:
                //   PurchaseServiceImpl#createPurchaseOrder 的累加循环:
                //     totalAmount += item.getLineAmount()                      ⇒ 未税
                //     taxAmount   += lineAmountWithTax - lineAmount            ⇒ 税额
                //   (⛔ 这里不写行号 —— 那个文件正被别的批次改动, 行号会漂; 认方法名与语句形状)
                //   ⇒ 含税 = totalAmount + taxAmount
                //
                // 本例只差 1 分, 但**按 13% 税率金额越大偏差越大**, 而审批人正是按这个数
                // 做批准决定的 —— 口径不标是实质风险, 不是文案洁癖。
                //
                // 🔒 owner 裁定 (2026-09-01, display 侧同一条口径): 「首先肯定是计算含税总额,
                // 然后告诉这个税率是多少, 然后再计算未税总额」—— 含税领先、税率说明、
                // 未税作为反算结果殿后, 顺序**反过来**是不对的。缺陷 24 当时只解决了「两个
                // 口径都要标」, 没有解决「谁在前面」; 这里补上顺序。
                // ⚠️ 有税额才拆两段; 税额为 0 或缺失时只写一个数并标「未税」——
                //    ⛔ 不在税额未知时凭空算一个「含税」出来 (那就是编数字)。
                if (showPurchaseAmounts && po.getTotalAmount() != null
                        && po.getTotalAmount().compareTo(BigDecimal.ZERO) > 0) {
                    BigDecimal untaxed = po.getTotalAmount();
                    BigDecimal tax = po.getTaxAmount();
                    if (tax != null && tax.compareTo(BigDecimal.ZERO) > 0) {
                        BigDecimal rate = tax.multiply(new BigDecimal("100"))
                                .divide(untaxed, 2, java.math.RoundingMode.HALF_UP);
                        sb.append(" 含税¥").append(untaxed.add(tax).toPlainString())
                          .append("（税率").append(rate.stripTrailingZeros().toPlainString()).append("%）")
                          .append(" / 未税¥").append(untaxed.toPlainString());
                    } else {
                        sb.append(" 未税¥").append(untaxed.toPlainString());
                    }
                }
                if (po.getSupplierName() != null && !po.getSupplierName().isBlank()) {
                    sb.append(" (").append(po.getSupplierName()).append(")");
                }
                return sb.toString();
            }
            return "采购订单 " + bizId;
        }
        if ("SALES_ORDER".equals(moduleCode)) {
            SalesOrder so = soById.get(bizId);
            if (so != null) {
                StringBuilder sb = new StringBuilder();
                sb.append(so.getOrderNumber() != null ? so.getOrderNumber() : bizId);
                if (salesAccess != null && salesAccess.currentSales(so.getFactoryId())
                        && so.getTotalAmount() != null && so.getTotalAmount().compareTo(BigDecimal.ZERO) > 0) {
                    sb.append(" ¥").append(so.getTotalAmount().toPlainString());
                }
                if (so.getCustomerName() != null && !so.getCustomerName().isBlank()) {
                    sb.append(" (").append(so.getCustomerName()).append(")");
                }
                return sb.toString();
            }
            return "销售订单 " + bizId;
        }
        if ("INVENTORY_TRANSFER".equals(moduleCode)) {
            Map<String, Object> context = inst.getContextJson();
            Object number = context == null ? null : context.get("transferNumber");
            Object sourceWarehouse = context == null ? null : context.get("sourceWarehouseId");
            Object targetWarehouse = context == null ? null : context.get("targetWarehouseId");
            StringBuilder sb = new StringBuilder(
                    number == null ? "调拨单 " + bizId : String.valueOf(number));
            if (sourceWarehouse != null || targetWarehouse != null) {
                sb.append(" (")
                        .append(warehouseLabel(sourceWarehouse, warehouseNameById))
                        .append(" → ")
                        .append(warehouseLabel(targetWarehouse, warehouseNameById))
                        .append(")");
            }
            return sb.toString();
        }
        if ("FORCE_INSERT".equals(moduleCode)) {
            // 强制插单: context 由 UrgentInsertServiceImpl#startForceInsertWorkflow 写入
            Map<String, Object> context = inst.getContextJson();
            Object number = context == null ? null : context.get("planNumber");
            Object qty = context == null ? null : context.get("plannedQuantity");
            Object unit = context == null ? null : context.get("plannedUnit");
            Object impact = context == null ? null : context.get("impactLevel");
            StringBuilder sb = new StringBuilder("强制插单 ").append(number == null ? bizId : number);
            if (qty != null) sb.append(" ").append(qty).append(unit == null ? "" : String.valueOf(unit));
            if (impact != null) sb.append("（影响等级 ").append(impact).append("）");
            return sb.toString();
        }
        if ("BUDGET".equals(moduleCode)) {
            // 会计期间的 context 本来就带 year / month(AccountingPeriodServiceImpl#tryStartWorkflow
            // 写入), 所以不必回查 accounting_periods —— 与上面 INVENTORY_TRANSFER 同样直接读 context。
            // 此前这里没有分支, 客户看到的是裸 UUID「BUDGET b67922a2-…」。
            Map<String, Object> context = inst.getContextJson();
            Object year = context == null ? null : context.get("year");
            Object month = context == null ? null : context.get("month");
            if (year != null && month != null) {
                return String.format("%s 年 %s 月 会计期间", year, month);
            }
            return "会计期间 " + bizId;
        }
        if ("INVENTORY_ADJUSTMENT".equals(moduleCode)) {
            var context = inst.getContextJson();
            if (context != null && ("FINISHED_COST_ADJUSTMENT".equals(context.get("requestType"))
                    || "SEMI_COST_ADJUSTMENT".equals(context.get("requestType")))) {
                return bizId + " · " + com.cretas.aims.i18n.ErrorMessages.text("fgCost.APPROVAL_SUMMARY",
                        "batch",String.valueOf(context.get("batch")),
                        "mode","C".equals(context.get("costMode")) ? "C" : "A");
            }
            // 此前这里没有分支, 厂长在待办里看到的是裸串
            // 「INVENTORY_ADJUSTMENT 5a5f4e93-a8ac-461d-8e03-53f14952edae」,
            // 而这正是他要点「通过」去调整实际库存的那一单。
            com.cretas.aims.entity.factory.FactoryStocktake stocktake = stocktakeById.get(bizId);
            if (stocktake != null) {
                StringBuilder sb = new StringBuilder(
                        stocktake.getStocktakeNo() != null ? stocktake.getStocktakeNo() : bizId);
                String warehouse = warehouseNameById.get(stocktake.getWarehouseId());
                if (warehouse != null && !warehouse.isBlank()) {
                    sb.append(" (").append(warehouse).append(")");
                }
                if (stocktake.getPeriodMonth() != null && !stocktake.getPeriodMonth().isBlank()) {
                    sb.append(" ").append(stocktake.getPeriodMonth());
                }
                return sb.toString();
            }
            return "盘点单 " + bizId;
        }
        // generic fallback
        return (moduleCode == null ? "业务单据" : moduleCode) + " " + bizId;
    }

    private void fillReportCorrectionDetails(WorkflowInstancePendingDTO dto,
                                             ApprovalWorkflowInstance inst,
                                             String factoryId,
                                             Map<String, Map<String, Object>> corrById) {
        if (!"PRODUCTION_REPORT_CORRECTION".equals(inst.getModuleCode())
                || productionReportCorrectionService == null) return;
        Map<String, Object> details = correctionSummary(factoryId, inst.getBusinessEntityId(), corrById);
        dto.setReportCorrectionDetails(details);
        dto.setBusinessCode("报工 #" + details.get("reportId"));
    }

    private Map<String, SalesOrder> loadSalesOrders(Set<String> soIds) {
        Map<String, SalesOrder> soById = new HashMap<>();
        if (!soIds.isEmpty() && salesOrderRepository != null) {
            try {
                salesOrderRepository.findAllById(soIds).forEach(so -> soById.put(so.getId(), so));
            } catch (Exception e) {
                log.warn("批量加载销售订单失败，OA 摘要降级为单据 ID: {}", e.getMessage());
            }
        }
        return soById;
    }

    private Map<String, ApprovalWorkflowNode> loadNodes(String factoryId, String workflowId) {
        try {
            Optional<ApprovalWorkflow> wf = approvalWorkflowService.getById(factoryId, workflowId);
            if (wf.isEmpty()) return Map.of();
            List<ApprovalWorkflowNode> nodes = approvalWorkflowService.deserializeNodes(
                    wf.get().getNodesJson());
            Map<String, ApprovalWorkflowNode> byId = new HashMap<>();
            for (ApprovalWorkflowNode n : nodes) byId.put(n.getId(), n);
            return byId;
        } catch (Exception e) {
            log.warn("loadNodes 失败 (currentNodeLabel 退化为 nodeId) — workflowId={}, error={}",
                    workflowId, e.getMessage());
            return Map.of();
        }
    }

    private Long extractUserId(String authorization) {
        String token = TokenUtils.extractToken(authorization);
        return mobileService.getUserFromToken(token).getId();
    }

    /**
     * SEC-APPROVAL-NODE-1201 R3: 当前操作人只认本厂账号 (平台主体按已认证身份解析)。
     * 平台账号与工厂账号是两张表、编号可以相同; 按编号全表查会把别厂 / 平台同号账号的角色拿来判审批权。
     */
    private User resolveCurrentUser(String factoryId, String authorization) {
        try {
            Long userId = extractUserId(authorization);
            if (userId == null) return null;
            return com.cretas.aims.security.ActorIdentityGuard
                    .resolveActingUser(userRepository, userId, factoryId).orElse(null);
        } catch (Exception e) {
            log.debug("resolveCurrentUser failed: {}", e.getMessage());
            return null;
        }
    }
}

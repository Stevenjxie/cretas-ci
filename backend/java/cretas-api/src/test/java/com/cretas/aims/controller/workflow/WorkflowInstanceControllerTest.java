package com.cretas.aims.controller.workflow;

import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.dto.workflow.WorkflowInstancePendingDTO;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.ApprovalWorkflow;
import com.cretas.aims.entity.config.ApprovalWorkflowNode;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.InternalTransfer;
import com.cretas.aims.entity.enums.TransferStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance.InstanceStatus;
import com.cretas.aims.repository.UserRepository;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doReturn;

/**
 * Tests for {@link WorkflowInstanceController} — issue #20 Phase 1 closure for ADR-001 AC-3.
 *
 * <p>Strategy: 不启动 Spring context, 用 Mockito 替换 WorkflowEngineService /
 * ApprovalWorkflowService / Repos / MobileService. Controller 字段注入的
 * optional {@code purchaseOrderRepository} 通过 {@link ReflectionTestUtils} 灌入.
 *
 * <p>Scenarios:
 * <ol>
 *   <li>{@link #finance_mgr_sees_pending_with_finance_node} —
 *     finance_manager 角色看到含财务审批节点的 PO</li>
 *   <li>{@link #quality_mgr_sees_zero_pending} —
 *     quality_manager 不应看到 finance-only workflow</li>
 *   <li>{@link #factory_super_admin_sees_all} —
 *     super_admin 看全部 RUNNING 实例 (兜底)</li>
 *   <li>{@link #pagination_works} —
 *     分页参数正确传给 service 并返回 PageResponse</li>
 * </ol>
 *
 * @since 2026-05-18 (issue #20)
 */
@DisplayName("WorkflowInstanceController — issue #20 我待审 widget")
@ExtendWith(MockitoExtension.class)
class WorkflowInstanceControllerTest {

    private static final String FACTORY_ID = "F006";
    private static final String AUTH_HEADER = "Bearer fake-token";

    @Mock private WorkflowEngineService workflowEngine;
    @Mock private OaModuleLabelResolver oaModuleLabelResolver;
    @Mock private ApprovalWorkflowService approvalWorkflowService;
    @Mock private UserRepository userRepository;
    @Mock private MobileService mobileService;
    @Mock private PurchaseOrderRepository purchaseOrderRepository;
    @Mock private SalesOrderRepository salesOrderRepository;
    @Mock private OaActionIdempotencyService oaActionIdempotencyService;
    @Mock private PurchaseService purchaseService;
    @Mock private SalesService salesService;
    @Mock private TransferService transferService;
    @Mock private FactoryStocktakeService stocktakeService;
    @Mock private com.cretas.aims.service.ProductionReportCorrectionService productionReportCorrectionService;

    @InjectMocks private WorkflowInstanceController controller;

    @BeforeEach
    void setUp() {
        // purchaseOrderRepository 在 controller 是 @Autowired(required=false) 字段注入,
        // @InjectMocks 不会自动注入, 用 ReflectionTestUtils.
        ReflectionTestUtils.setField(controller, "purchaseOrderRepository", purchaseOrderRepository);
        ReflectionTestUtils.setField(controller, "salesOrderRepository", salesOrderRepository);
        ReflectionTestUtils.setField(controller, "oaActionIdempotencyService", oaActionIdempotencyService);
        ReflectionTestUtils.setField(controller, "oaModuleLabelResolver", oaModuleLabelResolver);
        lenient().when(oaActionIdempotencyService.execute(any(), any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            java.util.function.Supplier<Map<String, Object>> action = invocation.getArgument(1);
            return action.get();
        });
    }

    // ==================== Fixtures ====================

    private User buildUser(Long id, String username, String roleCode) {
        User u = new User();
        u.setId(id);
        u.setUsername(username);
        u.setRoleCode(roleCode);
        u.setIsActive(true);
        return u;
    }

    private ApprovalWorkflowInstance buildInstance(String instanceId, String workflowId,
                                                   String moduleCode, String bizId,
                                                   List<String> activeNodes, Long initiator) {
        ApprovalWorkflowInstance inst = ApprovalWorkflowInstance.builder()
                .id(instanceId)
                .factoryId(FACTORY_ID)
                .workflowId(workflowId)
                .moduleCode(moduleCode)
                .businessEntityId(bizId)
                .status(InstanceStatus.RUNNING)
                .currentNodeIds(new ArrayList<>(activeNodes))
                .contextJson(new HashMap<>())
                .initiatedBy(initiator)
                .initiatedAt(LocalDateTime.now())
                .build();
        return inst;
    }

    private PurchaseOrder buildPo(String id, String orderNum, BigDecimal amount, String supplierName) {
        PurchaseOrder po = new PurchaseOrder();
        po.setId(id);
        po.setFactoryId(FACTORY_ID);
        po.setOrderNumber(orderNum);
        po.setTotalAmount(amount);
        // supplierName 是 @Formula 字段, 测试里用 reflection 直接 set.
        ReflectionTestUtils.setField(po, "supplierName", supplierName);
        return po;
    }

    private void mockAuth(Long userId, String username, String roleCode) {
        UserDTO dto = new UserDTO();
        dto.setId(userId);
        dto.setUsername(username);
        lenient().when(mobileService.getUserFromToken(anyString())).thenReturn(dto);
        User user = buildUser(userId, username, roleCode);
        // SEC-APPROVAL-NODE-1201 R3: 当前操作人按本厂账号解析
        lenient().when(userRepository.findByIdAndFactoryId(eq(userId), anyString())).thenReturn(Optional.of(user));
    }

    private ApprovalWorkflow buildWorkflow(String id, String label, String approverRole) {
        ApprovalWorkflow wf = new ApprovalWorkflow();
        wf.setId(id);
        wf.setFactoryId(FACTORY_ID);
        wf.setNodesJson("[]"); // body irrelevant; deserializeNodes mocked
        // mock per-call return
        lenient().when(approvalWorkflowService.getById(FACTORY_ID, id))
                .thenReturn(Optional.of(wf));
        lenient().when(approvalWorkflowService.deserializeNodes(anyString()))
                .thenReturn(List.of(
                        ApprovalWorkflowNode.builder()
                                .id("approval_finance")
                                .type("approval")
                                .label(label)
                                .config(Map.of("approverRoles", List.of(approverRole)))
                                .build()));
        return wf;
    }

    // ==================== Tests ====================

    @Test
    @DisplayName("finance_mgr_sees_pending_with_finance_node: finance_manager 看到财务节点 pending PO")
    void finance_mgr_sees_pending_with_finance_node() {
        // user
        mockAuth(100L, "f006_finance_mgr", "finance_manager");

        // 1 RUNNING instance with finance approval node
        String poId = "po-" + UUID.randomUUID();
        ApprovalWorkflowInstance inst = buildInstance(
                "inst-1", "wf-1", "PURCHASE_ORDER", poId,
                List.of("approval_finance"), 200L);

        Pageable expectedPageable = PageRequest.of(0, 20);
        Page<ApprovalWorkflowInstance> page = new PageImpl<>(List.of(inst), expectedPageable, 1L);
        when(workflowEngine.findPendingForRole(eq(FACTORY_ID), eq("finance_manager"),
                eq(null), any(Pageable.class))).thenReturn(page);

        // workflow + nodes hydration
        buildWorkflow("wf-1", "财务审批", "finance_manager");

        // PO hydration
        PurchaseOrder po = buildPo(poId, "PO-20260518-0001",
                new BigDecimal("40000"), "供应商甲");
        when(purchaseOrderRepository.findAllById(any())).thenReturn(List.of(po));

        // initiator username hydration
        User initiator = buildUser(200L, "f006_procurement_mgr", "procurement_manager");
        when(userRepository.findByFactoryIdAndIdIn(eq(FACTORY_ID), any())).thenReturn(List.of(initiator));

        // exec
        ApiResponse<PageResponse<WorkflowInstancePendingDTO>> resp =
                controller.getPendingForUser(FACTORY_ID, AUTH_HEADER, null, 1, 20);

        // assert
        assertTrue(resp.getSuccess());
        assertNotNull(resp.getData());
        assertEquals(1, resp.getData().getContent().size());
        WorkflowInstancePendingDTO dto = resp.getData().getContent().get(0);
        assertEquals("inst-1", dto.getInstanceId());
        assertEquals("PURCHASE_ORDER", dto.getModuleCode());
        assertEquals(poId, dto.getBusinessEntityId());
        assertEquals("approval_finance", dto.getCurrentNodeId());
        assertEquals("财务审批", dto.getCurrentNodeLabel());
        assertEquals(List.of("finance_manager"), dto.getApproverRoles());
        assertEquals("f006_procurement_mgr", dto.getInitiatedByUsername());
        // businessSummary 应含订单号 + 金额 + 供应商名
        assertNotNull(dto.getBusinessSummary());
        assertTrue(dto.getBusinessSummary().contains("PO-20260518-0001"));
        assertTrue(dto.getBusinessSummary().contains("40000"));
        assertTrue(dto.getBusinessSummary().contains("供应商甲"));

        // 验证 findPendingForRole 调用参数
        ArgumentCaptor<Pageable> pageCap = ArgumentCaptor.forClass(Pageable.class);
        verify(workflowEngine).findPendingForRole(eq(FACTORY_ID), eq("finance_manager"),
                eq(null), pageCap.capture());
        assertEquals(0, pageCap.getValue().getPageNumber(), "page 1 → spring 0-based");
        assertEquals(20, pageCap.getValue().getPageSize());
    }

    @Test
    @DisplayName("quality_mgr_sees_zero_pending: 无关角色返空")
    void quality_mgr_sees_zero_pending() {
        mockAuth(101L, "f006_quality_mgr", "quality_manager");
        // service 在它 in-memory filter 阶段把 finance-only instance 过滤掉, 返空 page
        when(workflowEngine.findPendingForRole(eq(FACTORY_ID), eq("quality_manager"),
                eq(null), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L));

        ApiResponse<PageResponse<WorkflowInstancePendingDTO>> resp =
                controller.getPendingForUser(FACTORY_ID, AUTH_HEADER, null, 1, 20);

        assertTrue(resp.getSuccess());
        assertEquals(0, resp.getData().getContent().size());
        assertEquals(0L, resp.getData().getTotalElements());
    }

    @Test
    @DisplayName("factory_super_admin_sees_all: super_admin 看全部 (兜底)")
    void factory_super_admin_sees_all() {
        mockAuth(102L, "f006_admin", "factory_super_admin");

        // mock returning 2 instances regardless of role (service 内部 super_admin 兜底逻辑)
        ApprovalWorkflowInstance inst1 = buildInstance(
                "inst-finance", "wf-1", "PURCHASE_ORDER", "po-A",
                List.of("approval_finance"), 200L);
        ApprovalWorkflowInstance inst2 = buildInstance(
                "inst-quality", "wf-2", "PURCHASE_ORDER", "po-B",
                List.of("approval_quality"), 201L);

        when(workflowEngine.findPendingForRole(eq(FACTORY_ID), eq("factory_super_admin"),
                eq(null), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(inst1, inst2),
                        PageRequest.of(0, 20), 2L));

        // workflow nodes hydration for both (mock returns same nodes for any workflowId)
        ApprovalWorkflow wf = new ApprovalWorkflow();
        wf.setId("wf-x");
        wf.setNodesJson("[]");
        when(approvalWorkflowService.getById(eq(FACTORY_ID), anyString()))
                .thenReturn(Optional.of(wf));
        when(approvalWorkflowService.deserializeNodes(anyString()))
                .thenReturn(List.of(
                        ApprovalWorkflowNode.builder()
                                .id("approval_finance").type("approval").label("财务审批").build(),
                        ApprovalWorkflowNode.builder()
                                .id("approval_quality").type("approval").label("质检审批").build()));

        // No PO hydration available — fallback summary used
        when(purchaseOrderRepository.findAllById(any())).thenReturn(List.of());
        when(userRepository.findByFactoryIdAndIdIn(eq(FACTORY_ID), any())).thenReturn(List.of());

        ApiResponse<PageResponse<WorkflowInstancePendingDTO>> resp =
                controller.getPendingForUser(FACTORY_ID, AUTH_HEADER, null, 1, 20);

        assertTrue(resp.getSuccess());
        assertEquals(2, resp.getData().getContent().size());
        // fallback summary still set
        assertNotNull(resp.getData().getContent().get(0).getBusinessSummary());
    }

    @Test
    @DisplayName("pagination_works: page=2 size=5 → Pageable 0-based offset 5 size 5")
    void pagination_works() {
        mockAuth(100L, "f006_finance_mgr", "finance_manager");

        when(workflowEngine.findPendingForRole(eq(FACTORY_ID), eq("finance_manager"),
                eq("PURCHASE_ORDER"), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(), PageRequest.of(1, 5), 12L));

        ApiResponse<PageResponse<WorkflowInstancePendingDTO>> resp =
                controller.getPendingForUser(FACTORY_ID, AUTH_HEADER, "PURCHASE_ORDER", 2, 5);

        assertTrue(resp.getSuccess());
        assertEquals(12L, resp.getData().getTotalElements());
        assertEquals(2, resp.getData().getPage());
        assertEquals(5, resp.getData().getSize());

        ArgumentCaptor<Pageable> pageCap = ArgumentCaptor.forClass(Pageable.class);
        verify(workflowEngine, times(1)).findPendingForRole(eq(FACTORY_ID),
                eq("finance_manager"), eq("PURCHASE_ORDER"), pageCap.capture());
        assertEquals(1, pageCap.getValue().getPageNumber(), "page 2 → spring 1-based");
        assertEquals(5, pageCap.getValue().getPageSize());
    }

    @Test
    @DisplayName("personal OA acted and copied endpoints use current user identity and role")
    void personal_oa_acted_and_copied_use_current_user() {
        mockAuth(108L, "f006_finance", "finance_manager");
        Pageable pageable = PageRequest.of(0, 20);
        ApprovalWorkflowInstance instance = buildInstance(
                "inst-personal", "wf-personal", "PURCHASE_ORDER", "po-personal",
                List.of("approval_finance"), 200L);
        Page<ApprovalWorkflowInstance> result =
                new PageImpl<>(List.of(instance), pageable, 1L);

        when(workflowEngine.findActedBy(
                eq(FACTORY_ID), eq(108L), any(Pageable.class))).thenReturn(result);
        when(workflowEngine.findCopiedTo(
                eq(FACTORY_ID), eq(108L), eq("finance_manager"), any(Pageable.class)))
                .thenReturn(result);
        buildWorkflow("wf-personal", "财务审批", "finance_manager");
        when(purchaseOrderRepository.findAllById(any())).thenReturn(List.of());
        when(userRepository.findAllById(any())).thenReturn(List.of());

        ApiResponse<PageResponse<WorkflowInstancePendingDTO>> acted =
                controller.getActed(FACTORY_ID, AUTH_HEADER, 1, 20);
        ApiResponse<PageResponse<WorkflowInstancePendingDTO>> copied =
                controller.getCopied(FACTORY_ID, AUTH_HEADER, 1, 20);

        assertTrue(acted.getSuccess());
        assertEquals(1, acted.getData().getTotalElements());
        assertTrue(copied.getSuccess());
        assertEquals(1, copied.getData().getTotalElements());
        verify(workflowEngine).findActedBy(
                eq(FACTORY_ID), eq(108L), any(Pageable.class));
        verify(workflowEngine).findCopiedTo(
                eq(FACTORY_ID), eq(108L), eq("finance_manager"), any(Pageable.class));
    }

    @Test
    @DisplayName("已处理列表下发权威业务类型名称, 不把报工修正显示成未知状态")
    void acted_history_uses_authoritative_module_label() {
        mockAuth(108L, "f006_admin", "factory_super_admin");
        ApprovalWorkflowInstance instance = buildInstance(
                "inst-report-correction", "wf-report-correction",
                "PRODUCTION_REPORT_CORRECTION", "correction-1",
                List.of(), 1552L);
        instance.setStatus(InstanceStatus.APPROVED);
        Page<ApprovalWorkflowInstance> result = new PageImpl<>(
                List.of(instance), PageRequest.of(0, 20), 1L);
        when(workflowEngine.findActedBy(
                eq(FACTORY_ID), eq(108L), any(Pageable.class))).thenReturn(result);
        when(oaModuleLabelResolver.resolve(
                eq("PRODUCTION_REPORT_CORRECTION"), any(Map.class)))
                .thenReturn("报工修正审批");
        when(userRepository.findAllById(any())).thenReturn(List.of());

        ApiResponse<PageResponse<WorkflowInstancePendingDTO>> response =
                controller.getActed(FACTORY_ID, AUTH_HEADER, 1, 20);

        assertEquals("报工修正审批",
                response.getData().getContent().get(0).getModuleLabel());
    }

    @Test
    @DisplayName("sales OA action delegates to sales domain adapter and returns projected status")
    void sales_oa_action_delegates_to_sales_domain_adapter() {
        mockAuth(108L, "f006_finance", "finance_manager");
        ApprovalWorkflowInstance running = buildInstance(
                "inst-sales", "wf-sales", "SALES_ORDER", "so-1",
                List.of("approval_finance"), 200L);
        when(workflowEngine.getInstance(FACTORY_ID, "inst-sales")).thenReturn(Optional.of(running));
        when(workflowEngine.canTransition(eq(running), any(User.class)))
                .thenReturn(true);

        SalesOrder order = new SalesOrder();
        order.setId("so-1");
        order.setStatus(SalesOrderStatus.FINANCE_APPROVED);
        when(salesService.applyWorkflowActionAtNode(
                eq(FACTORY_ID), eq("so-1"), eq("inst-sales"), eq(108L),
                eq("finance_manager"), eq("approval_finance"), eq(HistoryAction.APPROVE), eq("approved")))
                .thenReturn(order);
        ApprovalWorkflowInstance approved = buildInstance(
                "inst-sales", "wf-sales", "SALES_ORDER", "so-1", List.of(), 200L);
        approved.setStatus(InstanceStatus.APPROVED);
        when(workflowEngine.getLatestInstance(FACTORY_ID, "SALES_ORDER", "so-1"))
                .thenReturn(Optional.of(approved));

        ApiResponse<Map<String, Object>> response = controller.executeAction(
                FACTORY_ID,
                "inst-sales",
                AUTH_HEADER,
                new WorkflowInstanceController.WorkflowActionRequest(
                        "APPROVE", "approved", "idem-sales-1", "approval_finance"));

        assertTrue(response.getSuccess());
        assertEquals("APPROVED", response.getData().get("workflowStatus"));
        assertEquals("FINANCE_APPROVED", response.getData().get("businessStatus"));
        // SEC-APPROVAL-NODE-1201 R1: 审批中心把看到的节点带进锁内核对 (同 AI 审批工具)
        verify(salesService).applyWorkflowActionAtNode(
                FACTORY_ID, "so-1", "inst-sales", 108L, "finance_manager",
                "approval_finance", HistoryAction.APPROVE, "approved");
        verify(salesService, org.mockito.Mockito.never()).applyWorkflowAction(
                any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void pending_sales_order_summary_is_batch_hydrated() {
        mockAuth(108L, "f006_finance", "finance_manager");
        ApprovalWorkflowInstance instance = buildInstance(
                "inst-sales-summary", "wf-sales", "SALES_ORDER", "so-summary",
                List.of("approval_finance"), 200L);
        when(workflowEngine.findPendingForRole(
                eq(FACTORY_ID), eq("finance_manager"), eq("SALES_ORDER"), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(instance), PageRequest.of(0, 20), 1L));
        buildWorkflow("wf-sales", "财务审批", "finance_manager");
        SalesOrder order = new SalesOrder();
        order.setId("so-summary");
        order.setFactoryId(FACTORY_ID);
        var access = org.mockito.Mockito.mock(com.cretas.aims.security.InsightPriceAccess.class);
        when(access.currentSales(FACTORY_ID)).thenReturn(true);
        ReflectionTestUtils.setField(controller, "salesAccess", access);
        order.setOrderNumber("SO-20260722-0099");
        order.setCustomerName("测试客户");
        order.setTotalAmount(new BigDecimal("1440.00"));
        when(salesOrderRepository.findAllById(any())).thenReturn(List.of(order));
        when(userRepository.findByFactoryIdAndIdIn(eq(FACTORY_ID), any())).thenReturn(List.of());

        ApiResponse<PageResponse<WorkflowInstancePendingDTO>> response =
                controller.getPendingForUser(
                        FACTORY_ID, AUTH_HEADER, "SALES_ORDER", 1, 20);

        assertEquals("SO-20260722-0099 ¥1440.00 (测试客户)",
                response.getData().getContent().get(0).getBusinessSummary());
        verify(salesOrderRepository).findAllById(any());
    }

    @Test
    @DisplayName("B672 r2: /pending 发起人姓名只按本厂查 (与 AI 工具 approval_pending_query 同一查询), 别厂同号账号不显示名字")
    void pending_initiator_name_only_from_this_factory() {
        mockAuth(100L, "f006_finance_mgr", "finance_manager");
        ApprovalWorkflowInstance inst = buildInstance(
                "inst-xf", "wf-1", "PURCHASE_ORDER", "po-xf",
                List.of("approval_finance"), 200L);
        when(workflowEngine.findPendingForRole(eq(FACTORY_ID), eq("finance_manager"),
                eq(null), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(inst), PageRequest.of(0, 20), 1L));
        buildWorkflow("wf-1", "财务审批", "finance_manager");
        // 编号 200 在本厂查不到 (是别厂账号); 不分厂的按编号查会拿到别厂的人
        when(userRepository.findByFactoryIdAndIdIn(eq(FACTORY_ID), any())).thenReturn(List.of());
        User otherFactory = buildUser(200L, "other_factory_user", "procurement_manager");
        otherFactory.setFactoryId("F-OTHER");
        lenient().when(userRepository.findAllById(any())).thenReturn(List.of(otherFactory));

        WorkflowInstancePendingDTO dto = controller.getPendingForUser(FACTORY_ID, AUTH_HEADER, null, 1, 20)
                .getData().getContent().get(0);

        assertEquals("inst-xf", dto.getInstanceId(), "阳性对照: 实例本身照常返回");
        assertNull(dto.getInitiatedByUsername(), "别厂同号账号的名字不得出现在本厂待审列表");
        verify(userRepository).findByFactoryIdAndIdIn(eq(FACTORY_ID), any());
        verify(userRepository, never()).findAllById(any());
    }

    @Test
    void completed_action_replay_returns_durable_result_without_domain_reexecution() {
        mockAuth(108L, "f006_finance", "finance_manager");
        ApprovalWorkflowInstance approved = buildInstance(
                "inst-replay", "wf-sales", "SALES_ORDER", "so-replay", List.of(), 200L);
        approved.setStatus(InstanceStatus.APPROVED);
        when(workflowEngine.getInstance(FACTORY_ID, "inst-replay")).thenReturn(Optional.of(approved));
        doReturn(Map.of(
                "instanceId", "inst-replay",
                "workflowStatus", "APPROVED",
                "businessEntityId", "so-replay",
                "businessStatus", "FINANCE_APPROVED"))
                .when(oaActionIdempotencyService).execute(any(), any());

        ApiResponse<Map<String, Object>> response = controller.executeAction(
                FACTORY_ID,
                "inst-replay",
                AUTH_HEADER,
                new WorkflowInstanceController.WorkflowActionRequest(
                        "APPROVE", "approved", "same-key", "approval_finance"));

        assertEquals("APPROVED", response.getData().get("workflowStatus"));
        verify(salesService, never()).applyWorkflowAction(
                anyString(), anyString(), anyString(), any(), anyString(), any(), any());
    }

    @Test
    @DisplayName("SEC-APPROVAL-NODE-1201 R1: 报工修正 OA 动作把看到的节点带进服务 (锁原报工行后核对)")
    void production_report_correction_action_pins_the_seen_node() {
        ReflectionTestUtils.setField(controller, "productionReportCorrectionService", productionReportCorrectionService);
        mockAuth(109L, "f006_finance", "finance_manager");
        ApprovalWorkflowInstance running = buildInstance(
                "inst-cor", "wf-cor", "PRODUCTION_REPORT_CORRECTION", "cor-1", List.of("approval_finance"), 200L);
        when(workflowEngine.getInstance(FACTORY_ID, "inst-cor")).thenReturn(Optional.of(running));
        when(workflowEngine.canTransition(eq(running), any(User.class))).thenReturn(true);
        when(productionReportCorrectionService.applyWorkflowActionAtNode(
                eq(FACTORY_ID), eq("cor-1"), eq("inst-cor"), eq(109L),
                eq("finance_manager"), eq("approval_finance"), eq(HistoryAction.APPROVE), eq("同意")))
                .thenReturn(com.cretas.aims.dto.production.ProductionReportCorrectionDTO.builder()
                        .id("cor-1").status("APPROVED_APPLIED").build());
        ApprovalWorkflowInstance approved = buildInstance(
                "inst-cor", "wf-cor", "PRODUCTION_REPORT_CORRECTION", "cor-1", List.of(), 200L);
        approved.setStatus(InstanceStatus.APPROVED);
        when(workflowEngine.getLatestInstance(FACTORY_ID, "PRODUCTION_REPORT_CORRECTION", "cor-1"))
                .thenReturn(Optional.of(approved));

        ApiResponse<Map<String, Object>> response = controller.executeAction(FACTORY_ID, "inst-cor", AUTH_HEADER,
                new WorkflowInstanceController.WorkflowActionRequest("APPROVE", "同意", "idem-cor-1", "approval_finance"));

        assertEquals("APPROVED_APPLIED", response.getData().get("businessStatus"));
        verify(productionReportCorrectionService).applyWorkflowActionAtNode(
                FACTORY_ID, "cor-1", "inst-cor", 109L, "finance_manager", "approval_finance",
                HistoryAction.APPROVE, "同意");
        verify(productionReportCorrectionService, never()).applyWorkflowAction(
                any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("inventory transfer OA action delegates to transfer adapter")
    void inventory_transfer_action_delegates_to_transfer_adapter() {
        mockAuth(109L, "f006_warehouse_manager", "warehouse_manager");
        ApprovalWorkflowInstance running = buildInstance(
                "inst-transfer", "wf-transfer", "INVENTORY_TRANSFER", "trf-1",
                List.of("approval_warehouse"), 200L);
        when(workflowEngine.getInstance(FACTORY_ID, "inst-transfer"))
                .thenReturn(Optional.of(running));
        when(workflowEngine.canTransition(eq(running), any(User.class))).thenReturn(true);

        InternalTransfer transfer = new InternalTransfer();
        transfer.setId("trf-1");
        transfer.setStatus(TransferStatus.APPROVED);
        when(transferService.applyWorkflowActionAtNode(
                eq(FACTORY_ID), eq("trf-1"), eq("inst-transfer"), eq(109L),
                eq("warehouse_manager"), eq("approval_warehouse"), eq(HistoryAction.APPROVE), eq("同意")))
                .thenReturn(transfer);
        ApprovalWorkflowInstance approved = buildInstance(
                "inst-transfer", "wf-transfer", "INVENTORY_TRANSFER", "trf-1",
                List.of(), 200L);
        approved.setStatus(InstanceStatus.APPROVED);
        when(workflowEngine.getLatestInstance(
                FACTORY_ID, "INVENTORY_TRANSFER", "trf-1"))
                .thenReturn(Optional.of(approved));

        ApiResponse<Map<String, Object>> response = controller.executeAction(
                FACTORY_ID,
                "inst-transfer",
                AUTH_HEADER,
                new WorkflowInstanceController.WorkflowActionRequest(
                        "APPROVE", "同意", "idem-transfer-1", "approval_warehouse"));

        assertEquals("APPROVED", response.getData().get("workflowStatus"));
        assertEquals("APPROVED", response.getData().get("businessStatus"));
        // SEC-APPROVAL-NODE-1201 R1: 节点带进调拨单锁内核对, 不走不带节点的旧方法
        verify(transferService).applyWorkflowActionAtNode(
                FACTORY_ID, "trf-1", "inst-transfer", 109L,
                "warehouse_manager", "approval_warehouse", HistoryAction.APPROVE, "同意");
        verify(transferService, never()).applyWorkflowAction(any(), any(), any(), any(), any(), any(), any());
    }
    @Test
    @DisplayName("1551-11: 强制插单 OA 动作走插单适配器, 审批意见原样传下去")
    void force_insert_action_delegates_to_urgent_insert_adapter() {
        com.cretas.aims.service.UrgentInsertService urgentInsertService =
                org.mockito.Mockito.mock(com.cretas.aims.service.UrgentInsertService.class);
        ReflectionTestUtils.setField(controller, "urgentInsertService", urgentInsertService);
        mockAuth(110L, "f006_production_mgr", "production_manager");
        ApprovalWorkflowInstance running = buildInstance(
                "inst-fi", "wf-fi", "FORCE_INSERT", "plan-fi-1", List.of("approval_pm"), 109L);
        when(workflowEngine.getInstance(FACTORY_ID, "inst-fi")).thenReturn(Optional.of(running));
        when(workflowEngine.canTransition(eq(running), any(User.class))).thenReturn(true);
        com.cretas.aims.dto.production.ProductionPlanDTO plan =
                com.cretas.aims.dto.production.ProductionPlanDTO.builder().approvalStatus("APPROVED").build();
        when(urgentInsertService.applyWorkflowAction(
                eq(FACTORY_ID), eq("plan-fi-1"), eq("inst-fi"), eq(110L),
                eq("production_manager"), eq("approval_pm"), eq(HistoryAction.APPROVE), eq("客户急单, 同意")))
                .thenReturn(plan);
        ApprovalWorkflowInstance approved = buildInstance(
                "inst-fi", "wf-fi", "FORCE_INSERT", "plan-fi-1", List.of(), 109L);
        approved.setStatus(InstanceStatus.APPROVED);
        when(workflowEngine.getLatestInstance(FACTORY_ID, "FORCE_INSERT", "plan-fi-1"))
                .thenReturn(Optional.of(approved));

        ApiResponse<Map<String, Object>> response = controller.executeAction(
                FACTORY_ID, "inst-fi", AUTH_HEADER,
                new WorkflowInstanceController.WorkflowActionRequest(
                        "APPROVE", "客户急单, 同意", "idem-fi-1", "approval_pm"));

        assertEquals("APPROVED", response.getData().get("workflowStatus"));
        assertEquals("APPROVED", response.getData().get("businessStatus"));
        assertEquals("plan-fi-1", response.getData().get("businessEntityId"));
        verify(urgentInsertService).applyWorkflowAction(
                FACTORY_ID, "plan-fi-1", "inst-fi", 110L,
                "production_manager", "approval_pm", HistoryAction.APPROVE, "客户急单, 同意");
    }

    @Test
    @DisplayName("纪律排查 B2: 盘点 OA 动作走盘点适配器, 审批意见原样作为 notes (= 本人审批原因) 传下去")
    void inventory_adjustment_action_delegates_to_stocktake_adapter_with_notes() {
        mockAuth(109L, "f006_admin", "factory_super_admin");
        ApprovalWorkflowInstance running = buildInstance(
                "inst-stk", "wf-stk", "INVENTORY_ADJUSTMENT", "stk-1",
                List.of("approval_finance"), 109L);
        when(workflowEngine.getInstance(FACTORY_ID, "inst-stk")).thenReturn(Optional.of(running));
        when(workflowEngine.canTransition(eq(running), any(User.class))).thenReturn(true);

        com.cretas.aims.entity.factory.FactoryStocktake stocktake = new com.cretas.aims.entity.factory.FactoryStocktake();
        stocktake.setId("stk-1");
        stocktake.setStatus(com.cretas.aims.entity.factory.FactoryStocktake.Status.APPROVED);
        when(stocktakeService.applyWorkflowActionAtNode(
                eq(FACTORY_ID), eq("stk-1"), eq("inst-stk"), eq(109L),
                eq("factory_super_admin"), eq("approval_finance"), eq(HistoryAction.APPROVE), eq("本厂只有我盘点")))
                .thenReturn(stocktake);
        ApprovalWorkflowInstance approved = buildInstance(
                "inst-stk", "wf-stk", "INVENTORY_ADJUSTMENT", "stk-1", List.of(), 109L);
        approved.setStatus(InstanceStatus.APPROVED);
        when(workflowEngine.getLatestInstance(FACTORY_ID, "INVENTORY_ADJUSTMENT", "stk-1"))
                .thenReturn(Optional.of(approved));

        ApiResponse<Map<String, Object>> response = controller.executeAction(
                FACTORY_ID, "inst-stk", AUTH_HEADER,
                new WorkflowInstanceController.WorkflowActionRequest(
                        "APPROVE", "本厂只有我盘点", "idem-stk-1", "approval_finance"));

        assertEquals("APPROVED", response.getData().get("businessStatus"));
        // SEC-APPROVAL-NODE-1201 R1: 节点带进盘点单锁内核对, 不走不带节点的旧方法
        verify(stocktakeService).applyWorkflowActionAtNode(
                FACTORY_ID, "stk-1", "inst-stk", 109L,
                "factory_super_admin", "approval_finance", HistoryAction.APPROVE, "本厂只有我盘点");
        verify(stocktakeService, never()).applyWorkflowAction(any(), any(), any(), any(), any(), any(), any());
    }
    @Test
    @DisplayName("复核 2: 盘点 OA 动作 —— 不在审批流节点角色里的人 (哪怕授了盘点审批权限) 403 OA_TASK_FORBIDDEN, 不进盘点服务")
    void inventory_adjustment_action_still_requires_the_oa_node_role() {
        mockAuth(110L, "f006_warehouse", "warehouse_manager");
        ApprovalWorkflowInstance running = buildInstance(
                "inst-stk2", "wf-stk", "INVENTORY_ADJUSTMENT", "stk-2", List.of("approval_finance"), 109L);
        when(workflowEngine.getInstance(FACTORY_ID, "inst-stk2")).thenReturn(Optional.of(running));
        when(workflowEngine.canTransition(eq(running), any(User.class))).thenReturn(false);

        com.cretas.aims.exception.BusinessException error = org.junit.jupiter.api.Assertions.assertThrows(
                com.cretas.aims.exception.BusinessException.class,
                () -> controller.executeAction(FACTORY_ID, "inst-stk2", AUTH_HEADER,
                        new WorkflowInstanceController.WorkflowActionRequest("APPROVE", "核对无误", "idem-stk-2", "approval_finance")));
        assertEquals(403, error.getCode());
        assertEquals("OA_TASK_FORBIDDEN", error.getErrorCode());
        org.junit.jupiter.api.Assertions.assertTrue(error.getActionHint().contains("审批流模板"));
        verify(stocktakeService, never()).applyWorkflowAction(any(), any(), any(), any(), any(), any(), any());
        verify(stocktakeService, never()).applyWorkflowActionAtNode(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("复核 2: 盘点 OA 动作 —— 在节点角色里但本厂取消了盘点审批权限: 盘点服务的 403 原样透出")
    void inventory_adjustment_action_surfaces_the_revoked_approval_permission() {
        mockAuth(111L, "f006_finance", "finance_manager");
        ApprovalWorkflowInstance running = buildInstance(
                "inst-stk3", "wf-stk", "INVENTORY_ADJUSTMENT", "stk-3", List.of("approval_finance"), 109L);
        when(workflowEngine.getInstance(FACTORY_ID, "inst-stk3")).thenReturn(Optional.of(running));
        when(workflowEngine.canTransition(eq(running), any(User.class))).thenReturn(true);
        when(stocktakeService.applyWorkflowActionAtNode(eq(FACTORY_ID), eq("stk-3"), eq("inst-stk3"), eq(111L),
                eq("finance_manager"), eq("approval_finance"), eq(HistoryAction.APPROVE), eq("核对无误")))
                .thenThrow(new com.cretas.aims.exception.BusinessException(403, "当前账号没有盘点差异审批权限")
                        .withCode("STOCKTAKE_APPROVAL_PERMISSION_REQUIRED"));

        com.cretas.aims.exception.BusinessException error = org.junit.jupiter.api.Assertions.assertThrows(
                com.cretas.aims.exception.BusinessException.class,
                () -> controller.executeAction(FACTORY_ID, "inst-stk3", AUTH_HEADER,
                        new WorkflowInstanceController.WorkflowActionRequest("APPROVE", "核对无误", "idem-stk-3", "approval_finance")));
        assertEquals("STOCKTAKE_APPROVAL_PERMISSION_REQUIRED", error.getErrorCode());
    }

    // ==================== G9: 审批中心筛选 (moduleCode / keyword / 岗位 / 发起人) ====================

    private Page<ApprovalWorkflowInstance> threeInstancesPage() {
        ApprovalWorkflowInstance po1 = buildInstance(
                "i-po1", "wf-g9", "PURCHASE_ORDER", "po-1", List.of("approval_finance"), 301L);
        ApprovalWorkflowInstance so1 = buildInstance(
                "i-so1", "wf-g9", "SALES_ORDER", "so-1", List.of("approval_finance"), 302L);
        ApprovalWorkflowInstance po2 = buildInstance(
                "i-po2", "wf-g9", "PURCHASE_ORDER", "po-2", List.of("approval_finance"), 302L);
        return new PageImpl<>(List.of(po1, so1, po2), PageRequest.of(0, 2000), 3L);
    }

    private void stubUsersForG9() {
        buildWorkflow("wf-g9", "财务审批", "finance_manager");
        when(purchaseOrderRepository.findAllById(any())).thenReturn(List.of());
        List<User> g9Users = List.of(
                buildUser(301L, "zhang_san", "operator"),
                buildUser(302L, "li_si", "operator"));
        // /pending 用本厂查询 (B672 r2), 其余列表 (我发起/已办/抄送) 仍走 findAllById: 各测试只用到其中一个
        lenient().when(userRepository.findAllById(any())).thenReturn(g9Users);
        lenient().when(userRepository.findByFactoryIdAndIdIn(eq(FACTORY_ID), any())).thenReturn(g9Users);
    }

    @Test
    @DisplayName("G9: /my-created 带 moduleCode 先扫全量再筛再分页 —— 命中数不受第 1 页大小限制")
    void my_created_module_filter_scans_all_then_paginates() {
        mockAuth(100L, "f006_finance", "finance_manager");
        stubUsersForG9();
        when(workflowEngine.findCreatedBy(eq(FACTORY_ID), eq(100L), any(Pageable.class)))
                .thenReturn(threeInstancesPage());

        PageResponse<WorkflowInstancePendingDTO> r = controller.getMyCreated(
                FACTORY_ID, AUTH_HEADER, "PURCHASE_ORDER", null, null, null, 1, 1).getData();

        assertEquals(2, r.getTotalElements(), "两条采购单都应命中, 而不是只在当前页 1 条里筛");
        assertEquals(1, r.getContent().size());
        assertEquals("PURCHASE_ORDER", r.getContent().get(0).getModuleCode());
        ArgumentCaptor<Pageable> pc = ArgumentCaptor.forClass(Pageable.class);
        verify(workflowEngine).findCreatedBy(eq(FACTORY_ID), eq(100L), pc.capture());
        assertEquals(0, pc.getValue().getPageNumber());
        assertEquals(2000, pc.getValue().getPageSize());
    }

    @Test
    @DisplayName("G9: /acted 按发起人 + 关键词筛选, 第 2 页读到剩余命中")
    void acted_initiator_and_keyword_filters() {
        mockAuth(100L, "f006_finance", "factory_super_admin");
        stubUsersForG9();
        when(workflowEngine.findActedBy(eq(FACTORY_ID), eq(100L), any(Pageable.class)))
                .thenReturn(threeInstancesPage());

        PageResponse<WorkflowInstancePendingDTO> byInitiator = controller.getActed(
                FACTORY_ID, AUTH_HEADER, null, null, null, "LI_SI", 1, 10).getData();
        assertEquals(2, byInitiator.getTotalElements());
        assertTrue(byInitiator.getContent().stream()
                .allMatch(d -> "li_si".equals(d.getInitiatedByUsername())));

        PageResponse<WorkflowInstancePendingDTO> byKeyword = controller.getActed(
                FACTORY_ID, AUTH_HEADER, null, "zhang", null, null, 1, 10).getData();
        assertEquals(1, byKeyword.getTotalElements());
        assertEquals("i-po1", byKeyword.getContent().get(0).getInstanceId());

        PageResponse<WorkflowInstancePendingDTO> page2 = controller.getActed(
                FACTORY_ID, AUTH_HEADER, null, null, null, "li_si", 2, 1).getData();
        assertEquals(2, page2.getTotalElements());
        assertEquals(1, page2.getContent().size());
    }

    @Test
    @DisplayName("G9: /copied 按负责岗位筛选 —— 岗位不在当前节点 approverRoles 里则排除")
    void copied_approver_role_filter() {
        mockAuth(100L, "f006_finance", "finance_manager");
        stubUsersForG9();
        when(workflowEngine.findCopiedTo(eq(FACTORY_ID), eq(100L), eq("finance_manager"), any(Pageable.class)))
                .thenReturn(threeInstancesPage());

        assertEquals(3, controller.getCopied(FACTORY_ID, AUTH_HEADER, null, null, "finance_manager", null, 1, 20)
                .getData().getTotalElements());
        assertEquals(0, controller.getCopied(FACTORY_ID, AUTH_HEADER, null, null, "quality_manager", null, 1, 20)
                .getData().getTotalElements());
    }

    @Test
    @DisplayName("G9: 无筛选参数时分页参数原样传给 service (不触发全量扫描)")
    void no_filter_keeps_native_pagination() {
        mockAuth(100L, "f006_finance", "finance_manager");
        when(workflowEngine.findCreatedBy(eq(FACTORY_ID), eq(100L), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(), PageRequest.of(2, 5), 0L));

        controller.getMyCreated(FACTORY_ID, AUTH_HEADER, null, null, null, null, 3, 5);

        ArgumentCaptor<Pageable> pc = ArgumentCaptor.forClass(Pageable.class);
        verify(workflowEngine).findCreatedBy(eq(FACTORY_ID), eq(100L), pc.capture());
        assertEquals(2, pc.getValue().getPageNumber());
        assertEquals(5, pc.getValue().getPageSize());
    }

    @Test
    @DisplayName("G9: /pending 关键词筛选在全量待审里命中, 而不是只在当前页")
    void pending_keyword_filter_scans_all_pending() {
        mockAuth(100L, "f006_finance", "finance_manager");
        stubUsersForG9();
        when(workflowEngine.findPendingForRole(eq(FACTORY_ID), eq("finance_manager"), eq(null), any(Pageable.class)))
                .thenReturn(threeInstancesPage());

        PageResponse<WorkflowInstancePendingDTO> r = controller.getPendingForUser(
                FACTORY_ID, AUTH_HEADER, null, "zhang_san", null, null, 1, 20).getData();

        assertEquals(1, r.getTotalElements());
        assertEquals("i-po1", r.getContent().get(0).getInstanceId());
    }

    @Test
    @DisplayName("G9: 扫描被 2000 条上限截断时响应带 truncated/scanLimit; 未截断不带")
    void filtered_scan_over_cap_is_flagged_truncated() {
        mockAuth(100L, "f006_finance", "finance_manager");
        stubUsersForG9();
        ApprovalWorkflowInstance po1 = buildInstance(
                "i-po1", "wf-g9", "PURCHASE_ORDER", "po-1", List.of("approval_finance"), 301L);
        when(workflowEngine.findCreatedBy(eq(FACTORY_ID), eq(100L), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(po1), PageRequest.of(0, 2000), 2500L));

        PageResponse<WorkflowInstancePendingDTO> r = controller.getMyCreated(
                FACTORY_ID, AUTH_HEADER, "PURCHASE_ORDER", null, null, null, 1, 10).getData();
        assertEquals(Boolean.TRUE, r.getTruncated(), "只扫了前 2000 条, 必须告诉前端结果不是全量");
        assertEquals(2000, r.getScanLimit());

        when(workflowEngine.findCreatedBy(eq(FACTORY_ID), eq(100L), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(po1), PageRequest.of(0, 2000), 1L));
        PageResponse<WorkflowInstancePendingDTO> ok = controller.getMyCreated(
                FACTORY_ID, AUTH_HEADER, "PURCHASE_ORDER", null, null, null, 1, 10).getData();
        org.junit.jupiter.api.Assertions.assertNull(ok.getTruncated());
    }

    @Test
    @DisplayName("M4: 报工修正审批摘要一次批量取, 不逐条查库")
    void report_correction_summaries_are_loaded_in_one_batch() {
        ReflectionTestUtils.setField(controller, "productionReportCorrectionService", productionReportCorrectionService);
        mockAuth(100L, "f006_finance", "finance_manager");
        buildWorkflow("wf-g9", "财务审批", "finance_manager");
        when(userRepository.findAllById(any())).thenReturn(List.of(buildUser(301L, "zhang_san", "operator")));
        ApprovalWorkflowInstance c1 = buildInstance(
                "i-c1", "wf-g9", "PRODUCTION_REPORT_CORRECTION", "corr-1", List.of("approval_finance"), 301L);
        ApprovalWorkflowInstance c2 = buildInstance(
                "i-c2", "wf-g9", "PRODUCTION_REPORT_CORRECTION", "corr-2", List.of("approval_finance"), 301L);
        when(workflowEngine.findCreatedBy(eq(FACTORY_ID), eq(100L), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(c1, c2), PageRequest.of(0, 2000), 2L));
        when(productionReportCorrectionService.approvalSummaries(eq(FACTORY_ID), any()))
                .thenReturn(java.util.Map.of(
                        "corr-1", java.util.Map.of("reportId", 11L, "processCategory", "切配"),
                        "corr-2", java.util.Map.of("reportId", 12L, "processCategory", "包装")));

        PageResponse<WorkflowInstancePendingDTO> r = controller.getMyCreated(
                FACTORY_ID, AUTH_HEADER, "PRODUCTION_REPORT_CORRECTION", null, null, null, 1, 10).getData();

        assertEquals(2, r.getContent().size());
        assertEquals("报工 #11 修正（切配）", r.getContent().get(0).getBusinessSummary());
        verify(productionReportCorrectionService, times(1)).approvalSummaries(eq(FACTORY_ID), any());
        verify(productionReportCorrectionService, never()).approvalSummary(anyString(), anyString());
    }
}

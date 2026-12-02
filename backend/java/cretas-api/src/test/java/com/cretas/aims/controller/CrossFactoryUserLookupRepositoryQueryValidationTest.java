package com.cretas.aims.controller;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.impl.workflow.ApprovalPendingQueryTool;
import com.cretas.aims.controller.inventory.ReturnOrderController;
import com.cretas.aims.entity.DecisionAuditLog;
import com.cretas.aims.entity.QualityInspection;
import com.cretas.aims.entity.enums.ReturnType;
import com.cretas.aims.entity.inventory.ReturnOrder;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.repository.DecisionAuditLogRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.QualityInspectionRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.inventory.ReturnOrderItemRepository;
import com.cretas.aims.repository.inventory.ReturnOrderRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.ApprovalWorkflowService;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.NotificationService;
import com.cretas.aims.service.PushNotificationService;
import com.cretas.aims.service.QualityDispositionRuleService;
import com.cretas.aims.service.StateMachineService;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.inventory.impl.ReturnOrderServiceImpl;
import com.cretas.aims.service.quality.QualityDispositionDecisionGuard;
import com.cretas.aims.service.workflow.WorkflowEngineService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B555-FOLLOWUP-1202: 三处按编号查 users 的地方必须只认当前 / 路径工厂的账号。
 *
 * <p>甲、乙两厂各有账号; 甲厂的单据 / 工作流 / 请求上记着乙厂账号的编号 (以及平台账号与甲厂用户撞号)。
 * 走真实入口 (MockMvc → 真控制器 → 真服务; AI 工具走 {@code execute}), UserRepository 是真 JPA 仓储 (H2),
 * 派生查询 {@code findByIdAndFactoryId} / {@code findByFactoryIdAndIdIn} 真执行。
 */
@DataJpaTest(showSql = false, properties = {"spring.flyway.enabled=false"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
@DisplayName("跨厂同号账号: 待审批工具 / 退货单审批人 / 质检处置留痕 只认本厂 users (B555-FOLLOWUP-1202)")
class CrossFactoryUserLookupRepositoryQueryValidationTest {

    private static final String FA = "XF-USR-A";
    private static final String FB = "XF-USR-B";

    /** 甲厂用户; 也是与平台账号撞号的编号 */
    private static final long A_USER = 9201L;
    /** 乙厂用户; 甲厂的单据 / 请求上记着这个编号 */
    private static final long B_USER = 9202L;
    private static final long A_OTHER = 9203L;

    private static final String A_USER_NAME = "甲厂张三";
    private static final String B_USER_NAME = "乙厂李四";
    private static final String A_OTHER_NAME = "甲厂王五";
    private static final String A_USERNAME = "xf_a_zhangsan";
    private static final String B_USERNAME = "xf_b_lisi";
    private static final String A_OTHER_USERNAME = "xf_a_wangwu";

    @Autowired private UserRepository users;
    @Autowired private DecisionAuditLogRepository auditLogs;
    @Autowired private JdbcTemplate jdbc;

    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());

    @BeforeEach
    void seedUsers() {
        jdbc.execute("SET REFERENTIAL_INTEGRITY FALSE");
        jdbc.update("DELETE FROM decision_audit_logs WHERE factory_id IN (?, ?)", FA, FB);
        jdbc.update("DELETE FROM users WHERE factory_id IN (?, ?)", FA, FB);
        user(A_USER, FA, A_USERNAME, A_USER_NAME, "quality_manager");
        user(B_USER, FB, B_USERNAME, B_USER_NAME, "finance_manager");
        user(A_OTHER, FA, A_OTHER_USERNAME, A_OTHER_NAME, "quality_manager");
    }

    // ================================================================ 1. AI 待审批工具

    @Nested
    @DisplayName("ApprovalPendingQueryTool (AI 工具 execute)")
    class PendingQueryTool {

        private WorkflowEngineService engine;
        private ApprovalPendingQueryTool tool;

        @BeforeEach
        void setUp() {
            engine = mock(WorkflowEngineService.class);
            ApprovalWorkflowService workflows = mock(ApprovalWorkflowService.class);
            when(workflows.getById(anyString(), anyString())).thenReturn(Optional.empty());
            tool = new ApprovalPendingQueryTool();
            ReflectionTestUtils.setField(tool, "workflowEngine", engine);
            ReflectionTestUtils.setField(tool, "userRepository", users);
            ReflectionTestUtils.setField(tool, "approvalWorkflowService", workflows);
            ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper().findAndRegisterModules());
        }

        @Test
        @DisplayName("甲厂待审批的发起人记着乙厂同号账号: 不显示乙厂账号名, 本厂发起人照常显示")
        void initiatorFromOtherFactoryIsNotResolved() throws Exception {
            when(engine.findPendingForRole(any(), any(), any(), any(Pageable.class))).thenReturn(new PageImpl<>(List.of(
                    instance("xf-inst-1", B_USER), instance("xf-inst-2", A_OTHER))));

            String out = run(A_USER, "quality_manager");
            System.out.println("[XF-USR] pending tool out=" + out);

            assertThat(out).doesNotContain(B_USERNAME).contains("user#" + B_USER).contains(A_OTHER_USERNAME);
        }

        @Test
        @DisplayName("角色回退: 上下文没角色、编号是乙厂账号 → 不借乙厂账号的角色查甲厂待审批")
        void roleFallbackDoesNotBorrowOtherFactoryUsersRole() throws Exception {
            String out = run(B_USER, null);
            System.out.println("[XF-USR] role fallback out=" + out);

            assertThat(out).contains("无 role");
            verify(engine, never()).findPendingForRole(any(), any(), any(), any(Pageable.class));
        }

        @Test
        @DisplayName("阳性对照: 上下文没角色、编号是本厂账号 → 取本厂账号的角色查询")
        void roleFallbackUsesOwnFactoryUser() throws Exception {
            when(engine.findPendingForRole(any(), any(), any(), any(Pageable.class))).thenReturn(new PageImpl<>(List.of()));
            run(A_USER, null);
            verify(engine).findPendingForRole(org.mockito.ArgumentMatchers.eq(FA),
                    org.mockito.ArgumentMatchers.eq("quality_manager"), any(), any(Pageable.class));
        }

        private String run(long userId, String role) throws Exception {
            Map<String, Object> context = new HashMap<>();
            context.put("factoryId", FA);
            context.put("userId", userId);
            if (role != null) context.put("userRole", role);
            return tool.execute(ToolCall.of("xf-t1", "approval_pending_query", "{}"), context);
        }

        private ApprovalWorkflowInstance instance(String id, long initiatedBy) {
            ApprovalWorkflowInstance inst = new ApprovalWorkflowInstance();
            inst.setId(id);
            inst.setFactoryId(FA);
            inst.setWorkflowId("xf-wf");
            inst.setModuleCode("SALES_ORDER");
            inst.setBusinessEntityId("so-" + id);
            inst.setInitiatedBy(initiatedBy);
            return inst;
        }
    }

    // ================================================================ 2. 退货单审批人姓名

    @Nested
    @DisplayName("ReturnOrderController → ReturnOrderServiceImpl (MockMvc)")
    class ReturnOrders {

        private ReturnOrderRepository returnOrders;
        private MockMvc mvc;

        @BeforeEach
        void setUp() {
            returnOrders = mock(ReturnOrderRepository.class);
            ReturnOrderServiceImpl service = new ReturnOrderServiceImpl(returnOrders,
                    mock(ReturnOrderItemRepository.class), mock(ArApService.class),
                    mock(ApplicationEventPublisher.class));
            ReflectionTestUtils.setField(service, "userRepository", users);
            ReturnOrderController controller = new ReturnOrderController(service, mock(MobileService.class), returnOrders);
            mvc = MockMvcBuilders.standaloneSetup(controller).build();
        }

        @Test
        @DisplayName("列表: 甲厂退货单审批人记着乙厂同号账号 → 不显示乙厂人名; 本厂审批人照常")
        void listDoesNotResolveOtherFactoryApprover() throws Exception {
            ReturnOrder foreign = order("xf-ro-1", B_USER);
            ReturnOrder own = order("xf-ro-2", A_OTHER);
            when(returnOrders.findByFactoryIdOrderByCreatedAtDesc(anyString(), any(Pageable.class)))
                    .thenReturn(new PageImpl<>(List.of(foreign, own)));

            String body = getBody("/api/mobile/{f}/return-orders", FA);
            System.out.println("[XF-USR] return list=" + body);
            JsonNode rows = json.readTree(body).path("data").path("content");
            assertThat(rows).hasSize(2);
            assertThat(rows.get(0).path("approvedByName").isNull()).as(body).isTrue();
            assertThat(rows.get(1).path("approvedByName").asText()).isEqualTo(A_OTHER_NAME);
            assertThat(body).doesNotContain(B_USER_NAME);
        }

        @Test
        @DisplayName("详情: 甲厂退货单审批人记着乙厂同号账号 → 不显示乙厂人名")
        void detailDoesNotResolveOtherFactoryApprover() throws Exception {
            when(returnOrders.findByIdAndFactoryId("xf-ro-1", FA)).thenReturn(Optional.of(order("xf-ro-1", B_USER)));
            when(returnOrders.findByIdAndFactoryId("xf-ro-2", FA)).thenReturn(Optional.of(order("xf-ro-2", A_OTHER)));

            String foreign = getBody("/api/mobile/{f}/return-orders/xf-ro-1", FA);
            System.out.println("[XF-USR] return detail=" + foreign);
            assertThat(foreign).doesNotContain(B_USER_NAME);
            assertThat(json.readTree(foreign).path("data").path("approvedByName").isNull()).isTrue();

            String own = getBody("/api/mobile/{f}/return-orders/xf-ro-2", FA);
            assertThat(json.readTree(own).path("data").path("approvedByName").asText()).isEqualTo(A_OTHER_NAME);
        }

        private String getBody(String url, String factoryId) throws Exception {
            return mvc.perform(get(url, factoryId)).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        }

        private ReturnOrder order(String id, long approvedBy) {
            ReturnOrder o = new ReturnOrder();
            o.setId(id);
            o.setFactoryId(FA);
            o.setReturnType(ReturnType.SALES_RETURN);
            o.setApprovedBy(approvedBy);
            return o;
        }
    }

    // ================================================================ 3. 质检处置申请留痕姓名 (写路径)

    @Nested
    @DisplayName("QualityDispositionController /apply (MockMvc, 写 decision_audit_logs)")
    class QualityDispositionApply {

        private static final String INSPECTION_ID = "xf-qi-1";
        private static final long BATCH_ID = 9290L;
        private MockMvc mvc;

        @BeforeEach
        void setUp() {
            QualityInspectionRepository inspections = mock(QualityInspectionRepository.class);
            QualityInspection inspection = new QualityInspection();
            inspection.setId(INSPECTION_ID);
            inspection.setFactoryId(FA);
            inspection.setProductionBatchId(BATCH_ID);
            when(inspections.findById(INSPECTION_ID)).thenReturn(Optional.of(inspection));
            QualityDispositionDecisionGuard guard = mock(QualityDispositionDecisionGuard.class);
            when(guard.lockInspection(any(), any())).thenAnswer(inv -> inv.getArgument(1));

            QualityDispositionController controller = new QualityDispositionController(guard,
                    mock(QualityDispositionRuleService.class), inspections, auditLogs,
                    mock(ProductionBatchRepository.class), mock(StateMachineService.class),
                    mock(NotificationService.class), mock(PushNotificationService.class));
            ReflectionTestUtils.setField(controller, "userRepository", users);
            mvc = MockMvcBuilders.standaloneSetup(controller).build();
        }

        @Test
        @DisplayName("乙厂账号编号在甲厂路径上申请: 留痕不写乙厂人名, 退回令牌用户名")
        void otherFactoryUserIdDoesNotStoreOtherFactoryName() throws Exception {
            JsonNode data = apply(B_USER, "token_b_user", null);
            System.out.println("[XF-USR] qd cross-factory=" + data);
            assertThat(data.path("applicantName").asText()).isEqualTo("token_b_user");
            assertThat(storedExecutorNames()).containsExactly("token_b_user");
        }

        @Test
        @DisplayName("平台账号与甲厂用户撞号: 留痕写「平台管理员#编号」(ActorIdentityGuard.resolveActingUser), 不写甲厂张三")
        void platformActorCollidingWithFactoryUserStoresPlatformIdentity() throws Exception {
            JsonNode data = apply(A_USER, "platform_ops",
                    new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, A_USER, null, "platform_admin"));
            System.out.println("[XF-USR] qd platform=" + data);
            assertThat(data.path("applicantName").asText()).isEqualTo("平台管理员#" + A_USER);
            assertThat(storedExecutorNames()).containsExactly("平台管理员#" + A_USER);
        }

        @Test
        @DisplayName("阳性对照: 甲厂本厂用户申请 → 留痕写本厂姓名")
        void ownFactoryUserStoresOwnName() throws Exception {
            JsonNode data = apply(A_OTHER, "token_a_other",
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, A_OTHER, FA, "quality_manager"));
            assertThat(data.path("applicantName").asText()).isEqualTo(A_OTHER_NAME);
            assertThat(storedExecutorNames()).containsExactly(A_OTHER_NAME);
        }

        private JsonNode apply(long userId, String tokenUsername, AuthenticatedActor actor) throws Exception {
            Map<String, Object> req = new HashMap<>();
            req.put("inspectionId", INSPECTION_ID);
            req.put("batchId", BATCH_ID);
            req.put("actionCode", "SCRAP");
            req.put("reason", "跨厂同号回归");
            req.put("applicantId", userId);
            req.put("applicantName", "请求体里自称的名字");
            MockHttpServletRequestBuilder builder = post("/api/mobile/{f}/quality-disposition/apply", FA)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(req))
                    .requestAttr("userId", userId)
                    .requestAttr("username", tokenUsername);
            if (actor != null) builder = builder.requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor);
            String body = mvc.perform(builder).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            JsonNode root = json.readTree(body);
            assertThat(root.path("success").asBoolean()).as(body).isTrue();
            assertThat(body).doesNotContain(B_USER_NAME).doesNotContain(A_USER_NAME);
            return root.path("data");
        }

        private List<String> storedExecutorNames() {
            return auditLogs.findAll().stream()
                    .filter(l -> FA.equals(l.getFactoryId()))
                    .map(DecisionAuditLog::getExecutorName)
                    .toList();
        }
    }

    private void user(long id, String factoryId, String username, String fullName, String role) {
        jdbc.update("INSERT INTO users (id, factory_id, username, password_hash, full_name, role_code, is_active, "
                        + "created_at, updated_at) VALUES (?, ?, ?, 'x', ?, ?, TRUE, NOW(), NOW())",
                id, factoryId, username, fullName, role);
    }
}

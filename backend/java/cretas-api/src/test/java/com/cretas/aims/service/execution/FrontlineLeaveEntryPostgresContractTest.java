package com.cretas.aims.service.execution;

import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.hr.LeaveRequestApproveTool;
import com.cretas.aims.ai.tool.impl.hr.LeaveRequestQueryTool;
import com.cretas.aims.ai.tool.impl.hr.LeaveRequestSubmitTool;
import com.cretas.aims.ai.tool.impl.hr.LeaveRequestWithdrawTool;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.service.hr.LeaveRequestService;
import com.cretas.aims.service.hr.CompTimeService;
import com.cretas.aims.service.hr.impl.CompTimeServiceImpl;
import com.cretas.aims.event.listener.CompTimeEventListener;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.controller.AiFrontlineGrantController;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.entity.hr.LeaveBalance;
import com.cretas.aims.entity.hr.LeaveRequest;
import com.cretas.aims.entity.hr.enums.HrRequestStatus;
import com.cretas.aims.entity.hr.enums.LeaveType;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.AiFrontlineIntentGrantRepository;
import com.cretas.aims.repository.hr.LeaveBalanceRepository;
import com.cretas.aims.repository.hr.LeaveRequestRepository;
import com.cretas.aims.repository.intent.IntentPreviewTokenRepository;
import com.cretas.aims.entity.conversation.ConversationSession;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.ApprovalChainService;
import com.cretas.aims.service.PreviewTokenService;
import com.cretas.aims.service.hr.impl.LeaveBalanceServiceImpl;
import com.cretas.aims.service.hr.impl.LeaveRequestServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.permission.PlatformRolePermission;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.service.impl.PreviewTokenServiceImpl;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.json.AutoConfigureJson;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/** Real HTTP entry, JWT-established actor fixture, real RBAC, preview token and leaves in disposable PG.
 * Only the recognizer/parameter model and the factory's approval policy supply fixture answers.
 */
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_URL", matches = ".+")
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@AutoConfigureJson
@ActiveProfiles("test")
@EntityScan("com.cretas.aims.entity")
@EnableJpaRepositories("com.cretas.aims.repository")
@Import({CompTimeServiceImpl.class, CompTimeEventListener.class, PermissionServiceImpl.class, ToolRbacGuard.class, ToolRbacEnforcer.class,
        LeaveRequestServiceImpl.class, LeaveBalanceServiceImpl.class, PreviewTokenServiceImpl.class,
        LeaveRequestSubmitTool.class, LeaveRequestWithdrawTool.class, LeaveRequestQueryTool.class, LeaveRequestApproveTool.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class FrontlineLeaveEntryPostgresContractTest {
    private static final String FACTORY = "F006";
    private static final String OTHER_FACTORY = "F007";
    private static final String SUBMIT = "HR_LEAVE_SUBMIT";
    private static final String SUBMIT_PERMISSIONS = "hr:read,hr:leave_submit_self,hr:read_write";
    private static final String PATH = "/api/mobile/{factoryId}/ai-intents";
    private static final String GRANTS = "/api/mobile/{factoryId}/ai-frontline-grants/{role}/{intent}";
    private static final String REQUEST = "我要请假明天一天";
    private static final String BEHALF = "我要替张三请假明天一天";
    private static final String QUERY = "查询张三的请假记录";
    private static final String APPROVE = "批准张三的请假";

    @Autowired private UserRepository users;
    @Autowired private FactoryRepository factories;
    @Autowired private LeaveBalanceRepository balances;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PermissionServiceImpl permissions;
    @Autowired private FactoryModuleConfigRepository configs;
    @Autowired private PlatformRolePermissionRepository roles;
    @Autowired private LeaveRequestRepository leaves;
    @Autowired private AiFrontlineIntentGrantRepository overrides;
    @Autowired private IntentPreviewTokenRepository tokens;
    @Autowired private PreviewTokenService tokenService;
    @Autowired private ObjectMapper mapper;
    @Autowired private LeaveRequestSubmitTool submit;
    @Autowired private LeaveRequestWithdrawTool withdraw;
    @Autowired private LeaveRequestService leaveService;
    @Autowired private CompTimeService compTime;
    @Autowired private com.cretas.aims.repository.FactorySettingsRepository settings;
    private final java.util.concurrent.atomic.AtomicBoolean leaveEnabled = new java.util.concurrent.atomic.AtomicBoolean(true);
    @Autowired private LeaveRequestQueryTool query;
    @Autowired private LeaveRequestApproveTool approve;
    @Autowired private ToolRbacGuard rbacGuard;
    @Autowired private ToolRbacEnforcer rbac;
    @MockBean private ApprovalChainService approvalChain;

    private User operator;
    private User teammate;
    private User otherFactoryUser;
    private User manager;
    private User salesManager;
    private User dispatcher;
    private LocalDate tomorrow;
    private final List<SseStreamingService> streams = new java.util.ArrayList<>();

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        registry.add("spring.datasource.url", () -> url + "?stringtype=unspecified");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");
        registry.add("spring.flyway.enabled", () -> "false");
    }

    @BeforeEach
    void seed() {
        configs.deleteAllInBatch();
        roles.deleteAllInBatch();
        tokens.deleteAllInBatch();
        overrides.deleteAllInBatch();
        leaves.deleteAllInBatch();
        balances.deleteAllInBatch();
        users.deleteAllInBatch();
        for (String id : List.of(FACTORY, OTHER_FACTORY)) {
            if (!factories.existsById(id)) {
                Factory factory = new Factory();
                factory.setId(id);
                factory.setName(id);
                factory.setType(FactoryType.FACTORY);
                factory.setIsActive(true);
                factories.saveAndFlush(factory);
            }
        }
        operator = user(FACTORY, "operator", "operator-leave");
        teammate = user(FACTORY, "operator", "teammate-leave");
        otherFactoryUser = user(OTHER_FACTORY, "operator", "other-leave");
        manager = user(FACTORY, "factory_super_admin", "manager-leave");
        dispatcher = user(FACTORY, "dispatcher", "dispatcher-leave");
        salesManager = user(FACTORY, "sales_manager", "sales-leave");
        tomorrow = LlmParameterGrounding.relativeDateToday().plusDays(1);
        when(approvalChain.requiresApproval(anyString(), any(), any())).thenReturn(true);
    }

    private void seedHrRead() {
        configs.saveAndFlush(FactoryModuleConfig.builder().factoryId(FACTORY).moduleCode("hr")
                .configVersion(1).roleModuleOverride(Map.of()).build());
        PlatformRolePermission row = new PlatformRolePermission();
        row.setRoleCode("dispatcher");
        row.setModuleCode("hr");
        row.setPermissionLevel("r");
        roles.saveAndFlush(row);
    }

    @Test
    void configuredDispatcherSelf() throws Exception {
        seedHrRead();
        var execute = StreamTurnCollectorEntryParityContractTest.Entry.EXECUTE;
        var mvc = entry(execute, submit, SUBMIT, SUBMIT_PERMISSIONS, REQUEST, Map.of());
        JsonNode preview = run(mvc, execute, dispatcher, FACTORY, Map.of("userInput", REQUEST, "mode", "WRITE"));
        assertThat(preview.path("status").asText()).isEqualTo("PREVIEW");
        assertThat(preview.at("/confirmableAction/newValues/申请人").asText()).isEqualTo("本人");
        assertThat(leaves.count()).isZero();
    }

    @Test
    void configuredPreviewChecksPermissionBeforeDisabledSwitch() throws Exception {
        seedHrRead();
        var mvc = entry(StreamTurnCollectorEntryParityContractTest.Entry.EXECUTE, submit,
                SUBMIT, null, REQUEST, Map.of(), false); // Legacy intent without an earlier intent-level denial.
        for (User actor : List.of(dispatcher, salesManager)) {
            var request = Map.of("userInput", REQUEST, "intentCode", SUBMIT, "previewOnly", true,
                    "context", Map.of("applicantScope", "SELF", "startDate", tomorrow.toString(),
                            "endDate", tomorrow.toString()));
            JsonNode result = body(mvc, auth(post(PATH + "/preview", FACTORY), actor)
                    .contentType("application/json").content(mapper.writeValueAsString(request))).path("data");
            if (actor == dispatcher) {
                assertThat(result.path("status").asText()).isEqualTo("TOOL_DISABLED");
            } else {
                assertDenied(result);
            }
            assertThat(result.hasNonNull("confirmableAction")).isFalse();
        }
        assertThat(tokens.count()).isZero();
        assertThat(leaves.count()).isZero();
    }

    @AfterEach
    void closeStreams() {
        streams.forEach(SseStreamingService::destroy);
    }

    @ParameterizedTest
    @EnumSource(StreamTurnCollectorEntryParityContractTest.Entry.class)
    void hrReadOnlyDispatcherCanConfirmOwnLeave(StreamTurnCollectorEntryParityContractTest.Entry entry) throws Exception {
        MockMvc mvc = entry(entry, submit, SUBMIT, SUBMIT_PERMISSIONS, REQUEST, Map.of());
        JsonNode preview = run(mvc, entry, dispatcher, FACTORY, Map.of("userInput", REQUEST, "mode", "WRITE"));
        assertThat(preview.path("status").asText()).isEqualTo("PREVIEW");
        assertThat(preview.at("/confirmableAction/newValues/申请人").asText()).isEqualTo("本人");
        assertThat(leaves.count()).isZero();
        assertThat(tokens.count()).isOne();

        assertThat(confirm(mvc, dispatcher, FACTORY, preview).path("status").asText()).isEqualTo("SUCCESS");
        assertThat(leaves.findAll()).singleElement().satisfies(leave -> {
            assertThat(leave.getFactoryId()).isEqualTo(FACTORY);
            assertThat(leave.getUserId()).isEqualTo(dispatcher.getId());
            assertThat(leave.getStatus()).isEqualTo(HrRequestStatus.SUBMITTED);
        });
    }

    @ParameterizedTest
    @EnumSource(StreamTurnCollectorEntryParityContractTest.Entry.class)
    void hrReadOnlyDispatcherCannotFileForAnotherUser(StreamTurnCollectorEntryParityContractTest.Entry entry) throws Exception {
        seedHrRead();
        MockMvc behalf = entry(entry, submit, SUBMIT, SUBMIT_PERMISSIONS, BEHALF, Map.of("applicantName", "张三"));
        JsonNode denied = run(behalf, entry, dispatcher, FACTORY, Map.of("userInput", BEHALF, "mode", "WRITE",
                "context", Map.of("applicantUserId", teammate.getId())));
        assertThat(denied.path("message").asText()).contains("只能为本人");
        assertThat(denied.hasNonNull("confirmableAction")).isFalse();
        assertThat(tokens.count()).isZero();
        assertThat(leaves.count()).isZero();
    }

    @ParameterizedTest
    @EnumSource(StreamTurnCollectorEntryParityContractTest.Entry.class)
    void operatorOnlyWritesTheirOwnLeaveAfterConfirm(StreamTurnCollectorEntryParityContractTest.Entry entry) throws Exception {
        seedHrRead();
        MockMvc mvc = entry(entry, submit, SUBMIT, SUBMIT_PERMISSIONS, REQUEST, Map.of("durationHours", 1));
        JsonNode preview = run(mvc, entry, operator, FACTORY,
                Map.of("userInput", REQUEST, "mode", "WRITE", "context", Map.of(
                        "confirmed", true, "userId", teammate.getId(), "factoryId", OTHER_FACTORY)));
        assertThat(preview.path("status").asText()).isEqualTo("PREVIEW");
        assertThat(preview.at("/confirmableAction/newValues/请假类型").asText()).isEqualTo("事假");
        assertThat(preview.at("/confirmableAction/newValues/申请人").asText()).isEqualTo("本人");
        assertThat(preview.at("/confirmableAction/newValues/请假时间").asText())
                .contains(tomorrow.toString(), "1 天", "8 小时");
        assertThat(leaves.count()).isZero();
        assertThat(tokens.count()).isOne();

        JsonNode response = confirm(mvc, operator, FACTORY, preview);
        assertThat(response.path("status").asText()).isEqualTo("SUCCESS");
        assertThat(leaves.findAll()).singleElement().satisfies(leave -> {
            assertThat(leave.getFactoryId()).isEqualTo(FACTORY);
            assertThat(leave.getUserId()).isEqualTo(operator.getId());
            assertThat(leave.getStartDate()).isEqualTo(tomorrow);
            assertThat(leave.getEndDate()).isEqualTo(tomorrow);
            assertThat(leave.getDurationHours()).isEqualByComparingTo("8");
            assertThat(leave.getStatus()).isEqualTo(HrRequestStatus.SUBMITTED);
        });
    }

    @ParameterizedTest
    @EnumSource(StreamTurnCollectorEntryParityContractTest.Entry.class)
    void operatorCannotSubmitForSomeoneElseQueryOrApprove(StreamTurnCollectorEntryParityContractTest.Entry entry) throws Exception {
        LeaveRequest existing = leaves.save(LeaveRequest.builder().factoryId(FACTORY).userId(teammate.getId())
                .leaveType(LeaveType.PERSONAL).startDate(tomorrow.plusDays(2)).endDate(tomorrow.plusDays(2))
                .durationHours(BigDecimal.valueOf(8)).status(HrRequestStatus.SUBMITTED).build());
        MockMvc behalf = entry(entry, submit, SUBMIT, SUBMIT_PERMISSIONS, BEHALF, Map.of("applicantName", "张三"));
        JsonNode byId = run(behalf, entry, operator, FACTORY, Map.of("userInput", BEHALF, "mode", "WRITE",
                "context", Map.of("applicantUserId", teammate.getId())));
        assertThat(byId.path("message").asText()).contains("只能为本人");
        assertThat(byId.hasNonNull("confirmableAction")).isFalse();
        assertThat(tokens.count()).isZero();
        assertThat(leaves.count()).isOne();
        JsonNode refusal = run(behalf, entry, operator, FACTORY, Map.of("userInput", BEHALF, "mode", "WRITE"));
        assertThat(refusal.path("message").asText()).contains("只能为本人");
        assertThat(refusal.path("confirmableAction").isNull() || refusal.path("confirmableAction").isMissingNode()).isTrue();

        MockMvc read = entry(entry, query, "HR_LEAVE_REQUEST_QUERY", "hr:read,hr:read_write", QUERY, Map.of());
        assertDenied(run(read, entry, operator, FACTORY, Map.of("userInput", QUERY, "mode", "READ",
                "context", Map.of("scope", "all", "leaveRequestId", existing.getId()))));
        MockMvc approval = entry(entry, approve, "HR_LEAVE_APPROVE", "hr:read_write", APPROVE, Map.of());
        assertDenied(run(approval, entry, operator, FACTORY, Map.of("userInput", APPROVE, "mode", "WRITE",
                "context", Map.of("decision", "APPROVE", "leaveRequestId", existing.getId()))));
        assertThat(leaves.findAll()).singleElement().satisfies(leave -> {
            assertThat(leave.getId()).isEqualTo(existing.getId());
            assertThat(leave.getStatus()).isEqualTo(HrRequestStatus.SUBMITTED);
        });
        assertThat(tokens.count()).isZero();
    }

    @ParameterizedTest
    @EnumSource(StreamTurnCollectorEntryParityContractTest.Entry.class)
    void factoryCanCloseAndReopenAndPendingProofCannotBypass(StreamTurnCollectorEntryParityContractTest.Entry entry) throws Exception {
        MockMvc mvc = entry(entry, submit, SUBMIT, SUBMIT_PERMISSIONS, REQUEST, Map.of());
        JsonNode request = mapper.valueToTree(Map.of("userInput", REQUEST, "mode", "WRITE"));
        JsonNode preview = run(mvc, entry, operator, FACTORY, request);
        assertThat(preview.path("status").asText()).isEqualTo("PREVIEW");
        JsonNode closed = body(mvc, auth(delete(GRANTS, FACTORY, "operator", SUBMIT), manager)
                .requestAttr("userId", manager.getId()));
        assertThat(closed.path("success").asBoolean()).isTrue();
        assertThat(closed.at("/data/description").asText()).contains("仅限本人", "HR 模块", "在此关闭");
        assertThat(closed.at("/data/grantedRoles").toString()).doesNotContain("\"operator\"");
        assertThat(overrides.findAll()).singleElement().satisfies(row -> {
            assertThat(row.getFactoryId()).isEqualTo(FACTORY);
            assertThat(row.isEnabled()).isFalse();
        });
        JsonNode refused = run(mvc, entry, operator, FACTORY, request);
        assertThat(refused.path("message").asText()).contains("工厂已关闭该岗位的 AI 请假提交");
        assertThat(confirm(mvc, operator, FACTORY, preview).path("message").asText())
                .contains("工厂已关闭该岗位的 AI 请假提交");
        assertThat(leaves.count()).isZero();
        JsonNode reopened = body(mvc, auth(put(GRANTS, FACTORY, "operator", SUBMIT), manager)
                .requestAttr("userId", manager.getId()));
        assertThat(reopened.at("/data/grantedRoles").toString()).contains("\"operator\"");
        assertThat(run(mvc, entry, operator, FACTORY, request).path("status").asText()).isEqualTo("PREVIEW");
    }

    @ParameterizedTest
    @EnumSource(StreamTurnCollectorEntryParityContractTest.Entry.class)
    void toolGateAndTenantCheckStillApplyWithLegacyIntentConfig(StreamTurnCollectorEntryParityContractTest.Entry entry) throws Exception {
        seedHrRead();
        MockMvc mvc = entry(entry, submit, SUBMIT, null, REQUEST, Map.of());
        var request = Map.of("userInput", REQUEST, "mode", "WRITE");
        // The default viewer has hr:read. Use a role with none of the leave permissions.
        assertDenied(run(mvc, entry, salesManager, FACTORY, request));
        assertDenied(run(mvc, entry, operator, OTHER_FACTORY, request));
        assertThat(tokens.count()).isZero();
        assertThat(leaves.count()).isZero();
    }

    @ParameterizedTest
    @EnumSource(StreamTurnCollectorEntryParityContractTest.Entry.class)
    void hrWriterCannotDelegateButCanConfirmOwnLeave(StreamTurnCollectorEntryParityContractTest.Entry entry) throws Exception {
        assertThat(permissions.hasFreshPermission(manager, "hr:read_write")).isTrue();
        when(approvalChain.requiresApproval(anyString(), any(), any())).thenReturn(false);
        // Hibernate DDL omits the generated expression used by PostgreSQL in production.
        jdbc.execute("ALTER TABLE leave_balances DROP COLUMN balance_hours, ADD COLUMN balance_hours "
                + "numeric(8,2) GENERATED ALWAYS AS (earned_hours - used_hours) STORED");
        for (User user : List.of(teammate, manager)) {
            balances.saveAndFlush(LeaveBalance.builder().factoryId(FACTORY).userId(user.getId())
                    .yearMonth(YearMonth.from(tomorrow).toString()).leaveType(LeaveType.ANNUAL)
                    .earnedHours(BigDecimal.valueOf(40)).build());
        }
        MockMvc mvc = entry(entry, submit, SUBMIT, SUBMIT_PERMISSIONS, BEHALF, Map.of("applicantName", "张三"));
        for (Map<String, Object> context : List.<Map<String, Object>>of(
                Map.of("leaveType", "ANNUAL", "applicantUserId", teammate.getId()),
                Map.of("leaveType", "ANNUAL"),
                Map.of("leaveType", "ANNUAL", "applicantUserId", otherFactoryUser.getId()))) {
            JsonNode denied = run(mvc, entry, manager, FACTORY, Map.of("userInput", BEHALF, "mode", "WRITE",
                    "context", context));
            assertThat(denied.path("status").asText()).isNotEqualTo("PREVIEW");
            assertThat(denied.path("message").asText()).contains("只能为本人");
            assertThat(denied.hasNonNull("confirmableAction")).isFalse();
            assertThat(tokens.count()).isZero();
            assertThat(leaves.count()).isZero();
            assertBalance(teammate, 40);
            assertBalance(manager, 40);
        }

        MockMvc own = entry(entry, submit, SUBMIT, SUBMIT_PERMISSIONS, REQUEST, Map.of());
        JsonNode preview = run(own, entry, manager, FACTORY, Map.of("userInput", REQUEST, "mode", "WRITE",
                "context", Map.of("leaveType", "ANNUAL")));
        assertThat(preview.path("status").asText()).isEqualTo("PREVIEW");
        assertThat(preview.at("/confirmableAction/newValues/申请人").asText()).isEqualTo("本人");
        assertThat(confirm(own, manager, OTHER_FACTORY, preview).path("status").asText()).isNotEqualTo("SUCCESS");
        assertThat(leaves.count()).isZero();
        assertThat(confirm(own, manager, FACTORY, preview).path("status").asText()).isEqualTo("SUCCESS");
        assertThat(leaves.findAll()).singleElement().satisfies(leave -> {
            assertThat(leave.getUserId()).isEqualTo(manager.getId());
            assertThat(leave.getFactoryId()).isEqualTo(FACTORY);
            assertThat(leave.getApproverIds()).isEqualTo("[" + manager.getId() + "]");
        });
        assertBalance(teammate, 40);
        assertBalance(manager, 32);
    }

    @Test
    void migrationRegistersOnlyTheSelfServiceTool() throws Exception {
        var sql = new org.springframework.core.io.ClassPathResource(
                "db/flyway/V20261214_6758__hr_leave_withdraw.sql").getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        jdbc.execute(sql);
        jdbc.execute(sql);
        var update = new org.springframework.core.io.ClassPathResource(
                "db/flyway/V20261215_6759__leave_withdraw_by_date.sql").getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        jdbc.execute(update);
        jdbc.execute(update);
        assertThat(jdbc.queryForObject("select description from ai_intent_configs where factory_id is null "
                + "and intent_code = ?", String.class, WITHDRAW)).contains("可按请假日期或单号查找");
        assertThat(jdbc.queryForObject("select required_permission from ai_intent_configs "
                + "where intent_code = ? and tool_name = ? and is_active and business_type = 'COMMON'",
                String.class, WITHDRAW, withdraw.getToolName())).isEqualTo(SUBMIT_PERMISSIONS);
    }

    private LeaveRequest addLeave(String factory, User owner, LocalDate date, LeaveType type) {
        return leaves.saveAndFlush(LeaveRequest.builder().factoryId(factory).userId(owner.getId())
                .leaveType(type).startDate(date).endDate(date.plusDays(1)).durationHours(BigDecimal.valueOf(8))
                .status(HrRequestStatus.SUBMITTED).build());
    }

    private JsonNode byDate(LocalDate date, Map<String, Object> extra) throws Exception {
        String text = "帮我把 " + date.getMonthValue() + " 月 " + date.getDayOfMonth() + " 号的请假撤回";
        Map<String, Object> slots = new java.util.HashMap<>(extra);
        slots.put("leaveDate", date.toString());
        MockMvc mvc = entry(EXECUTE, withdraw, WITHDRAW, SUBMIT_PERMISSIONS, text, slots);
        return run(mvc, EXECUTE, operator, FACTORY, Map.of("userInput", text, "mode", "WRITE"));
    }

    @Test
    void dateBindsOnlyOwnAnnualAndRestoresBalanceDespiteInventedId() throws Exception {
        LeaveRequest req = approved(operator);
        addLeave(FACTORY, operator, tomorrow.plusDays(2), LeaveType.PERSONAL);
        String text = "帮我把 " + tomorrow.getMonthValue() + " 月 " + tomorrow.getDayOfMonth() + " 号的请假撤回";
        MockMvc mvc = entry(EXECUTE, withdraw, WITHDRAW, SUBMIT_PERMISSIONS, text,
                Map.of("leaveRequestId", "invented", "leaveDate", tomorrow.toString()));
        JsonNode preview = run(mvc, EXECUTE, operator, FACTORY, Map.of("userInput", text, "mode", "WRITE"));
        assertThat(preview.at("/confirmableAction/previewData/data/leaveRequestId").asText())
                .isEqualTo(req.getId());
        unchanged(req, operator);
        assertThat(confirm(mvc, operator, FACTORY, preview).path("status").asText()).isEqualTo("SUCCESS");
        assertThat(leaves.findById(req.getId()).orElseThrow().getStatus()).isEqualTo(HrRequestStatus.CANCELLED);
        assertBalance(operator, 40);
    }

    @Test
    void dateExcludesOtherActor() throws Exception {
        addLeave(FACTORY, teammate, tomorrow, LeaveType.SICK);
        assertNoDateMatch();
    }

    @Test
    void dateExcludesOtherFactory() throws Exception {
        addLeave(OTHER_FACTORY, operator, tomorrow, LeaveType.SICK);
        assertNoDateMatch();
    }

    private void assertNoDateMatch() throws Exception {
        JsonNode response = byDate(tomorrow, Map.of());
        assertThat(response.path("message").asText()).contains("没有找到你", "可撤回的请假").doesNotContain("病假");
        assertThat(tokens.count()).isZero();
    }

    @Test
    void dateChoicesOnlyShowOwnOverlappingActiveRows() throws Exception {
        addLeave(FACTORY, operator, tomorrow, LeaveType.PERSONAL);
        addLeave(FACTORY, operator, tomorrow.plusDays(1), LeaveType.ANNUAL);
        addLeave(FACTORY, teammate, tomorrow, LeaveType.SICK);
        addLeave(OTHER_FACTORY, operator, tomorrow, LeaveType.MARRIAGE);
        JsonNode response = byDate(tomorrow.plusDays(1), Map.of());
        assertThat(response.path("status").asText()).isEqualTo("NEED_MORE_INFO");
        assertThat(response.path("message").asText()).contains("事假", "年假", "待审批", tomorrow.toString())
                .doesNotContain("病假", "婚假");
        assertThat(tokens.count()).isZero();
    }

    @Test
    void dateScopeDefaultsOnlyWhenOmitted() throws Exception {
        var own = approved(operator);
        assertThat(byDate(tomorrow, Map.of("applicantScope", "UNKNOWN")).path("message").asText())
                .contains("只能撤回本人");
        assertThat(tokens.count()).isZero();
        assertThat(byDate(tomorrow, Map.of()).at("/confirmableAction/previewData/data/leaveRequestId").asText())
                .isEqualTo(own.getId());
    }

    @Test
    void dateChoiceFallbackAsksForDate() {
        addLeave(FACTORY, operator, tomorrow, LeaveType.PERSONAL);
        addLeave(FACTORY, operator, tomorrow, LeaveType.SICK);
        var choices = withdraw.resolveChoices(FACTORY, operator.getId(), Map.of("leaveDate", tomorrow.toString()), null);
        assertThat(choices.rephraseHint()).contains("哪天").doesNotContain("单号");
    }

    @Test
    void dateChoiceReplyBindsFirstOfferedLeave() throws Exception {
        var first = addLeave(FACTORY, operator, tomorrow, LeaveType.PERSONAL);
        var second = addLeave(FACTORY, operator, tomorrow.plusDays(1), LeaveType.ANNUAL);
        String text = "撤回" + tomorrow.plusDays(1) + "的请假";
        // The extractor echoes the wrong UUID on both turns. Only the session can supply the selected id.
        var mvc = entry(EXECUTE, withdraw, WITHDRAW, SUBMIT_PERMISSIONS, text,
                Map.of("leaveDate", tomorrow.plusDays(1).toString(), "leaveRequestId", second.getId()));
        var asked = run(mvc, EXECUTE, operator, FACTORY, Map.of("userInput", text, "mode", "WRITE"));
        assertThat(asked.path("status").asText()).isEqualTo("NEED_MORE_INFO");
        assertThat(asked.path("message").asText()).contains("1. " + tomorrow, "事假", "年假", "请回复序号");
        assertThat(tokens.count()).isZero();
        String session = asked.path("sessionId").asText();
        assertThat(session).isNotBlank();
        var preview = run(mvc, EXECUTE, operator, FACTORY,
                Map.of("userInput", "1", "mode", "WRITE", "sessionId", session));
        assertThat(preview.at("/confirmableAction/previewData/data/leaveRequestId").asText())
                .as("preview after reply: %s", preview).isEqualTo(first.getId());
        assertThat(confirm(mvc, operator, FACTORY, preview).path("status").asText()).isEqualTo("SUCCESS");
        assertThat(leaves.findById(first.getId()).orElseThrow().getStatus()).isEqualTo(HrRequestStatus.CANCELLED);
        assertThat(leaves.findById(second.getId()).orElseThrow().getStatus()).isEqualTo(HrRequestStatus.SUBMITTED);
    }

    @Test
    void noDateStartedLeaveNeedsSupervisor() throws Exception {
        addLeave(FACTORY, operator, tomorrow.minusDays(2), LeaveType.SICK);
        String text = "撤回我的请假";
        var mvc = entry(EXECUTE, withdraw, WITHDRAW, SUBMIT_PERMISSIONS, text, Map.of());
        assertThat(run(mvc, EXECUTE, operator, FACTORY, Map.of("userInput", text, "mode", "WRITE"))
                .path("message").asText()).contains("假期已开始，请联系主管处理");
        assertThat(tokens.count()).isZero();
    }

    @Test
    void dateLiteralTeammateIdCannotFallBackToOwn() throws Exception {
        var own = approved(operator);
        var other = addLeave(FACTORY, teammate, tomorrow, LeaveType.SICK);
        String text = "撤回" + tomorrow + "的请假，单号 " + other.getId();
        var mvc = entry(EXECUTE, withdraw, WITHDRAW, SUBMIT_PERMISSIONS, text,
                Map.of("leaveDate", tomorrow.toString(), "leaveRequestId", other.getId()));
        var refused = run(mvc, EXECUTE, operator, FACTORY, Map.of("userInput", text, "mode", "WRITE"));
        assertThat(refused.path("message").asText()).contains("只能撤回本人");
        assertThat(tokens.count()).isZero();
        unchanged(own, operator);
        assertThat(leaves.findById(other.getId()).orElseThrow().getStatus()).isEqualTo(HrRequestStatus.SUBMITTED);
    }

    @Test
    void dateSwitchOffBeforeConfirm() throws Exception {
        var own = approved(operator);
        String text = "撤回" + tomorrow + "的请假";
        var mvc = entry(EXECUTE, withdraw, WITHDRAW, SUBMIT_PERMISSIONS, text, Map.of("leaveDate", tomorrow.toString()));
        var preview = run(mvc, EXECUTE, operator, FACTORY, Map.of("userInput", text, "mode", "WRITE"));
        assertThat(preview.at("/confirmableAction/previewData/data/leaveRequestId").asText()).isEqualTo(own.getId());
        leaveEnabled.set(false);
        assertThat(confirm(mvc, operator, FACTORY, preview).path("status").asText()).isEqualTo("TOOL_DISABLED");
        unchanged(own, operator);
    }

    @Test
    void dateHonorsStartAndSwitch() throws Exception {
        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        addLeave(FACTORY, operator, today, LeaveType.SICK);
        assertThat(byDate(today, Map.of()).path("message").asText()).contains("假期已开始，请联系主管处理");
        leaveEnabled.set(false);
        assertThat(byDate(tomorrow, Map.of()).path("status").asText()).isEqualTo("TOOL_DISABLED");
        assertThat(tokens.count()).isZero();
    }

    @Test
    void omittedNameBlocksBeforePreviewAndConfirmationRechecksBoundText() throws Exception {
        var req = approved(operator);
        String text = "帮张三撤回 " + tomorrow + " 的请假";
        var mvc = entry(EXECUTE, withdraw, WITHDRAW, SUBMIT_PERMISSIONS, text,
                Map.of("leaveDate", tomorrow.toString(), "applicantScope", "SELF"));
        var body = Map.<String, Object>of("userInput", text, "mode", "WRITE");
        assertThat(run(mvc, EXECUTE, operator, FACTORY, body).path("message").asText()).contains("只能撤回本人");
        assertThat(tokens.count()).isZero();
        unchanged(req, operator);

        teammate.setIsActive(false);
        users.saveAndFlush(teammate);
        otherFactoryUser.setFullName("张三");
        users.saveAndFlush(otherFactoryUser);
        var preview = run(mvc, EXECUTE, operator, FACTORY, body);
        assertThat(preview.at("/confirmableAction/previewData/data/leaveRequestId").asText()).isEqualTo(req.getId());
        teammate.setIsActive(true);
        users.saveAndFlush(teammate);
        assertThat(confirm(mvc, operator, FACTORY, preview).path("status").asText()).isNotEqualTo("SUCCESS");
        unchanged(req, operator);
    }

    @Test
    void uniqueCallerNameIsAllowedButNamesakesAreAmbiguousEvenInSlotsAlone() throws Exception {
        var req = approved(operator);
        operator.setFullName("张三");
        users.saveAndFlush(operator);
        teammate.setFullName(" 张三 ");
        users.saveAndFlush(teammate);
        String text = "帮张三撤回 12 月 29 号的请假";
        var slots = Map.<String, Object>of("leaveDate", tomorrow.toString(), "applicantScope", "SELF");
        assertThat(withdraw.resolveChoices(FACTORY, operator.getId(), slots, text).message()).contains("只能撤回本人");
        assertThat(byDate(tomorrow, Map.of("applicantName", "张三")).path("message").asText()).contains("只能撤回本人");
        assertThat(tokens.count()).isZero();
        teammate.setFullName(" 张 ");
        users.saveAndFlush(teammate);
        assertThat(users.mentionsOtherActiveUser(FACTORY, operator.getId(), "帮teammate-leave撤回")).isTrue();
        assertThat(users.mentionsOtherActiveUser(FACTORY, operator.getId(), "帮operator-leave撤回")).isFalse();
        assertThat(withdraw.resolveChoices(FACTORY, operator.getId(), slots, text).choices())
                .singleElement().satisfies(choice -> assertThat(choice.value()).isEqualTo(req.getId()));
        unchanged(req, operator);
    }

    @Test
    void selfNameAndDecimalIdAreAcceptedButConflictingSubjectsCannotSeeChoices() throws Exception {
        operator.setFullName("李四");
        users.saveAndFlush(operator);
        var req = approved(operator);
        for (Map<String, Object> bad : List.<Map<String, Object>>of(Map.of("applicantScope", "UNKNOWN"),
                Map.of("applicantScope", "OTHER"), Map.of("applicantScope", "SELF", "applicantName", "张三"),
                Map.of("employeeId", operator.getId() + ".1"))) {
            assertThat(byDate(tomorrow, bad).path("message").asText()).contains("只能撤回本人");
        }
        assertThat(tokens.count()).isZero();
        assertThat(byDate(tomorrow, Map.of("applicantScope", "SELF", "applicantName", " 李四 ",
                "employeeId", operator.getId() + ".0")).at("/confirmableAction/previewData/data/leaveRequestId").asText())
                .isEqualTo(req.getId());
    }

    @Test
    void pendingLeaveDoesNotGetCredited() throws Exception {
        LocalDate date = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(1);
        var req = leaveService.createAndSubmit(FACTORY, operator.getId(), LeaveType.SICK,
                date, date, BigDecimal.valueOf(4), "病假");
        assertThat(req.getStatus()).isEqualTo(HrRequestStatus.SUBMITTED);
        MockMvc mvc = withdrawal(req, Map.of());
        var preview = previewWithdrawal(mvc, req, operator);
        assertThat(confirm(mvc, operator, FACTORY, preview).path("status").asText()).isEqualTo("SUCCESS");
        assertThat(leaves.findById(req.getId()).orElseThrow().getStatus()).isEqualTo(HrRequestStatus.CANCELLED);
        assertThat(balances.count()).isZero();
    }

    private LeaveRequest approved(User owner) {
        tomorrow = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(1);
        when(approvalChain.requiresApproval(anyString(), any(), any())).thenReturn(false);
        jdbc.execute("ALTER TABLE leave_balances DROP COLUMN balance_hours, ADD COLUMN balance_hours "
                + "numeric(8,2) GENERATED ALWAYS AS (earned_hours - used_hours) STORED");
        balances.saveAndFlush(LeaveBalance.builder().factoryId(FACTORY).userId(owner.getId())
                .yearMonth(YearMonth.from(tomorrow).toString()).leaveType(LeaveType.ANNUAL)
                .earnedHours(BigDecimal.valueOf(40)).build());
        LeaveRequest req = leaveService.createAndSubmit(FACTORY, owner.getId(), LeaveType.ANNUAL,
                tomorrow, tomorrow, BigDecimal.valueOf(4), "下午半天");
        assertBalance(owner, 36);
        return req;
    }

    private static final String WITHDRAW = "HR_LEAVE_WITHDRAW";
    private static final StreamTurnCollectorEntryParityContractTest.Entry EXECUTE =
            StreamTurnCollectorEntryParityContractTest.Entry.EXECUTE;

    private MockMvc withdrawal(LeaveRequest req, Map<String, Object> extra) throws Exception {
        Map<String, Object> slots = new java.util.HashMap<>(extra);
        slots.put("leaveRequestId", req.getId());
        return entry(EXECUTE, withdraw, WITHDRAW, SUBMIT_PERMISSIONS, withdrawalText(req), slots);
    }

    private String withdrawalText(LeaveRequest req) {
        return "撤回我本人的请假，单号 " + req.getId();
    }

    private JsonNode previewWithdrawal(MockMvc mvc, LeaveRequest req, User actor) throws Exception {
        return run(mvc, EXECUTE, actor, FACTORY, Map.of("userInput", withdrawalText(req), "mode", "WRITE"));
    }

    private void unchanged(LeaveRequest req, User owner) {
        LeaveRequest saved = leaves.findById(req.getId()).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(HrRequestStatus.APPROVED);
        assertThat(saved.getCancelledAt()).isNull();
        assertBalance(owner, 36);
    }

    @Test
    void withdrawTomorrowOnlyOnceWithConcurrentConfirms() throws Exception {
        LeaveRequest req = approved(operator);
        MockMvc mvc = withdrawal(req, Map.of());
        JsonNode first = previewWithdrawal(mvc, req, operator);
        JsonNode second = previewWithdrawal(mvc, req, operator);
        assertThat(first.path("status").asText()).as(first.toString()).isEqualTo("PREVIEW");
        assertThat(first.at("/confirmableAction/confirmToken").asText())
                .isNotBlank().isNotEqualTo(second.at("/confirmableAction/confirmToken").asText());
        unchanged(req, operator);
        CyclicBarrier barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var results = List.of(first, second).stream().map(preview -> pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return confirm(mvc, operator, FACTORY, preview);
            })).toList();
            var a = results.get(0).get(30, TimeUnit.SECONDS);
            var b = results.get(1).get(30, TimeUnit.SECONDS);
            assertThat(List.of(a, b)).filteredOn(r -> "SUCCESS".equals(r.path("status").asText())).hasSize(1);
        }
        LeaveRequest saved = leaves.findById(req.getId()).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(HrRequestStatus.CANCELLED);
        assertThat(saved.getCancelledAt()).isNotNull();
        assertBalance(operator, 40);
    }

    // Minting another preview revokes the first. Race the transaction itself as well,
    // so the HTTP token gate cannot hide a missing leave lock.
    @Test
    void twoWritersPastTheTokenGateReverseOnlyOnce() throws Exception {
        LeaveRequest req = approved(operator);
        CyclicBarrier barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Boolean> writer = () -> {
                barrier.await(10, TimeUnit.SECONDS);
                try {
                    leaveService.withdrawOwn(FACTORY, operator.getId(), req.getId());
                    return true;
                } catch (com.cretas.aims.exception.BusinessException conflict) {
                    assertThat(conflict.getMessage()).contains("不能撤回");
                    return false;
                }
            };
            var a = pool.submit(writer);
            var b = pool.submit(writer);
            assertThat(List.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        assertBalance(operator, 40);
    }

    @Test
    void revokedPermissionBlocksConfirmation() throws Exception {
        LeaveRequest req = approved(operator);
        MockMvc mvc = withdrawal(req, Map.of());
        JsonNode preview = previewWithdrawal(mvc, req, operator);
        User demoted = users.findById(operator.getId()).orElseThrow();
        demoted.setRoleCode("sales_manager");
        users.saveAndFlush(demoted);
        assertThat(confirm(mvc, operator, FACTORY, preview).path("status").asText())
                .isIn("PERMISSION_DENIED", "NO_PERMISSION");
        unchanged(req, operator);
    }

    @Test
    void factoryLocalMidnightOverridesServerDay() throws Exception {
        LeaveRequest req = approved(operator);
        var factory = new com.cretas.aims.entity.FactorySettings();
        factory.setFactoryId(FACTORY);
        var west = java.time.ZoneId.of("Pacific/Pago_Pago");
        var east = java.time.ZoneId.of("Pacific/Kiritimati");
        factory.setTimezone(west.getId());
        factory = settings.saveAndFlush(factory);
        try {
            req.setStartDate(LocalDate.now(east));
            req.setEndDate(req.getStartDate());
            leaves.saveAndFlush(req);
            MockMvc mvc = withdrawal(req, Map.of());
            JsonNode preview = previewWithdrawal(mvc, req, operator);
            assertThat(preview.path("status").asText()).isEqualTo("PREVIEW");
            factory.setTimezone(east.getId());
            settings.saveAndFlush(factory);
            assertThat(confirm(mvc, operator, FACTORY, preview).path("message").asText())
                    .contains("假期已开始，请联系主管处理");
            unchanged(req, operator);
        } finally {
            settings.deleteById(factory.getId());
        }
    }

    @Test
    void compTimeReversesBothRecordedDebits() throws Exception {
        when(approvalChain.requiresApproval(anyString(), any(), any())).thenReturn(false);
        LocalDate date = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(1);
        String month = YearMonth.from(date).toString();
        LeaveRequest req = leaveService.createAndSubmit(FACTORY, operator.getId(), LeaveType.COMPTIME,
                date, date, BigDecimal.valueOf(4), "调休");
        assertThat(compTime.getBalance(FACTORY, operator.getId(), month).orElseThrow().getUsedThisMonth())
                .isEqualByComparingTo("4");
        MockMvc mvc = withdrawal(req, Map.of());
        assertThat(confirm(mvc, operator, FACTORY, previewWithdrawal(mvc, req, operator))
                .path("status").asText()).isEqualTo("SUCCESS");
        var restored = compTime.getBalance(FACTORY, operator.getId(), month).orElseThrow();
        assertThat(restored.getAvailableHours()).isZero();
        assertThat(restored.getUsedThisMonth()).isZero();
        assertThat(restored.getEarnedThisMonth()).isZero();
        assertThat(balances.findByFactoryIdAndUserIdAndLeaveTypeAndYearMonth(
                FACTORY, operator.getId(), LeaveType.COMPTIME, month).orElseThrow().getUsedHours()).isZero();
    }

    @Test
    void yesterdayAndTodayIncludingAfternoonCannotWithdraw() throws Exception {
        LeaveRequest req = approved(operator);
        MockMvc mvc = withdrawal(req, Map.of());
        JsonNode pending = previewWithdrawal(mvc, req, operator);
        for (int days : List.of(1, 2)) {
            req.setStartDate(tomorrow.minusDays(days));
            req.setEndDate(req.getStartDate());
            leaves.saveAndFlush(req);
            assertThat(previewWithdrawal(mvc, req, operator).path("message").asText())
                    .contains("假期已开始，请联系主管处理");
            if (days == 1) {
                assertThat(confirm(mvc, operator, FACTORY, pending).path("message").asText())
                        .contains("假期已开始，请联系主管处理");
            }
            unchanged(req, operator);
        }
    }

    @Test
    void otherFactoryLeaveIsIndistinguishableFromMissing() throws Exception {
        LeaveRequest req = approved(operator);
        // Preserve the actor ID so the ownership check cannot mask a lost factory predicate.
        req.setFactoryId(OTHER_FACTORY);
        leaves.saveAndFlush(req);
        assertThat(leaves.findByIdAndFactoryId(req.getId(), OTHER_FACTORY)).isPresent();
        var response = previewWithdrawal(withdrawal(req, Map.of()), req, operator);
        assertThat(response.path("message").asText()).contains("只能撤回本人的请假申请");
        assertThat(tokens.count()).isZero();
        for (String id : List.of(req.getId(), java.util.UUID.randomUUID().toString())) {
            assertThatThrownBy(() -> leaveService.previewWithdrawal(FACTORY, operator.getId(), id))
                    .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(403))
                    .hasMessage("只能撤回本人的请假申请");
            assertThatThrownBy(() -> leaveService.withdrawOwn(FACTORY, operator.getId(), id))
                    .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(403))
                    .hasMessage("只能撤回本人的请假申请");
        }
        unchanged(req, operator);
    }

    @Test
    void invalidFactoryTimezoneBlocksPreviewAndWithdrawal() throws Exception {
        LeaveRequest req = approved(operator);
        var factory = new com.cretas.aims.entity.FactorySettings();
        factory.setFactoryId(FACTORY);
        factory.setTimezone("Invalid/Timezone");
        factory = settings.saveAndFlush(factory);
        try {
            assertThat(previewWithdrawal(withdrawal(req, Map.of()), req, operator).path("message").asText())
                    .contains("工厂时区配置无效，请联系管理员");
            assertThat(tokens.count()).isZero();
            assertThatThrownBy(() -> leaveService.withdrawOwn(FACTORY, operator.getId(), req.getId()))
                    .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409))
                    .hasMessage("工厂时区配置无效，请联系管理员");
            unchanged(req, operator);
        } finally {
            settings.deleteById(factory.getId());
        }
    }

    @Test
    void anotherOwnersIdCannotMintProof() throws Exception {
        LeaveRequest req = approved(teammate);
        assertThat(previewWithdrawal(withdrawal(req, Map.of()), req, operator).path("message").asText())
                .contains("只能撤回本人");
        assertThat(tokens.count()).isZero();
        unchanged(req, teammate);
    }

    @Test
    void namedColleagueAndConflictingIdsAreRefused() throws Exception {
        LeaveRequest req = approved(operator);
        for (String key : List.of("applicantName", "userId", "employeeId", "applicantUserId")) {
            var mvc = withdrawal(req, Map.of(key, key.equals("applicantName") ? "张三" : teammate.getId()));
            assertThat(previewWithdrawal(mvc, req, operator).path("message").asText())
                    .as(key).contains("只能撤回本人");
        }
        var mvc = withdrawal(req, Map.of());
        var refusal = run(mvc, EXECUTE, operator, FACTORY, Map.of("userInput", withdrawalText(req),
                "mode", "WRITE", "context", Map.of("userId", teammate.getId())));
        assertThat(refusal.path("message").asText()).contains("只能撤回本人");
        assertThat(tokens.count()).isZero();
        unchanged(req, operator);
    }

    @Test
    void permissionBeforeSubmitSwitchAndRecheckPendingProof() throws Exception {
        LeaveRequest req = approved(operator);
        MockMvc mvc = withdrawal(req, Map.of());
        JsonNode pending = previewWithdrawal(mvc, req, operator);
        leaveEnabled.set(false);
        assertThat(previewWithdrawal(mvc, req, salesManager).path("status").asText()).isEqualTo("NO_PERMISSION");
        assertThat(previewWithdrawal(mvc, req, operator).path("status").asText()).isEqualTo("TOOL_DISABLED");
        assertThat(confirm(mvc, operator, FACTORY, pending).path("status").asText()).isNotEqualTo("SUCCESS");
        unchanged(req, operator);
    }

    @Test
    void optOutAfterPreviewStopsWithdrawal() throws Exception {
        LeaveRequest req = approved(operator);
        MockMvc mvc = withdrawal(req, Map.of());
        JsonNode pending = previewWithdrawal(mvc, req, operator);
        MockMvc settings = entry(EXECUTE, submit, SUBMIT, SUBMIT_PERMISSIONS, REQUEST, Map.of());
        assertThat(body(settings, auth(delete(GRANTS, FACTORY, "operator", SUBMIT), manager)
                .requestAttr("userId", manager.getId())).path("success").asBoolean()).isTrue();
        assertThat(confirm(mvc, operator, FACTORY, pending).path("message").asText()).contains("工厂已关闭");
        unchanged(req, operator);
    }

    private void assertBalance(User user, int hours) {
        LeaveBalance balance = balances.findByFactoryIdAndUserIdAndLeaveTypeAndYearMonth(
                FACTORY, user.getId(), LeaveType.ANNUAL, YearMonth.from(tomorrow).toString()).orElseThrow();
        assertThat(balance.getBalanceHours()).isEqualByComparingTo(BigDecimal.valueOf(hours));
        assertThat(balance.getUsedHours()).isEqualByComparingTo(BigDecimal.valueOf(40 - hours));
    }

    @Test
    void demotedManagerWithOldJwtCannotUseOrReopenDisabledOperatorPermission() throws Exception {
        var endpoint = StreamTurnCollectorEntryParityContractTest.Entry.EXECUTE;
        MockMvc mvc = entry(endpoint, submit, SUBMIT, SUBMIT_PERMISSIONS, REQUEST, Map.of());
        var request = Map.of("userInput", REQUEST, "mode", "WRITE");
        JsonNode pending = run(mvc, endpoint, manager, FACTORY, request);
        assertThat(pending.path("status").asText()).isEqualTo("PREVIEW");
        assertThat(body(mvc, auth(delete(GRANTS, FACTORY, "operator", SUBMIT), manager)
                .requestAttr("userId", manager.getId())).path("success").asBoolean()).isTrue();
        User demoted = users.findById(manager.getId()).orElseThrow();
        demoted.setRoleCode("operator");
        users.saveAndFlush(demoted);
        assertThat(run(mvc, endpoint, manager, FACTORY, request).path("message").asText())
                .contains("工厂已关闭该岗位的 AI 请假提交");
        assertThat(confirm(mvc, manager, FACTORY, pending).path("message").asText())
                .contains("工厂已关闭该岗位的 AI 请假提交");
        assertThat(body(mvc, auth(put(GRANTS, FACTORY, "operator", SUBMIT), manager)
                .requestAttr("userId", manager.getId())).path("message").asText()).contains("只有本工厂");
        assertThat(leaves.count()).isZero();
    }

    @Test
    void unknownApplicantCannotMintProofAndApprovalPolicyFailureRollsBackDraft() throws Exception {
        var endpoint = StreamTurnCollectorEntryParityContractTest.Entry.EXECUTE;
        MockMvc ambiguous = entry(endpoint, submit, SUBMIT, SUBMIT_PERMISSIONS, REQUEST,
                Map.of("applicantScope", "UNKNOWN"));
        var request = Map.of("userInput", REQUEST, "mode", "WRITE");
        assertThat(run(ambiguous, endpoint, operator, FACTORY, request).path("message").asText())
                .contains("是否为你本人");
        assertThat(tokens.count()).isZero();

        MockMvc mvc = entry(endpoint, submit, SUBMIT, SUBMIT_PERMISSIONS, REQUEST, Map.of());
        JsonNode pending = run(mvc, endpoint, operator, FACTORY, request);
        when(approvalChain.requiresApproval(anyString(), any(), any()))
                .thenThrow(new IllegalStateException("approval policy unavailable"));
        assertThat(confirm(mvc, operator, FACTORY, pending).path("status").asText()).isNotEqualTo("SUCCESS");
        assertThat(leaves.count()).isZero();
    }

    private User user(String factory, String role, String username) {
        User user = new User();
        user.setFactoryId(factory);
        user.setRoleCode(role);
        user.setUsername(username);
        if ("teammate-leave".equals(username)) {
            user.setFullName("张三");
        }
        user.setPasswordHash("test-fixture");
        return users.saveAndFlush(user);
    }

    private MockMvc entry(StreamTurnCollectorEntryParityContractTest.Entry entry, ToolExecutor tool, String code,
                          String permissions, String input, Map<String, Object> applicant) throws Exception {
        return entry(entry, tool, code, permissions, input, applicant, true);
    }

    private MockMvc entry(StreamTurnCollectorEntryParityContractTest.Entry entry, ToolExecutor tool, String code,
                          String permissions, String input, Map<String, Object> applicant, boolean enabled) throws Exception {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(entry);
        var intent = h.intent(code, "请假", tool.getToolName(), tool.getAccessMode());
        intent.setRequiredPermission(permissions);
        when(h.configService.getAllIntents(FACTORY)).thenReturn(List.of(intent));
        when(h.recognizer.getIntentByCode(OTHER_FACTORY, code)).thenReturn(Optional.of(intent));
        when(h.recognizer.hasPermission(code, "sales_manager")).thenReturn(true);
        when(h.recognizer.hasPermission(code, "operator")).thenReturn(true);
        when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        h.recognizerAnswers(IntentMatchResult.builder().userInput(input).bestMatch(intent).confidence(0.99)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).build());
        h.useRealDispatch();
        when(h.toolRegistry.isToolEnabledForFactory(FACTORY, tool.getToolName())).thenReturn(enabled);
        when(h.toolRegistry.isToolEnabledForFactory(FACTORY, "hr_leave_submit"))
                .thenAnswer(call -> enabled && leaveEnabled.get());
        when(h.dispatchLlm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(new ChatCompletionResponse());
        when(h.dispatchLlm.hasToolCalls(any())).thenReturn(true);
        Map<String, Object> modelSlots = new java.util.HashMap<>(applicant);
        if (tool != withdraw || !applicant.containsKey("leaveDate")) {
            modelSlots.putIfAbsent("applicantScope", applicant.containsKey("applicantName") ? "OTHER" : "SELF");
        }
        if (tool != withdraw) {
            modelSlots.put("startDate", tomorrow.toString());
            modelSlots.put("endDate", tomorrow.toString());
        }
        when(h.dispatchLlm.getFirstToolCall(any())).thenReturn(
                ToolCall.of("leave-slot-fixture", "extract_parameters", mapper.writeValueAsString(modelSlots)));
        var grants = new FrontlineAiWriteGrantService(overrides, new WriteGuardService(), h.configService, h.toolRegistry);
        ReflectionTestUtils.setField(grants, "rbacGuard", rbacGuard);
        ReflectionTestUtils.setField(rbac, "frontlineWriteGrants", grants);
        var intentPermission = new IntentPermissionGate();
        ReflectionTestUtils.setField(intentPermission, "rbacGuard", rbacGuard);
        ReflectionTestUtils.setField(intentPermission, "configService", h.configService);
        ReflectionTestUtils.setField(h.toolDispatch, "previewTokenService", tokenService);
        ReflectionTestUtils.setField(h.toolDispatch, "frontlineWriteGrants", grants);
        ReflectionTestUtils.setField(h.toolDispatch, "toolRbacEnforcer", rbac);
        var facade = h.facade();
        if (tool == withdraw) {
            var sessions = new java.util.HashMap<String, ConversationSession>();
            when(h.sessionRepository.save(any(ConversationSession.class)))
                    .thenAnswer(call -> {
                        ConversationSession session = call.getArgument(0);
                        if (session.getSessionId() == null) session.setSessionId(java.util.UUID.randomUUID().toString());
                        sessions.put(session.getSessionId(), session);
                        return session;
                    });
            when(h.sessionRepository.findBySessionIdAndFactoryIdAndUserId(anyString(), anyString(),
                    org.mockito.ArgumentMatchers.anyLong())).thenAnswer(call ->
                    Optional.ofNullable(sessions.get((String) call.getArgument(0)))
                            .filter(row -> row.getFactoryId().equals(call.getArgument(1))
                                    && row.getUserId().equals(call.getArgument(2))));
            var admission = mock(WriteConversationAdmission.class);
            ReflectionTestUtils.setField(h.conversations, "writeConversationAdmission", admission);
            ReflectionTestUtils.setField(h.toolDispatch, "conversationService", h.conversations);
            var state = new ConversationTaskStateService(h.sessionRepository);
            ReflectionTestUtils.setField(state, "writeConversationAdmission", admission);
            state.setFactories(FACTORY);
            ReflectionTestUtils.setField(h.sse, "taskStateService", state);
        }
        streams.add(h.sse);
        ReflectionTestUtils.setField(h.orchestrator, "previewTokenService", tokenService);
        ReflectionTestUtils.setField(h.orchestrator, "intentPermissionGate", intentPermission);
        ReflectionTestUtils.setField(h.sse, "intentPermissionGate", intentPermission);
        ReflectionTestUtils.setField(h.sse, "frontlineWriteGrants", grants);
        for (User user : List.of(operator, manager, salesManager, dispatcher)) {
            when(h.recognizer.hasPermission(code, user.getRoleCode())).thenReturn(true);
        }
        JwtUtil jwt = mock(JwtUtil.class);
        for (User user : List.of(operator, manager, salesManager, dispatcher)) {
            when(jwt.getUserIdFromToken(user.getUsername())).thenReturn(user.getId());
            when(jwt.getRoleFromToken(user.getUsername())).thenReturn(user.getRoleCode());
        }
        var controller = new AIIntentConfigController(h.recognizer, facade, null, null, null, jwt, h.configService);
        return MockMvcBuilders.standaloneSetup(controller, new AiFrontlineGrantController(grants))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private JsonNode run(MockMvc mvc, StreamTurnCollectorEntryParityContractTest.Entry entry, User user,
                         String factory, Object request) throws Exception {
        long before = leaves.count();
        boolean stream = entry == StreamTurnCollectorEntryParityContractTest.Entry.STREAM;
        var call = auth(post(PATH + (stream ? "/execute/stream" : "/execute"), factory), user)
                .contentType("application/json").content(mapper.writeValueAsString(request));
        JsonNode result = stream ? streamResult(mvc, call) : body(mvc, call).path("data");
        if ("WRITE_CONFIRM_REQUIRED".equals(result.path("status").asText())) {
            assertThat(leaves.count()).as("recognition cannot write").isEqualTo(before);
            var preview = mapper.createObjectNode();
            preview.set("userInput", mapper.valueToTree(request).get("userInput"));
            preview.put("intentCode", result.path("intentCode").asText());
            preview.put("previewOnly", true);
            preview.set("context", result.at("/metadata/previewParams"));
            return body(mvc, auth(post(PATH + "/preview", factory), user)
                    .contentType("application/json").content(mapper.writeValueAsString(preview))).path("data");
        }
        return result;
    }

    private JsonNode streamResult(MockMvc mvc, MockHttpServletRequestBuilder call) throws Exception {
        var pending = mvc.perform(call).andReturn();
        pending.getAsyncResult(10_000L);
        String events = mvc.perform(asyncDispatch(pending)).andReturn().getResponse()
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        for (String event : events.replace("\r", "").split("\n\n")) {
            if (event.startsWith("event:result\n")) {
                return mapper.readTree(event.substring(event.indexOf("data:") + "data:".length()));
            }
        }
        throw new AssertionError("Missing SSE result: " + events);
    }

    private JsonNode confirm(MockMvc mvc, User user, String factory, JsonNode preview) throws Exception {
        JsonNode action = preview.path("confirmableAction");
        assertThat(action.path("confirmToken").asText()).isNotBlank();
        return body(mvc, auth(post(PATH + "/confirm", factory), user)
                .header("X-Cretas-Confirmation-Token", action.path("confirmToken").asText())
                .contentType("application/json").content(mapper.writeValueAsString(Map.of(
                        "commandDigest", action.path("commandDigest").asText(), "expiresAt", action.get("expiresAt"),
                        "requestId", "leave-test-req", "idempotencyKey", "leave-test-key")))).path("data");
    }

    private JsonNode body(MockMvc mvc, MockHttpServletRequestBuilder request) throws Exception {
        return mapper.readTree(mvc.perform(request).andReturn().getResponse()
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder request, User user) {
        return request.header("Authorization", "Bearer " + user.getUsername())
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, new AuthenticatedActor(
                        AuthenticatedActorType.FACTORY_USER, user.getId(), user.getFactoryId(), user.getRoleCode()));
    }

    private static void assertDenied(JsonNode response) {
        assertThat(response.path("status").asText()).isIn("NO_PERMISSION", "PERMISSION_DENIED");
        assertThat(response.path("confirmableAction").isNull() || response.path("confirmableAction").isMissingNode()).isTrue();
    }
}

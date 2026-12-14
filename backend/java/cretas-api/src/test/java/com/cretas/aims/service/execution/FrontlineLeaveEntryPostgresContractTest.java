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
@Import({PermissionServiceImpl.class, ToolRbacGuard.class, ToolRbacEnforcer.class,
        LeaveRequestServiceImpl.class, LeaveBalanceServiceImpl.class, PreviewTokenServiceImpl.class,
        LeaveRequestSubmitTool.class, LeaveRequestQueryTool.class, LeaveRequestApproveTool.class})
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
        when(h.dispatchLlm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(new ChatCompletionResponse());
        when(h.dispatchLlm.hasToolCalls(any())).thenReturn(true);
        Map<String, Object> modelSlots = new java.util.HashMap<>(applicant);
        modelSlots.putIfAbsent("applicantScope", applicant.containsKey("applicantName") ? "OTHER" : "SELF");
        modelSlots.put("startDate", tomorrow.toString());
        modelSlots.put("endDate", tomorrow.toString());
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

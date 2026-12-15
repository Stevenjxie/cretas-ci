package com.cretas.aims.integration;

import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.workflow.ApprovalActionExecuteTool;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.controller.workflow.WorkflowInstanceController;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.workflow.OaActionIdempotencyService;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.config.ApprovalChainConfig.DecisionType;
import com.cretas.aims.entity.config.ApprovalWorkflow;
import com.cretas.aims.entity.config.ApprovalWorkflowEdge;
import com.cretas.aims.entity.config.ApprovalWorkflowNode;
import com.cretas.aims.entity.enums.PurchaseOrderStatus;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.workflow.ApprovalHistory;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance.InstanceStatus;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.AIIntentConfigRepository;
import com.cretas.aims.repository.intent.IntentPreviewTokenRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderItemRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderRepository;
import com.cretas.aims.repository.workflow.ApprovalHistoryRepository;
import com.cretas.aims.repository.workflow.ApprovalWorkflowInstanceRepository;
import com.cretas.aims.repository.workflow.OaActionIdempotencyLedgerRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.ApprovalWorkflowService;
import com.cretas.aims.service.PreviewTokenService;
import com.cretas.aims.service.execution.BusinessTypeGate;
import com.cretas.aims.service.execution.IntentExecutionOrchestrator;
import com.cretas.aims.service.execution.IntentPermissionGate;
import com.cretas.aims.service.execution.StreamTurnCollector;
import com.cretas.aims.service.execution.ToolDispatchService;
import com.cretas.aims.service.execution.ToolPermissionChain;
import com.cretas.aims.service.execution.WriteConversationAdmission;
import com.cretas.aims.service.impl.ApprovalWorkflowServiceImpl;
import com.cretas.aims.service.impl.IntentExecutorServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.impl.PreviewTokenServiceImpl;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.cretas.aims.service.intent.impl.IntentConfigManagementServiceImpl;
import com.cretas.aims.service.inventory.PurchaseService;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.service.inventory.impl.PurchaseServiceImpl;
import com.cretas.aims.service.workflow.WorkflowEngineService;
import com.cretas.aims.service.workflow.impl.WorkflowEngineServiceImpl;
import com.cretas.aims.testsupport.ToolRegistryStubs;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

/**
 * APPROVAL-INTENT-PERM-1203: web 工作台审批预览 / 确认 (POST /ai-intents/execute previewOnly → POST /ai-intents/confirm)
 * 的授权 = 审批引擎「当前节点处理人」, 不再是系统配置读写码。
 *
 * <p>真的: {@link AIIntentConfigController} (MockMvc) → {@link IntentExecutorServiceImpl} → 编排器显式意图路径 / 确认路径
 * (意图权限门 {@link IntentPermissionGate}、写会话准入 {@link WriteConversationAdmission} → {@link ToolPermissionChain} →
 * {@link ToolRbacEnforcer} → {@link ToolRbacGuard} → {@link PermissionServiceImpl}) → {@link ToolDispatchService} 预览 / 执行 →
 * {@link ApprovalActionExecuteTool} → {@link PurchaseServiceImpl} (采购单行锁) → {@link WorkflowEngineServiceImpl} (B273c 锁内重读);
 * 意图配置读真表 ({@link IntentConfigManagementServiceImpl} 按厂直查), 确认令牌写真表 ({@link PreviewTokenServiceImpl}),
 * 迁移 V20261202_75 原文在真 PostgreSQL 上执行。桩: 画布定义读取、JWT 解析、识别服务 (只转发到真意图配置服务)、一线开放名单。
 *
 * <p>没有 {@code CRETAS_WORKFLOW_PG_URL} 时整类跳过, CI 由 run-with-test-postgres.sh 提供一次性库。
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan("com.cretas.aims.entity")
@EnableJpaRepositories("com.cretas.aims.repository")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_URL", matches = ".+")
class ApprovalIntentNodeHandlerAuthorizationPostgresContractTest {

    private static final String INTENT = "APPROVAL_ACTION_EXECUTE";
    private static final String OTHER_INTENT = "AIP_NEGATIVE_CONTROL_INTENT";
    private static final String MIGRATION = "db/flyway/V20261202_75__approval_action_execute_node_handler_auth.sql";
    private static final String SYSTEM_CONFIG = "system:read_write";
    private static final String HANDLER_ROLE = "finance_manager";
    private static final String NOT_HANDLER = "您不属于当前审批节点的处理角色";
    private static final String NOT_ACTIVE_HERE = "当前账号不是本工厂的在职账号";
    private static final String PLATFORM_REFUSED = "平台账号不能通过 AI 助手审批";

    @Autowired EntityManager em;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired PurchaseOrderRepository purchaseOrders;
    @Autowired PurchaseOrderItemRepository purchaseOrderItems;
    @Autowired ApprovalWorkflowInstanceRepository instances;
    @Autowired ApprovalHistoryRepository histories;
    @Autowired OaActionIdempotencyLedgerRepository ledgers;
    @Autowired AIIntentConfigRepository intentRows;
    @Autowired IntentPreviewTokenRepository tokenRows;
    @Autowired PlatformRolePermissionRepository platformPermissions;
    @Autowired FactoryModuleConfigRepository factoryModules;

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    /** JWT 里签发时的角色 (库里改了角色 JWT 不会跟着变, 与线上一致)。 */
    private final Map<Long, String> jwtRoles = new HashMap<>();
    private String factory;
    private String otherFactory;
    private Long initiator;
    private Long finance;
    private ApprovalWorkflow canvas;
    private WorkflowEngineService engine;
    private MockMvc http;
    private PurchaseServiceImpl purchase;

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
    }

    private <T> T tx(Supplier<T> action) {
        return new TransactionTemplate(transactions).execute(status -> action.get());
    }

    /** 手工构造的服务没有 Spring 事务代理: 按接口包一层, 每次调用一个事务 (与生产 @Transactional 同边界)。 */
    @SuppressWarnings("unchecked")
    private <T> T transactional(Class<T> type, T target) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                return method.invoke(target, args);
            }
            return tx(() -> {
                try {
                    return method.invoke(target, args);
                } catch (InvocationTargetException e) {
                    if (e.getCause() instanceof RuntimeException runtime) {
                        throw runtime;
                    }
                    throw new IllegalStateException(e.getCause());
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException(e);
                }
            });
        });
    }

    private Long persistUser(String factoryId, String role, boolean active) {
        return tx(() -> {
            User u = new User();
            u.setFactoryId(factoryId);
            u.setUsername("aip-" + UUID.randomUUID());
            u.setFullName(role);
            u.setPasswordHash("unused-test-fixture");
            u.setRoleCode(role);
            u.setIsActive(active);
            em.persist(u);
            em.flush();
            jwtRoles.put(u.getId(), role);
            return u.getId();
        });
    }

    @BeforeEach
    void committedFixture() throws Exception {
        factory = "AIP-" + UUID.randomUUID().toString().substring(0, 8);
        otherFactory = "AIQ-" + UUID.randomUUID().toString().substring(0, 8);
        tx(() -> {
            for (String id : List.of(factory, otherFactory)) {
                Factory f = new Factory();
                f.setId(id);
                f.setName(id);
                em.persist(f);
            }
            return null;
        });
        initiator = persistUser(factory, "factory_super_admin", true);
        finance = persistUser(factory, HANDLER_ROLE, true);

        // 线上形状: 全局行被手工填了系统配置读写码 (ai_intent_configs 有 UNIQUE(intent_code), 每个意图只有一行)。
        jdbc.execute("DROP TABLE IF EXISTS ai_intent_approval_action_perm_bak_20261203");
        jdbc.update("DELETE FROM intent_preview_tokens");
        jdbc.update("DELETE FROM ai_intent_configs WHERE intent_code IN (?, ?)", INTENT, OTHER_INTENT);
        tx(() -> {
            intentRows.save(AIIntentConfig.builder().intentCode(INTENT).intentName("执行审批")
                    .intentCategory("DATA_OP").sensitivityLevel("HIGH").businessType("COMMON")
                    .toolName("approval_action_execute").requiredPermission(SYSTEM_CONFIG).isActive(true).build());
            intentRows.save(AIIntentConfig.builder().intentCode(OTHER_INTENT).intentName("工厂配置")
                    .intentCategory("DATA_OP").sensitivityLevel("HIGH").businessType("COMMON")
                    .toolName("factory_config_agent").requiredPermission(SYSTEM_CONFIG).isActive(true).build());
            return null;
        });

        Map<String, Object> financeNode = new HashMap<>();
        financeNode.put("approverRoles", List.of(HANDLER_ROLE));
        Map<String, Object> procurementNode = new HashMap<>();
        procurementNode.put("approverRoles", List.of("procurement_manager"));
        List<ApprovalWorkflowNode> nodes = List.of(
                ApprovalWorkflowNode.builder().id("start").type("start").build(),
                ApprovalWorkflowNode.builder().id("a1").type("approval").label("财务审批").config(financeNode).build(),
                ApprovalWorkflowNode.builder().id("a2").type("approval").label("采购复核").config(procurementNode).build(),
                ApprovalWorkflowNode.builder().id("approved").type("end").config(Map.of("outcome", "APPROVED")).build(),
                ApprovalWorkflowNode.builder().id("rejected").type("end").config(Map.of("outcome", "REJECTED")).build());
        List<ApprovalWorkflowEdge> edges = List.of(
                ApprovalWorkflowEdge.builder().id("e0").source("start").target("a1").build(),
                ApprovalWorkflowEdge.builder().id("e1").source("a1").target("a2").condition("#decision == 'APPROVE'").build(),
                ApprovalWorkflowEdge.builder().id("e2").source("a1").target("rejected")
                        .condition("#decision == 'REJECT'").priority(1).build(),
                ApprovalWorkflowEdge.builder().id("e3").source("a2").target("approved").condition("#decision == 'APPROVE'").build(),
                ApprovalWorkflowEdge.builder().id("e4").source("a2").target("rejected")
                        .condition("#decision == 'REJECT'").priority(1).build());
        canvas = ApprovalWorkflow.builder()
                .id(UUID.randomUUID().toString()).factoryId(factory)
                .decisionType(DecisionType.PURCHASE_ORDER_APPROVAL)
                .name("采购审批 财务节点").nodesJson(mapper.writeValueAsString(nodes))
                .edgesJson(mapper.writeValueAsString(edges))
                .startNodeId("start").version(1).publishStatus("published").enabled(true).build();
        ApprovalWorkflowService definitions = new ApprovalWorkflowServiceImpl(null, mapper) {
            @Override
            public Optional<ApprovalWorkflow> getByIdForUpdate(String factoryId, String id) {
                return factory.equals(factoryId) ? Optional.of(canvas) : Optional.empty();
            }

            @Override
            public Optional<ApprovalWorkflow> getActiveByDecisionType(String factoryId, DecisionType type) {
                return factory.equals(factoryId) ? Optional.of(canvas) : Optional.empty();
            }

            @Override
            public Optional<ApprovalWorkflow> getById(String factoryId, String id) {
                return factory.equals(factoryId) ? Optional.of(canvas) : Optional.empty();
            }
        };
        WorkflowEngineServiceImpl realEngine = new WorkflowEngineServiceImpl(instances, histories, definitions,
                new com.cretas.aims.service.workflow.SandboxedSpelEvaluator(), null);
        com.cretas.aims.service.workflow.DecisionTypeMetadataRegistry decisionTypes =
                new com.cretas.aims.service.workflow.DecisionTypeMetadataRegistry();
        decisionTypes.init();
        ReflectionTestUtils.setField(realEngine, "decisionTypeMetadataRegistry", decisionTypes);
        ReflectionTestUtils.setField(realEngine, "userRepository", users);
        engine = realEngine;

        purchase = construct(PurchaseServiceImpl.class, Map.of(
                PurchaseOrderRepository.class, purchaseOrders,
                PurchaseOrderItemRepository.class, purchaseOrderItems,
                ApplicationEventPublisher.class, mock(ApplicationEventPublisher.class)));
        ReflectionTestUtils.setField(purchase, "workflowEngine", engine);
        ReflectionTestUtils.setField(purchase, "approvalWorkflowService", definitions);

        ApprovalActionExecuteTool tool = new ApprovalActionExecuteTool();
        ReflectionTestUtils.setField(tool, "workflowEngine", engine);
        ReflectionTestUtils.setField(tool, "instanceRepository", instances);
        ReflectionTestUtils.setField(tool, "approvalWorkflowService", definitions);
        ReflectionTestUtils.setField(tool, "userRepository", users);
        ReflectionTestUtils.setField(tool, "purchaseService", transactional(PurchaseService.class, purchase));
        ReflectionTestUtils.setField(tool, "salesService", mock(SalesService.class));
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);

        // 权限链全真: PermissionServiceImpl ← ToolRbacGuard ← ToolRbacEnforcer ← ToolPermissionChain ← 写会话准入
        PermissionServiceImpl permissions = new PermissionServiceImpl();
        ReflectionTestUtils.setField(permissions, "platformRepo", platformPermissions);
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", factoryModules);
        ReflectionTestUtils.setField(permissions, "entityManager", em);
        ReflectionTestUtils.setField(permissions, "userRepository", users);
        ToolRbacGuard rbacGuard = new ToolRbacGuard();
        ReflectionTestUtils.setField(rbacGuard, "permissionService", permissions);
        ReflectionTestUtils.setField(rbacGuard, "userRepository", users);
        ToolRbacEnforcer enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", rbacGuard);
        IntentPermissionGate intentGate = new IntentPermissionGate();
        ReflectionTestUtils.setField(intentGate, "rbacGuard", rbacGuard);

        ToolRegistry registry = ToolRegistryStubs.allToolsEnabled();
        when(registry.getExecutor("approval_action_execute")).thenReturn(Optional.of(tool));

        // 意图配置: 真服务按厂直查真表; 识别服务只转发 (预览 / 确认都不经识别)
        IntentConfigManagementServiceImpl intentConfigs = new IntentConfigManagementServiceImpl(intentRows);
        AIIntentService recognition = mock(AIIntentService.class);
        when(recognition.getIntentByCode(anyString(), anyString())).thenAnswer(
                call -> intentConfigs.getIntentByCode(call.getArgument(0), call.getArgument(1)));
        when(recognition.getIntentByCode(anyString())).thenAnswer(call -> intentConfigs.getIntentByCode((String) call.getArgument(0)));
        when(recognition.hasPermission(anyString(), anyString())).thenAnswer(
                call -> intentConfigs.hasPermission((String) call.getArgument(0), (String) call.getArgument(1)));
        when(recognition.hasPermission(anyString(), anyString(), anyString())).thenAnswer(
                call -> intentConfigs.hasPermission(call.getArgument(0), call.getArgument(1), call.getArgument(2)));

        WriteConversationAdmission admission = new WriteConversationAdmission(
                new ToolPermissionChain(enforcer, mock(FrontlineAiWriteGrantService.class)), registry, recognition);
        PreviewTokenService tokens = transactional(PreviewTokenService.class, new PreviewTokenServiceImpl(tokenRows, mapper));
        WriteGuardService writeGuard = new WriteGuardService();

        ToolDispatchService dispatch = new ToolDispatchService(registry, mapper, null, null, null, null, null, null, null);
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", admission);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", writeGuard);
        ReflectionTestUtils.setField(dispatch, "previewTokenService", tokens);
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", enforcer);

        var orchestrator = new IntentExecutionOrchestrator(recognition, null, null, null, null, null,
                mapper, null, null, null, null, registry, null, null, null, null, null, dispatch, null, null);
        IntentConfigManagementService domain = mock(IntentConfigManagementService.class);
        when(domain.resolveBusinessDomain(anyString())).thenReturn("FACTORY");
        ReflectionTestUtils.setField(orchestrator, "configService", domain);
        BusinessTypeGate businessType = mock(BusinessTypeGate.class);
        when(businessType.resolveDomain(anyString())).thenReturn("FACTORY");
        when(businessType.check(anyString(), Mockito.any())).thenReturn(Optional.empty());
        ReflectionTestUtils.setField(orchestrator, "businessTypeGate", businessType);
        ReflectionTestUtils.setField(orchestrator, "writeGuardService", writeGuard);
        ReflectionTestUtils.setField(orchestrator, "previewTokenService", tokens);
        ReflectionTestUtils.setField(orchestrator, "writeConversationAdmission", admission);
        ReflectionTestUtils.setField(orchestrator, "intentPermissionGate", intentGate);
        ReflectionTestUtils.setField(admission, "orchestrator", orchestrator);

        var executor = new IntentExecutorServiceImpl(orchestrator, null, null, null);
        ReflectionTestUtils.setField(executor, "streamTurnCollector", new StreamTurnCollector(null, orchestrator));
        JwtUtil jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken(anyString())).thenAnswer(call -> userOf(call.getArgument(0)));
        when(jwt.getRoleFromToken(anyString())).thenAnswer(call -> {
            String token = call.getArgument(0);
            return token.contains("p-") ? "platform_admin" : jwtRoles.get(userOf(token));
        });
        http = standaloneSetup(new AIIntentConfigController(recognition, executor, null, null, null, jwt, domain))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
    }

    private static Long userOf(String token) {
        // "u-<id>" 工厂员工令牌, "p-<id>" 平台账号令牌 (编号可与工厂员工相同)
        return Long.valueOf(token.substring(token.lastIndexOf('-') + 1));
    }

    private static <T> T construct(Class<T> type, Map<Class<?>, Object> provided) {
        try {
            Constructor<?> ctor = Arrays.stream(type.getDeclaredConstructors())
                    .max(Comparator.comparingInt(Constructor::getParameterCount))
                    .orElseThrow();
            Class<?>[] params = ctor.getParameterTypes();
            Object[] args = new Object[params.length];
            for (int i = 0; i < params.length; i++) {
                args[i] = provided.containsKey(params[i]) ? provided.get(params[i]) : Mockito.mock(params[i]);
            }
            ctor.setAccessible(true);
            return type.cast(ctor.newInstance(args));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot construct " + type.getSimpleName(), e);
        }
    }

    private void applyMigration() throws Exception {
        String sql = new String(new ClassPathResource(MIGRATION).getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        tx(() -> {
            jdbc.execute(sql);
            return null;
        });
    }

    /** 已提交的: 采购单 (审批中) + 经真引擎启动的审批实例 (停在 a1 财务审批)。 */
    private MockMvc approvalEntry(WorkflowEngineService workflow) {
        MobileService mobile = mock(MobileService.class);
        when(mobile.getUserFromToken("u-" + finance)).thenReturn(UserDTO.builder().id(finance).build());
        ReflectionTestUtils.setField(purchase, "workflowEngine", workflow);
        WorkflowInstanceController controller = construct(WorkflowInstanceController.class, Map.of(
                WorkflowEngineService.class, workflow, UserRepository.class, users, MobileService.class, mobile,
                PurchaseService.class, transactional(PurchaseService.class, purchase)));
        OaActionIdempotencyService idempotency = new OaActionIdempotencyService(ledgers, em, mapper) {
            @Override
            public Map<String, Object> execute(ActionContext context, Supplier<Map<String, Object>> action) {
                return tx(() -> super.execute(context, action));
            }
        };
        ReflectionTestUtils.setField(controller, "oaActionIdempotencyService", idempotency);
        return standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private String refusedApproval(MockMvc entry, String id, boolean pinned) throws Exception {
        Map<String, String> body = new HashMap<>(Map.of("action", "APPROVE", "idempotencyKey", UUID.randomUUID().toString()));
        if (pinned) body.put("expectedNodeId", "a1");
        AuthenticatedActor actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, finance, factory, HANDLER_ROLE);
        String response = entry.perform(post("/api/mobile/{factory}/workflow/instances/{id}/actions", factory, id)
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor).header("Authorization", "Bearer u-" + finance)
                        .contentType("application/json").content(mapper.writeValueAsBytes(body)))
                .andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(response).doesNotContain(id);
        return mapper.readTree(response).path("message").asText();
    }

    @Test
    void foreignPurchaseAndMissingIdAreIndistinguishableAtEntryAndPinnedReload() throws Exception {
        String[] local = runningApproval();
        Long otherInitiator = persistUser(otherFactory, "factory_super_admin", true);
        String foreign = tx(() -> instances.saveAndFlush(ApprovalWorkflowInstance.builder()
                .id(UUID.randomUUID().toString()).factoryId(otherFactory).workflowId(UUID.randomUUID().toString()).initiatedBy(otherInitiator)
                .moduleCode("PURCHASE_ORDER").businessEntityId("PO-" + UUID.randomUUID())
                .status(InstanceStatus.RUNNING).currentNodeIds(List.of("a1")).build()).getId());
        String missing = UUID.randomUUID().toString();
        assertThat(historyRows(foreign)).isZero();
        MockMvc entry = approvalEntry(engine);
        // Mutation A still returns 404 after filtering in memory. Detect the foreign entity load itself.
        var stats = em.getEntityManagerFactory().unwrap(org.hibernate.SessionFactory.class).getStatistics();
        boolean previous = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        try {
            var loads = stats.getEntityStatistics(ApprovalWorkflowInstance.class.getName());
            long before = loads.getLoadCount();
            for (boolean pinned : List.of(false, true)) {
                assertThat(refusedApproval(entry, foreign, pinned))
                        .isEqualTo(refusedApproval(entry, missing, pinned)).isEqualTo("OA 审批实例不存在");
            }
            assertThat(loads.getLoadCount()).as("foreign instances must never be hydrated").isEqualTo(before);
        } finally {
            stats.setStatisticsEnabled(previous);
        }

        // Normally the controller already refused both ids. Simulate stale prechecks only, so the
        // real purchase branch and engine must independently repeat the scoped lookup on PostgreSQL.
        WorkflowEngineService stale = mock(WorkflowEngineService.class, org.mockito.AdditionalAnswers.delegatesTo(engine));
        ApprovalWorkflowInstance snapshot = engine.getInstance(factory, local[1]).orElseThrow();
        MockMvc pinnedEntry = approvalEntry(stale);
        for (String id : List.of(foreign, missing)) {
            Mockito.doReturn(Optional.of(snapshot)).when(stale).getInstance(factory, id);
            assertThat(refusedApproval(pinnedEntry, id, true)).isEqualTo("工作流实例不存在");
            Mockito.verify(stale).transitionNodeForFactory(factory, id, finance, HANDLER_ROLE,
                    ApprovalHistory.HistoryAction.APPROVE, null, "a1");
        }
        ApprovalWorkflowInstance after = instances.findById(foreign).orElseThrow();
        assertThat(after.getFactoryId()).isEqualTo(otherFactory);
        assertThat(after.getStatus()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(after.getCurrentNodeIds()).containsExactly("a1");
        assertThat(historyRows(foreign)).isZero();
    }

    private String[] runningApproval() {
        String orderId = "PO-" + UUID.randomUUID().toString().substring(0, 8);
        String instanceId = tx(() -> {
            PurchaseOrder po = new PurchaseOrder();
            po.setId(orderId);
            po.setFactoryId(factory);
            po.setOrderNumber("AIP-" + orderId);
            po.setOrderDate(LocalDate.now());
            po.setStatus(PurchaseOrderStatus.WORKFLOW_RUNNING);
            po.setCreatedBy(initiator);
            purchaseOrders.saveAndFlush(po);
            return engine.startWorkflowIfConfigured(factory, "PURCHASE_ORDER", orderId, new HashMap<>(), initiator)
                    .orElseThrow().getId();
        });
        assertThat(instances.findById(instanceId).orElseThrow().getCurrentNodeIds()).containsExactly("a1");
        return new String[] {orderId, instanceId};
    }

    /** web 工作台「预览」: 与 FinanceManagerWorkdesk.vue approvalFlowDeps.preview 同一个请求体。 */
    private JsonNode preview(Long user, String actorFactory, String instanceId) throws Exception {
        return previewAs(new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, user, actorFactory,
                jwtRoles.get(user)), "u-" + user, instanceId);
    }

    private JsonNode previewAs(AuthenticatedActor actor, String bearer, String instanceId) throws Exception {
        Map<String, Object> toolParams = new LinkedHashMap<>();
        toolParams.put("instanceId", instanceId);
        toolParams.put("action", "APPROVE");
        toolParams.put("expectedNodeId", "a1");
        toolParams.put("notes", "同意");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("userInput", "预览审批 instanceId=" + instanceId + " action=APPROVE");
        body.put("intentCode", INTENT);
        body.put("context", toolParams);
        body.put("skipSlotFilling", true);
        body.put("previewOnly", true);
        String raw = http.perform(post("/api/mobile/{factoryId}/ai-intents/execute", factory)
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor).header("Authorization", "Bearer " + bearer)
                        .contentType("application/json").content(mapper.writeValueAsString(body)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return mapper.readTree(raw).path("data");
    }

    /** web 工作台「确认」: POST /ai-intents/confirm + 预览给的令牌。 */
    private JsonNode confirm(Long user, JsonNode previewed) throws Exception {
        JsonNode action = previewed.path("confirmableAction");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("commandDigest", action.path("commandDigest").asText());
        body.put("expiresAt", mapper.treeToValue(action.path("expiresAt"), java.time.Instant.class));
        body.put("requestId", "aip-request-" + UUID.randomUUID());
        body.put("idempotencyKey", "aip-idem-" + UUID.randomUUID());
        AuthenticatedActor actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, user, factory,
                jwtRoles.get(user));
        String raw = http.perform(post("/api/mobile/{factoryId}/ai-intents/confirm", factory)
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor).header("Authorization", "Bearer u-" + user)
                        .header("X-Cretas-Confirmation-Token", action.path("confirmToken").asText())
                        .contentType("application/json").content(mapper.writeValueAsString(body)))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return mapper.readTree(raw).path("data");
    }

    private List<ApprovalHistory> decisions(String instanceId) {
        return histories.findAll().stream()
                .filter(h -> instanceId.equals(h.getInstanceId()))
                .filter(h -> h.getAction() == ApprovalHistory.HistoryAction.APPROVE
                        || h.getAction() == ApprovalHistory.HistoryAction.REJECT)
                .toList();
    }

    private long historyRows(String instanceId) {
        return histories.findAll().stream().filter(h -> instanceId.equals(h.getInstanceId())).count();
    }

    private long tokenRows() {
        Long n = jdbc.queryForObject("select count(*) from intent_preview_tokens", Long.class);
        return n == null ? 0 : n;
    }

    private void assertUntouched(String orderId, String instanceId, long historyBefore) {
        ApprovalWorkflowInstance after = instances.findById(instanceId).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(after.getCurrentNodeIds()).containsExactly("a1");
        assertThat(decisions(instanceId)).isEmpty();
        assertThat(historyRows(instanceId)).isEqualTo(historyBefore);
        assertThat(ledgers.count()).as("OA 幂等账本").isZero();
        assertThat(jdbc.queryForObject("select status from purchase_orders where id = ?", String.class, orderId))
                .isEqualTo(PurchaseOrderStatus.WORKFLOW_RUNNING.name());
        assertThat(jdbc.queryForObject("select approved_by from purchase_orders where id = ?", Long.class, orderId))
                .isNull();
    }

    /** 预览被拒: 没有确认卡、没有令牌、零写入。 */
    private void assertPreviewRefused(JsonNode response, String orderId, String instanceId, long historyBefore,
                                      String... statuses) {
        System.out.println("AIP-OBSERVE preview-refused: " + response);
        assertThat(response.path("status").asText()).as(response.toString()).isIn((Object[]) statuses);
        assertThat(response.path("confirmableAction").isMissingNode() || response.path("confirmableAction").isNull())
                .as("不出确认卡").isTrue();
        assertThat(tokenRows()).as("不铸确认令牌").isZero();
        assertUntouched(orderId, instanceId, historyBefore);
    }

    @Test
    void migrationClearsTheHandFilledSystemConfigGateOnTheSingleIntentRowAndKeepsABackup() throws Exception {
        String[] ids = runningApproval();
        long historyBefore = historyRows(ids[1]);

        // 迁移前 = 线上现象: 节点处理人点预览 → NO_PERMISSION, 需要系统配置读写
        assertThat(jdbc.queryForObject("select required_permission from ai_intent_configs where intent_code = ?",
                String.class, INTENT)).as("迁移前意图行的系统配置门槛").isEqualTo(SYSTEM_CONFIG);
        JsonNode before = preview(finance, factory, ids[1]);
        System.out.println("AIP-OBSERVE before-migration: " + before);
        assertThat(before.path("status").asText()).isEqualTo("NO_PERMISSION");
        assertThat(before.path("message").asText())
                .isEqualTo("你没有执行此操作的权限（执行审批）。如需开通请联系管理员。")
                .doesNotContainPattern("[a-z_]+:[a-z_]+");
        assertThat(tokenRows()).isZero();
        assertUntouched(ids[0], ids[1], historyBefore);

        applyMigration();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select factory_id, required_permission, required_roles::text as roles, is_active from ai_intent_configs"
                        + " where intent_code = ?", INTENT);
        System.out.println("AIP-OBSERVE rows-after-migration: " + rows);
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row.get("required_permission")).isNull();
            assertThat(row.get("roles")).isNull();
            assertThat(row.get("is_active")).as("只清门槛, 不停用意图").isEqualTo(true);
        });
        List<Map<String, Object>> backup = jdbc.queryForList(
                "select factory_id, old_required_permission, old_required_roles::text as roles"
                        + " from ai_intent_approval_action_perm_bak_20261203");
        System.out.println("AIP-OBSERVE backup: " + backup);
        assertThat(backup).singleElement().satisfies(row -> {
            assertThat(row.get("factory_id")).isNull();
            assertThat(row.get("old_required_permission")).isEqualTo(SYSTEM_CONFIG);
        });
        // 阴性对照: 别的意图的门槛不动
        assertThat(jdbc.queryForObject("select required_permission from ai_intent_configs where intent_code = ?",
                String.class, OTHER_INTENT)).isEqualTo(SYSTEM_CONFIG);

        // 幂等: 再跑一次不报错、不新增备份、不改行
        applyMigration();
        assertThat(jdbc.queryForObject("select count(*) from ai_intent_approval_action_perm_bak_20261203", Long.class))
                .isEqualTo(1L);
    }

    @Test
    void currentNodeHandlerFinanceManagerPreviewsThenConfirmsThroughTheWebEntry() throws Exception {
        applyMigration();
        String[] ids = runningApproval();

        JsonNode previewed = preview(finance, factory, ids[1]);
        System.out.println("AIP-OBSERVE handler-preview: " + previewed);
        assertThat(previewed.path("status").asText()).as(previewed.toString()).isEqualTo("PREVIEW");
        assertThat(previewed.path("confirmableAction").path("confirmToken").asText()).isNotBlank();
        assertThat(previewed.toString()).as("改前值进令牌, 确认时才能核对").contains("currentNodeIds").contains("currentStatus");
        assertThat(tokenRows()).isOne();
        assertThat(decisions(ids[1])).as("预览只读").isEmpty();
        assertThat(instances.findById(ids[1]).orElseThrow().getCurrentNodeIds()).containsExactly("a1");

        JsonNode done = confirm(finance, previewed);
        System.out.println("AIP-OBSERVE handler-confirm: " + done);
        assertThat(done.path("status").asText()).as(done.toString()).isIn("SUCCESS", "COMPLETED");
        ApprovalWorkflowInstance after = instances.findById(ids[1]).orElseThrow();
        assertThat(after.getCurrentNodeIds()).containsExactly("a2");
        assertThat(decisions(ids[1])).singleElement().satisfies(h -> {
            assertThat(h.getNodeId()).isEqualTo("a1");
            assertThat(h.getActorId()).isEqualTo(finance);
            assertThat(h.getActorRole()).isEqualTo(HANDLER_ROLE);
        });
        assertThat(jdbc.queryForObject("select status from intent_preview_tokens", String.class)).isEqualTo("CONFIRMED");
    }

    @Test
    void sameFactoryNonHandlerIsRefusedAtPreviewWithZeroWrites() throws Exception {
        applyMigration();
        String[] ids = runningApproval();
        long historyBefore = historyRows(ids[1]);
        Long sales = persistUser(factory, "sales_manager", true);

        JsonNode response = preview(sales, factory, ids[1]);
        assertPreviewRefused(response, ids[0], ids[1], historyBefore, "PERMISSION_DENIED");
        assertThat(response.path("message").asText()).contains(NOT_HANDLER);
    }

    @Test
    void crossFactoryAccountIsRefusedAtPreviewWithZeroWrites() throws Exception {
        applyMigration();
        String[] ids = runningApproval();
        long historyBefore = historyRows(ids[1]);

        // 别厂的财务经理 (自己厂的身份) 打本厂的地址 → 写会话准入拒
        Long foreign = persistUser(otherFactory, HANDLER_ROLE, true);
        assertPreviewRefused(preview(foreign, otherFactory, ids[1]), ids[0], ids[1], historyBefore, "NO_PERMISSION");

        // 账号已调到别厂但 JWT 还写着本厂 → 工具重读账号 (本厂在职) 拒
        Long moved = persistUser(otherFactory, HANDLER_ROLE, true);
        JsonNode response = preview(moved, factory, ids[1]);
        assertPreviewRefused(response, ids[0], ids[1], historyBefore, "PERMISSION_DENIED");
        assertThat(response.path("message").asText()).contains(NOT_ACTIVE_HERE);
    }

    /**
     * APPROVAL-INTENT-PERM-1203 P1: 平台账号 (hasFactoryBypass, 写会话准入放它进任何工厂) 的编号恰好等于本厂财务
     * (当前节点处理人) 的 users.id。迁移清空门槛之后, 工具若按 (id, factoryId) 查 users 就会借到财务的角色出确认卡。
     */
    @Test
    void platformAdminWhoseIdEqualsTheFinanceHandlerIsRefusedAtPreviewWithZeroWrites() throws Exception {
        applyMigration();
        String[] ids = runningApproval();
        long historyBefore = historyRows(ids[1]);
        assertThat(jdbc.queryForObject("select count(*) from users where id = ? and factory_id = ? and is_active",
                Long.class, finance, factory)).as("同号的本厂员工真实存在且在职").isOne();

        AuthenticatedActor platform = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, finance, null,
                "platform_admin");
        assertThat(platform.hasFactoryBypass()).as("能跨厂的平台角色").isTrue();
        JsonNode response = previewAs(platform, "p-" + finance, ids[1]);
        assertPreviewRefused(response, ids[0], ids[1], historyBefore, "PERMISSION_DENIED");
        assertThat(response.path("message").asText()).contains(PLATFORM_REFUSED);
    }

    /** 在职但岗位仍是「未激活」(role_code=unactivated) 的本厂账号: 预览即拒, 不出确认卡、不铸令牌、零写入。 */
    @Test
    void unactivatedRoleAccountIsRefusedAtPreviewWithZeroWrites() throws Exception {
        applyMigration();
        String[] ids = runningApproval();
        long historyBefore = historyRows(ids[1]);
        Long pending = persistUser(factory, "unactivated", true);

        JsonNode response = preview(pending, factory, ids[1]);
        System.out.println("AIP-OBSERVE unactivated-preview: " + response);
        assertPreviewRefused(response, ids[0], ids[1], historyBefore, "PERMISSION_DENIED", "NO_PERMISSION");
    }

    @Test
    void deactivatedAccountIsRefusedAtPreviewWithZeroWrites() throws Exception {
        applyMigration();
        String[] ids = runningApproval();
        long historyBefore = historyRows(ids[1]);
        Long disabled = persistUser(factory, HANDLER_ROLE, false);

        JsonNode response = preview(disabled, factory, ids[1]);
        assertPreviewRefused(response, ids[0], ids[1], historyBefore, "PERMISSION_DENIED", "NO_PERMISSION");
        assertThat(response.toString()).containsAnyOf(NOT_ACTIVE_HERE, "没有权限");
    }

    /** 预览之后身份变了 (改成非处理人 / 停用 / 调去别厂): 确认时同一判定再跑一次, 不写。 */
    private void identityChangeAfterPreviewIsRefusedAtConfirm(String changeSql, Object arg, String expectedReason)
            throws Exception {
        applyMigration();
        String[] ids = runningApproval();
        long historyBefore = historyRows(ids[1]);
        JsonNode previewed = preview(finance, factory, ids[1]);
        assertThat(previewed.path("status").asText()).as(previewed.toString()).isEqualTo("PREVIEW");

        assertThat(tx(() -> jdbc.update(changeSql, arg, finance))).isOne();
        JsonNode refused = confirm(finance, previewed);
        System.out.println("AIP-OBSERVE confirm-refused: " + refused);
        assertThat(refused.path("status").asText()).as(refused.toString()).isNotIn("SUCCESS", "COMPLETED");
        assertThat(refused.toString()).contains(expectedReason);
        assertUntouched(ids[0], ids[1], historyBefore);
        assertThat(jdbc.queryForObject("select status from intent_preview_tokens", String.class))
                .isNotEqualTo("CONFIRMED");
    }

    @Test
    void handlerWhoseRoleChangedAfterPreviewIsRefusedAtConfirm() throws Exception {
        identityChangeAfterPreviewIsRefusedAtConfirm("update users set role_code = ? where id = ?", "sales_manager",
                NOT_HANDLER);
    }

    @Test
    void handlerDeactivatedAfterPreviewIsRefusedAtConfirm() throws Exception {
        identityChangeAfterPreviewIsRefusedAtConfirm("update users set is_active = ? where id = ?", false,
                NOT_ACTIVE_HERE);
    }

    @Test
    void handlerMovedToAnotherFactoryAfterPreviewIsRefusedAtConfirm() throws Exception {
        identityChangeAfterPreviewIsRefusedAtConfirm("update users set factory_id = ? where id = ?", otherFactory,
                NOT_ACTIVE_HERE);
    }
}

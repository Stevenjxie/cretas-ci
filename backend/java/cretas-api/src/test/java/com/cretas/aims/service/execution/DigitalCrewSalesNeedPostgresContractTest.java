package com.cretas.aims.service.execution;

import com.cretas.aims.ai.capability.FactoryBusinessTypeResolver;
import com.cretas.aims.ai.capability.FactoryCapabilityPackSelector;
import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.sales.SalesNeedConvertTool;
import com.cretas.aims.ai.tool.impl.sales.SalesNeedCreateTool;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.controller.DigitalCrewController;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.crew.*;
import com.cretas.aims.repository.intent.IntentPreviewTokenRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.repository.sales.SalesNeedRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.service.*;
import com.cretas.aims.service.crew.DigitalCrewExecutionGate;
import com.cretas.aims.service.crew.DigitalCrewService;
import com.cretas.aims.service.entity.EntityKind;
import com.cretas.aims.service.entity.FactoryEntityResolver;
import com.cretas.aims.service.impl.IntentExecutorServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.impl.PreviewTokenServiceImpl;
import com.cretas.aims.service.intent.IntentAccessModeFilter;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.service.sales.impl.SalesNeedServiceImpl;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

/** Real MVC, preview/confirmation dispatch and transaction commits. Model and master-data inputs are fixtures. */
@DataJpaTest(showSql = false, properties = {"spring.jpa.hibernate.ddl-auto=none", "spring.sql.init.mode=never",
        "spring.flyway.enabled=false", "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect"})
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@EntityScan(basePackages = {"com.cretas.aims.entity.crew", "com.cretas.aims.entity.intent", "com.cretas.aims.entity.sales"})
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository", includeFilters = @ComponentScan.Filter(
        type = FilterType.ASSIGNABLE_TYPE, classes = {DigitalCrewWorkItemRepository.class,
        DigitalCrewMemberSettingRepository.class, DigitalCrewRoleMappingRepository.class,
        DigitalCrewSettingLogRepository.class, DigitalCrewDelegationLockRepository.class,
        IntentPreviewTokenRepository.class, SalesNeedRepository.class}))
@Import({SalesNeedCreateTool.class, SalesNeedServiceImpl.class, PreviewTokenServiceImpl.class,
        DigitalCrewSalesNeedPostgresContractTest.JsonConfig.class})
class DigitalCrewSalesNeedPostgresContractTest {
    private static final String FACTORY = "F006";
    private static final String URL = "/api/mobile/" + FACTORY + "/digital-crew";
    private static final String WRITER = "factory_super_admin";
    private static final String VIEWER = "viewer";
    private static final String CREATE = "SALES_NEED_CREATE";
    private static final String CONVERT = "SALES_NEED_CONVERT";
    private static final String TEXT = "杭州团餐中心月底要 150 箱香辣鸡丁，先记个需求";
    private static final String SCHEMA = "crew_need_" + UUID.randomUUID().toString().replace("-", "");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry props) throws Exception {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        String user = System.getenv("CRETAS_WORKFLOW_PG_USER");
        String password = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
        String schemaUrl = url + "?currentSchema=" + SCHEMA + "&stringtype=unspecified";
        try (var connection = java.sql.DriverManager.getConnection(schemaUrl, user, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA IF NOT EXISTS " + SCHEMA);
            for (String migration : List.of("V20261115_61__digital_crew.sql", "V20260526_02__sales_needs.sql",
                    "V20261028_75__intent_preview_token_atomic_confirmation.sql",
                    "V20261112_40__intent_preview_token_outcome_unknown.sql",
                    "V20261205_101__intent_preview_source_turn.sql")) {
                statement.execute(new ClassPathResource("db/flyway/" + migration)
                        .getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        props.add("spring.datasource.url", () -> schemaUrl);
        props.add("spring.datasource.username", () -> user);
        props.add("spring.datasource.password", () -> password);
        props.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        props.add("spring.datasource.hikari.maximum-pool-size", () -> "3");
    }

    @TestConfiguration
    static class JsonConfig {
        @Bean ObjectMapper objectMapper() {
            return new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        }
    }

    @MockBean private SalesService downstreamSales;
    @MockBean private CustomerRepository customers;
    @MockBean private ProductTypeRepository products;
    @MockBean private FactoryEntityResolver entities;
    @MockBean private BusinessRowScope rowScope;

    @Autowired private SalesNeedCreateTool createTool;
    @Autowired private PreviewTokenService tokens;
    @Autowired private DigitalCrewWorkItemRepository items;
    @Autowired private DigitalCrewMemberSettingRepository settings;
    @Autowired private DigitalCrewRoleMappingRepository roles;
    @Autowired private DigitalCrewSettingLogRepository logs;
    @Autowired private DigitalCrewDelegationLockRepository locks;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper mapper;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        UserRepository users = mock(UserRepository.class);
        registerUser(users, 11L, WRITER);
        registerUser(users, 12L, VIEWER);
        PermissionServiceImpl permissions = new PermissionServiceImpl();
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", mock(FactoryModuleConfigRepository.class));
        ReflectionTestUtils.setField(permissions, "platformRepo", mock(PlatformRolePermissionRepository.class));

        Customer customer = new Customer();
        customer.setId("C-1");
        customer.setFactoryId(FACTORY);
        customer.setName("杭州团餐中心");
        customer.setCreatedBy(11L);
        ProductType product = new ProductType();
        product.setId("P-1");
        product.setFactoryId(FACTORY);
        product.setName("香辣鸡丁");
        when(customers.findByIdAndFactoryId("C-1", FACTORY)).thenReturn(Optional.of(customer));
        Customer hidden = new Customer();
        hidden.setId("C-PRIVATE");
        hidden.setFactoryId(FACTORY);
        hidden.setName(customer.getName());
        hidden.setCreatedBy(99L);
        when(customers.findByIdAndFactoryId(hidden.getId(), FACTORY)).thenReturn(Optional.of(hidden));
        when(products.findByIdAndFactoryId("P-1", FACTORY)).thenReturn(Optional.of(product));
        when(rowScope.recordAccessForExecution(FACTORY, 11L, WRITER))
                .thenReturn(new BusinessRowScope.RecordAccess(List.of(11L), WRITER, true));
        when(entities.resolve(FACTORY, EntityKind.CUSTOMER, customer.getName(), FactoryEntityResolver.Purpose.WRITE))
                .thenReturn(new FactoryEntityResolver.Resolution(EntityKind.CUSTOMER, customer.getName(),
                        List.of(candidate(hidden.getId(), hidden.getName()), candidate(customer.getId(), customer.getName())),
                        List.of(), FactoryEntityResolver.SuggestionBasis.NONE));
        entity(EntityKind.PRODUCT, product.getId(), product.getName());

        AIIntentService configs = mock(AIIntentService.class);
        var convertTool = new SalesNeedConvertTool();
        registerIntent(configs, CREATE, "创建客户需求", createTool.getToolName());
        registerIntent(configs, CONVERT, "客户需求转销售订单", convertTool.getToolName());
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory(eq(FACTORY), anyString())).thenReturn(true);
        when(registry.getExecutor(createTool.getToolName())).thenReturn(Optional.of(createTool));
        when(registry.getExecutor(convertTool.getToolName())).thenReturn(Optional.of(convertTool));
        WriteGuardService guard = new WriteGuardService();
        ToolRbacGuard rbac = new ToolRbacGuard();
        ReflectionTestUtils.setField(rbac, "permissionService", permissions);
        ReflectionTestUtils.setField(rbac, "userRepository", users);
        ToolRbacEnforcer enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", rbac);
        var chain = new ToolPermissionChain(enforcer, mock(
                com.cretas.aims.service.intent.FrontlineAiWriteGrantService.class));

        DashScopeClient llm = mock(DashScopeClient.class);
        ChatCompletionResponse extraction = new ChatCompletionResponse();
        when(llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(extraction);
        when(llm.hasToolCalls(extraction)).thenReturn(true);
        when(llm.getFirstToolCall(extraction)).thenReturn(ToolCall.of("extract", "extract_parameters",
                mapper.writeValueAsString(Map.of("customerName", customer.getName(), "productName", product.getName(),
                        "qtyDemand", 150, "unit", "箱"))));
        var dispatch = new ToolDispatchService(registry, mapper, llm, null, null, null, null, null, null);
        var admission = mock(WriteConversationAdmission.class);
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", admission);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", guard);
        ReflectionTestUtils.setField(dispatch, "previewTokenService", tokens);
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", enforcer);
        ReflectionTestUtils.setField(dispatch, "factoryEntityResolver", entities);

        var orchestrator = new IntentExecutionOrchestrator(configs, null, null, null, null, null, mapper, llm,
                null, null, null, registry, null, null, mock(AgentOrchestrator.class),
                mock(AgenticRAGRouterService.class), mock(ResultValidatorService.class), dispatch,
                mock(DynamicToolSelectionService.class), mock(QueryPreprocessorService.class));
        FactoryAnalysisTestMetadata.bindNamedFactories(orchestrator);
        ReflectionTestUtils.setField(orchestrator, "previewTokenService", tokens);
        ReflectionTestUtils.setField(orchestrator, "writeGuardService", guard);
        ReflectionTestUtils.setField(orchestrator, "writeConversationAdmission", admission);
        ReflectionTestUtils.setField(orchestrator, "businessTypeGate", mock(BusinessTypeGate.class));
        ReflectionTestUtils.setField(orchestrator, "intentAccessModeFilter",
                new IntentAccessModeFilter(mock(IntentConfigManagementService.class), guard, registry));
        var permissionGate = new IntentPermissionGate();
        ReflectionTestUtils.setField(permissionGate, "rbacGuard", rbac);
        ReflectionTestUtils.setField(orchestrator, "intentPermissionGate", permissionGate);

        var intents = new IntentExecutorServiceImpl(orchestrator, null, null, null);
        StreamTurnCollector recognition = mock(StreamTurnCollector.class);
        when(recognition.route(any())).thenCallRealMethod();
        when(recognition.collect(eq(FACTORY), any(), anyLong(), anyString())).thenAnswer(call -> {
            IntentExecuteRequest ask = call.getArgument(1);
            ask.setIntentCode(TEXT.equals(ask.getUserInput()) ? CREATE : CONVERT);
            return orchestrator.executeWithExplicitIntent(FACTORY, ask, call.getArgument(2), call.getArgument(3));
        });
        ReflectionTestUtils.setField(intents, "streamTurnCollector", recognition);
        DigitalCrewExecutionGate executionGate = new DigitalCrewExecutionGate(configs, registry, chain);
        var service = new DigitalCrewService(items, settings, roles, logs, locks, users, permissions, intents, configs,
                tokens, mock(FactoryCapabilityPackSelector.class), mock(FactoryBusinessTypeResolver.class),
                executionGate, transactions);
        mvc = standaloneSetup(new DigitalCrewController(service))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .addInterceptors(new PermissionInterceptor(permissions, users, mapper))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void ordinarySalesNeedToolRequiresIdsWhileCrewExtractionAcceptsNames() throws Exception {
        assertThat(createTool.getParametersSchema().get("required"))
                .isEqualTo(List.of("customerId", "productId", "qtyDemand", "unit"));
        var crewSchema = createTool.crewPreviewParametersSchema();
        assertThat(com.cretas.aims.ai.tool.ToolParameterGroups.groups(crewSchema))
                .containsExactly(List.of("customerId", "customerName"), List.of("productId", "productName"));

        int before = jdbc.queryForObject("SELECT COUNT(*) FROM sales_needs", Integer.class);
        String namesOnly = mapper.writeValueAsString(Map.of("customerName", "杭州团餐中心",
                "productName", "香辣鸡丁", "qtyDemand", 150, "unit", "箱"));
        var result = mapper.readTree(createTool.execute(ToolCall.of("names-only", createTool.getToolName(), namesOnly),
                Map.of("factoryId", FACTORY, "userId", 11L, "userRole", WRITER)));
        assertThat(result.path("status").asText()).isEqualTo("NEED_MORE_INFO");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sales_needs", Integer.class)).isEqualTo(before);
        verifyNoInteractions(entities);
    }

    @Test
    void askPreviewAndConfirmCreatesOneDraftAndChargesOne() throws Exception {
        long before = needs();
        long quota = quota();
        long id = askForNeed();
        assertThat(needs()).isEqualTo(before);
        assertThat(quota()).isEqualTo(quota);

        when(rowScope.recordAccessForExecution(FACTORY, 11L, WRITER))
                .thenReturn(new BusinessRowScope.RecordAccess(List.of(), WRITER, true));
        mvc.perform(actor(post(URL + "/items/" + id + "/preview"), 11L, WRITER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.preview.status").value("PREVIEW_BLOCKED"))
                .andExpect(jsonPath("$.data.preview.message", containsString("无法唯一匹配可使用的客户")))
                .andExpect(jsonPath("$.data.preview.confirmableAction").doesNotExist());
        assertThat(needs()).isEqualTo(before);
        when(rowScope.recordAccessForExecution(FACTORY, 11L, WRITER))
                .thenReturn(new BusinessRowScope.RecordAccess(List.of(11L), WRITER, true));

        JsonNode action = body(mvc.perform(actor(post(URL + "/items/" + id + "/preview"), 11L, WRITER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.preview.status").value("PREVIEW"))
                .andExpect(jsonPath("$.data.preview.confirmableAction.newValues.客户").value("杭州团餐中心"))
                .andExpect(jsonPath("$.data.preview.confirmableAction.newValues.产品").value("香辣鸡丁"))
                .andExpect(jsonPath("$.data.preview.confirmableAction.newValues.需求数量").value(150))
                .andExpect(jsonPath("$.data.preview.confirmableAction.newValues.单位").value("箱"))
                .andExpect(jsonPath("$.data.item.previewedByMe").value(true)))
                .at("/data/preview/confirmableAction");
        assertThat(action.path("confirmToken").asText()).isNotBlank();
        assertThat(needs()).as("preview must leave the sales_needs count unchanged").isEqualTo(before);
        assertThat(quota()).isEqualTo(quota);

        // The same name can later refer to another customer. Confirmation must use the ID bound by preview.
        entity(EntityKind.CUSTOMER, "C-OTHER", "杭州团餐中心");
        clearInvocations(entities);
        confirm(id, action, 12L, VIEWER).andExpect(status().isForbidden());
        assertThat(needs()).isEqualTo(before);
        assertThat(quota()).isEqualTo(quota);

        confirm(id, action, 11L, WRITER).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DONE"))
                .andExpect(jsonPath("$.data.quotaCost").value(1));
        assertThat(needs()).isEqualTo(before + 1);
        assertThat(quota()).isEqualTo(quota + 1);
        verifyNoInteractions(entities);
        assertThat(jdbc.queryForMap("""
                SELECT customer_id, product_id, qty_demand, unit, status, created_by
                FROM sales_needs WHERE factory_id = ? AND customer_id = 'C-1' AND product_id = 'P-1'
                """, FACTORY)).containsEntry("created_by", 11L).containsEntry("status", "DRAFT")
                .containsEntry("unit", "箱").containsEntry("qty_demand", new java.math.BigDecimal("150.0000"));

        confirm(id, action, 11L, WRITER).andExpect(status().isConflict());
        assertThat(needs()).isEqualTo(before + 1);
        assertThat(quota()).isEqualTo(quota + 1);
    }

    @Test
    void unsupportedConversionIsRefusedBeforeCreatingATask() throws Exception {
        long before = items.count();
        long lockCount = locks.count();
        long needs = needs();
        ask("把这件客户需求转成销售单").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.kind").value("REFUSED"))
                .andExpect(jsonPath("$.data.status").value("PREVIEW_UNSUPPORTED"))
                .andExpect(jsonPath("$.data.intentCode").value(CONVERT))
                .andExpect(jsonPath("$.data.text", containsString("销售管理")))
                .andExpect(jsonPath("$.data.item").doesNotExist());
        assertThat(items.count()).isEqualTo(before);
        assertThat(locks.count()).isEqualTo(lockCount);
        assertThat(needs()).isEqualTo(needs);
    }

    private long askForNeed() throws Exception {
        return body(ask(TEXT).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.intentCode").value(CREATE))
                .andExpect(jsonPath("$.data.item.status").value("DELEGATED"))
                .andExpect(jsonPath("$.data.item.quotaCost").value(0))).at("/data/item/id").asLong();
    }

    private ResultActions ask(String text) throws Exception {
        return mvc.perform(actor(post(URL + "/members/clerk/ask"), 11L, WRITER)
                .contentType("application/json").content(mapper.writeValueAsString(Map.of("text", text))));
    }

    private ResultActions confirm(long id, JsonNode action, long user, String role) throws Exception {
        return mvc.perform(actor(post(URL + "/items/" + id + "/confirm"), user, role)
                .header("X-Cretas-Confirmation-Token", action.path("confirmToken").asText())
                .contentType("application/json").content(mapper.writeValueAsString(Map.of(
                        "commandDigest", action.path("commandDigest").asText(),
                        "expiresAt", action.path("expiresAt").asText(),
                        "requestId", "req-b158-contract", "idempotencyKey", "idem-b158-contract"))));
    }

    private MockHttpServletRequestBuilder actor(MockHttpServletRequestBuilder request, long user, String role) {
        return request.requestAttr("userId", user).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, user, FACTORY, role));
    }

    private JsonNode body(ResultActions result) throws Exception {
        return mapper.readTree(result.andReturn().getResponse().getContentAsByteArray());
    }

    private long needs() {
        return jdbc.queryForObject("SELECT count(*) FROM sales_needs WHERE factory_id = ?", Long.class, FACTORY);
    }

    private long quota() {
        return jdbc.queryForObject("SELECT coalesce(sum(quota_cost), 0) FROM digital_crew_work_items WHERE factory_id = ?",
                Long.class, FACTORY);
    }

    private void entity(EntityKind kind, String id, String name) {
        when(entities.resolve(FACTORY, kind, name, FactoryEntityResolver.Purpose.WRITE))
                .thenReturn(new FactoryEntityResolver.Resolution(kind, name, List.of(candidate(id, name)), List.of(),
                        FactoryEntityResolver.SuggestionBasis.NONE));
    }

    private FactoryEntityResolver.Candidate candidate(String id, String name) {
        return new FactoryEntityResolver.Candidate(id, name, "", Map.of(), true);
    }

    private void registerUser(UserRepository users, long id, String role) {
        User user = new User();
        user.setId(id);
        user.setFactoryId(FACTORY);
        user.setRoleCode(role);
        user.setUsername("test-" + id);
        when(users.findById(id)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(id, FACTORY)).thenReturn(Optional.of(user));
    }

    private void registerIntent(AIIntentService configs, String code, String name, String tool) {
        var intent = AIIntentConfig.builder().intentCode(code).intentName(name).toolName(tool)
                .requiredPermission("sales:read_write").intentCategory("DATA_OPERATION")
                .sensitivityLevel("LOW").isActive(true).build();
        when(configs.getIntentByCode(FACTORY, code)).thenReturn(Optional.of(intent));
    }
}

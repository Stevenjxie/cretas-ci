package com.cretas.aims.integration;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.gateway.ConfirmationProof;
import com.cretas.aims.ai.tool.gateway.AuthenticatedToolPrincipalFactory;
import com.cretas.aims.ai.tool.gateway.DefaultToolExecutionGateway;
import com.cretas.aims.ai.tool.gateway.LegacyToolMigrationRegistry;
import com.cretas.aims.ai.tool.gateway.ToolConfirmationLease;
import com.cretas.aims.ai.tool.gateway.ToolExecutionLedgerService;
import com.cretas.aims.ai.tool.gateway.ToolPrincipalPolicy;
import com.cretas.aims.ai.tool.gateway.ToolRuntimeRegistry;
import com.cretas.aims.ai.tool.impl.config.FactoryTradeCaliberConfigTool;
import com.cretas.aims.ai.tool.impl.config.FactoryConfigAgentTool;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.controller.CanvasFactoryConfigController;
import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.controller.FactoryTradeCaliberConfigController;
import com.cretas.aims.controller.ImportReconController;
import com.cretas.aims.dto.FactorySettingsDTO;
import com.cretas.aims.dto.inventory.CreatePurchaseOrderRequest;
import com.cretas.aims.dto.inventory.UpdatePurchaseOrderRequest;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.CustomerPriceHistory;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.SupplierMaterial;
import com.cretas.aims.i18n.FactoryLocaleResolver;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.enums.ArApTransactionType;
import com.cretas.aims.entity.enums.CounterpartyType;
import com.cretas.aims.entity.finance.ArApTransaction;
import com.cretas.aims.entity.inventory.PriceList;
import com.cretas.aims.entity.inventory.PriceListItem;
import com.cretas.aims.entity.inventory.PurchaseOrderItem;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.SupplierMaterialRepository;
import com.cretas.aims.repository.SupplierRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderItemRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.service.FactorySettingsService;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.IntentExecutorService;
import com.cretas.aims.service.PreviewTokenService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigService;
import com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigStore;
import com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberRecognizer;
import com.cretas.aims.service.config.aiconfig.ImportReconToleranceConfig;
import com.cretas.aims.service.config.aiconfig.WipOverflowConfig;
import com.cretas.aims.service.consent.LlmEgressGuard;
import com.cretas.aims.service.governance.ToolSimilarityService;
import com.cretas.aims.service.execution.BusinessTypeGate;
import com.cretas.aims.service.execution.IntentExecutionOrchestrator;
import com.cretas.aims.service.execution.ToolDispatchService;
import com.cretas.aims.service.importrecon.ImportReconStore;
import com.cretas.aims.service.importrecon.ImportReconTolerance;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.cretas.aims.service.impl.FactorySettingsServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.impl.PreviewTokenServiceImpl;
import com.cretas.aims.service.inventory.CounterpartyLedgerSummaryService;
import com.cretas.aims.service.inventory.CustomerPriceOverviewService;
import com.cretas.aims.service.inventory.TradeCaliberSettings;
import com.cretas.aims.service.inventory.TradeJpaFixtures;
import com.cretas.aims.service.inventory.impl.PurchaseServiceImpl;
import com.cretas.aims.service.mobile.WebLoginSessionService;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan.Filter;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import com.cretas.aims.service.config.aiconfig.FactoryConfigAssistantPilot;
import com.cretas.aims.service.config.aiconfig.FactoryConfigAssistantPreview;
import com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigActivation;
import com.cretas.aims.entity.FactoryFeatureConfig;
import com.cretas.aims.repository.FactoryFeatureConfigRepository;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.http.MediaType;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER;
import static com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigActivation.PROPERTY;
import static com.cretas.aims.service.inventory.TradeCaliberSettings.CUSTOMER_AVERAGE_KEY;
import static com.cretas.aims.service.inventory.TradeCaliberSettings.LEDGER_KEY;
import static com.cretas.aims.service.inventory.TradeCaliberSettings.PURCHASE_PRICE_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = FactoryTradeCaliberConfigPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {PROPERTY + "=true", "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create",
                "spring.sql.init.mode=never", "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
                "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
                "spring.jpa.show-sql=false", "management.endpoint.health.validate-group-membership=false"})
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class FactoryTradeCaliberConfigPostgresContractTest {
    private static final String SCHEMA = "trade_aiconfig_" + UUID.randomUUID().toString().replace("-", "");
    private static final String OTHERS = """
            {"shippedRevenueBasis":"NET","threshold":12345678901234567890.1234567890123456789,"nested":{"foo":[1,true]}}
            """;
    private static final Set<String> TABLES = Set.of("factories", "users", "factory_settings", "factory_feature_config",
            "factory_tool_configs", "factory_module_configs", "platform_role_permissions", "role_definitions",
            "intent_preview_tokens", "tool_execution_idempotency", "tool_execution_audit_events", "operation_logs",
            "ar_ap_transactions", "ar_ap_payment_allocations", "payment_records", "payment_requests", "return_orders",
            "sales_orders", "sales_order_items", "sales_delivery_records",
            "purchase_orders", "purchase_order_items", "purchase_receive_records",
            "customers", "product_types", "customer_price_history", "price_lists", "price_list_items",
            "suppliers", "supplier_materials", "raw_material_types");

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories(basePackages = "com.cretas.aims.repository", includeFilters = @Filter(
            type = FilterType.REGEX, pattern = ".*\\.(FactoryRepository|UserRepository|FactorySettingsRepository"
            + "|FactoryFeatureConfigRepository|FactoryToolConfigRepository|FactoryModuleConfigRepository|PlatformRolePermissionRepository"
            + "|IntentPreviewTokenRepository|ToolExecutionIdempotencyRepository|ToolExecutionAuditEventRepository"
            + "|OperationLogRepository|RoleDefinitionRepository|ArApTransactionRepository|PurchaseOrderRepository"
            + "|PurchaseOrderItemRepository|SupplierRepository|SupplierMaterialRepository|RawMaterialTypeRepository)"))
    @Import({FactoryConfigAssistantPilot.class, FactoryConfigAssistantPreview.class, FactoryTradeCaliberConfigController.class, FactoryTradeCaliberConfigService.class,
            FactoryTradeCaliberConfigStore.class, FactoryTradeCaliberConfigTool.class, FactoryTradeCaliberRecognizer.class,
            ToolRegistry.class, ToolRuntimeRegistry.class, LegacyToolMigrationRegistry.class,
            AuthenticatedToolPrincipalFactory.class, ToolPrincipalPolicy.class, PermissionServiceImpl.class,
            ToolConfirmationLease.class, PreviewTokenServiceImpl.class, ToolExecutionLedgerService.class,
            DefaultToolExecutionGateway.class, JwtUtil.class, JwtAuthInterceptor.class, FactoryLocaleResolver.class,
            BusinessRowScope.class, DataScopeResolver.class, TradeCaliberSettings.class,
            CounterpartyLedgerSummaryService.class,
            CustomerPriceOverviewService.class, FactorySettingsServiceImpl.class, ImportReconToleranceConfig.class,
            WipOverflowConfig.class})
    static class Runtime {
        @Bean CanvasFactoryConfigController canvas(FactorySettingsRepository settings) {
            return new CanvasFactoryConfigController(null, null, null, null, null, settings);
        }
        @Bean ToolSimilarityService similarity() { return mock(ToolSimilarityService.class); }
        @Bean LlmEgressGuard egress() { return LlmEgressGuard.standalone(); }
        @Bean TokenBlacklistService blacklist() { return mock(TokenBlacklistService.class); }
        @Bean WebLoginSessionService sessions() { return mock(WebLoginSessionService.class); }

        @Bean
        HibernatePropertiesCustomizer narrowSchema() {
            return FactoryShortageConfigPostgresContractTest.Runtime.createOnly(TABLES);
        }
    }

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) throws Exception {
        schemaSql("CREATE SCHEMA " + SCHEMA);
        registry.add("spring.datasource.url", () -> pgUrl()
                + "?currentSchema=" + SCHEMA + "&stringtype=unspecified&ApplicationName=cretas_trade_config_test");
        registry.add("spring.datasource.username", FactoryTradeCaliberConfigPostgresContractTest::pgUser);
        registry.add("spring.datasource.password", FactoryTradeCaliberConfigPostgresContractTest::pgPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @AfterAll
    static void dropPrivateSchema() throws Exception {
        schemaSql("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    private static void schemaSql(String sql) throws Exception {
        try (var connection = DriverManager.getConnection(pgUrl(), pgUser(), pgPassword());
             var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String pgUrl() {
        return DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
    }

    private static String pgUser() { return System.getenv("CRETAS_WORKFLOW_PG_USER"); }
    private static String pgPassword() { return System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""); }

    @MockBean private DashScopeClient model;
    @Autowired private FactoryConfigAssistantPilot pilot;
    @Autowired private ConfigurableEnvironment environment;
    @Autowired private FactoryFeatureConfigRepository featureConfigs;
    @Autowired private FactoryConfigAssistantPreview assistant;
    @Autowired private FactoryTradeCaliberConfigController controller;
    @Autowired private FactoryTradeCaliberConfigService service;
    @Autowired private FactoryRepository factories;
    @Autowired private FactorySettingsRepository settings;
    @Autowired private UserRepository users;
    @Autowired private FactorySettingsService ordinarySettings;
    @Autowired private CounterpartyLedgerSummaryService ledger;
    @Autowired private CustomerPriceOverviewService prices;
    @Autowired private PurchaseOrderRepository orders;
    @Autowired private PurchaseOrderItemRepository items;
    @Autowired private SupplierRepository suppliers;
    @Autowired private SupplierMaterialRepository supplierMaterials;
    @Autowired private RawMaterialTypeRepository materials;
    @Autowired private TradeCaliberSettings trade;
    @Autowired private JwtAuthInterceptor auth;
    @Autowired private JwtUtil jwt;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate transactions;
    @Autowired private ObjectMapper mapper;
    @Autowired private ImportReconToleranceConfig reconTolerance;
    @Autowired private WipOverflowConfig wip;
    @Autowired private CanvasFactoryConfigController canvas;
    @Autowired private PreviewTokenService previewTokens;
    @PersistenceContext private EntityManager em;
    private MockMvc mvc;

    @BeforeEach
    void setupHttp() {
        mvc = MockMvcBuilders.standaloneSetup(controller).addInterceptors(auth)
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS factory_role_data_scopes (
                    factory_id varchar(64), role_code varchar(64), data_scope varchar(32),
                    PRIMARY KEY (factory_id, role_code)
                )
                """);
    }

    @Test
    void deployedPilotRechecksTenantPermissionAndFlagAndReadsTheConsumerAfterWriteAndUndo() {
        Fixture f = fixture(OTHERS);
        var feature = featureConfigs.saveAndFlush(FactoryFeatureConfig.builder().factoryId(f.factory())
                .moduleId(FactoryConfigAssistantPilot.FEATURE_ID).moduleName("AI 配置助手").enabled(true).build());
        String[] profiles = environment.getActiveProfiles();
        environment.setActiveProfiles("pg-prod");
        try {
            assertThat(FactoryTradeCaliberConfigActivation.isEnabled(environment, pilot)).isTrue();
            var preview = as(f.admin(), () -> assistant.preview(f.factory(), "隐藏受限账号的台账汇总",
                    Map.of("action", "trade-calibers", "tradeKey", LEDGER_KEY, "tradeValue", "HIDDEN")));
            String token = preview.getConfirmableAction().getConfirmToken();
            assertThat(trade.ledgerMode(f.factory())).isEqualTo(TradeCaliberSettings.LedgerMode.SCOPED);
            assertThatThrownBy(() -> as(account(f.factory(), "viewer"), () -> service.confirm(f.factory(), token)))
                    .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(403));
            assertThatThrownBy(() -> as(f.admin(), () -> service.confirm(f.other(), token)))
                    .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(403));
            feature.setEnabled(false);
            featureConfigs.saveAndFlush(feature);
            assertThatThrownBy(() -> as(f.admin(), () -> service.confirm(f.factory(), token)))
                    .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(404));
            assertThat(trade.ledgerMode(f.factory())).isEqualTo(TradeCaliberSettings.LedgerMode.SCOPED);
            feature.setEnabled(true);
            featureConfigs.saveAndFlush(feature);
            var result = as(f.admin(), () -> service.confirm(f.factory(), token));
            assertThat(result.current().value().value()).isEqualTo("HIDDEN");
            assertThat(trade.ledgerMode(f.factory())).isEqualTo(TradeCaliberSettings.LedgerMode.HIDDEN);
            var undo = as(f.admin(), () -> service.previewUndo(f.factory(), UUID.fromString(result.operationId()), "撤销"));
            assertThat(as(f.admin(), () -> service.confirm(f.factory(), undo.confirmationToken())).current().value().value())
                    .isEqualTo("SCOPED");
            assertThat(trade.ledgerMode(f.factory())).isEqualTo(TradeCaliberSettings.LedgerMode.SCOPED);
        } finally {
            environment.setActiveProfiles(profiles);
        }
    }

    private AIIntentConfigController configAi(Fixture f) {
        var tool = new FactoryConfigAgentTool();
        ReflectionTestUtils.setField(tool, "toleranceConfig", reconTolerance);
        ReflectionTestUtils.setField(tool, "wipOverflowConfig", wip);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        var guard = new WriteGuardService();
        var registry = mock(ToolRegistry.class);
        when(registry.getExecutor(FactoryConfigAgentTool.NAME)).thenReturn(java.util.Optional.of(tool));
        when(registry.isToolEnabledForFactory(anyString(), eq(FactoryConfigAgentTool.NAME))).thenReturn(true);
        var dispatch = new ToolDispatchService(registry, mapper, model,
                mock(com.cretas.aims.service.calibration.ToolCallRedundancyService.class), null, null, null, null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
        ReflectionTestUtils.setField(dispatch, "previewTokenService", previewTokens);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", guard);
        var rbac = mock(ToolRbacEnforcer.class);
        when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.allow());
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", rbac);
        var intent = AIIntentConfig.builder().intentCode(FactoryConfigAgentTool.INTENT).intentName("工厂配置向导")
                .toolName(tool.getToolName()).intentCategory("SYSTEM").build();
        var intents = mock(AIIntentService.class);
        when(intents.getIntentByCode(f.factory(), intent.getIntentCode())).thenReturn(java.util.Optional.of(intent));
        when(intents.hasPermission(eq(intent.getIntentCode()), anyString())).thenReturn(true);
        var metadata = mock(IntentConfigManagementService.class);
        when(metadata.resolveBusinessDomain(anyString())).thenReturn("FACTORY");
        var orchestrator = new IntentExecutionOrchestrator(intents, null, null, null, null, null, mapper, model, null,
                null, null, registry, null, null, null, null, null, dispatch, null, null);
        ReflectionTestUtils.setField(orchestrator, "previewTokenService", previewTokens);
        ReflectionTestUtils.setField(orchestrator, "writeGuardService", guard);
        ReflectionTestUtils.setField(orchestrator, "configService", metadata);
        ReflectionTestUtils.setField(orchestrator, "businessTypeGate", new BusinessTypeGate(metadata));
        var executor = mock(IntentExecutorService.class);
        when(executor.execute(anyString(), any(), any(), anyString())).thenAnswer(call ->
                dispatch.executeWithTool(tool, call.getArgument(0), call.getArgument(1), intent,
                        call.getArgument(2), call.getArgument(3), null));
        when(executor.preview(anyString(), any(), any(), anyString())).thenAnswer(call ->
                dispatch.executeToolPreview(tool, call.getArgument(0), call.getArgument(1), intent,
                        call.getArgument(2), call.getArgument(3)));
        when(executor.confirm(anyString(), any(ConfirmationProof.class), any(), anyString())).thenAnswer(call ->
                orchestrator.confirm(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3)));
        return new AIIntentConfigController(intents, executor, null, null, null, jwt, metadata);
    }

    @Test
    void canvasWipUsesPagePermissionsAndAuditsTheAdmittedActor() throws Exception {
        Fixture f = fixture(OTHERS);
        mvc = MockMvcBuilders.standaloneSetup(canvas)
                .addInterceptors(auth, new com.cretas.aims.config.RequireRoleInterceptor(mapper))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
        String page = "/api/mobile/" + f.factory() + "/canvas-factory-config/settings";
        long version = row(f.factory()).getVersion();
        var platform = new Account(null, "super_admin", 42L, jwt.generatePlatformToken(42L, "platform", "super_admin"));
        var change = Map.of("version", version, "factoryName", "PROBE-NAME", WipOverflowConfig.SETTING, true);
        call(platform, put(page), change, 200);
        var saved = row(f.factory());
        assertThat(saved.getFactoryName()).isEqualTo("PROBE-NAME");
        assertThat(saved.getWipOverflowOffsetsOtherOrders()).isTrue();
        assertThat(saved.getVersion()).isEqualTo(version + 1);
        assertThat(jdbc.queryForMap("select user_id, username from operation_logs where factory_id=? and action=?",
                f.factory(), WipOverflowConfig.ACTION))
                .containsEntry("user_id", 42L).containsEntry("username", "PLATFORM_ADMIN:42:platform");

        String otherPage = "/api/mobile/" + f.other() + "/canvas-factory-config/settings";
        String snapshot = "select to_jsonb(s)::text from factory_settings s where factory_id=?";
        String before = jdbc.queryForObject(snapshot, String.class, f.other());
        call(f.admin(), put(otherPage), change, 403);
        var viewer = new Account(null, "super_admin", 42L,
                jwt.generatePlatformFactoryViewToken(42L, "viewer", "super_admin", f.other()));
        call(viewer, put(otherPage), change, 403);
        call(account(f.other(), "operator"), put(otherPage), change, 403);
        assertThat(jdbc.queryForObject(snapshot, String.class, f.other())).isEqualTo(before);
        assertThat(wipLogs(f.other())).isEmpty();

        call(f.admin(), put(page), Map.of("version", version + 1, "factoryName", "LOCAL",
                WipOverflowConfig.SETTING, false), 200);
        var local = row(f.factory());
        assertThat(local.getFactoryName()).isEqualTo("LOCAL");
        assertThat(local.getWipOverflowOffsetsOtherOrders()).isFalse();
        assertThat(local.getVersion()).isEqualTo(version + 2);
        assertThat(wipLogs(f.factory())).hasSize(2).last().isEqualTo(wipLog(f, false));
    }

    @Test
    void wipConfirmationAndCanvasShareOneAuditFormat() throws Exception {
        Fixture f = fixture(OTHERS);
        mvc = MockMvcBuilders.standaloneSetup(canvas, configAi(f))
                .addInterceptors(auth, new com.cretas.aims.config.RequireRoleInterceptor(mapper))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new StringHttpMessageConverter(java.nio.charset.StandardCharsets.UTF_8),
                        new MappingJackson2HttpMessageConverter(mapper)).build();
        String own = "/api/mobile/" + f.factory();
        String page = own + "/canvas-factory-config/settings";
        String ai = own + "/ai-intents";
        String key = "wipOverflowOffsetsOtherOrders";
        var body = Map.of("intentCode", FactoryConfigAgentTool.INTENT, "userInput", "以后开启超出来源订单的在产抵其他订单",
                "context", Map.of("action", "update_wip_overflow", "wipOverflowEnabled", true, "confirmed", true),
                "claimedPreviewCurrentValues", "{}");
        assertThat(call(f.admin(), post(ai + "/execute"), body, 200).path("status").asText())
                .isEqualTo("WRITE_CONFIRM_REQUIRED");
        call(account(f.factory(), "operator"), post(ai + "/preview"), body, 403);
        var card = call(f.admin(), post(ai + "/preview"), body, 200).required("confirmableAction");
        assertThat(card.required("currentValues").required("enabled").booleanValue()).isFalse();
        assertThat(card.required("newValues").required(key).booleanValue()).isTrue();
        var proof = Map.of("commandDigest", card.required("commandDigest").asText(),
                "expiresAt", card.required("expiresAt").asText(), "requestId", "wip-request", "idempotencyKey", "wip-idempotency");
        String header = "X-Cretas-Confirmation-Token";
        String token = card.required("confirmToken").asText();
        String otherAi = "/api/mobile/" + f.other() + "/ai-intents";
        call(f.admin(), post(otherAi + "/preview"), body, 403);
        call(f.admin(), post(otherAi + "/confirm").header(header, token), proof, 403);
        assertThat(call(f.admin(), post(ai + "/confirm").header(header, "forged"), proof, 200)
                .path("status").asText()).isEqualTo("FAILED");
        assertThat(wip.isEnabled(f.factory())).isFalse();
        assertThat(wipLogs(f.factory())).isEmpty();
        assertThat(call(f.admin(), post(ai + "/confirm").header(header, token), proof, 200)
                .path("status").asText()).isEqualTo("SUCCESS");
        assertThat(wip.isEnabled(f.factory())).isTrue();
        var on = call(f.admin(), get(page), null, 200);
        assertThat(on.required(key).booleanValue()).isTrue();
        assertThat(wipLogs(f.factory())).containsExactly(wipLog(f, true));
        assertThat(call(f.admin(), post(ai + "/confirm").header(header, token), proof, 200)
                .path("status").asText()).isEqualTo("ALREADY_EXECUTED");
        var off = call(f.admin(), put(page), Map.of("version", on.required("version"), key, false, "userId", -1), 200);
        assertThat(off.required(key).asBoolean(true)).isFalse();
        assertThat(wip.isEnabled(f.factory())).isFalse();
        assertThat(wipLogs(f.factory())).containsExactly(wipLog(f, true), wipLog(f, false));
        var same = call(f.admin(), put(page), Map.of("version", off.required("version"), key, false), 200);
        assertThat(wipLogs(f.factory())).hasSize(2);
        call(f.admin(), put(page), Map.of("version", same.required("version"), key, true), 200);
        assertThat(wipLogs(f.factory())).containsExactly(wipLog(f, true), wipLog(f, false), wipLog(f, true));
        assertThat(wipLogs(f.other())).isEmpty();
        assertThat(wip.isEnabled(f.other())).isFalse();

        long version = row(f.factory()).getVersion();
        jdbc.execute("""
                ALTER TABLE operation_logs ADD CONSTRAINT reject_wip_log
                CHECK (action IS DISTINCT FROM 'UPDATE_WIP_OVERFLOW_POLICY') NOT VALID
                """);
        try {
            call(f.admin(), put(page), Map.of("version", version, key, false), 409);
            String originalName = row(f.factory()).getFactoryName();
            var rejected = mvc.perform(put(page).header("Authorization", "Bearer "
                            + jwt.generatePlatformToken(42L, "platform", "super_admin"))
                    .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(
                            Map.of("version", version, key, false, "factoryName", "ROLLBACK"))))
                    .andExpect(status().isConflict()).andReturn().getResponse();
            assertThat(mapper.readTree(rejected.getContentAsByteArray()).path("message").asText())
                    .isEqualTo("无法写入操作日志，工厂设置未保存");
            assertThat(row(f.factory()).getFactoryName()).isEqualTo(originalName);
            assertThat(wip.isEnabled(f.factory())).isTrue();
            assertThat(row(f.factory()).getVersion()).isEqualTo(version);
            assertThat(wipLogs(f.factory())).hasSize(3);
        } finally {
            jdbc.execute("ALTER TABLE operation_logs DROP CONSTRAINT reject_wip_log");
        }
    }

    private List<JsonNode> wipLogs(String factory) throws Exception {
        var logs = new java.util.ArrayList<JsonNode>();
        for (String json : jdbc.queryForList("""
                SELECT to_jsonb(a)::text FROM (
                    SELECT user_id, module, entity_type, entity_id, old_value, new_value, diff, summary
                      FROM operation_logs WHERE factory_id = ? AND action = 'UPDATE_WIP_OVERFLOW_POLICY'
                       AND created_at IS NOT NULL ORDER BY id
                ) a
                """, String.class, factory)) {
            logs.add(precise(json));
        }
        return logs;
    }

    private JsonNode wipLog(Fixture f, boolean enabled) throws Exception {
        String key = "wipOverflowOffsetsOtherOrders";
        return precise(mapper.writeValueAsString(Map.of("user_id", f.admin().id(), "module", "FACTORY_CONFIG",
                "entity_type", "WIP_OVERFLOW_POLICY", "entity_id", f.factory(),
                "old_value", Map.of(key, !enabled), "new_value", Map.of(key, enabled),
                "diff", List.of(Map.of("field", key, "from", !enabled, "to", enabled)),
                "summary", enabled ? "开启：超出来源订单的在产抵其他订单" : "关闭：超出来源订单的在产只抵本单")));
    }

    @Test
    void importToleranceSharesAuditedWritesBetweenRestAndTheFactoryConfigConfirmationFlow() throws Exception {
        Fixture f = fixture(OTHERS);
        Account operator = account(f.factory(), "operator");
        var source = java.util.Objects.requireNonNull(jdbc.getDataSource());
        // Apply every import-recon migration the store reads (V20261130_50 added import_recon_recorded_scope,
        // which ImportReconStore.summary queries), exactly as ImportReconPostgresContractTest does.
        new ResourceDatabasePopulator(new ClassPathResource("db/flyway/V20261127_61__import_reconciliation.sql"),
                new ClassPathResource("db/flyway/V20261130_50__import_recon_recorded_sources.sql")).execute(source);
        var rowScope = mock(BusinessRowScope.class);
        when(rowScope.recordCreatorIds(f.factory())).thenReturn(null);
        mvc = MockMvcBuilders.standaloneSetup(
                        new ImportReconController(new ImportReconStore(source, mapper), rowScope, reconTolerance),
                        configAi(f))
                .addInterceptors(auth).setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new StringHttpMessageConverter(java.nio.charset.StandardCharsets.UTF_8),
                        new MappingJackson2HttpMessageConverter(mapper)).build();

        String own = "/api/mobile/" + f.factory();
        String other = "/api/mobile/" + f.other();
        var percent = Map.of("mode", "PERCENT", "value", "0.1");
        var absolute = Map.of("mode", "ABSOLUTE", "value", "0.02");
        for (var bad : List.of(Map.of("mode", "ABSOLUTE", "value", "-1"), Map.of("mode", "PERCENT", "value", "101"),
                Map.of("mode", "ABSOLUTE", "value", ""), Map.of("mode", "ABSOLUTE"), Map.of("mode", "BOX", "value", "0"),
                Map.of("mode", "PERCENT", "value", new BigDecimal("100.0000000000000000001")))) {
            call(f.admin(), put(own + "/import-recon/tolerance"), bad, 400);
        }
        call(f.admin(), put(other + "/import-recon/tolerance"), percent, 403);
        call(operator, put(own + "/import-recon/tolerance"), percent, 403);
        assertThat(reconAuditCount(f.factory())).isZero();
        assertThat(call(f.admin(), put(own + "/import-recon/tolerance"), absolute, 200).path("value").asText()).isEqualTo("0.02");
        call(f.admin(), put(own + "/import-recon/tolerance"), absolute, 200);
        assertThat(reconAuditCount(f.factory())).isEqualTo(1);
        assertThat(call(f.admin(), get(own + "/import-recon/summary"), null, 200)
                .at("/tolerance/value").asText()).isEqualTo("0.02");
        assertThat(call(operator, get(own + "/import-recon/summary"), null, 200)
                .path("canEditTolerance").asBoolean(true)).isFalse();

        var params = Map.of("action", "update_import_recon_tolerance", "toleranceMode", "PERCENT",
                "toleranceValue", "0.1", "confirmed", true);
        var previewBody = Map.of("intentCode", FactoryConfigAgentTool.INTENT, "userInput", "导入对账容差调整为百分之零点一",
                "context", params, "claimedPreviewCurrentValues", "{}");
        String ai = own + "/ai-intents";
        assertThat(call(f.admin(), post(ai + "/execute"), previewBody, 200).path("status").asText())
                .isEqualTo("WRITE_CONFIRM_REQUIRED");
        call(operator, post(ai + "/preview"), previewBody, 403);
        call(f.admin(), post(other + "/ai-intents/preview"), previewBody, 403);
        var card = call(f.admin(), post(ai + "/preview"), previewBody, 200).required("confirmableAction");
        assertThat(card.at("/currentValues/tolerance/value").asText()).isEqualTo("0.02");
        assertThat(card.at("/newValues/tolerance/mode").asText()).isEqualTo("PERCENT");
        assertThat(reconAuditCount(f.factory())).isEqualTo(1);
        var confirmation = Map.of("commandDigest", card.path("commandDigest").asText(),
                "expiresAt", card.path("expiresAt").asText(), "requestId", "recon-request", "idempotencyKey", "recon-idempotency");
        String token = card.path("confirmToken").asText();
        assertThat(call(f.admin(), post(ai + "/confirm").header("X-Cretas-Confirmation-Token", "forged"),
                confirmation, 200).path("status").asText()).isEqualTo("FAILED");
        assertThat(reconAuditCount(f.factory())).isEqualTo(1);
        assertThat(call(f.admin(), post(ai + "/confirm").header("X-Cretas-Confirmation-Token", token),
                confirmation, 200).path("status").asText()).isEqualTo("SUCCESS");
        call(f.admin(), post(ai + "/confirm").header("X-Cretas-Confirmation-Token", token), confirmation, 200);
        assertThat(reconAuditCount(f.factory())).isEqualTo(2);
        assertThat(reconAuditCount(f.other())).isZero();
        assertThat(ImportReconTolerance.read(row(f.factory()).getProductionSettings()))
                .isEqualTo(new ImportReconTolerance(ImportReconTolerance.Mode.PERCENT, "0.1"));
        assertThat(call(f.admin(), get(own + "/import-recon/summary"), null, 200)
                .at("/tolerance/value").asText()).isEqualTo("0.1");
        assertThat(precise(row(f.factory()).getProductionSettings()).path("threshold")).isEqualTo(precise(OTHERS).path("threshold"));
        assertThat(row(f.other()).getProductionSettings()).isEqualTo(OTHERS);
        assertThat(jdbc.queryForMap("""
                SELECT user_id, old_value ->> 'value' AS before, new_value ->> 'value' AS after, created_at
                  FROM operation_logs WHERE factory_id = ? AND action = ? ORDER BY id DESC LIMIT 1
                """, f.factory(), ImportReconToleranceConfig.ACTION))
                .containsEntry("user_id", f.admin().id()).containsEntry("before", "0.02").containsEntry("after", "0.1")
                .hasEntrySatisfying("created_at", time -> assertThat(time).isNotNull());

        var staleCard = call(f.admin(), post(ai + "/preview"), previewBody, 200).required("confirmableAction");
        call(f.admin(), put(own + "/import-recon/tolerance"), absolute, 200);
        assertThat(call(f.admin(), post(ai + "/confirm").header("X-Cretas-Confirmation-Token", staleCard.path("confirmToken").asText()),
                Map.of("commandDigest", staleCard.path("commandDigest").asText(),
                        "expiresAt", staleCard.path("expiresAt").asText(),
                        "requestId", "recon-stale-request", "idempotencyKey", "recon-stale-idempotency"),
                200).path("status").asText()).isEqualTo("PREVIEW_STALE");
        assertThat(reconAuditCount(f.factory())).isEqualTo(3);
    }

    private int reconAuditCount(String factory) {
        return jdbc.queryForObject("SELECT count(*) FROM operation_logs WHERE factory_id = ? AND action = ?",
                Integer.class, factory, ImportReconToleranceConfig.ACTION);
    }

    @Test
    void ledgerPolicySwitchesRealAggregationForExplicitAndInheritedSelfAndPreservesAll() throws Exception {
        Fixture f = fixture(OTHERS);
        Account inherited = account(f.factory(), "operator");
        Account explicit = account(f.factory(), "sales_manager");
        jdbc.update("insert into factory_role_data_scopes values (?, ?, 'SELF')", f.factory(), explicit.role());
        String customer = "ledger-" + f.factory();
        transactions.executeWithoutResult(tx -> {
            invoice(f.factory(), customer, inherited.id(), "100");
            invoice(f.factory(), customer, explicit.id(), "200");
            invoice(f.factory(), customer, f.admin().id(), "700");
        });
        assertLedger(f, inherited, customer, "SCOPED", "100");
        assertLedger(f, explicit, customer, "SCOPED", "200");
        assertLedger(f, f.admin(), customer, "SCOPED", "1000");

        var preview = recognize(f, LEDGER_KEY, "HIDDEN", "隐藏受限账号往来台账汇总");
        assertPreview(preview, LEDGER_KEY, "SCOPED", "HIDDEN");
        assertLedger(f, inherited, customer, "SCOPED", "100");
        var applied = confirm(f, preview);
        assertLedger(f, inherited, customer, "HIDDEN", null);
        assertLedger(f, explicit, customer, "HIDDEN", null);
        assertLedger(f, f.admin(), customer, "HIDDEN", "1000");
        assertThat(ledger.customerSummary(f.other(), customer).get("pendingCollection")).isEqualTo(BigDecimal.ZERO);
        assertThat(applied.at("/current/value/value").asText()).isEqualTo("HIDDEN");

        var undone = undo(f, applied);
        assertLedger(f, inherited, customer, "SCOPED", "100");
        assertLedger(f, explicit, customer, "SCOPED", "200");
        assertLedger(f, f.admin(), customer, "SCOPED", "1000");
        assertRestored(f, undone, LEDGER_KEY, "SCOPED");
    }

    @Test
    void purchaseCreateAndHeaderOnlyChangeFollowCurrentModeWithoutReplacingTheLine() throws Exception {
        Fixture f = fixture(OTHERS);
        String supplier = "S-" + f.factory();
        String material = "M-" + f.factory();
        transactions.executeWithoutResult(tx -> {
            TradeJpaFixtures.createSupplier(em, f.factory(), f.admin().id(), supplier, "供货商");
            TradeJpaFixtures.createMaterial(em, f.factory(), material);
            var relation = new SupplierMaterial();
            relation.setFactoryId(f.factory());
            relation.setSupplierId(supplier);
            relation.setMaterialTypeId(material);
            relation.setPurchaseUnit("kg");
            em.persist(relation);
            addPrice(f.factory(), null, material, "10");
        });
        var purchase = new PurchaseServiceImpl(orders, items, null, suppliers, materials, null, null, null, null, null);
        ReflectionTestUtils.setField(purchase, "tradeCaliberSettings", trade);
        ReflectionTestUtils.setField(purchase, "supplierMaterialRepository", supplierMaterials);
        assertPurchaseCreate(f, purchase, supplier, material, "10", "SERVER_DETERMINED", "手改");

        var preview = recognize(f, PURCHASE_PRICE_KEY, "CLIENT_PRESERVED", "创建采购单时保留客户端的单价来源标记");
        assertPreview(preview, PURCHASE_PRICE_KEY, "SERVER_DETERMINED", "CLIENT_PRESERVED");
        var applied = confirm(f, preview);
        String order = assertPurchaseCreate(f, purchase, supplier, material, "20", "CLIENT_PRESERVED", "客户端标记");
        PurchaseOrderItem original = items.findByPurchaseOrderId(order).getFirst();
        assertHeader(f, purchase, order, original, "CLIENT_PRESERVED", "客户端标记");

        var undone = undo(f, applied);
        assertHeader(f, purchase, order, original, "SERVER_DETERMINED", "手改");
        assertPurchaseCreate(f, purchase, supplier, material, "30", "SERVER_DETERMINED", "手改");
        assertRestored(f, undone, PURCHASE_PRICE_KEY, "SERVER_DETERMINED");
    }

    @Test
    void averagePolicyRequeriesRealHistoryIncludingExistingUnknownQuantityRule() throws Exception {
        Fixture f = fixture(OTHERS);
        transactions.executeWithoutResult(tx -> {
            String customerId = "C-" + f.factory();
            String productId = "P-" + f.factory();
            var customer = new Customer();
            customer.setId(customerId);
            customer.setFactoryId(f.factory());
            customer.setCode(customerId);
            customer.setCustomerCode(customerId);
            customer.setName(customerId);
            customer.setCreatedBy(f.admin().id());
            em.persist(customer);
            var product = new ProductType();
            product.setId(productId);
            product.setFactoryId(f.factory());
            product.setCode(productId);
            product.setName("成品");
            product.setUnit("kg");
            em.persist(product);
            addPrice(f.factory(), customerId, productId, "10");
            addTrade(f.factory(), customerId, productId, "9", "1", 1);
            addTrade(f.factory(), customerId, productId, "13", "3", 2);
            addTrade(f.factory(), customerId, productId, "99", null, 3);
        });
        assertAverage(f, "QUANTITY_WEIGHTED", "12", 1);
        var preview = recognize(f, CUSTOMER_AVERAGE_KEY, "SIMPLE", "把客户成交均价改为简单平均");
        assertPreview(preview, CUSTOMER_AVERAGE_KEY, "QUANTITY_WEIGHTED", "SIMPLE");
        var applied = confirm(f, preview);
        assertAverage(f, "SIMPLE", "40.3333", 0);
        assertRestored(f, undo(f, applied), CUSTOMER_AVERAGE_KEY, "QUANTITY_WEIGHTED");
        assertAverage(f, "QUANTITY_WEIGHTED", "12", 1);
    }

    @Test
    void existingProductionJsonAndOrdinarySettingsProtectionArePreserved() throws Exception {
        var json = (com.fasterxml.jackson.databind.node.ObjectNode) precise(OTHERS);
        json.put(PURCHASE_PRICE_KEY, "CLIENT_PRESERVED");
        json.put(CUSTOMER_AVERAGE_KEY, "SIMPLE");
        json.putNull(LEDGER_KEY);
        Fixture f = fixture(json.toString());
        var preview = preview(f, LEDGER_KEY, "HIDDEN", "隐藏汇总 token=do-not-store");
        assertThat(preview.at("/plan/current/value/source").asText()).isEqualTo("EXPLICIT_NULL");
        assertThat(auditCount(f.factory())).isZero();
        var applied = confirm(f, preview);
        var expected = json.deepCopy().put(LEDGER_KEY, "HIDDEN");
        assertThat(precise(row(f.factory()).getProductionSettings())).isEqualTo(expected);
        var log = jdbc.queryForMap("""
                select user_id, summary, created_at, old_value->>'key' as key, new_value->>'version' as version
                from operation_logs where factory_id=? and action='AI_TRADE_CALIBER_CHANGE'
                """, f.factory());
        assertThat(log).containsEntry("user_id", f.admin().id()).containsEntry("key", LEDGER_KEY)
                .containsEntry("version", "1").containsEntry("summary", "隐藏汇总 token=[REDACTED]");
        assertThat(log.get("created_at")).isNotNull();

        var undone = undo(f, applied);
        assertThat(undone.at("/current/value/source").asText()).isEqualTo("EXPLICIT_NULL");
        assertThat(precise(row(f.factory()).getProductionSettings())).isEqualTo(json);
        var ordinary = new FactorySettingsDTO.ProductionSettings();
        ordinarySettings.updateProductionSettings(f.factory(), ordinary);
        var afterOrdinary = precise(row(f.factory()).getProductionSettings());
        assertThat(afterOrdinary.get(LEDGER_KEY).isNull()).isTrue();
        assertThat(afterOrdinary.get(PURCHASE_PRICE_KEY).asText()).isEqualTo("CLIENT_PRESERVED");
        assertThat(afterOrdinary.get(CUSTOMER_AVERAGE_KEY).asText()).isEqualTo("SIMPLE");
    }

    @Test
    void absentMalformedUnknownAndAlreadyEffectiveSettingsCannotCreateAConfirmation() throws Exception {
        Fixture absent = fixture(null);
        assertThat(preview(absent, LEDGER_KEY, "HIDDEN", "隐藏汇总").at("/plan/message").asText()).contains("初始化");
        assertThat(settings.findByFactoryId(absent.factory())).isEmpty();
        for (String invalid : List.of("{", "[]", """
                {"counterpartyLedgerScopeMode":"UNKNOWN"}
                """, """
                {"counterpartyLedgerScopeMode":"SCOPED","counterpartyLedgerScopeMode":"HIDDEN"}
                """)) {
            Fixture f = fixture(invalid);
            var response = preview(f, LEDGER_KEY, "HIDDEN", "隐藏汇总");
            assertThat(response.at("/plan/current/value/source").asText()).isEqualTo("INVALID");
            assertThat(response.path("confirmationToken").isTextual()).isFalse();
            assertThat(row(f.factory()).getProductionSettings()).isEqualTo(invalid);
            assertThat(auditCount(f.factory())).isZero();
        }
        Fixture f = fixture(OTHERS);
        var same = preview(f, LEDGER_KEY, "SCOPED", "按可见归属范围");
        assertThat(same.at("/plan/canDo").asBoolean()).isFalse();
        assertThat(same.path("confirmationToken").isTextual()).isFalse();
        assertThat(row(f.factory()).getVersion()).isZero();
        assertThat(auditCount(f.factory())).isZero();
    }

    @Test
    void authAndBoundCredentialRejectPlatformCrossFactoryOtherUserAndForgedPayload() throws Exception {
        Fixture f = fixture(OTHERS);
        Account viewer = account(f.factory(), "operator");
        Account otherAdmin = account(f.other(), "factory_super_admin");
        Account peer = account(f.factory(), "permission_admin");
        String path = route(f.factory());
        var preview = preview(f, LEDGER_KEY, "HIDDEN", "隐藏汇总");
        String operation = preview.path("operationId").asText();
        String credential = preview.path("confirmationToken").asText();
        mvc.perform(get(path + "/choices")).andExpect(status().isUnauthorized());
        mvc.perform(get(path + "/choices").header("Authorization", "Bearer "
                        + jwt.generatePlatformFactoryViewToken(42L, "viewer", "super_admin", f.factory())))
                .andExpect(status().isForbidden());
        mvc.perform(get(path + "/choices").header("Authorization", "Bearer "
                        + jwt.generatePlatformToken(42L, "platform", "super_admin")))
                .andExpect(status().isForbidden());
        for (var post : Map.of("/preview", Map.of("key", LEDGER_KEY, "value", "HIDDEN", "utterance", "隐藏"),
                "/confirm", Map.of("confirmationToken", credential), "/cancel", Map.of("confirmationToken", credential),
                "/recognize", Map.of("utterance", "隐藏"), "/receipts/" + operation + "/undo", Map.of("utterance", "撤销")).entrySet()) {
            call(viewer, post(path + post.getKey()), post.getValue(), 403);
        }
        call(viewer, get(path + "/receipts/" + operation), null, 403);
        call(otherAdmin, get(path + "/choices"), null, 403);
        call(otherAdmin, post(route(f.other()) + "/confirm"), Map.of("confirmationToken", credential), 409);
        call(peer, post(path + "/confirm"), Map.of("confirmationToken", credential), 409);
        call(f.admin(), post(path + "/confirm"), Map.of("confirmationToken", UUID.randomUUID().toString()), 409);
        call(f.admin(), post(path + "/preview"), Map.of("key", LEDGER_KEY, "value", "SIMPLE", "utterance", "改"), 400);
        call(f.admin(), post(path + "/preview"), Map.of("key", "globalOther", "value", "HIDDEN", "utterance", "改"), 400);
        assertThat(auditCount(f.factory())).isZero();
        var applied = confirm(f, preview);
        assertThat(confirm(f, preview)).isEqualTo(applied);
        call(peer, get(path + "/receipts/" + operation), null, 404);
        call(otherAdmin, get(route(f.other()) + "/receipts/" + operation), null, 404);
        call(otherAdmin, post(route(f.other()) + "/receipts/" + operation + "/undo"), Map.of("utterance", "撤销"), 404);
        var undo = call(peer, post(path + "/receipts/" + operation + "/undo"), Map.of("utterance", "撤销"), 200);
        call(f.admin(), post(path + "/confirm"), Map.of("confirmationToken", undo.path("confirmationToken").asText()), 409);
        var reverted = call(peer, post(path + "/confirm"), Map.of("confirmationToken", undo.path("confirmationToken").asText()), 200);
        assertThat(reverted.at("/current/value/value").asText()).isEqualTo("SCOPED");
        assertThat(auditCount(f.factory())).isEqualTo(2);
        assertThat(auditCount(f.other())).isZero();
    }

    @Test
    void ambiguityInvalidModelOutputAndUnavailableModelCannotPrepareAWrite() throws Exception {
        Fixture f = fixture(OTHERS);
        String path = route(f.factory()) + "/recognize";
        String text = "改口径，简单平均或数量加权";
        for (String output : List.of("{\"status\":\"CLARIFY\"}", """
                {"status":"SELECTED","key":"customerTradedAverageMode","value":["SIMPLE","QUANTITY_WEIGHTED"],"evidence":"简单平均"}
                """, """
                {"status":"SELECTED","key":"customerTradedAverageMode","value":"SIMPLE","evidence":"不存在"}
                """, """
                {"status":"SELECTED","key":"customerTradedAverageMode","value":"OTHER","evidence":"简单平均"}
                """)) {
            when(model.chatWithThinking(anyString(), eq(text), eq(50))).thenReturn(modelOutput(output));
            var result = call(f.admin(), post(path), Map.of("utterance", text), 200);
            assertThat(result.path("status").asText()).isEqualTo("CLARIFY");
            assertThat(result.path("preview").isObject()).isFalse();
        }
        var alternatives = modelOutput("""
                {"status":"SELECTED","key":"customerTradedAverageMode","value":"SIMPLE","evidence":"简单平均"}
                """);
        var weighted = modelOutput("""
                {"status":"SELECTED","key":"customerTradedAverageMode","value":"QUANTITY_WEIGHTED","evidence":"数量加权"}
                """);
        alternatives.setChoices(List.of(alternatives.getChoices().getFirst(), weighted.getChoices().getFirst()));
        when(model.chatWithThinking(anyString(), eq(text), eq(50))).thenReturn(alternatives);
        assertThat(call(f.admin(), post(path), Map.of("utterance", text), 200).path("status").asText())
                .isEqualTo("CLARIFY");
        when(model.chatWithThinking(anyString(), eq(text), eq(50))).thenReturn(new ChatCompletionResponse());
        call(f.admin(), post(path), Map.of("utterance", text), 503);
        assertThat(row(f.factory()).getVersion()).isZero();
        assertThat(auditCount(f.factory())).isZero();
        assertThat(jdbc.queryForObject("select count(*) from intent_preview_tokens where factory_id=?",
                Integer.class, f.factory())).isZero();
    }

    @Test
    void aSingleStructurallyValidModelSelectionCannotOverrideUtteranceAmbiguity() throws Exception {
        Fixture f = fixture(OTHERS);
        String path = route(f.factory()) + "/recognize";
        Map<String, String> utterances = Map.of(
                "不要把客户成交均价改为简单平均", "简单平均",
                "比较一下客户成交均价的简单平均和数量加权", "简单平均",
                "改口径，简单平均或数量加权", "简单平均",
                "把客户成交均价改为简单平均，并隐藏受限账号往来台账汇总", "简单平均",
                "把客户成交均价改为按成交数量加权", "按成交数量加权",
                "把另一家工厂的客户成交均价改为简单平均", "简单平均",
                "把客户成交均价改为最近一笔", "最近一笔");
        for (var sample : utterances.entrySet()) {
            String response = mapper.writeValueAsString(Map.of("status", "SELECTED", "key", CUSTOMER_AVERAGE_KEY,
                    "value", "SIMPLE", "evidence", sample.getValue()));
            when(model.chatWithThinking(anyString(), eq(sample.getKey()), eq(50))).thenReturn(modelOutput(response));
            var result = call(f.admin(), post(path), Map.of("utterance", sample.getKey()), 200);
            verify(model).chatWithThinking(anyString(), eq(sample.getKey()), eq(50));
            assertThat(result.path("status").asText()).as(sample.getKey()).isEqualTo("CLARIFY");
            assertThat(result.path("preview").isObject()).isFalse();
        }
        assertThat(jdbc.queryForObject("select count(*) from intent_preview_tokens where factory_id=?",
                Integer.class, f.factory())).isZero();
        assertThat(auditCount(f.factory())).isZero();
        assertThat(row(f.factory()).getVersion()).isZero();
    }

    @Test
    void cancellationAndStaleVersionCannotWriteAndAuditFailureRollsBackTheSetting() throws Exception {
        Fixture f = fixture(OTHERS);
        String path = route(f.factory());
        var cancelled = preview(f, LEDGER_KEY, "HIDDEN", "隐藏汇总");
        var ack = call(f.admin(), post(path + "/cancel"),
                Map.of("confirmationToken", cancelled.path("confirmationToken").asText()), 200);
        assertThat(ack.path("cancelled").asBoolean()).isTrue();
        confirmWithStatus(f, cancelled, 409);
        assertThat(row(f.factory()).getVersion()).isZero();

        var stale = preview(f, LEDGER_KEY, "HIDDEN", "隐藏汇总");
        var second = preview(f, PURCHASE_PRICE_KEY, "CLIENT_PRESERVED", "保留客户输入的单价");
        confirm(f, second);
        confirmWithStatus(f, stale, 409);
        assertThat(auditCount(f.factory())).isEqualTo(1);
        assertThat(row(f.factory()).getVersion()).isEqualTo(1L);
        assertThat(trade.ledgerMode(f.factory())).isEqualTo(TradeCaliberSettings.LedgerMode.SCOPED);

        var failing = preview(f, LEDGER_KEY, "HIDDEN", "审计失败回滚");
        jdbc.execute("""
                ALTER TABLE operation_logs ADD CONSTRAINT test_reject_trade_audit
                CHECK (summary IS DISTINCT FROM '审计失败回滚')
                """);
        try {
            confirmWithStatus(f, failing, 409);
        } finally {
            jdbc.execute("alter table operation_logs drop constraint test_reject_trade_audit");
        }
        assertThat(row(f.factory()).getVersion()).isEqualTo(1L);
        assertThat(trade.ledgerMode(f.factory())).isEqualTo(TradeCaliberSettings.LedgerMode.SCOPED);
        assertThat(auditCount(f.factory())).isEqualTo(1);
    }

    private Fixture fixture(String document) {
        String id = UUID.randomUUID().toString().substring(0, 10);
        String factory = "TR-A-" + id;
        String other = "TR-B-" + id;
        for (String name : List.of(factory, other)) {
            var row = new Factory();
            row.setId(name);
            row.setName(name);
            factories.saveAndFlush(row);
        }
        if (document != null) {
            settings.saveAndFlush(FactorySettings.builder().factoryId(factory).productionSettings(document).build());
        }
        settings.saveAndFlush(FactorySettings.builder().factoryId(other).productionSettings(OTHERS).build());
        return new Fixture(factory, other, account(factory, "factory_super_admin"));
    }

    private Account account(String factory, String role) {
        var user = new User();
        user.setFactoryId(factory);
        user.setUsername(factory + "-" + role);
        user.setPasswordHash("fixture-no-login");
        user.setRoleCode(role);
        long id = users.saveAndFlush(user).getId();
        return new Account(factory, role, id, jwt.generateToken(id, factory, user.getUsername(), role));
    }

    private JsonNode recognize(Fixture f, String key, String value, String utterance) throws Exception {
        var choices = call(f.admin(), get(route(f.factory()) + "/choices"), null, 200);
        assertThat(choices).hasSize(3);
        assertThat(choices.findValuesAsText("key")).containsExactlyInAnyOrder(LEDGER_KEY, PURCHASE_PRICE_KEY, CUSTOMER_AVERAGE_KEY);
        String response = mapper.writeValueAsString(Map.of("status", "SELECTED", "key", key, "value", value,
                "evidence", utterance));
        when(model.chatWithThinking(anyString(), eq(utterance), eq(50))).thenReturn(modelOutput(response));
        var recognized = call(f.admin(), post(route(f.factory()) + "/recognize"), Map.of("utterance", utterance), 200);
        verify(model).chatWithThinking(anyString(), eq(utterance), eq(50));
        assertThat(recognized.path("status").asText()).isEqualTo("RECOGNIZED");
        return recognized.required("preview");
    }

    private ChatCompletionResponse modelOutput(String body) {
        var response = new ChatCompletionResponse();
        var choice = new ChatCompletionResponse.Choice();
        choice.setMessage(new ChatCompletionResponse.Message("assistant", body, null, null));
        choice.setFinishReason("stop");
        response.setChoices(List.of(choice));
        return response;
    }

    private static void assertPreview(JsonNode preview, String key, String oldValue, String target) {
        assertThat(preview.at("/setting/key").asText()).isEqualTo(key);
        assertThat(preview.at("/setting/reader").asText()).isNotBlank();
        assertThat(preview.at("/setting/impact").asText()).isNotBlank();
        assertThat(preview.at("/setting/allowedValues")).hasSize(2);
        assertThat(preview.at("/plan/current/value/value").asText()).isEqualTo(oldValue);
        assertThat(preview.at("/plan/current/value/source").asText()).isEqualTo("DEFAULT");
        assertThat(preview.at("/plan/target/value").asText()).isEqualTo(target);
        assertThat(preview.path("confirmationToken").asText()).isNotBlank();
    }

    private void assertRestored(Fixture f, JsonNode receipt, String key, String defaultValue) throws Exception {
        assertThat(receipt.at("/current/value/value").asText()).isEqualTo(defaultValue);
        assertThat(receipt.at("/current/value/source").asText()).isEqualTo("DEFAULT");
        assertThat(precise(row(f.factory()).getProductionSettings()).has(key)).isFalse();
        assertThat(precise(row(f.factory()).getProductionSettings())).isEqualTo(precise(OTHERS));
        assertThat(precise(row(f.other()).getProductionSettings())).isEqualTo(precise(OTHERS));
        assertThat(row(f.other()).getVersion()).isZero();
        assertThat(auditCount(f.factory())).isEqualTo(2);
        assertThat(auditCount(f.other())).isZero();
    }

    private JsonNode undo(Fixture f, JsonNode applied) throws Exception {
        String id = applied.path("operationId").asText();
        var undo = call(f.admin(), post(route(f.factory()) + "/receipts/" + id + "/undo"),
                Map.of("utterance", "撤销刚才的配置"), 200);
        // Simulate losing the HTTP confirm response and use the independent GET and retry.
        confirm(f, undo);
        var persisted = call(f.admin(), get(route(f.factory()) + "/receipts/" + undo.path("operationId").asText()), null, 200);
        assertThat(persisted.path("undoOf").asText()).isEqualTo(id);
        assertThat(confirm(f, undo)).isEqualTo(persisted);
        return persisted;
    }

    private JsonNode preview(Fixture f, String key, String value, String text) throws Exception {
        return call(f.admin(), post(route(f.factory()) + "/preview"), Map.of("key", key, "value", value, "utterance", text), 200);
    }

    private JsonNode confirm(Fixture f, JsonNode preview) throws Exception {
        return confirmWithStatus(f, preview, 200);
    }

    private JsonNode confirmWithStatus(Fixture f, JsonNode preview, int code) throws Exception {
        return call(f.admin(), post(route(f.factory()) + "/confirm"),
                Map.of("confirmationToken", preview.path("confirmationToken").asText()), code);
    }

    private JsonNode call(Account account, MockHttpServletRequestBuilder request, Object body, int expected)
            throws Exception {
        request.header("Authorization", "Bearer " + account.token());
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body));
        }
        String result = mvc.perform(request).andExpect(status().is(expected)).andReturn().getResponse()
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        return mapper.readTree(result).path("data");
    }

    private void invoice(String factory, String customer, long operator, String amount) {
        var entry = new ArApTransaction();
        entry.setFactoryId(factory);
        entry.setTransactionNumber(UUID.randomUUID().toString());
        entry.setTransactionType(ArApTransactionType.AR_INVOICE);
        entry.setCounterpartyType(CounterpartyType.CUSTOMER);
        entry.setCounterpartyId(customer);
        entry.setCounterpartyName("客户");
        entry.setAmount(new BigDecimal(amount));
        entry.setBalanceAfter(new BigDecimal("99999"));
        entry.setOperatedBy(operator);
        entry.setTransactionDate(LocalDate.of(2026, 11, 10));
        em.persist(entry);
    }

    private void assertLedger(Fixture fixture, Account account, String customerId, String mode, String net) {
        Map<String, Object> summary = as(account, () -> ledger.customerSummary(fixture.factory(), customerId));
        assertThat(summary.get(LEDGER_KEY).toString()).isEqualTo(mode);
        if (net == null) {
            assertThat(summary.get("pendingCollection")).isNull();
        } else {
            assertThat((BigDecimal) summary.get("pendingCollection")).isEqualByComparingTo(net);
        }
        assertThat(summary).doesNotContainKey("balanceAfter");
    }

    private String assertPurchaseCreate(Fixture f, PurchaseServiceImpl purchase, String supplier, String material,
                                        String quantity, String mode, String source) {
        var line = new CreatePurchaseOrderRequest.PurchaseOrderItemDTO();
        line.setMaterialTypeId(material);
        line.setQuantity(new BigDecimal(quantity));
        line.setUnit("kg");
        line.setUnitPrice(new BigDecimal("11"));
        line.setTaxRate(new BigDecimal("13"));
        line.setPriceSource("客户端标记");
        var req = new CreatePurchaseOrderRequest();
        req.setSupplierId(supplier);
        req.setOrderDate(LocalDate.of(2026, 11, 10));
        req.setItems(List.of(line));
        var result = transactions.execute(tx -> purchase.createPurchaseOrder(f.factory(), req, f.admin().id()));
        assertThat(result.getPurchasePriceSourceMode()).isEqualTo(mode);
        var saved = items.findByPurchaseOrderId(result.getId()).getFirst();
        assertThat(saved.getPriceSource()).isEqualTo(source);
        assertThat(saved.getUnitPrice()).isEqualByComparingTo("11");
        assertThat(saved.getReferencePrice()).isEqualByComparingTo("10");
        return result.getId();
    }

    private void assertHeader(Fixture f, PurchaseServiceImpl purchase, String order, PurchaseOrderItem original,
                              String mode, String source) {
        var update = new UpdatePurchaseOrderRequest();
        update.setRemark("只改表头");
        var updated = transactions.execute(tx -> purchase.updateDraftOrder(f.factory(), order, update));
        assertThat(updated.getPurchasePriceSourceMode()).isEqualTo(mode);
        assertThat(updated.getRemark()).isEqualTo("只改表头");
        var after = items.findByPurchaseOrderId(order).getFirst();
        assertThat(after.getId()).isEqualTo(original.getId());
        assertThat(after.getQuantity()).isEqualByComparingTo(original.getQuantity());
        assertThat(after.getUnitPrice()).isEqualByComparingTo(original.getUnitPrice());
        assertThat(after.getPriceSource()).isEqualTo(source);
    }

    private void addPrice(String factory, String customer, String item, String price) {
        var header = new PriceList();
        header.setId(UUID.randomUUID().toString());
        header.setFactoryId(factory);
        header.setName("价格表");
        header.setCustomerId(customer);
        header.setPriceType(customer == null ? "PURCHASE_PRICE" : "SELLING_PRICE");
        header.setEffectiveFrom(LocalDate.of(2026, 1, 1));
        em.persist(header);
        var line = new PriceListItem();
        line.setPriceListId(header.getId());
        if (customer == null) line.setMaterialTypeId(item);
        else line.setProductTypeId(item);
        line.setItemName("测试商品");
        line.setUnit("kg");
        line.setStandardPrice(new BigDecimal(price));
        em.persist(line);
    }

    private void addTrade(String factory, String customer, String product, String price, String quantity, int day) {
        var line = new CustomerPriceHistory();
        line.setFactoryId(factory);
        line.setCustomerId(customer);
        line.setProductTypeId(product);
        line.setSourceSalesOrderId("SO-" + day);
        line.setOrderDate(LocalDate.of(2026, 11, day));
        line.setUnitPrice(new BigDecimal(price));
        if (quantity != null) line.setQuantity(new BigDecimal(quantity));
        line.setQuantityUnit("kg");
        em.persist(line);
    }

    private void assertAverage(Fixture f, String mode, String average, int excluded) {
        var result = prices.list(f.factory(), null, 1, 10, null);
        assertThat(mapper.valueToTree(result).path(CUSTOMER_AVERAGE_KEY).asText()).isEqualTo(mode);
        assertThat(result.getContent()).singleElement().satisfies(row -> {
            assertThat(row.getAverageTradedPrice()).isEqualByComparingTo(average);
            assertThat(row.getExcludedTradeCount()).isEqualTo(excluded);
            assertThat(row.getLatestTradedPrice()).isEqualByComparingTo("99");
        });
    }

    private static <T> T as(Account account, Supplier<T> call) {
        var request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(FACTORY_USER, account.id(), account.factory(), account.role()));
        var attributes = new ServletRequestAttributes(request);
        RequestContextHolder.setRequestAttributes(attributes);
        try {
            return call.get();
        } finally {
            RequestContextHolder.resetRequestAttributes();
            attributes.requestCompleted();
        }
    }

    private static JsonNode precise(String json) throws Exception {
        return new ObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .readTree(json);
    }

    private FactorySettings row(String id) { return settings.findByFactoryId(id).orElseThrow(); }

    private int auditCount(String id) {
        return jdbc.queryForObject("select count(*) from operation_logs where factory_id=? and action='AI_TRADE_CALIBER_CHANGE'",
                Integer.class, id);
    }

    private static String route(String factory) { return "/api/mobile/" + factory + "/ai-config/trade-calibers"; }

    record Fixture(String factory, String other, Account admin) {}
    record Account(String factory, String role, long id, String token) {}
}

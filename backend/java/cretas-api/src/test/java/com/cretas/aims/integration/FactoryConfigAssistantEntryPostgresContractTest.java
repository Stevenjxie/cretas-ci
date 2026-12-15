package com.cretas.aims.integration;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.gateway.AuthenticatedToolPrincipalFactory;
import com.cretas.aims.ai.tool.gateway.DefaultToolExecutionGateway;
import com.cretas.aims.ai.tool.gateway.LegacyToolMigrationRegistry;
import com.cretas.aims.ai.tool.gateway.ToolConfirmationLease;
import com.cretas.aims.ai.tool.gateway.ToolExecutionLedgerService;
import com.cretas.aims.ai.tool.gateway.ToolPrincipalPolicy;
import com.cretas.aims.ai.tool.gateway.ToolRuntimeRegistry;
import com.cretas.aims.ai.tool.impl.config.FactoryConfigAgentTool;
import com.cretas.aims.ai.tool.impl.config.FactoryLanguageConfigTool;
import com.cretas.aims.ai.tool.impl.config.FactoryShortageConfigTool;
import com.cretas.aims.ai.tool.impl.config.FactoryTradeCaliberConfigTool;
import com.cretas.aims.audit.PlatformDataAccessLogInterceptor;
import com.cretas.aims.config.DemoReadOnlyInterceptor;
import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.ModuleEnabledInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.RequireRoleInterceptor;
import com.cretas.aims.config.WebMvcConfig;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.controller.FactoryConfigAssistantController;
import com.cretas.aims.controller.FactorySettingsController;
import com.cretas.aims.controller.finance.PaymentWritePermission;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.engine.DDLExecutor;
import com.cretas.aims.engine.DynamicFieldService;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.FactoryFeatureConfig;
import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.i18n.FactoryLocaleResolver;
import com.cretas.aims.i18n.RequestLocaleInterceptor;
import com.cretas.aims.repository.FactoryFeatureConfigRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.security.DataScopeRouteInterceptor;
import com.cretas.aims.security.FactoryModuleAccess;
import com.cretas.aims.security.ProcessSecretGuardInterceptor;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.FactoryAIService;
import com.cretas.aims.service.IntentExecutorService;
import com.cretas.aims.service.PreviewTokenService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.config.aiconfig.FactoryConfigAssistantPilot;
import com.cretas.aims.service.config.aiconfig.FactoryConfigAssistantPreview;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigService;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigStore;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageRecognizer;
import com.cretas.aims.service.config.aiconfig.FactoryShortageConfigService;
import com.cretas.aims.service.config.aiconfig.FactoryShortageConfigStore;
import com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigService;
import com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigStore;
import com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberRecognizer;
import com.cretas.aims.service.config.aiconfig.ImportReconToleranceConfig;
import com.cretas.aims.service.config.aiconfig.WipOverflowConfig;
import com.cretas.aims.service.config.impl.FactoryConfigServiceImpl;
import com.cretas.aims.service.consent.LlmEgressGuard;
import com.cretas.aims.service.execution.BusinessTypeGate;
import com.cretas.aims.service.execution.IntentExecutionOrchestrator;
import com.cretas.aims.service.execution.IntentPermissionGate;
import com.cretas.aims.service.execution.ToolDispatchService;
import com.cretas.aims.service.execution.WriteConversationAdmission;
import com.cretas.aims.service.governance.ToolSimilarityService;
import com.cretas.aims.service.impl.FactorySettingsServiceImpl;
import com.cretas.aims.service.impl.IntentExecutorServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.impl.PreviewTokenServiceImpl;
import com.cretas.aims.service.impl.UserModuleAccessServiceImpl;
import com.cretas.aims.service.intent.ControlledPurchaseTaskExecutionService;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.cretas.aims.service.intent.IntentConfigWriteGuard;
import com.cretas.aims.service.inventory.TradeCaliberSettings;
import com.cretas.aims.service.mobile.WebLoginSessionService;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.autoconfigure.security.servlet.ManagementWebSecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan.Filter;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Profiles;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * B209 fix round (review P1-1): the three AI configuration contracts driven through the product's real entries.
 *
 * <p>Preview goes through {@code POST /ai-intents/execute} with exactly the body the web assistant sends
 * (explicit intent code + {@code sourceScope=factory_config_assistant} + {@code previewOnly}) → real
 * {@link AIIntentConfigController} → {@link IntentExecutorServiceImpl} → {@link IntentExecutionOrchestrator}
 * → the Spring-wired {@link ToolDispatchService} sourceScope branch → parameter extraction (only the model
 * client is stubbed, with the tool-call JSON a model returns) → the real contract services on PostgreSQL.
 * Confirm / cancel / undo go through {@link FactoryConfigAssistantController} over MockMvc with the real JWT
 * interceptor chain.
 *
 * <p>Controller loading: the controller keeps {@code @Profile({"pg-prod & !test", "prod & !test"})} untouched.
 * This context is started on the {@code test} property set and {@link DeployedProfile} then replaces the active
 * profiles with exactly {@code pg-prod} before any bean is registered, so the controller, the three
 * {@code Factory*ConfigActivation} conditions and {@link FactoryConfigAssistantPilot#enabled} all evaluate the
 * same expression production evaluates — without loading {@code application-pg-prod.properties} (production
 * datasource / Flyway settings). {@link #controllerStaysOutOfEveryNonDeployedProfile} pins the gate itself.
 */
@SpringBootTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create",
        "spring.sql.init.mode=never", "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "spring.jpa.show-sql=false", "management.endpoint.health.validate-group-membership=false"})
@ContextConfiguration(classes = FactoryConfigAssistantEntryPostgresContractTest.Runtime.class,
        initializers = FactoryConfigAssistantEntryPostgresContractTest.DeployedProfile.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class FactoryConfigAssistantEntryPostgresContractTest {
    private static final String SCHEMA = "assistant_entry_" + UUID.randomUUID().toString().replace("-", "");
    private static final String SIGNING_KEY = UUID.randomUUID().toString();
    private static final String DENIED = "仅限本厂获授权的管理员操作此设置";
    private static final String SWITCHED_OFF = "本厂尚未开放 AI 配置助手";
    private static final Set<String> TABLES = Set.of("factories", "users", "factory_settings",
            "factory_feature_config", "factory_tool_configs", "factory_module_configs", "platform_role_permissions",
            "intent_preview_tokens", "tool_execution_idempotency", "tool_execution_audit_events", "operation_logs");

    /** Same sentences a factory admin would type; the argument JSON is the tool call a model returns for them. */
    private enum Contract {
        SHORTAGE("shortage", "缺料的时候拦住开工", "缺料开工拦截",
                "{\"action\":\"shortage\",\"shortageEnabled\":true}", "false", "true"),
        TRADE("trade-calibers", "往来台账汇总对受限账号隐藏", "往来台账汇总",
                "{\"action\":\"trade-calibers\",\"tradeKey\":\"counterpartyLedgerScopeMode\",\"tradeValue\":\"HIDDEN\"}",
                "SCOPED", "HIDDEN"),
        LANGUAGE("language", "把本厂默认语言改成意大利语", "工厂默认语言",
                "{\"action\":\"language\",\"targetLanguage\":\"it-IT\"}", "zh-CN", "it-IT");

        private final String path;
        private final String sentence;
        private final String label;
        private final String modelArguments;
        private final String before;
        private final String after;

        Contract(String path, String sentence, String label, String modelArguments, String before, String after) {
            this.path = path;
            this.sentence = sentence;
            this.label = label;
            this.modelArguments = modelArguments;
            this.before = before;
            this.after = after;
        }
    }

    /** Replaces the active profiles with the deployed one before bean registration (see class comment). */
    static class DeployedProfile implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext context) {
            context.getEnvironment().setActiveProfiles("pg-prod");
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class,
            ManagementWebSecurityAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories(basePackages = "com.cretas.aims.repository", includeFilters = @Filter(
            type = FilterType.REGEX, pattern = ".*\\.(FactoryRepository|UserRepository|FactorySettingsRepository"
            + "|FactoryFeatureConfigRepository|FactoryToolConfigRepository|FactoryModuleConfigRepository"
            + "|UserModuleAccessRepository|ModuleSchemaRepository|FactoryConfigurationRepository"
            + "|ConfigChangeLogRepository|CanvasDynamicFieldRepository|CanvasDDLLogRepository"
            + "|PlatformRolePermissionRepository|IntentPreviewTokenRepository|ToolExecutionIdempotencyRepository"
            + "|ToolExecutionAuditEventRepository|OperationLogRepository)"))
    @Import({FactoryConfigAssistantController.class, AIIntentConfigController.class, ToolDispatchService.class,
            IntentPermissionGate.class, ToolRbacGuard.class,
            PaymentWritePermission.class, FactoryModuleAccess.class, UserModuleAccessServiceImpl.class,
            FactoryConfigServiceImpl.class, DDLExecutor.class, DynamicFieldService.class,
            com.cretas.aims.security.PriceFieldResponseAdvice.class,
            FactoryConfigAgentTool.class, WriteGuardService.class,
            FactoryConfigAssistantPilot.class, FactoryConfigAssistantPreview.class,
            FactoryShortageConfigService.class, FactoryShortageConfigStore.class, FactoryShortageConfigTool.class,
            FactoryTradeCaliberConfigService.class, FactoryTradeCaliberConfigStore.class,
            FactoryTradeCaliberConfigTool.class, FactoryTradeCaliberRecognizer.class, TradeCaliberSettings.class,
            FactoryLanguageConfigService.class, FactoryLanguageConfigStore.class, FactoryLanguageConfigTool.class,
            FactoryLanguageRecognizer.class, ToolRegistry.class, ToolRuntimeRegistry.class,
            LegacyToolMigrationRegistry.class, AuthenticatedToolPrincipalFactory.class, ToolPrincipalPolicy.class,
            PermissionServiceImpl.class, ToolConfirmationLease.class, PreviewTokenServiceImpl.class,
            ToolExecutionLedgerService.class, DefaultToolExecutionGateway.class, WebMvcConfig.class,
            JwtAuthInterceptor.class, JwtUtil.class, PermissionInterceptor.class, DemoReadOnlyInterceptor.class,
            RequireRoleInterceptor.class, GlobalExceptionHandler.class, FactoryLocaleResolver.class,
            RequestLocaleInterceptor.class, FactorySettingsServiceImpl.class, FactorySettingsController.class})
    static class Runtime {
        @Bean ToolSimilarityService similarity() { return mock(ToolSimilarityService.class); }
        @Bean LlmEgressGuard egress() { return LlmEgressGuard.standalone(); }

        /**
         * The production facade. The orchestrator is built here rather than registered as a bean because only
         * its explicit-intent path is under test; the dispatch service it calls is the Spring-wired bean, so the
         * branch and its {@code configurationAssistant} injection are the production ones.
         */
        @Bean
        IntentExecutorService intentExecutor(AIIntentService intents, ObjectMapper mapper, DashScopeClient model,
                ToolRegistry registry, ToolDispatchService dispatch, PreviewTokenService tokens,
                WriteGuardService guard, IntentConfigManagementService metadata,
                WriteConversationAdmission admission) {
            var orchestrator = new IntentExecutionOrchestrator(intents, null, null, null, null, null, mapper, model,
                    null, null, null, registry, null, null, null, null, null, dispatch, null, null);
            ReflectionTestUtils.setField(orchestrator, "previewTokenService", tokens);
            ReflectionTestUtils.setField(orchestrator, "writeGuardService", guard);
            ReflectionTestUtils.setField(orchestrator, "configService", metadata);
            ReflectionTestUtils.setField(orchestrator, "businessTypeGate", new BusinessTypeGate(metadata));
            ReflectionTestUtils.setField(orchestrator, "writeConversationAdmission", admission);
            return new IntentExecutorServiceImpl(orchestrator, null, null, null);
        }

        @Bean
        HibernatePropertiesCustomizer narrowSchema() {
            return FactoryShortageConfigPostgresContractTest.Runtime.createOnly(TABLES);
        }
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        String url = pgUrl();
        schemaSql("CREATE SCHEMA " + SCHEMA);
        registry.add("spring.datasource.url", () -> url
                + "?currentSchema=" + SCHEMA + "&stringtype=unspecified&ApplicationName=cretas_config_assistant_entry_test");
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", FactoryConfigAssistantEntryPostgresContractTest::pgPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("cretas.jwt.secret", () -> SIGNING_KEY);
    }

    @AfterAll
    static void dropPrivateSchema() throws Exception {
        schemaSql("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    private static void schemaSql(String sql) throws Exception {
        try (var connection = DriverManager.getConnection(pgUrl(), System.getenv("CRETAS_WORKFLOW_PG_USER"),
                pgPassword()); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String pgUrl() {
        return DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
    }

    private static String pgPassword() {
        return System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
    }

    @MockBean private TokenBlacklistService blacklist;
    @MockBean private WebLoginSessionService sessions;
    @MockBean private ModuleEnabledInterceptor modules;
    @MockBean private DataScopeRouteInterceptor dataScope;
    @MockBean private ProcessSecretGuardInterceptor processSecrets;
    @MockBean private PlatformDataAccessLogInterceptor platformAudit;
    @MockBean private DashScopeClient model;
    @MockBean private FactoryAIService factoryAIService;
    // Intent catalogue and collaborators outside this package's diff.
    @MockBean private AIIntentService intents;
    @MockBean private IntentConfigManagementService metadata;
    @MockBean private IntentConfigWriteGuard intentConfigWriteGuard;
    @MockBean private com.cretas.aims.service.KeywordEffectivenessService keywordEffectiveness;
    @MockBean private com.cretas.aims.service.impl.IntentConfigRollbackService rollback;
    @MockBean private com.cretas.aims.service.ParameterExtractionLearningService extractionLearning;
    @MockBean private com.cretas.aims.service.calibration.ToolCallRedundancyService redundancy;
    @MockBean private com.cretas.aims.service.calibration.SelfCorrectionService selfCorrection;
    @MockBean private com.cretas.aims.service.calibration.CorrectionAgentService correctionAgent;
    @MockBean private com.cretas.aims.service.calibration.ExternalVerifierService externalVerifier;
    @MockBean private com.cretas.aims.service.calibration.ToolResultValidatorService resultValidator;
    @MockBean private WriteConversationAdmission writeAdmission;
    @MockBean private ControlledPurchaseTaskExecutionService controlledPurchase;
    @MockBean private ToolRbacEnforcer rbac;
    @MockBean private FrontlineAiWriteGrantService frontlineGrants;
    // Dependencies of the workflow wizard tool the assistant intent is bound to; the branch never calls them.
    @MockBean private com.cretas.aims.service.workflow.WorkflowNodeRegistry workflowNodes;
    @MockBean private com.cretas.aims.service.WorkflowTemplateService workflowTemplates;
    @MockBean private ImportReconToleranceConfig reconTolerance;
    @MockBean private WipOverflowConfig wipOverflow;

    @Autowired private ApplicationContext context;
    @Autowired private ConfigurableEnvironment environment;
    @Autowired private FactoryFeatureConfigRepository featureConfigs;
    @Autowired private MockMvc mvc;
    @Autowired private JwtUtil jwt;
    @Autowired private ObjectMapper json;
    @Autowired private FactoryRepository factories;
    @Autowired private FactorySettingsRepository settings;
    @Autowired private UserRepository users;
    @Autowired private FactoryModuleConfigRepository moduleConfigs;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TradeCaliberSettings tradeSettings;
    @Autowired private ToolDispatchService dispatch;

    @BeforeEach
    void wireCollaboratorsOutsideThePackage() throws Exception {
        when(modules.preHandle(any(), any(), any())).thenReturn(true);
        when(dataScope.preHandle(any(), any(), any())).thenReturn(true);
        when(processSecrets.preHandle(any(), any(), any())).thenReturn(true);
        when(platformAudit.preHandle(any(), any(), any())).thenReturn(true);
        var intent = AIIntentConfig.builder().intentCode(FactoryConfigAgentTool.INTENT).intentName("工厂配置向导")
                .toolName(FactoryConfigAgentTool.NAME).intentCategory("SYSTEM").build();
        when(intents.getIntentByCode(anyString(), eq(FactoryConfigAgentTool.INTENT))).thenReturn(Optional.of(intent));
        when(intents.hasPermission(eq(FactoryConfigAgentTool.INTENT), anyString())).thenReturn(true);
        when(metadata.resolveBusinessDomain(anyString())).thenReturn("FACTORY");
        when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.allow());
        when(rbac.checkFactoryWideWrite(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.allow());
        reset(model);
    }

    @Test
    void controllerStaysOutOfEveryNonDeployedProfile() {
        assertThat(environment.getActiveProfiles()).containsExactly("pg-prod");
        assertThat(context.getBeansOfType(FactoryConfigAssistantController.class)).hasSize(1);
        assertThat(context.getBeansOfType(FactoryConfigAssistantPilot.class)).hasSize(1);
        String[] gate = FactoryConfigAssistantController.class.getAnnotation(Profile.class).value();
        assertThat(gate).containsExactly("pg-prod & !test", "prod & !test");
        Profiles profiles = Profiles.of(gate);
        assertThat(profiles.matches(Set.of("pg-prod")::contains)).isTrue();
        assertThat(profiles.matches(Set.of("prod")::contains)).isTrue();
        for (Set<String> active : List.of(Set.<String>of(), Set.of("test"), Set.of("pg-prod", "test"),
                Set.of("prod", "test"), Set.of("dev"), Set.of("pg"))) {
            assertThat(profiles.matches(active::contains)).as("active profiles %s", active).isFalse();
        }
    }

    @Test
    void shortageSentenceIsPreviewedConfirmedReadBackAndUndoneThroughTheHttpEntries() throws Exception {
        roundTrip(Contract.SHORTAGE);
    }

    @Test
    void tradeCaliberSentenceIsPreviewedConfirmedReadBackAndUndoneThroughTheHttpEntries() throws Exception {
        roundTrip(Contract.TRADE);
    }

    @Test
    void languageSentenceIsPreviewedConfirmedReadBackAndUndoneThroughTheHttpEntries() throws Exception {
        roundTrip(Contract.LANGUAGE);
    }

    private void roundTrip(Contract contract) throws Exception {
        Fixture f = fixture(true);
        assertThat(call(f.admin(), get(assistant(f.factory()) + "/capability"), null, 200)
                .at("/data/enabled").asBoolean()).isTrue();
        modelReturns(contract.modelArguments);

        JsonNode preview = execute(f.admin(), f.factory(), contract.sentence, 200);
        assertThat(preview.at("/data/status").asText()).isEqualTo("PREVIEW");
        assertThat(preview.at("/data/intentCode").asText()).isEqualTo(FactoryConfigAgentTool.INTENT);
        assertThat(preview.at("/data/resultData/configurationContract").asText()).isEqualTo(contract.path);
        assertThat(preview.at("/data/confirmableAction/currentValues").path(contract.label).asText())
                .isEqualTo(contract.before);
        assertThat(preview.at("/data/confirmableAction/newValues").path(contract.label).asText())
                .isEqualTo(contract.after);
        // The assistant's own schema reached the model through a forced tool call, exactly once.
        verify(model, times(1)).chatWithTools(anyString(), anyString(), anyList(), any());
        verify(model, never()).chatWithTools(anyString(), anyString(), anyList());
        assertThat(consumer(contract, f.factory())).as("preview must not write").isEqualTo(contract.before);

        String token = preview.at("/data/confirmableAction/confirmToken").asText();
        assertThat(token).isNotBlank();
        JsonNode written = confirm(f.admin(), f.factory(), contract, token, 200);
        assertThat(written.path("message").asText()).isEqualTo("已读回本厂当前设置");
        assertThat(written.at("/data/label").asText()).isEqualTo(contract.label);
        assertThat(written.at("/data/current").asText()).isEqualTo(contract.after);
        assertThat(written.at("/data/undoOf").isMissingNode() || written.at("/data/undoOf").isNull()).isTrue();
        assertThat(consumer(contract, f.factory())).isEqualTo(contract.after);
        assertThat(consumer(contract, f.other())).as("the other factory keeps its value").isEqualTo(contract.before);

        String operation = written.at("/data/operationId").asText();
        JsonNode undo = call(f.admin(),
                post(assistant(f.factory()) + "/" + contract.path + "/receipts/" + operation + "/undo"), null, 200);
        assertThat(undo.at("/data/status").asText()).isEqualTo("PREVIEW");
        assertThat(undo.at("/data/confirmableAction/newValues").path(contract.label).asText())
                .isEqualTo(contract.before);
        assertThat(consumer(contract, f.factory())).as("undo preview must not write").isEqualTo(contract.after);
        JsonNode restored = confirm(f.admin(), f.factory(), contract,
                undo.at("/data/confirmableAction/confirmToken").asText(), 200);
        assertThat(restored.at("/data/current").asText()).isEqualTo(contract.before);
        assertThat(restored.at("/data/undoOf").asText()).isEqualTo(operation);
        assertThat(consumer(contract, f.factory())).isEqualTo(contract.before);
    }

    @Test
    void cancellationAndUnknownContractsRespectAccessBeforeRouting() throws Exception {
        Fixture f = fixture(true);
        Account readOnly = account(f.factory(), "permission_admin");
        moduleConfigs.saveAndFlush(FactoryModuleConfig.builder().factoryId(f.factory()).moduleCode("system")
                .roleModuleOverride(Map.of("permission_admin", Map.of("system", "r"))).build());
        String header = "X-Cretas-Confirmation-Token";
        for (Contract contract : Contract.values()) {
            modelReturns(contract.modelArguments);
            String token = execute(f.admin(), f.factory(), contract.sentence, 200)
                    .at("/data/confirmableAction/confirmToken").asText();
            assertThat(token).isNotBlank();
            for (String route : List.of("/confirm", "/cancel", "/receipts/" + UUID.randomUUID() + "/undo")) {
                String url = assistant(f.factory()) + "/unknown" + route;
                assertThat(call(readOnly, post(url).header(header, token), null, 403)
                        .path("message").asText()).isEqualTo(DENIED);
                assertThat(call(f.admin(), post(url).header(header, token), null, 404)
                        .path("message").asText()).isEqualTo("未找到此工厂配置合同");
            }
            String path = "/" + contract.path + "/cancel";
            call(f.admin(), post(assistant(f.other()) + path).header(header, token), null, 403);
            assertThat(call(f.admin(), post(assistant(f.factory()) + path).header(header, token), null, 200)
                    .at("/data/cancelled").booleanValue()).isTrue();
            assertThat(consumer(contract, f.factory())).isEqualTo(contract.before);
        }
    }

    @Test
    void readOnlyAdminIsRefusedOnAllThreeContractsBeforeTheSentenceReachesTheModel() throws Exception {
        Fixture f = fixture(true);
        Account readOnly = account(f.factory(), "permission_admin");
        moduleConfigs.saveAndFlush(FactoryModuleConfig.builder().factoryId(f.factory()).moduleCode("system")
                .roleModuleOverride(Map.of("permission_admin", Map.of("system", "r"))).build());
        for (Contract contract : Contract.values()) {
            modelReturns(contract.modelArguments);
            String token = execute(f.admin(), f.factory(), contract.sentence, 200)
                    .at("/data/confirmableAction/confirmToken").asText();
            assertThat(token).as(contract.path).isNotBlank();
            clearInvocations(model);

            JsonNode refused = execute(readOnly, f.factory(), contract.sentence, 403);
            assertThat(refused.path("message").asText()).as(contract.path).isEqualTo(DENIED);
            assertThat(refused.at("/data/status").asText()).isEqualTo("PERMISSION_DENIED");
            assertThat(refused.at("/data/confirmableAction").isMissingNode()
                    || refused.at("/data/confirmableAction").isNull()).isTrue();
            // Positive reading for "the model was not asked": the admin call above did reach it (cleared here).
            verify(model, never()).chatWithTools(anyString(), anyString(), anyList(), any());
            verify(model, never()).chatWithTools(anyString(), anyString(), anyList());

            assertThat(confirm(readOnly, f.factory(), contract, token, 403).path("message").asText()).isEqualTo(DENIED);
            assertThat(call(readOnly, post(assistant(f.factory()) + "/" + contract.path + "/cancel")
                    .header("X-Cretas-Confirmation-Token", token), null, 403).path("message").asText()).isEqualTo(DENIED);
            assertThat(call(readOnly, post(assistant(f.factory()) + "/" + contract.path + "/receipts/"
                    + UUID.randomUUID() + "/undo"), null, 403).path("message").asText()).isEqualTo(DENIED);
            assertThat(consumer(contract, f.factory())).as(contract.path).isEqualTo(contract.before);
            // The same token still works for the authorised admin, so the refusals above were about the caller.
            assertThat(confirm(f.admin(), f.factory(), contract, token, 200).at("/data/current").asText())
                    .isEqualTo(contract.after);
        }
    }

    @Test
    void accountWithoutTheConfigurationRoleIsRefused() throws Exception {
        Fixture f = fixture(true);
        Account viewer = account(f.factory(), "viewer");
        for (Contract contract : Contract.values()) {
            modelReturns(contract.modelArguments);
            String token = execute(f.admin(), f.factory(), contract.sentence, 200)
                    .at("/data/confirmableAction/confirmToken").asText();
            clearInvocations(model);
            execute(viewer, f.factory(), contract.sentence, 403);
            verify(model, never()).chatWithTools(anyString(), anyString(), anyList(), any());
            assertThat(confirm(viewer, f.factory(), contract, token, 403).path("message").asText()).isEqualTo(DENIED);
            assertThat(consumer(contract, f.factory())).isEqualTo(contract.before);
        }
    }

    @Test
    void nonPilotFactoryIsRejectedEvenWhenAnotherFactoryIsEnabled() throws Exception {
        Fixture f = fixture(false);
        featureConfigs.saveAndFlush(FactoryFeatureConfig.builder().factoryId(f.other())
                .moduleId(FactoryConfigAssistantPilot.FEATURE_ID).moduleName("AI 配置助手").enabled(true).build());
        assertThat(context.getBean(FactoryConfigAssistantPilot.class).enabled(f.other())).isTrue();
        for (Contract contract : Contract.values()) {
            modelReturns(contract.modelArguments);
            assertSwitchedOffPreview(f, contract);
            assertThat(consumer(contract, f.factory())).isEqualTo(contract.before);
        }
    }

    @Test
    void anotherFactoryCannotPreviewConfirmOrUndoAcrossTheTenantBoundary() throws Exception {
        Fixture f = fixture(true);
        featureConfigs.saveAndFlush(FactoryFeatureConfig.builder().factoryId(f.other())
                .moduleId(FactoryConfigAssistantPilot.FEATURE_ID).moduleName("AI 配置助手").enabled(true).build());
        Account otherAdmin = account(f.other(), "factory_super_admin");
        for (Contract contract : Contract.values()) {
            modelReturns(contract.modelArguments);
            String token = execute(f.admin(), f.factory(), contract.sentence, 200)
                    .at("/data/confirmableAction/confirmToken").asText();
            clearInvocations(model);

            // This factory's admin on the other factory's path.
            execute(f.admin(), f.other(), contract.sentence, 403);
            confirm(f.admin(), f.other(), contract, token, 403);
            call(f.admin(), post(assistant(f.other()) + "/" + contract.path + "/receipts/"
                    + UUID.randomUUID() + "/undo"), null, 403);
            call(f.admin(), get(assistant(f.other()) + "/capability"), null, 403);
            // The other factory's admin on this factory's path, holding this factory's token.
            execute(otherAdmin, f.factory(), contract.sentence, 403);
            confirm(otherAdmin, f.factory(), contract, token, 403);
            verify(model, never()).chatWithTools(anyString(), anyString(), anyList(), any());
            // The other factory's admin on its own path cannot spend a token bound to this factory.
            int status = mvc.perform(authorised(post(assistant(f.other()) + "/" + contract.path + "/confirm")
                    .header("X-Cretas-Confirmation-Token", token), otherAdmin)).andReturn().getResponse().getStatus();
            assertThat(status).as("foreign token on %s", contract.path).isBetween(400, 499);
            assertThat(consumer(contract, f.factory())).isEqualTo(contract.before);
            assertThat(consumer(contract, f.other())).isEqualTo(contract.before);
        }
    }

    @Test
    void factoryWithTheSwitchOffKeepsItsValuesAndNeverReachesTheModel() throws Exception {
        Fixture f = fixture(false);
        for (Contract contract : Contract.values()) {
            modelReturns(contract.modelArguments);
            // No feature row at all.
            assertThat(call(f.admin(), get(assistant(f.factory()) + "/capability"), null, 200)
                    .at("/data/enabled").asBoolean(true)).isFalse();
            assertSwitchedOffPreview(f, contract);

            // Row present and on: mint a token, then switch the factory off before confirming.
            var feature = featureConfigs.saveAndFlush(FactoryFeatureConfig.builder().factoryId(f.factory())
                    .moduleId(FactoryConfigAssistantPilot.FEATURE_ID).moduleName("AI 配置助手").enabled(true).build());
            String token = execute(f.admin(), f.factory(), contract.sentence, 200)
                    .at("/data/confirmableAction/confirmToken").asText();
            assertThat(token).isNotBlank();
            feature.setEnabled(false);
            featureConfigs.saveAndFlush(feature);
            clearInvocations(model);

            assertSwitchedOffPreview(f, contract);
            assertThat(confirm(f.admin(), f.factory(), contract, token, 404).path("message").asText())
                    .isEqualTo(SWITCHED_OFF);
            assertThat(call(f.admin(), post(assistant(f.factory()) + "/" + contract.path + "/cancel")
                    .header("X-Cretas-Confirmation-Token", token), null, 404).path("message").asText())
                    .isEqualTo(SWITCHED_OFF);
            assertThat(call(f.admin(), post(assistant(f.factory()) + "/" + contract.path + "/receipts/"
                    + UUID.randomUUID() + "/undo"), null, 404).path("message").asText()).isEqualTo(SWITCHED_OFF);
            assertThat(consumer(contract, f.factory())).as(contract.path).isEqualTo(contract.before);
            featureConfigs.delete(feature);
            featureConfigs.flush();
        }
    }

    private void assertSwitchedOffPreview(Fixture f, Contract contract) throws Exception {
        clearInvocations(model);
        JsonNode off = execute(f.admin(), f.factory(), contract.sentence, 200);
        assertThat(off.path("success").asBoolean(true)).isFalse();
        assertThat(off.path("message").asText()).isEqualTo(SWITCHED_OFF);
        assertThat(off.at("/data/status").asText()).isEqualTo("FAILED");
        assertThat(off.at("/data/confirmableAction").isMissingNode()
                || off.at("/data/confirmableAction").isNull()).isTrue();
        verify(model, never()).chatWithTools(anyString(), anyString(), anyList(), any());
    }

    @Test
    void sameRequestWithoutTheAssistantScopeNeverReachesTheThreeContracts() throws Exception {
        Fixture f = fixture(true);
        modelReturns(Contract.SHORTAGE.modelArguments);
        var body = Map.of("intentCode", FactoryConfigAgentTool.INTENT, "previewOnly", true,
                "userInput", Contract.SHORTAGE.sentence);
        String ordinary = new String(mvc.perform(authorised(post("/api/mobile/" + f.factory() + "/ai-intents/execute")
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)), f.admin()))
                .andReturn().getResponse().getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(ordinary).doesNotContain("configurationContract").doesNotContain(Contract.SHORTAGE.label);
        assertThat(tokenCount(f.factory())).isZero();
        // Positive control on the same fixture: with the scope the contract is reached and a token is minted.
        assertThat(execute(f.admin(), f.factory(), Contract.SHORTAGE.sentence, 200)
                .at("/data/resultData/configurationContract").asText()).isEqualTo("shortage");
        assertThat(tokenCount(f.factory())).isEqualTo(1);
    }

    /**
     * Intent ruling A, condition ①(a): the scope value is the only key to the three contracts. Whatever the
     * sentence says and whatever the model extracts, a preview request whose {@code sourceScope} is absent or is
     * anything other than the exact assistant value opens none of them: no contract card, no confirmation token,
     * no changed value. Each contract has its own positive control on the same fixture and the same model reply.
     */
    @Test
    void noPreviewWithoutTheExactAssistantScopeOpensAnyOfTheThreeContracts() throws Exception {
        Fixture f = fixture(true);
        List<Optional<String>> notTheAssistant = List.of(Optional.empty(), Optional.of(""),
                Optional.of("FACTORY_CONFIG_ASSISTANT"), Optional.of("factory_config_assistant "),
                Optional.of("factory-config-assistant"));
        for (Contract contract : Contract.values()) {
            modelReturns(contract.modelArguments);
            int tokensBefore = tokenCount(f.factory());
            for (Optional<String> scope : notTheAssistant) {
                Map<String, Object> body = new java.util.HashMap<>(Map.of("intentCode", FactoryConfigAgentTool.INTENT,
                        "previewOnly", true, "userInput", contract.sentence));
                scope.ifPresent(value -> body.put("sourceScope", value));
                String reply = new String(mvc.perform(authorised(
                                post("/api/mobile/" + f.factory() + "/ai-intents/execute")
                                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)),
                                f.admin())).andReturn().getResponse().getContentAsByteArray(),
                        java.nio.charset.StandardCharsets.UTF_8);
                assertThat(reply).as("%s with sourceScope %s", contract.path, scope)
                        .isNotBlank().doesNotContain("configurationContract").doesNotContain("confirmToken");
                assertThat(tokenCount(f.factory())).as("%s with sourceScope %s", contract.path, scope)
                        .isEqualTo(tokensBefore);
                assertThat(consumer(contract, f.factory())).as("%s with sourceScope %s", contract.path, scope)
                        .isEqualTo(contract.before);
            }
            // Positive control: the same sentence and the same model reply, with the exact scope, do open it.
            JsonNode opened = execute(f.admin(), f.factory(), contract.sentence, 200);
            assertThat(opened.at("/data/resultData/configurationContract").asText()).isEqualTo(contract.path);
            assertThat(opened.at("/data/confirmableAction/confirmToken").asText()).isNotBlank();
        }
    }

    /**
     * Intent ruling A, condition ③: the ordinary assistant (no {@code sourceScope}) after the decision model has
     * picked {@code FACTORY_CONFIG_AGENT}. Both ways that turn reaches the tool are driven here: the recognised
     * branch's call ({@code SseStreamingService} → {@link ToolDispatchService#executeWithTool}) on the Spring-wired
     * dispatch service, and the explicit-intent entry over HTTP. Neither runs the tool: each stops at the
     * write-confirm card, also when the caller claims to be confirmed already and hands in a complete command for
     * the tool's own settings. The three contracts stay closed and the tool's own configuration stores are never
     * touched. The only way on from the card is a preview token claimed by the server.
     */
    @Test
    void ordinaryAssistantTurnStopsAtTheWriteConfirmCardAndWritesNothingWithoutAClaimedPreview() throws Exception {
        Fixture f = fixture(true);
        FactoryConfigAgentTool tool = context.getBean(FactoryConfigAgentTool.class);
        AIIntentConfig intent = intents.getIntentByCode(f.factory(), FactoryConfigAgentTool.INTENT).orElseThrow();
        // What a caller can put in a request: confirmation look-alikes plus a full command for the tool's old path.
        Map<String, Object> forged = Map.of("confirmed", true, "forceExecute", true,
                "action", "update_wip_overflow", "wipOverflowEnabled", true);
        clearInvocations(wipOverflow, reconTolerance);
        for (Contract contract : Contract.values()) {
            modelReturns(contract.modelArguments);
            clearInvocations(model);
            for (Map<String, Object> supplied : List.of(Map.<String, Object>of(), forged)) {
                // Recognised branch: the call the stream pipeline makes once the model has chosen the intent.
                IntentExecuteResponse recognised = dispatch.executeWithTool(tool, f.factory(),
                        IntentExecuteRequest.builder().userInput(contract.sentence)
                                .intentCode(FactoryConfigAgentTool.INTENT).forceExecute(true)
                                .context(new java.util.HashMap<>(supplied)).build(),
                        intent, f.admin().id(), "factory_super_admin", null);
                assertThat(recognised.getStatus()).as("recognised branch, %s, context %s", contract.path, supplied)
                        .isEqualTo("WRITE_CONFIRM_REQUIRED");
                assertThat(recognised.getRequiresApproval()).isTrue();
                assertThat(recognised.getConfirmableAction()).isNull();
                assertThat(recognised.getResultData()).isNull();

                // Explicit-intent entry: the same turn as an HTTP request that is not a preview.
                JsonNode explicit = call(f.admin(), post("/api/mobile/" + f.factory() + "/ai-intents/execute"),
                        Map.of("intentCode", FactoryConfigAgentTool.INTENT, "userInput", contract.sentence,
                                "forceExecute", true, "context", supplied), 200);
                assertThat(explicit.at("/data/status").asText())
                        .as("explicit entry, %s, context %s", contract.path, supplied)
                        .isEqualTo("WRITE_CONFIRM_REQUIRED");
                assertThat(explicit.at("/data/requiresApproval").asBoolean()).isTrue();
                assertThat(explicit.at("/data/resultData/configurationContract").isMissingNode()).isTrue();
                assertThat(explicit.at("/data/confirmableAction").isMissingNode()
                        || explicit.at("/data/confirmableAction").isNull()).isTrue();
            }
            assertThat(consumer(contract, f.factory())).as(contract.path).isEqualTo(contract.before);
            // The sentence was not sent for extraction before the card (modelReturns resets the mock per contract).
            verify(model, never()).chatWithTools(anyString(), anyString(), anyList(), any());
            verify(model, never()).chatWithTools(anyString(), anyString(), anyList());
        }
        // Nothing was minted and the old path's own stores were not called.
        assertThat(tokenCount(f.factory())).isZero();
        verifyNoInteractions(wipOverflow, reconTolerance);

        // Positive control on the same fixture: the readers above do move once a preview is confirmed.
        modelReturns(Contract.SHORTAGE.modelArguments);
        String token = execute(f.admin(), f.factory(), Contract.SHORTAGE.sentence, 200)
                .at("/data/confirmableAction/confirmToken").asText();
        assertThat(token).isNotBlank();
        assertThat(consumer(Contract.SHORTAGE, f.factory())).as("preview must not write")
                .isEqualTo(Contract.SHORTAGE.before);
        confirm(f.admin(), f.factory(), Contract.SHORTAGE, token, 200);
        assertThat(consumer(Contract.SHORTAGE, f.factory())).isEqualTo(Contract.SHORTAGE.after);
    }

    @Test
    void modelFailureIsReportedAsAFailureAndOnlyAModelClarifyAsksTheUserToBeClearer() throws Exception {
        Fixture f = fixture(true);
        // The model answered without calling the tool (also the shape of an egress refusal: nothing extracted).
        when(model.chatWithTools(anyString(), anyString(), anyList(), any())).thenReturn(new ChatCompletionResponse());
        assertExtractionFailure(execute(f.admin(), f.factory(), Contract.SHORTAGE.sentence, 200));
        // Timeout / transport error.
        reset(model);
        when(model.chatWithTools(anyString(), anyString(), anyList(), any()))
                .thenThrow(new IllegalStateException("Read timed out"));
        assertExtractionFailure(execute(f.admin(), f.factory(), Contract.SHORTAGE.sentence, 200));
        // Unparseable arguments.
        modelReturns("not-json");
        assertExtractionFailure(execute(f.admin(), f.factory(), Contract.SHORTAGE.sentence, 200));

        // The model itself chose clarify: this, and only this, asks the user to be clearer.
        modelReturns("{\"action\":\"clarify\"}");
        JsonNode clarify = execute(f.admin(), f.factory(), "这个设置是什么意思", 200);
        assertThat(clarify.at("/data/status").asText()).isEqualTo("NEED_MORE_INFO");
        assertThat(clarify.path("message").asText()).contains("请明确要修改的本厂设置与目标值");
        // A target without its value is still the user's sentence being incomplete, not a model failure.
        modelReturns("{\"action\":\"language\"}");
        assertThat(execute(f.admin(), f.factory(), "改一下语言", 200).at("/data/status").asText())
                .isEqualTo("NEED_MORE_INFO");
        assertThat(tokenCount(f.factory())).isZero();
        for (Contract contract : Contract.values()) {
            assertThat(consumer(contract, f.factory())).isEqualTo(contract.before);
        }
    }

    private static void assertExtractionFailure(JsonNode reply) {
        assertThat(reply.path("success").asBoolean(true)).isFalse();
        assertThat(reply.at("/data/status").asText()).isEqualTo("FAILED");
        assertThat(reply.path("message").asText())
                .isEqualTo(ToolDispatchService.FACTORY_CONFIG_EXTRACTION_UNAVAILABLE)
                .doesNotContain("请明确");
        assertThat(reply.at("/data/confirmableAction").isMissingNode()
                || reply.at("/data/confirmableAction").isNull()).isTrue();
    }

    @Test
    void tradeValueThatDoesNotBelongToTheChosenSettingIsAChineseClientError() throws Exception {
        Fixture f = fixture(true);
        // SIMPLE is a customer-average value; the schema's tradeValue enum is the union across settings.
        modelReturns("{\"action\":\"trade-calibers\",\"tradeKey\":\"counterpartyLedgerScopeMode\",\"tradeValue\":\"SIMPLE\"}");
        JsonNode mismatch = execute(f.admin(), f.factory(), Contract.TRADE.sentence, 400);
        assertThat(mismatch.at("/data/status").asText()).isEqualTo("VALIDATION_FAILED");
        assertThat(mismatch.path("message").asText()).isEqualTo("请选择该贸易口径支持的目标值");
        modelReturns("{\"action\":\"trade-calibers\",\"tradeKey\":\"notASetting\",\"tradeValue\":\"HIDDEN\"}");
        assertThat(execute(f.admin(), f.factory(), Contract.TRADE.sentence, 400).path("message").asText())
                .isEqualTo("仅支持已列出的三项贸易口径");
        assertThat(tokenCount(f.factory())).isZero();
        assertThat(consumer(Contract.TRADE, f.factory())).isEqualTo(Contract.TRADE.before);
    }

    // ---- entries ----

    /** Exactly the body {@code FactoryConfigAssistant.vue} posts. */
    private JsonNode execute(Account account, String factory, String sentence, int expectedStatus) throws Exception {
        return call(account, post("/api/mobile/" + factory + "/ai-intents/execute"),
                Map.of("intentCode", FactoryConfigAgentTool.INTENT,
                        "sourceScope", FactoryConfigAssistantPreview.SOURCE, "previewOnly", true,
                        "userInput", sentence), expectedStatus);
    }

    private JsonNode confirm(Account account, String factory, Contract contract, String token, int expectedStatus)
            throws Exception {
        return call(account, post(assistant(factory) + "/" + contract.path + "/confirm")
                .header("X-Cretas-Confirmation-Token", token), null, expectedStatus);
    }

    private JsonNode call(Account account, MockHttpServletRequestBuilder request, Map<String, ?> body,
                          int expectedStatus) throws Exception {
        if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        var response = mvc.perform(authorised(request, account)).andReturn().getResponse();
        String text = new String(response.getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as("HTTP status, body: %s", text).isEqualTo(expectedStatus);
        return json.readTree(text);
    }

    private static MockHttpServletRequestBuilder authorised(MockHttpServletRequestBuilder request, Account account) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + account.token());
    }

    private static String assistant(String factory) {
        return "/api/mobile/" + factory + "/ai-config/assistant";
    }

    /** The tool call a model returns for the forced {@code extract_parameters} function. */
    private void modelReturns(String argumentsJson) {
        reset(model);
        var response = new ChatCompletionResponse();
        when(model.chatWithTools(anyString(), anyString(), anyList(), any())).thenReturn(response);
        when(model.hasToolCalls(response)).thenReturn(true);
        when(model.getFirstToolCall(response)).thenReturn(ToolCall.of("call-1", "extract_parameters", argumentsJson));
    }

    // ---- readback: what the consumers of each setting read ----

    private String consumer(Contract contract, String factory) throws Exception {
        return switch (contract) {
            // The single query ShortageStartGate reads before letting a plan start.
            case SHORTAGE -> String.valueOf(Boolean.TRUE.equals(settings.findBlockStartOnOpenShortageByFactoryId(factory)));
            // The reader the ledger summary uses.
            case TRADE -> tradeSettings.ledgerMode(factory).name();
            // The endpoint the web client loads the factory language from.
            case LANGUAGE -> call(adminOf(factory), get("/api/mobile/" + factory + "/settings/display"), null, 200)
                    .at("/data/language").asText();
        };
    }

    private final Map<String, Account> admins = new java.util.HashMap<>();

    private Account adminOf(String factory) {
        return admins.computeIfAbsent(factory, id -> account(id, "factory_super_admin"));
    }

    // ---- fixtures ----

    private Fixture fixture(boolean switchedOn) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String factory = "CFA" + suffix;
        String other = "CFB" + suffix;
        for (String id : List.of(factory, other)) {
            Factory row = new Factory();
            row.setId(id);
            row.setName(id);
            row.setType(FactoryType.FACTORY);
            row.setIsActive(true);
            factories.saveAndFlush(row);
            settings.saveAndFlush(FactorySettings.builder().factoryId(id).language("zh-CN")
                    .timezone("Asia/Shanghai").currency("CNY").workingHours(9).blockStartOnOpenShortage(false)
                    .productionSettings("{\"retained\":true}").build());
        }
        if (switchedOn) {
            featureConfigs.saveAndFlush(FactoryFeatureConfig.builder().factoryId(factory)
                    .moduleId(FactoryConfigAssistantPilot.FEATURE_ID).moduleName("AI 配置助手").enabled(true).build());
        }
        Account admin = account(factory, "factory_super_admin");
        admins.put(factory, admin);
        return new Fixture(factory, other, admin);
    }

    private Account account(String factory, String role) {
        User user = new User();
        user.setUsername("cfa-" + UUID.randomUUID());
        user.setPasswordHash("unused-test-fixture");
        user.setFactoryId(factory);
        user.setRoleCode(role);
        user.setIsActive(true);
        user = users.saveAndFlush(user);
        return new Account(user.getId(), jwt.generateToken(user.getId(), factory, user.getUsername(), role));
    }

    private int tokenCount(String factory) {
        return jdbc.queryForObject("select count(*) from intent_preview_tokens where factory_id=?",
                Integer.class, factory);
    }

    private record Account(long id, String token) {}
    private record Fixture(String factory, String other, Account admin) {}
}

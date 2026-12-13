package com.cretas.aims.integration;

import com.cretas.aims.ai.tool.gateway.PrincipalType;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.gateway.AuthenticatedToolPrincipalFactory;
import com.cretas.aims.ai.tool.gateway.DefaultToolExecutionGateway;
import com.cretas.aims.ai.tool.gateway.LegacyToolMigrationRegistry;
import com.cretas.aims.ai.tool.gateway.ToolConfirmationLease;
import com.cretas.aims.ai.tool.gateway.ToolExecutionCommand;
import com.cretas.aims.ai.tool.gateway.ToolExecutionLedgerService;
import com.cretas.aims.ai.tool.gateway.ToolExecutionMode;
import com.cretas.aims.ai.tool.gateway.ToolExecutionSource;
import com.cretas.aims.ai.tool.gateway.ToolExecutionStatus;
import com.cretas.aims.ai.tool.gateway.ToolPrincipalPolicy;
import com.cretas.aims.ai.tool.gateway.ToolRuntimeRegistry;
import com.cretas.aims.ai.tool.impl.config.FactoryLanguageConfigTool;
import com.cretas.aims.audit.PlatformDataAccessLogInterceptor;
import com.cretas.aims.config.DemoReadOnlyInterceptor;
import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.ModuleEnabledInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.RequireRoleInterceptor;
import com.cretas.aims.config.WebMvcConfig;
import com.cretas.aims.controller.FactoryLanguageConfigController;
import com.cretas.aims.controller.FactorySettingsController;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.i18n.FactoryLocaleResolver;
import com.cretas.aims.i18n.RequestLocaleInterceptor;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.security.DataScopeRouteInterceptor;
import com.cretas.aims.security.ProcessSecretGuardInterceptor;
import com.cretas.aims.service.FactoryAIService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigService;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigStore;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageRecognizer;
import com.cretas.aims.service.consent.LlmEgressGuard;
import com.cretas.aims.service.governance.ToolSimilarityService;
import com.cretas.aims.service.impl.FactorySettingsServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.impl.PreviewTokenServiceImpl;
import com.cretas.aims.service.mobile.WebLoginSessionService;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.hibernate.boot.model.relational.Namespace;
import org.hibernate.mapping.Table;
import org.hibernate.tool.schema.spi.SchemaFilter;
import org.hibernate.tool.schema.spi.SchemaFilterProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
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
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan.Filter;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import com.cretas.aims.service.config.aiconfig.FactoryConfigAssistantPilot;
import com.cretas.aims.service.config.aiconfig.FactoryConfigAssistantPreview;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigActivation;
import com.cretas.aims.entity.FactoryFeatureConfig;
import com.cretas.aims.repository.FactoryFeatureConfigRepository;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigService.ENABLED_PROPERTY;
import static com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigService.NAME;
import static com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigService.VERSION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = FactoryLanguageConfigPostgresContractTest.Runtime.class, properties = {
        ENABLED_PROPERTY + "=true", "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create",
        "spring.sql.init.mode=never", "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "spring.jpa.show-sql=false", "management.endpoint.health.validate-group-membership=false"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class FactoryLanguageConfigPostgresContractTest {
    private static final String SCHEMA = "language_aiconfig_" + UUID.randomUUID().toString().replace("-", "");
    private static final String SIGNING_KEY = UUID.randomUUID().toString();
    private static final String AUDIT_ACTION = "AI_FACTORY_LANGUAGE_CHANGE";
    private static final Set<String> TABLES = Set.of("factories", "users", "factory_settings", "factory_feature_config",
            "factory_tool_configs", "factory_module_configs", "platform_role_permissions",
            "intent_preview_tokens", "tool_execution_idempotency", "tool_execution_audit_events", "operation_logs");

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class,
            ManagementWebSecurityAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories(basePackages = "com.cretas.aims.repository", includeFilters = @Filter(
            type = FilterType.REGEX, pattern = ".*\\.(FactoryRepository|UserRepository|FactorySettingsRepository"
            + "|FactoryFeatureConfigRepository|FactoryToolConfigRepository|FactoryModuleConfigRepository|PlatformRolePermissionRepository"
            + "|IntentPreviewTokenRepository|ToolExecutionIdempotencyRepository"
            + "|ToolExecutionAuditEventRepository|OperationLogRepository)"))
    @Import({FactoryConfigAssistantPilot.class, FactoryConfigAssistantPreview.class, FactoryLanguageConfigController.class, FactoryLanguageConfigService.class, FactoryLanguageConfigStore.class,
            FactoryLanguageConfigTool.class, FactoryLanguageRecognizer.class, ToolRegistry.class, ToolRuntimeRegistry.class,
            LegacyToolMigrationRegistry.class, AuthenticatedToolPrincipalFactory.class, ToolPrincipalPolicy.class,
            PermissionServiceImpl.class, ToolConfirmationLease.class, PreviewTokenServiceImpl.class,
            ToolExecutionLedgerService.class, DefaultToolExecutionGateway.class, WebMvcConfig.class,
            JwtAuthInterceptor.class, JwtUtil.class, PermissionInterceptor.class, DemoReadOnlyInterceptor.class,
            RequireRoleInterceptor.class, GlobalExceptionHandler.class, FactoryLocaleResolver.class,
            RequestLocaleInterceptor.class, FactorySettingsServiceImpl.class, FactorySettingsController.class})
    static class Runtime {
        @Bean ToolSimilarityService similarity() { return mock(ToolSimilarityService.class); }
        @Bean LlmEgressGuard egress() { return LlmEgressGuard.standalone(); }

        @Bean
        HibernatePropertiesCustomizer narrowSchema() {
            return properties -> properties.put("hibernate.hbm2ddl.schema_filter_provider",
                    new SchemaFilterProvider() {
                        private final SchemaFilter filter = new SchemaFilter() {
                            @Override public boolean includeNamespace(Namespace namespace) { return true; }
                            @Override public boolean includeTable(Table table) { return TABLES.contains(table.getName()); }
                            @Override public boolean includeSequence(
                                    org.hibernate.boot.model.relational.Sequence sequence) { return true; }
                        };
                        @Override public SchemaFilter getCreateFilter() { return filter; }
                        @Override public SchemaFilter getDropFilter() { return filter; }
                        @Override public SchemaFilter getTruncatorFilter() { return filter; }
                        @Override public SchemaFilter getMigrateFilter() { return filter; }
                        @Override public SchemaFilter getValidateFilter() { return filter; }
                    });
        }
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        String url = pgUrl();
        schemaSql("CREATE SCHEMA " + SCHEMA);
        registry.add("spring.datasource.url", () -> url
                + "?currentSchema=" + SCHEMA + "&stringtype=unspecified&ApplicationName=cretas_language_config_test");
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", FactoryLanguageConfigPostgresContractTest::pgPassword);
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

    @Autowired private FactoryConfigAssistantPilot pilot;
    @Autowired private ConfigurableEnvironment environment;
    @Autowired private FactoryFeatureConfigRepository featureConfigs;
    @Autowired private FactoryConfigAssistantPreview assistant;
    @Autowired private MockMvc mvc;
    @Autowired private FactoryLanguageConfigService service;
    @Autowired private JwtUtil jwt;
    @Autowired private ObjectMapper json;
    @Autowired private FactoryRepository factories;
    @Autowired private FactorySettingsRepository settings;
    @Autowired private UserRepository users;
    @Autowired private FactoryModuleConfigRepository moduleConfigs;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private FactorySettingsServiceImpl ordinarySettings;
    @Autowired private ToolRegistry registry;
    @Autowired private DefaultToolExecutionGateway gateway;
    @Autowired private AuthenticatedToolPrincipalFactory principals;

    @BeforeEach
    void allowUnrelatedInterceptors() throws Exception {
        when(modules.preHandle(any(), any(), any())).thenReturn(true);
        when(dataScope.preHandle(any(), any(), any())).thenReturn(true);
        when(processSecrets.preHandle(any(), any(), any())).thenReturn(true);
        when(platformAudit.preHandle(any(), any(), any())).thenReturn(true);
    }


    @Test
    void deployedPilotRechecksTenantPermissionAndFlagAndReadsTheConsumerAfterWriteAndUndo() throws Exception {
        Fixture f = fixture("zh-CN");
        var feature = featureConfigs.saveAndFlush(FactoryFeatureConfig.builder().factoryId(f.factory())
                .moduleId(FactoryConfigAssistantPilot.FEATURE_ID).moduleName("AI 配置助手").enabled(true).build());
        String[] profiles = environment.getActiveProfiles();
        environment.setActiveProfiles("pg-prod");
        try {
            assertThat(FactoryLanguageConfigActivation.isEnabled(environment, pilot)).isTrue();
            Account readOnlyAdmin = account(f.factory(), "permission_admin", null);
            moduleConfigs.saveAndFlush(FactoryModuleConfig.builder().factoryId(f.factory()).moduleCode("system")
                    .roleModuleOverride(Map.of("permission_admin", Map.of("system", "r"))).build());
            assertThatThrownBy(() -> asFactoryAccount(f.factory(), readOnlyAdmin, "permission_admin", () -> {
                assistant.requireAccess(f.factory());
                return null;
            })).isInstanceOfSatisfying(BusinessException.class, error -> {
                assertThat(error.getCode()).isEqualTo(403);
                assertThat(error.getMessage()).contains("仅限本厂");
            });
            var preview = asFactoryAccount(f.factory(), f.admin(), "factory_super_admin",
                    () -> assistant.preview(f.factory(), "将本厂默认语言设为意大利语",
                            Map.of("action", "language", "targetLanguage", "it-IT")));
            String token = preview.getConfirmableAction().getConfirmToken();
            Reply choices = request(get(route(f.factory()) + "/choices"), f.admin(), null, null, 200);
            assertLanguage(choices, "zh-CN");
            assertThatThrownBy(() -> asFactoryAccount(f.factory(), account(f.factory(), "viewer", null), "viewer",
                    () -> service.confirm(f.factory(), token)))
                    .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(403));
            assertThatThrownBy(() -> asFactoryAccount(f.factory(), f.admin(), "factory_super_admin",
                    () -> service.confirm(f.other(), token)))
                    .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(403));
            feature.setEnabled(false);
            featureConfigs.saveAndFlush(feature);
            assertThatThrownBy(() -> asFactoryAccount(f.factory(), f.admin(), "factory_super_admin",
                    () -> service.confirm(f.factory(), token)))
                    .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(404));
            assertState(f, "zh-CN", 0, 0);
            feature.setEnabled(true);
            featureConfigs.saveAndFlush(feature);
            var result = asFactoryAccount(f.factory(), f.admin(), "factory_super_admin",
                    () -> service.confirm(f.factory(), token));
            assertThat(result.current().language()).isEqualTo("it-IT");
            Reply display = request(get("/api/mobile/" + f.factory() + "/settings/display"), f.admin(), null, null, 200);
            assertThat(display.data().path("language").asText()).isEqualTo("it-IT");
            var undo = asFactoryAccount(f.factory(), f.admin(), "factory_super_admin",
                    () -> service.previewUndo(f.factory(), UUID.fromString(result.operationId()), "撤销"));
            assertThat(asFactoryAccount(f.factory(), f.admin(), "factory_super_admin",
                    () -> service.confirm(f.factory(), undo.confirmationToken())).current().language()).isEqualTo("zh-CN");
            Reply restored = request(get("/api/mobile/" + f.factory() + "/settings/display"), f.admin(), null, null, 200);
            assertThat(restored.data().path("language").asText()).isEqualTo("zh-CN");
        } finally {
            environment.setActiveProfiles(profiles);
        }
    }

    @Test
    void translatedPreviewConfirmationReplayAndUndoUseRequestLocaleAndRetainPersonalPreference() throws Exception {
        Fixture f = fixture("zh-CN");
        Account personal = account(f.factory(), "factory_super_admin", "en-US");
        String others = otherSettings(f.factory());
        assertLanguage(request(get(route(f.factory()) + "/choices"), f.admin(), null, null, 200), "zh-CN");
        Reply preview = preview(f, "it-IT", "en-US", "选择意大利文 token=synthetic-secret");
        assertLanguage(preview, "en-US");
        assertThat(preview.data().at("/plan/current/language").asText()).isEqualTo("zh-CN");
        assertThat(preview.data().at("/plan/targetLanguage").asText()).isEqualTo("it-IT");
        assertThat(preview.message()).contains("Simplified Chinese", "Italian");
        assertThat(preview.data().at("/plan/display/confirmLabel").asText()).isEqualTo("Confirm change");
        assertThat(preview.data().at("/plan/display/cancelLabel").asText()).isEqualTo("Cancel");
        assertThat(preview.data().at("/plan/display/impact").asText()).contains("personal preferences still apply");
        assertState(f, "zh-CN", 0, 0);

        Reply saved = confirm(f, preview, null, 200);
        assertLanguage(saved, "zh-CN");
        assertThat(saved.message()).isEqualTo("本厂默认语言已从简体中文改为意大利文。");
        assertThat(saved.data().at("/applied/language").asText()).isEqualTo("it-IT");
        assertThat(saved.data().at("/current/version").asLong()).isEqualTo(1);
        assertState(f, "it-IT", 1, 1);
        var audit = jdbc.queryForMap("""
                select user_id, factory_id, summary, created_at, old_value->>'language' as old_language,
                       new_value->>'language' as new_language, old_value->>'version' as old_version,
                       new_value->>'version' as new_version
                from operation_logs where factory_id=? and action=?
                """, f.factory(), AUDIT_ACTION);
        assertThat(audit).containsEntry("factory_id", f.factory()).containsEntry("user_id", f.admin().id())
                .containsEntry("summary", "选择意大利文 token=[REDACTED]")
                .containsEntry("old_language", "zh-CN").containsEntry("new_language", "it-IT")
                .containsEntry("old_version", "0").containsEntry("new_version", "1")
                .hasEntrySatisfying("created_at", time -> assertThat(time).isNotNull());

        var choices = get(route(f.factory()) + "/choices");
        assertLanguage(request(choices, f.admin(), null, null, 200), "it-IT");
        assertLanguage(request(get(route(f.factory()) + "/choices"), personal, null, null, 200), "en-US");
        assertLanguage(request(get(route(f.factory()) + "/choices"), personal, "de-DE, zh-CN;q=0.9", null, 200), "zh-CN");
        assertLanguage(request(get(route(f.factory()) + "/choices"), personal, "es-ES", null, 200), "en-US");
        assertThat(users.findById(personal.id()).orElseThrow().getPreferredLanguage()).isEqualTo("en-US");
        assertThat(otherSettings(f.factory())).isEqualTo(others);
        assertThat(row(f.other()).getLanguage()).isEqualTo("en-US");

        Reply replay = confirm(f, preview, "it-IT", 200);
        assertLanguage(replay, "it-IT");
        assertThat(replay.data().path("operationId").asText()).isEqualTo(saved.data().path("operationId").asText());
        assertThat(replay.message()).contains("Cinese semplificato", "Italiano");
        assertState(f, "it-IT", 1, 1);

        String originalOp = operation(saved);
        assertLanguage(request(get(route(f.factory()) + "/receipts/" + originalOp),
                f.admin(), null, null, 200), "it-IT");
        Reply undo = undo(f, originalOp, null);
        assertLanguage(undo, "it-IT");
        assertThat(undo.data().at("/plan/targetLanguage").asText()).isEqualTo("zh-CN");
        assertThat(undo.data().at("/plan/display/impact").asText()).contains("preferenze personali");
        assertThat(undo.data().at("/plan/display/confirmLabel").asText()).isEqualTo("Conferma modifica");
        assertThat(undo.data().at("/plan/display/cancelLabel").asText()).isEqualTo("Annulla");
        Reply restored = confirm(f, undo, null, 200);
        assertLanguage(restored, "it-IT");
        assertThat(restored.data().path("undoOf").asText()).isEqualTo(originalOp);
        assertThat(restored.message()).contains("ripristinata", "Italiano", "Cinese semplificato");
        assertState(f, "zh-CN", 2, 2);
        assertThat(undo(f, operation(restored), null).data().at("/plan/status").asText()).isEqualTo("UNDO_UNAVAILABLE");
        assertThat(undo(f, originalOp, null).data().at("/plan/status").asText()).isEqualTo("UNDO_UNAVAILABLE");
    }

    @Test
    void strongModelEvidenceAndTypedSelectionUseSeparateTargetAndDisplay() throws Exception {
        Fixture f = fixture("it-IT");
        String explicit = "把本厂默认语言改成中文";
        modelSelection(explicit, "zh-CN", "中文");
        Reply recognized = request(post(route(f.factory()) + "/recognize"), f.admin(), null,
                Map.of("utterance", explicit), 200);
        assertLanguage(recognized, "it-IT");
        assertThat(recognized.data().path("status").asText()).isEqualTo("RECOGNIZED");
        assertThat(recognized.data().at("/preview/plan/targetLanguage").asText()).isEqualTo("zh-CN");
        assertThat(recognized.data().at("/preview/confirmationToken").isTextual()).isTrue();

        verify(model).chatWithThinking(anyString(), eq(explicit), eq(50));
        for (String text : List.of("把本厂默认语言改成繁体中文", "把本厂默认语言改成zh-TW",
                "把本厂默认语言改成es-ES", "把我的默认语言改成中文", "把本厂默认语言改成中文和英文",
                "不要把本厂默认语言改成中文", "本厂默认语言选中文还是英文")) {
            Reply ambiguous = request(post(route(f.factory()) + "/recognize"), f.admin(), "zh-CN",
                    Map.of("utterance", text), 200);
            assertThat(ambiguous.data().path("status").asText()).isEqualTo("CLARIFY");
            assertThat(ambiguous.data().path("preview").isNull()).isTrue();
        }
        assertThat(tokenCount(f.factory())).isEqualTo(1);
        assertState(f, "it-IT", 0, 0);
        Reply typed = preview(f, "en-US", "zh-CN", "选择英文");
        assertLanguage(typed, "zh-CN");
        assertThat(typed.message()).contains("意大利文", "英文");
        assertThat(typed.data().at("/plan/display/confirmLabel").asText()).isEqualTo("确认变更");
        Reply cancelled = request(post(route(f.factory()) + "/cancel"), f.admin(), "en-US",
                Map.of("confirmationToken", credential(typed)), 200);
        assertThat(cancelled.data().path("cancelled").asBoolean()).isTrue();
        assertThat(cancelled.message()).isEqualTo("The language change was cancelled.");
        confirm(f, typed, "en-US", 409);
        assertState(f, "it-IT", 0, 0);
        verifyNoMoreInteractions(model);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "把本厂默认语言改成中文|zh-CN|中文|token=synthetic-language-token",
            "Set our factory's default language to English.|en-US|English|password=synthetic-language-password",
            "Imposta la lingua predefinita di questo stabilimento in italiano.|it-IT|italiano|API key=synthetic-language-key"
    })
    void recognizeBlocksCredentialsBeforeModelEgressButSendsTheCleanCommand(
            String command, String code, String evidence, String syntheticCredential) throws Exception {
        String existingLanguage = code.equals("it-IT") ? "en-US" : "it-IT";
        Fixture f = fixture(existingLanguage);
        String path = route(f.factory()) + "/recognize";
        String contaminated = command + "\n" + syntheticCredential;
        modelSelection(contaminated, code, evidence);

        Reply rejected = request(post(path), f.admin(), null, Map.of("utterance", contaminated), 200);
        assertThat(rejected.data().path("status").asText()).isEqualTo("CLARIFY");
        assertThat(rejected.data().path("preview").isNull()).isTrue();
        verifyNoInteractions(model);
        assertThat(tokenCount(f.factory())).isZero();
        assertState(f, existingLanguage, 0, 0);

        modelSelection(command, code, evidence);
        Reply recognized = request(post(path), f.admin(), null, Map.of("utterance", command), 200);
        assertThat(recognized.data().path("status").asText()).isEqualTo("RECOGNIZED");
        assertThat(recognized.data().at("/preview/plan/targetLanguage").asText()).isEqualTo(code);
        assertThat(recognized.data().at("/preview/confirmationToken").isTextual()).isTrue();
        var modelInput = ArgumentCaptor.forClass(String.class);
        verify(model).chatWithThinking(anyString(), modelInput.capture(), eq(50));
        assertThat(modelInput.getValue()).isEqualTo(command);
        verifyNoMoreInteractions(model);
        assertThat(tokenCount(f.factory())).isEqualTo(1);
        assertState(f, existingLanguage, 0, 0);
    }

    @Test
    void missingUnsupportedAndSameSettingsDoNotCreateCredentialsOrRows() throws Exception {
        Fixture absent = fixture(null);
        Reply missing = preview(absent, "en-US", "en-US", "选择英文");
        assertThat(missing.data().at("/plan/status").asText()).isEqualTo("SETTINGS_MISSING");
        assertThat(missing.message()).contains("Initialize");
        assertThat(settings.findByFactoryId(absent.factory())).isEmpty();
        assertThat(tokenCount(absent.factory())).isZero();
        assertLanguage(request(get(route(absent.factory()) + "/choices"), absent.admin(), null, null, 200), "zh-CN");

        Fixture invalid = fixture("zh-CN");
        jdbc.update("update factory_settings set language=? where factory_id=?", "es-ES", invalid.factory());
        Reply unsupported = preview(invalid, "en-US", "it-IT", "选择英文");
        assertThat(unsupported.data().at("/plan/status").asText()).isEqualTo("UNSUPPORTED_CURRENT_LANGUAGE");
        assertThat(unsupported.message()).contains("non è supportata");
        assertThat(unsupported.data().path("confirmationToken").isNull()).isTrue();
        assertState(invalid, "es-ES", 0, 0);
        assertThat(tokenCount(invalid.factory())).isZero();

        Fixture same = fixture("en-US");
        Reply unchanged = preview(same, "en-US", null, "选择英文");
        assertThat(unchanged.data().at("/plan/status").asText()).isEqualTo("ALREADY_SET");
        assertThat(unchanged.data().path("confirmationToken").isNull()).isTrue();
        assertThat(tokenCount(same.factory())).isZero();
        assertState(same, "en-US", 0, 0);
        request(post(route(same.factory()) + "/preview"), same.admin(), null,
                Map.of("targetLanguage", "zh-TW", "utterance", "选择繁体中文"), 400);
    }

    @Test
    void onlyOwnFactoryUsersWithCurrentSettingsPermissionCanPreviewOrUseTheBoundToken() throws Exception {
        Fixture f = fixture("zh-CN");
        Account viewer = account(f.factory(), "operator", null);
        Account other = account(f.other(), "factory_super_admin", null);
        Account peer = account(f.factory(), "factory_super_admin", null);
        String path = route(f.factory());
        Reply preview = preview(f, "en-US", null, "选择英文");
        String token = credential(preview);
        Map<String, String> confirmation = Map.of("confirmationToken", token);

        request(get(path + "/choices"), null, null, null, 401);
        rejectWithJwt(post(path + "/recognize"),
                jwt.generatePlatformToken(f.admin().id(), "platform", "super_admin"), 403);
        rejectWithJwt(post(path + "/recognize"),
                jwt.generatePlatformFactoryViewToken(f.admin().id(), "viewer", "super_admin", f.factory()), 403);
        request(post(path + "/recognize"), other, null, Map.of("utterance", "把本厂默认语言改成英文"), 403);
        request(post(path + "/recognize"), viewer, null, Map.of("utterance", "把本厂默认语言改成英文"), 403);
        request(post(path + "/confirm"), peer, null, confirmation, 409);
        request(post(route(f.other()) + "/confirm"), other, null, confirmation, 409);
        request(post(path + "/confirm"), f.admin(), null,
                Map.of("confirmationToken", token, "targetLanguage", "it-IT", "userId", peer.id()), 400);
        request(post(path + "/recognize"), f.admin(), null,
                Map.of("utterance", "把本厂默认语言改成英文", "factoryId", f.other()), 400);
        verifyNoInteractions(model);
        assertState(f, "zh-CN", 0, 0);

        assertThat(jdbc.update("update users set role_code=? where id=?", "operator", f.admin().id())).isEqualTo(1);
        request(post(path + "/confirm"), f.admin(), null, confirmation, 403);
        assertState(f, "zh-CN", 0, 0);
        assertThat(row(f.other()).getVersion()).isZero();
    }

    @Test
    void confirmationChecksCurrentSystemWritePermissionForAnOtherwiseAllowedRole() throws Exception {
        Fixture f = fixture("zh-CN");
        Account permissionAdmin = account(f.factory(), "permission_admin", null);
        var module = moduleConfigs.saveAndFlush(FactoryModuleConfig.builder().factoryId(f.factory())
                .moduleCode("system").roleModuleOverride(Map.of("permission_admin", Map.of("system", "rw"))).build());
        String path = route(f.factory());
        Reply preview = request(post(path + "/preview"), permissionAdmin, null,
                Map.of("targetLanguage", "it-IT", "utterance", "选择意大利文"), 200);
        String token = credential(preview);
        assertState(f, "zh-CN", 0, 0);

        module.setRoleModuleOverride(Map.of("permission_admin", Map.of("system", "r")));
        moduleConfigs.saveAndFlush(module);
        request(post(path + "/confirm"), permissionAdmin, null, Map.of("confirmationToken", token), 403);
        assertState(f, "zh-CN", 0, 0);
        assertThat(tokenCount(f.factory())).isEqualTo(1);
    }

    @Test
    void gatewayCannotExecuteTheToolFromAnotherSourceOrFromAnUnboundHttpCaller() {
        Fixture f = fixture("zh-CN");
        assertThat(registry.getExecutor(NAME)).isEmpty();
        assertThat(registry.getGatewayOnlyExecutor(NAME)).isPresent();
        var actor = principals.create(PrincipalType.FACTORY_USER, f.factory(), f.admin().id(), "factory_super_admin");
        for (ToolExecutionSource source : ToolExecutionSource.values()) {
            String id = UUID.randomUUID().toString();
            var call = new ToolExecutionCommand(id, id, id, NAME, VERSION,
                    json.createObjectNode().put("targetLanguage", "it-IT"), actor, source, ToolExecutionMode.PREVIEW,
                    Optional.empty(), Optional.empty(), Optional.empty(), Instant.now().plusSeconds(30));
            var result = gateway.execute(call);
            assertThat(result.status()).as("source %s", source).isEqualTo(source == ToolExecutionSource.HTTP_CONTROLLER
                    ? ToolExecutionStatus.FAILED : ToolExecutionStatus.DENIED);
        }
        assertThat(tokenCount(f.factory())).isZero();
        assertState(f, "zh-CN", 0, 0);
    }

    @Test
    void ordinarySettingsInvalidateOldCredentialsAndExpiryDoesNotUndoAChange() throws Exception {
        Fixture f = fixture("zh-CN");
        Reply stale = preview(f, "it-IT", "en-US", "选择意大利文");
        request(put("/api/mobile/" + f.factory() + "/settings/display").param("timezone", "UTC"),
                f.admin(), null, null, 200);
        Reply rejected = confirm(f, stale, "en-US", 409);
        assertThat(rejected.errorCode()).isEqualTo("PREVIEW_STALE");
        assertThat(rejected.message()).contains("Factory settings changed");
        assertState(f, "zh-CN", 1, 0);

        Reply fresh = preview(f, "it-IT", null, "选择意大利文");
        Reply saved = confirm(f, fresh, null, 200);
        Reply expiredUndo = undo(f, operation(saved), null);
        assertThat(jdbc.update("""
                update intent_preview_tokens set expires_at = CURRENT_TIMESTAMP - interval '1 hour' where token=?
                """, credential(expiredUndo))).isEqualTo(1);
        confirm(f, expiredUndo, "it-IT", 409);
        assertState(f, "it-IT", 2, 1);
        assertThat(row(f.factory()).getTimezone()).isEqualTo("UTC");
    }

    @Test
    void undoLosesAConcurrentOrdinaryWriteAfterTheGatewayRecheck() throws Exception {
        Fixture f = fixture("zh-CN");
        Reply saved = confirm(f, preview(f, "it-IT", null, "选择意大利文"), null, 200);
        Reply undo = undo(f, operation(saved), null);
        try (var worker = Executors.newSingleThreadExecutor()) {
            var raced = new TransactionTemplate(transactions).execute(transaction -> {
                ordinarySettings.updateDisplaySettings(f.factory(), "en-US", "UTC", null, null);
                settings.flush();
                var result = CompletableFuture.supplyAsync(() -> {
                    try {
                        return confirm(f, undo, "it-IT", 409);
                    } catch (Exception error) {
                        throw new AssertionError(error);
                    }
                }, worker);
                awaitBlockedUpdate();
                return result;
            });
            Reply conflict = raced.get(15, TimeUnit.SECONDS);
            assertThat(conflict.errorCode()).isEqualTo("PREVIEW_STALE");
            assertThat(conflict.message()).contains("Crea una nuova anteprima");
        }
        assertState(f, "en-US", 2, 1);
        assertThat(row(f.factory()).getTimezone()).isEqualTo("UTC");
        assertThat(undo(f, operation(saved), null).data().at("/plan/status").asText()).isEqualTo("UNDO_UNAVAILABLE");
    }

    @Test
    void databaseAuditConstraintRollsBackLanguageVersionAndReceipt() throws Exception {
        Fixture f = fixture("zh-CN");
        Reply preview = preview(f, "en-US", null, "选择英文");
        String unaffected = otherSettings(f.factory());
        jdbc.execute("alter table operation_logs add constraint reject_language_config_test_audit"
                + " check (factory_id <> '" + f.factory() + "' or action <> '" + AUDIT_ACTION + "')");
        try {
            confirm(f, preview, null, 409);
            request(get(route(f.factory()) + "/receipts/" + operation(preview)), f.admin(), null, null, 404);
            assertState(f, "zh-CN", 0, 0);
            assertThat(otherSettings(f.factory())).isEqualTo(unaffected);
        } finally {
            jdbc.execute("alter table operation_logs drop constraint reject_language_config_test_audit");
        }
        confirm(f, preview(f, "en-US", null, "选择英文"), null, 200);
        assertState(f, "en-US", 1, 1);
    }

    private void awaitBlockedUpdate() {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        do {
            jdbc.execute("select pg_stat_clear_snapshot()");
            Integer blocked = jdbc.queryForObject("""
                    select count(*) from pg_stat_activity
                    where application_name='cretas_language_config_test'
                      and wait_event_type='Lock' and query like 'update factory_settings %'
                    """, Integer.class);
            if (Integer.valueOf(1).equals(blocked)) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted waiting for PostgreSQL row lock", error);
            }
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Language confirmation did not reach the PostgreSQL row lock");
    }

    private void modelSelection(String input, String code, String evidence) {
        String content = json.createObjectNode().put("status", "SELECTED")
                .put("targetLanguage", code).put("evidence", evidence).toString();
        var response = new ChatCompletionResponse();
        response.setChoices(List.of(new ChatCompletionResponse.Choice(0,
                new ChatCompletionResponse.Message("assistant", content, null, null), null, "stop")));
        when(model.chatWithThinking(anyString(), eq(input), eq(50))).thenReturn(response);
    }

    private Reply preview(Fixture f, String target, String locale, String utterance) throws Exception {
        return request(post(route(f.factory()) + "/preview"), f.admin(), locale,
                Map.of("targetLanguage", target, "utterance", utterance), 200);
    }

    private Reply undo(Fixture f, String original, String locale) throws Exception {
        return request(post(route(f.factory()) + "/receipts/" + original + "/undo"), f.admin(), locale,
                Map.of("utterance", "恢复原来的工厂默认语言"), 200);
    }

    private Reply confirm(Fixture f, Reply preview, String locale, int status) throws Exception {
        return request(post(route(f.factory()) + "/confirm"), f.admin(), locale,
                Map.of("confirmationToken", credential(preview)), status);
    }

    private Reply request(MockHttpServletRequestBuilder request, Account account, String locale,
                          Map<String, ?> input, int expectedStatus) throws Exception {
        if (account != null) request.header(HttpHeaders.AUTHORIZATION, "Bearer " + account.token());
        if (locale != null) request.header(HttpHeaders.ACCEPT_LANGUAGE, locale);
        if (input != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(input));
        var response = mvc.perform(request).andExpect(status().is(expectedStatus)).andReturn().getResponse();
        var body = json.readTree(response.getContentAsByteArray());
        return new Reply(body.path("data"), body.path("message").asText(), body.path("errorCode").asText(),
                response.getHeader(HttpHeaders.CONTENT_LANGUAGE));
    }

    private void rejectWithJwt(MockHttpServletRequestBuilder request, String token, int expectedStatus) throws Exception {
        mvc.perform(request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"utterance\":\"把本厂默认语言改成英文\"}"))
                .andExpect(status().is(expectedStatus));
    }

    private static String credential(Reply preview) {
        assertThat(preview.data().path("confirmationToken").isTextual()).isTrue();
        return preview.data().path("confirmationToken").asText();
    }

    private static String operation(Reply response) {
        return response.data().path("operationId").asText();
    }

    private static void assertLanguage(Reply reply, String expected) {
        assertThat(reply.language()).isEqualTo(expected);
        String field = reply.data().path("responseLanguage").asText(
                reply.data().at("/plan/display/responseLanguage").asText());
        assertThat(field).isEqualTo(expected);
    }

    private static String route(String factory) {
        return "/api/mobile/" + factory + "/ai-config/language";
    }

    private Fixture fixture(String initialLanguage) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String factory = "LNG" + suffix;
        String other = "OTH" + suffix;
        addFactory(factory);
        addFactory(other);
        if (initialLanguage != null) {
            settings.saveAndFlush(newSettings(factory, initialLanguage));
        }
        settings.saveAndFlush(newSettings(other, "en-US"));
        return new Fixture(factory, other, account(factory, "factory_super_admin", null));
    }

    private void addFactory(String id) {
        Factory factory = new Factory();
        factory.setId(id);
        factory.setName(id);
        factory.setType(FactoryType.FACTORY);
        factory.setIsActive(true);
        factories.saveAndFlush(factory);
    }

    private static FactorySettings newSettings(String factory, String language) {
        return FactorySettings.builder().factoryId(factory).language(language).timezone("Asia/Shanghai")
                .currency("CNY").workingHours(9).blockStartOnOpenShortage(true)
                .productionSettings("{\"retained\":true}").build();
    }

    private Account account(String factory, String role, String preference) {
        User user = new User();
        user.setUsername("lang-" + UUID.randomUUID());
        user.setPasswordHash("unused-test-fixture");
        user.setFactoryId(factory);
        user.setRoleCode(role);
        user.setIsActive(true);
        user.setPreferredLanguage(preference);
        user = users.saveAndFlush(user);
        return new Account(user.getId(), jwt.generateToken(user.getId(), factory, user.getUsername(), role));
    }

    private FactorySettings row(String factory) {
        return settings.findByFactoryId(factory).orElseThrow();
    }

    private void assertState(Fixture fixture, String language, long version, int auditCount) {
        FactorySettings current = row(fixture.factory());
        assertThat(current.getLanguage()).isEqualTo(language);
        assertThat(current.getVersion()).isEqualTo(version);
        assertThat(jdbc.queryForObject("select count(*) from operation_logs where factory_id=? and action=?",
                Integer.class, fixture.factory(), AUDIT_ACTION)).isEqualTo(auditCount);
    }

    private String otherSettings(String factory) {
        return jdbc.queryForObject("""
                select (to_jsonb(s)-'language'-'version'-'updated_at'-'last_modified_at')::text
                from factory_settings s where factory_id=?
                """, String.class, factory);
    }

    private int tokenCount(String factory) {
        return jdbc.queryForObject("select count(*) from intent_preview_tokens where factory_id=?",
                Integer.class, factory);
    }

    private static <T> T asFactoryAccount(String factory, Account account, String role, Supplier<T> task) {
        var request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, account.id(), factory, role));
        var attributes = new ServletRequestAttributes(request);
        RequestContextHolder.setRequestAttributes(attributes);
        try {
            return task.get();
        } finally {
            RequestContextHolder.resetRequestAttributes();
            attributes.requestCompleted();
        }
    }

    private record Account(long id, String token) {}
    private record Fixture(String factory, String other, Account admin) {}
    private record Reply(JsonNode data, String message, String errorCode, String language) {}
}

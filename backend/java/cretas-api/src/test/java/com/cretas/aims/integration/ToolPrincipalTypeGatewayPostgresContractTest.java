package com.cretas.aims.integration;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.gateway.ApprovalPolicy;
import com.cretas.aims.ai.tool.gateway.AuthenticatedToolPrincipalFactory;
import com.cretas.aims.ai.tool.gateway.ConfirmationPolicy;
import com.cretas.aims.ai.tool.gateway.ConfirmationProof;
import com.cretas.aims.ai.tool.gateway.DataClassification;
import com.cretas.aims.ai.tool.gateway.DefaultToolExecutionGateway;
import com.cretas.aims.ai.tool.gateway.DescriptorProvenance;
import com.cretas.aims.ai.tool.gateway.ExecutionPrincipal;
import com.cretas.aims.ai.tool.gateway.GatewayResultCode;
import com.cretas.aims.ai.tool.gateway.IdempotencyPolicy;
import com.cretas.aims.ai.tool.gateway.LegacyToolMigrationRegistry;
import com.cretas.aims.ai.tool.gateway.PrincipalType;
import com.cretas.aims.ai.tool.gateway.ToolCommandDigest;
import com.cretas.aims.ai.tool.gateway.ToolConfirmationLease;
import com.cretas.aims.ai.tool.gateway.ToolDescriptor;
import com.cretas.aims.ai.tool.gateway.ToolEgressPolicy;
import com.cretas.aims.ai.tool.gateway.ToolExecutionCommand;
import com.cretas.aims.ai.tool.gateway.ToolExecutionLedgerService;
import com.cretas.aims.ai.tool.gateway.ToolExecutionMode;
import com.cretas.aims.ai.tool.gateway.ToolExecutionResult;
import com.cretas.aims.ai.tool.gateway.ToolExecutionSource;
import com.cretas.aims.ai.tool.gateway.ToolExecutionStatus;
import com.cretas.aims.ai.tool.gateway.ToolPrincipalPolicy;
import com.cretas.aims.ai.tool.gateway.ToolRuntimeRegistry;
import com.cretas.aims.ai.tool.gateway.ToolRuntimeRegistry.ResolvedTool;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.PlatformAdmin;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.ai.ToolExecutionAuditEvent;
import com.cretas.aims.entity.ai.ToolExecutionIdempotencyRecord;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.entity.enums.PlatformRole;
import com.cretas.aims.entity.enums.Status;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.PlatformAdminRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.ai.ToolExecutionAuditEventRepository;
import com.cretas.aims.repository.ai.ToolExecutionIdempotencyRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.PermissionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B397 (SEC-TOOL-PRINCIPAL-B397-1202) on a real PostgreSQL schema built by the real Flyway scripts.
 *
 * <p>A platform account P and a factory user U share the numeric id {@link #SHARED_ID}. The real
 * gateway, principal policy, principal factory and ledger run against PG; only the identity tables
 * (users / platform_admins / factories), the permission matrix, the runtime policy registry and the
 * confirmation lease are stubbed at their repository/service boundary.</p>
 *
 * <ul>
 *   <li>P on a factory write tool: DENIED with the platform refusal, audited as PLATFORM_USER, tool not run,
 *       users table never consulted; U on the same tool succeeds (positive control).</li>
 *   <li>P on a read tool: succeeds as the platform principal (no {@code userId} in the tool context).</li>
 *   <li>Migration V20261202_61: legacy USER rows become FACTORY_USER (counts before/after), and the same
 *       factory user replaying the old idempotency key gets the old record, the tool is not run again.</li>
 *   <li>Rows still written as USER after the migration (old slot) are matched for FACTORY_USER only.</li>
 * </ul>
 */
@DataJpaTest(properties = {
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=none",
        "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "spring.datasource.hikari.maximum-pool-size=6",
        "spring.datasource.hikari.minimum-idle=1"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@EntityScan(basePackageClasses = {ToolExecutionIdempotencyRecord.class, ToolExecutionAuditEvent.class})
@EnableJpaRepositories(basePackageClasses = {
        ToolExecutionIdempotencyRepository.class, ToolExecutionAuditEventRepository.class})
@Import({ToolPrincipalTypeGatewayPostgresContractTest.JsonConfig.class,
        ToolExecutionLedgerService.class, DefaultToolExecutionGateway.class,
        ToolPrincipalPolicy.class, AuthenticatedToolPrincipalFactory.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ToolPrincipalTypeGatewayPostgresContractTest {

    private static final String FACTORY_ID = "F-B397";
    private static final long SHARED_ID = 7001L;
    private static final String WRITE_TOOL = "product_create";
    private static final String READ_TOOL = "material_stock_summary";
    private static final String VERSION = "1.0.0";
    private static final String LEGACY_KEY = "legacy-idempotency-key";
    private static final String LEGACY_PROOF = "legacy-proof-token";
    private static final String PRIVATE_SCHEMA =
            "b397_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

    /** principal_type counts per table, read right before and right after V20261202_61. */
    static Map<String, Long> countsBeforeMigration = Map.of();
    static Map<String, Long> countsAfterMigration = Map.of();
    static String legacyIdempotencyId;

    @TestConfiguration
    static class JsonConfig {
        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }
    }

    @DynamicPropertySource
    static void postgresProperties(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(requiredEnv("CRETAS_WORKFLOW_PG_URL"));
        migrateWithLegacyRows(url);
        String scoped = url + (url.contains("?") ? "&" : "?")
                + "currentSchema=" + PRIVATE_SCHEMA
                + "&stringtype=unspecified&ApplicationName=cretas_b397_principal_type_test";
        registry.add("spring.datasource.url", () -> scoped);
        registry.add("spring.datasource.username", () -> requiredEnv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password",
                () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    /**
     * Builds the ledger with the real scripts as production did: V20261028_77 (+ V20261106_2), then
     * pre-B397 rows written with the untyped value USER, then the B397 migration under test.
     */
    private static void migrateWithLegacyRows(String url) {
        try (Connection connection = DriverManager.getConnection(url, requiredEnv("CRETAS_WORKFLOW_PG_USER"),
                System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""))) {
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE SCHEMA IF NOT EXISTS \"" + PRIVATE_SCHEMA + "\"");
                statement.execute("SET search_path TO \"" + PRIVATE_SCHEMA + "\"");
            }
            ScriptUtils.executeSqlScript(connection, new ClassPathResource(
                    "db/flyway/V20261028_77__tool_execution_gateway_ledger.sql"));
            ScriptUtils.executeSqlScript(connection, new ClassPathResource(
                    "db/flyway/V20261106_2__product_create_command_result_reference.sql"));

            String legacyAudit = UUID.randomUUID().toString();
            insertAudit(connection, legacyAudit, "USER", String.valueOf(SHARED_ID));
            insertAudit(connection, UUID.randomUUID().toString(), "USER", "8002");
            insertAudit(connection, UUID.randomUUID().toString(), "SYSTEM", "scheduler");
            legacyIdempotencyId = UUID.randomUUID().toString();
            insertIdempotency(connection, legacyIdempotencyId, "USER", String.valueOf(SHARED_ID),
                    ToolCommandDigest.persistentSecretFingerprint(LEGACY_KEY),
                    writeDigest(legacyParameters()),
                    ToolCommandDigest.persistentSecretFingerprint(LEGACY_PROOF), legacyAudit);

            countsBeforeMigration = typeCounts(connection);
            ScriptUtils.executeSqlScript(connection, new ClassPathResource(
                    "db/flyway/V20261202_61__tool_ledger_principal_types.sql"));
            countsAfterMigration = typeCounts(connection);
            System.out.println("B397 migration counts before=" + countsBeforeMigration
                    + " after=" + countsAfterMigration);
        } catch (Exception exception) {
            throw new IllegalStateException("Unable to build the isolated B397 ledger schema", exception);
        }
    }

    @AfterAll
    static void dropPrivateSchema() throws Exception {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(requiredEnv("CRETAS_WORKFLOW_PG_URL"));
        try (Connection connection = DriverManager.getConnection(url, requiredEnv("CRETAS_WORKFLOW_PG_USER"),
                System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS \"" + PRIVATE_SCHEMA + "\" CASCADE");
        }
    }

    @Autowired private DefaultToolExecutionGateway gateway;
    @Autowired private AuthenticatedToolPrincipalFactory principalFactory;
    @Autowired private ToolExecutionAuditEventRepository auditRepository;
    @Autowired private ToolExecutionIdempotencyRepository idempotencyRepository;
    @Autowired private javax.sql.DataSource dataSource;

    @MockBean private UserRepository userRepository;
    @MockBean private FactoryRepository factoryRepository;
    @MockBean private PlatformAdminRepository platformAdminRepository;
    @MockBean private PermissionService permissionService;
    @MockBean private ToolRuntimeRegistry runtimeRegistry;
    @MockBean private ToolConfirmationLease confirmationLease;
    @MockBean private LegacyToolMigrationRegistry legacyToolMigrationRegistry;

    private ToolExecutor writeExecutor;
    private ToolExecutor readExecutor;
    private final List<Map<String, Object>> readContexts = new java.util.ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        Factory factory = new Factory();
        factory.setId(FACTORY_ID);
        factory.setIsActive(true);
        factory.setType(FactoryType.FACTORY);
        when(factoryRepository.findById(FACTORY_ID)).thenReturn(Optional.of(factory));

        User factoryUser = new User();
        factoryUser.setId(SHARED_ID);
        factoryUser.setFactoryId(FACTORY_ID);
        factoryUser.setIsActive(true);
        factoryUser.setRoleCode("factory_super_admin");
        when(userRepository.findById(SHARED_ID)).thenReturn(Optional.of(factoryUser));
        when(permissionService.resolveModuleLevelsForAuthorization(any(User.class)))
                .thenReturn(Map.of("production", "rw", "inventory", "rw"));
        when(permissionService.hasPermission(any(User.class), anyString())).thenReturn(true);
        when(permissionService.knownModuleAxis()).thenReturn(List.of("production", "inventory"));

        PlatformAdmin platformAccount = PlatformAdmin.builder()
                .id(SHARED_ID)
                .username("b397-platform")
                .platformRole(PlatformRole.super_admin)
                .status(Status.active)
                .build();
        when(platformAdminRepository.findById(SHARED_ID)).thenReturn(Optional.of(platformAccount));

        writeExecutor = mock(ToolExecutor.class);
        when(writeExecutor.getToolName()).thenReturn(WRITE_TOOL);
        when(writeExecutor.execute(any(), anyMap())).thenReturn("{\"success\":true,\"data\":{\"created\":true}}");
        readExecutor = mock(ToolExecutor.class);
        when(readExecutor.getToolName()).thenReturn(READ_TOOL);
        readContexts.clear();
        when(readExecutor.execute(any(), anyMap())).thenAnswer(call -> {
            readContexts.add(new LinkedHashMap<>(call.getArgument(1)));
            return "{\"success\":true,\"data\":{\"rows\":1}}";
        });

        when(runtimeRegistry.approvedActionType(WRITE_TOOL)).thenReturn(Optional.of(ToolExecutor.ActionType.WRITE));
        when(runtimeRegistry.approvedActionType(READ_TOOL)).thenReturn(Optional.of(ToolExecutor.ActionType.READ));
        when(runtimeRegistry.resolve(any(), any())).thenAnswer(call -> {
            ToolExecutionCommand command = call.getArgument(0);
            ExecutionPrincipal current = call.getArgument(1);
            ToolDescriptor descriptor = WRITE_TOOL.equals(command.toolName()) ? writeDescriptor() : readDescriptor();
            boolean permitted = descriptor.requiredPermissions().stream().anyMatch(current.permissions()::contains);
            if (!permitted) {
                return Optional.empty();
            }
            return Optional.of(new ResolvedTool(descriptor,
                    WRITE_TOOL.equals(command.toolName()) ? writeExecutor : readExecutor));
        });
        when(confirmationLease.claim(any(), any(), anyString())).thenAnswer(call -> {
            ToolExecutionCommand command = call.getArgument(0);
            return Optional.of(new ToolConfirmationLease.Lease(
                    command.confirmationProof().orElseThrow().proofToken(), "claim-" + UUID.randomUUID(),
                    command.parameters(), null, "CANVAS_DIFF"));
        });
        when(confirmationLease.resolve(any(), eq(true))).thenReturn(true);
    }

    @AfterEach
    void clearRequest() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void migrationBackfillsLegacyRowsToFactoryUser() {
        assertThat(countsBeforeMigration)
                .containsEntry("audit:USER", 2L)
                .containsEntry("audit:SYSTEM", 1L)
                .containsEntry("idempotency:USER", 1L)
                .doesNotContainKey("audit:FACTORY_USER")
                .doesNotContainKey("idempotency:FACTORY_USER");
        assertThat(countsAfterMigration)
                .containsEntry("audit:FACTORY_USER", 2L)
                .containsEntry("audit:SYSTEM", 1L)
                .containsEntry("idempotency:FACTORY_USER", 1L)
                .doesNotContainKey("audit:USER")
                .doesNotContainKey("idempotency:USER")
                .doesNotContainKey("audit:PLATFORM_USER")
                .doesNotContainKey("idempotency:PLATFORM_USER");
        assertThat(idempotencyRepository.findById(legacyIdempotencyId).orElseThrow().getPrincipalType())
                .isEqualTo(PrincipalType.FACTORY_USER);
    }

    @Test
    void sameNumberedPlatformAccountCannotRunFactoryWriteButFactoryUserCan() throws Exception {
        String key = "write-" + UUID.randomUUID();
        Map<String, Object> parameters = Map.of("name", "SKU-" + key);

        bindRequestActor(AuthenticatedActorType.PLATFORM_ADMIN);
        ExecutionPrincipal platform = principalFactory.create(
                AuthenticatedToolPrincipalFactory.interactiveType(SHARED_ID), FACTORY_ID, SHARED_ID, "super_admin");
        assertThat(platform.principalType()).isEqualTo(PrincipalType.PLATFORM_USER);
        ToolExecutionResult refused = gateway.execute(writeCommand(platform, parameters, key, "proof-p-" + key));

        assertThat(refused.status()).isEqualTo(ToolExecutionStatus.DENIED);
        assertThat(refused.message()).isEqualTo("平台账号暂不能执行工厂写操作");
        ToolExecutionAuditEvent refusalAudit = auditRepository.findById(refused.auditEventId()).orElseThrow();
        assertThat(refusalAudit.getPrincipalType()).isEqualTo(PrincipalType.PLATFORM_USER);
        assertThat(refusalAudit.getPrincipalId()).isEqualTo(String.valueOf(SHARED_ID));
        assertThat(refusalAudit.getResultCode()).isEqualTo(GatewayResultCode.PLATFORM_WRITE_DENIED.name());
        assertThat(refusalAudit.getOutcomeStatus()).isEqualTo(ToolExecutionStatus.DENIED);
        verify(writeExecutor, never()).execute(any(), anyMap());
        verify(userRepository, never()).findById(SHARED_ID);

        bindRequestActor(AuthenticatedActorType.FACTORY_USER);
        ExecutionPrincipal factoryUser = principalFactory.create(
                AuthenticatedToolPrincipalFactory.interactiveType(SHARED_ID), FACTORY_ID, SHARED_ID,
                "factory_super_admin");
        assertThat(factoryUser.principalType()).isEqualTo(PrincipalType.FACTORY_USER);
        ToolExecutionResult executed = gateway.execute(writeCommand(factoryUser, parameters, key, "proof-u-" + key));

        assertThat(executed.status()).isEqualTo(ToolExecutionStatus.SUCCEEDED);
        verify(writeExecutor, times(1)).execute(any(), anyMap());
        ToolExecutionAuditEvent executedAudit = auditRepository.findById(executed.auditEventId()).orElseThrow();
        assertThat(executedAudit.getPrincipalType()).isEqualTo(PrincipalType.FACTORY_USER);
        assertThat(executedAudit.getResultCode()).isEqualTo(GatewayResultCode.TOOL_SUCCEEDED.name());
    }

    @Test
    void sameNumberedPlatformAccountReadsAsPlatformNotAsTheFactoryUser() {
        bindRequestActor(AuthenticatedActorType.PLATFORM_ADMIN);
        ExecutionPrincipal platform = principalFactory.create(
                AuthenticatedToolPrincipalFactory.interactiveType(SHARED_ID), FACTORY_ID, SHARED_ID, "super_admin");

        ToolExecutionResult result = gateway.execute(readCommand(platform));

        assertThat(result.status()).isEqualTo(ToolExecutionStatus.SUCCEEDED);
        assertThat(readContexts).hasSize(1);
        Map<String, Object> context = readContexts.get(0);
        assertThat(context.get("principalType")).isEqualTo("PLATFORM_USER");
        assertThat(context.get("platformUserId")).isEqualTo(SHARED_ID);
        assertThat(context).doesNotContainKey("userId");
        assertThat(context.get("roleCode")).isEqualTo("super_admin");
        assertThat(auditRepository.findById(result.auditEventId()).orElseThrow().getPrincipalType())
                .isEqualTo(PrincipalType.PLATFORM_USER);
        verify(userRepository, never()).findById(SHARED_ID);
    }

    @Test
    void requestWithoutTypedActorCannotAssertAnIdentity() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        assertThatThrownBy(() -> AuthenticatedToolPrincipalFactory.interactiveType(SHARED_ID))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void legacyRecordIsReplayedForTheSameFactoryUserWithoutRunningAgain() throws Exception {
        bindRequestActor(AuthenticatedActorType.FACTORY_USER);
        ExecutionPrincipal factoryUser = principalFactory.create(
                AuthenticatedToolPrincipalFactory.interactiveType(SHARED_ID), FACTORY_ID, SHARED_ID,
                "factory_super_admin");

        ToolExecutionResult replay = gateway.execute(
                writeCommand(factoryUser, legacyParameters(), LEGACY_KEY, LEGACY_PROOF));

        assertThat(replay.status()).isEqualTo(ToolExecutionStatus.IDEMPOTENT_REPLAY);
        verify(writeExecutor, never()).execute(any(), anyMap());
        assertThat(idempotencyRepository.findAll().stream()
                .filter(row -> row.getIdempotencyKeyHash().equals(
                        ToolCommandDigest.persistentSecretFingerprint(LEGACY_KEY)))
                .count()).isEqualTo(1L);
    }

    @Test
    void untypedRowWrittenByAnOldSlotIsReplayedOnlyForTheFactoryUser() throws Exception {
        String key = "old-slot-" + UUID.randomUUID();
        String proof = "old-slot-proof-" + key;
        Map<String, Object> parameters = Map.of("name", "SKU-" + key);
        try (Connection connection = dataSource.getConnection()) {
            String audit = UUID.randomUUID().toString();
            insertAudit(connection, audit, "USER", String.valueOf(SHARED_ID));
            insertIdempotency(connection, UUID.randomUUID().toString(), "USER", String.valueOf(SHARED_ID),
                    ToolCommandDigest.persistentSecretFingerprint(key), writeDigest(parameters),
                    ToolCommandDigest.persistentSecretFingerprint(proof), audit);
        }
        bindRequestActor(AuthenticatedActorType.FACTORY_USER);
        ExecutionPrincipal factoryUser = principalFactory.create(
                AuthenticatedToolPrincipalFactory.interactiveType(SHARED_ID), FACTORY_ID, SHARED_ID,
                "factory_super_admin");

        ToolExecutionResult replay = gateway.execute(writeCommand(factoryUser, parameters, key, proof));

        assertThat(replay.status()).isEqualTo(ToolExecutionStatus.IDEMPOTENT_REPLAY);
        verify(writeExecutor, never()).execute(any(), anyMap());
    }

    private void bindRequestActor(AuthenticatedActorType type) {
        reset(userRepository);
        User factoryUser = new User();
        factoryUser.setId(SHARED_ID);
        factoryUser.setFactoryId(FACTORY_ID);
        factoryUser.setIsActive(true);
        factoryUser.setRoleCode("factory_super_admin");
        when(userRepository.findById(SHARED_ID)).thenReturn(Optional.of(factoryUser));
        MockHttpServletRequest request = new MockHttpServletRequest();
        String role = type == AuthenticatedActorType.PLATFORM_ADMIN ? "super_admin" : "factory_super_admin";
        String tokenFactory = type == AuthenticatedActorType.PLATFORM_ADMIN ? "PLATFORM" : FACTORY_ID;
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(type, SHARED_ID, tokenFactory, role));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    private static ToolExecutionCommand writeCommand(
            ExecutionPrincipal principal, Map<String, Object> parameters, String key, String proofToken) {
        ObjectMapper mapper = new ObjectMapper();
        String id = "b397-" + UUID.randomUUID();
        return new ToolExecutionCommand(id, id, id + "-trace", WRITE_TOOL, VERSION,
                mapper.valueToTree(parameters), principal, ToolExecutionSource.HTTP_CONTROLLER,
                ToolExecutionMode.EXECUTE, Optional.of(key),
                Optional.of(new ConfirmationProof(proofToken, writeDigest(parameters),
                        Instant.now().plusSeconds(120), "CANVAS_DIFF", "b397")),
                Optional.empty(), Instant.now().plusSeconds(60));
    }

    private static ToolExecutionCommand readCommand(ExecutionPrincipal principal) {
        String id = "b397-read-" + UUID.randomUUID();
        ObjectNode parameters = new ObjectMapper().createObjectNode();
        return new ToolExecutionCommand(id, id, id + "-trace", READ_TOOL, VERSION, parameters, principal,
                ToolExecutionSource.AI_INTENT_DISPATCH, ToolExecutionMode.EXECUTE, Optional.empty(),
                Optional.empty(), Optional.empty(), Instant.now().plusSeconds(60));
    }

    private static Map<String, Object> legacyParameters() {
        return Map.of("name", "SKU-LEGACY");
    }

    private static String writeDigest(Map<String, Object> parameters) {
        JsonNode node = new ObjectMapper().valueToTree(parameters);
        return ToolCommandDigest.commandDigest(FACTORY_ID, SHARED_ID, WRITE_TOOL, VERSION,
                ToolExecutionMode.EXECUTE, node);
    }

    private static ToolDescriptor writeDescriptor() {
        return new ToolDescriptor(WRITE_TOOL, ToolExecutor.ActionType.WRITE, ToolExecutor.RiskLevel.MEDIUM,
                Set.of("production:read_write"), Set.of(), Set.of(FactoryType.FACTORY), Set.of("product"),
                VERSION, false, ConfirmationPolicy.REQUIRED_FOR_EXECUTION, ApprovalPolicy.NOT_REQUIRED,
                IdempotencyPolicy.REQUIRED_FOR_EXECUTION, DataClassification.INTERNAL,
                Set.of(ToolExecutionSource.HTTP_CONTROLLER), ToolEgressPolicy.denyAll(),
                DescriptorProvenance.EXPLICIT);
    }

    private static ToolDescriptor readDescriptor() {
        return new ToolDescriptor(READ_TOOL, ToolExecutor.ActionType.READ, ToolExecutor.RiskLevel.LOW,
                Set.of("inventory:read"), Set.of(), Set.of(FactoryType.FACTORY), Set.of("inventory"),
                VERSION, false, ConfirmationPolicy.NOT_REQUIRED, ApprovalPolicy.NOT_REQUIRED,
                IdempotencyPolicy.NOT_REQUIRED, DataClassification.INTERNAL,
                Set.of(ToolExecutionSource.AI_INTENT_DISPATCH), ToolEgressPolicy.denyAll(),
                DescriptorProvenance.EXPLICIT);
    }

    private static void insertAudit(Connection connection, String id, String type, String principalId)
            throws Exception {
        try (var statement = connection.prepareStatement("INSERT INTO tool_execution_audit_events "
                + "(id, request_fingerprint, correlation_fingerprint, trace_fingerprint, tenant_id, business_type, "
                + "principal_type, principal_id, tool_name, descriptor_version, source, execution_mode, state, "
                + "outcome_status, result_code, started_at, completed_at) "
                + "VALUES (?, ?, ?, ?, ?, 'FACTORY', ?, ?, ?, ?, 'HTTP_CONTROLLER', 'EXECUTE', 'COMPLETED', "
                + "'SUCCEEDED', 'TOOL_SUCCEEDED', now(), now())")) {
            statement.setString(1, id);
            statement.setString(2, ToolCommandDigest.persistentSecretFingerprint("req-" + id));
            statement.setString(3, ToolCommandDigest.persistentSecretFingerprint("cor-" + id));
            statement.setString(4, ToolCommandDigest.persistentSecretFingerprint("tr-" + id));
            statement.setString(5, FACTORY_ID);
            statement.setString(6, type);
            statement.setString(7, principalId);
            statement.setString(8, WRITE_TOOL);
            statement.setString(9, VERSION);
            statement.executeUpdate();
        }
    }

    private static void insertIdempotency(Connection connection, String id, String type, String principalId,
            String keyHash, String commandDigest, String confirmationFingerprint, String auditId) throws Exception {
        try (var statement = connection.prepareStatement("INSERT INTO tool_execution_idempotency "
                + "(id, tenant_id, business_type, principal_type, principal_id, tool_name, descriptor_version, "
                + "idempotency_key_hash, command_digest, confirmation_fingerprint, state, outcome_status, "
                + "original_audit_event_id, result_code, created_at, updated_at, completed_at) "
                + "VALUES (?, ?, 'FACTORY', ?, ?, ?, ?, ?, ?, ?, 'SUCCEEDED', 'SUCCEEDED', ?, 'TOOL_SUCCEEDED', "
                + "now(), now(), now())")) {
            statement.setString(1, id);
            statement.setString(2, FACTORY_ID);
            statement.setString(3, type);
            statement.setString(4, principalId);
            statement.setString(5, WRITE_TOOL);
            statement.setString(6, VERSION);
            statement.setString(7, keyHash);
            statement.setString(8, commandDigest);
            statement.setString(9, confirmationFingerprint);
            statement.setString(10, auditId);
            statement.executeUpdate();
        }
    }

    private static Map<String, Long> typeCounts(Connection connection) throws Exception {
        Map<String, Long> counts = new java.util.TreeMap<>();
        for (String[] table : new String[][] {
                {"audit", "tool_execution_audit_events"}, {"idempotency", "tool_execution_idempotency"}}) {
            try (var statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT principal_type, count(*) FROM "
                         + table[1] + " GROUP BY principal_type")) {
                while (rows.next()) {
                    counts.put(table[0] + ":" + rows.getString(1), rows.getLong(2));
                }
            }
        }
        return counts;
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is required for the opt-in PG proof");
        }
        return value;
    }
}

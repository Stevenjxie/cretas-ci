package com.cretas.aims.security;

import com.cretas.aims.audit.PlatformDataAccessLogWriter;
import com.cretas.aims.dto.MobileDTO;
import com.cretas.aims.dto.user.UpdateMyProfileRequest;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.PlatformAdmin;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.Whitelist;
import com.cretas.aims.entity.auth.UserMenuPermission;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.entity.enums.PlatformRole;
import com.cretas.aims.entity.enums.WhitelistStatus;
import com.cretas.aims.entity.permission.PlatformRolePermission;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.EquipmentAlertRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.PlatformAdminRepository;
import com.cretas.aims.repository.ProductProcessWorkflowRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.SessionRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.WhitelistRepository;
import com.cretas.aims.repository.bom.BomRecipeItemRepository;
import com.cretas.aims.repository.bom.BomRecipeRepository;
import com.cretas.aims.repository.bom.BomVersionRepository;
import com.cretas.aims.repository.factory.FactoryMaterialRequisitionRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderRepository;
import com.cretas.aims.service.UserModuleAccessService;
import com.cretas.aims.service.UserService;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.mobile.MobileAuthService;
import com.cretas.aims.service.mobile.MobileBusinessService;
import com.cretas.aims.service.mobile.MobileDeviceService;
import com.cretas.aims.service.mobile.MobilePasswordService;
import com.cretas.aims.service.mobile.WebLoginSessionService;
import com.cretas.aims.service.platform.PlatformEmployeeModulePermissions;
import com.cretas.aims.service.platform.PlatformFactoryControlAuthority;
import com.cretas.aims.service.processsecret.ProcessSecretAccessService;
import com.cretas.aims.utils.ExcelUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.hibernate.boot.model.relational.Namespace;
import org.hibernate.boot.model.relational.Sequence;
import org.hibernate.mapping.Table;
import org.hibernate.tool.schema.spi.SchemaFilter;
import org.hibernate.tool.schema.spi.SchemaFilterProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** Real HTTP, effective permission resolution and PostgreSQL transactions against a disposable schema. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {AccountSecurityTomcatSupport.Harness.class, AccountSecurityPostgresContractTest.JpaHarness.class},
        properties = {
                "server.address=127.0.0.1",
                "cretas.jwt.secret=embedded-postgres-test-secret-0123456789-0123456789-0123456789",
                "spring.main.banner-mode=off",
                "spring.flyway.enabled=false",
                "spring.jpa.open-in-view=true",
                "spring.jpa.hibernate.ddl-auto=create"
        })
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@MockBean({
        WebLoginSessionService.class, SessionRepository.class, MobileDeviceService.class,
        MobileBusinessService.class, ProcessSecretAccessService.class, PlatformDataAccessLogWriter.class,
        PlatformFactoryControlAuthority.class, ExcelUtil.class, BomRecipeRepository.class,
        BomRecipeItemRepository.class, ProductProcessWorkflowRepository.class, BomVersionRepository.class,
        ProductionBatchRepository.class, ProductionPlanRepository.class, FactoryMaterialRequisitionRepository.class,
        PurchaseOrderRepository.class, EquipmentAlertRepository.class,
        // The shared Harness imports RequestAuditInterceptor (658d259f22); keep it in the real HTTP chain and
        // stub only its log sink, as the sibling AccountSecurityTomcatSupport does.
        com.cretas.aims.service.datacenter.OperationLogService.class
})
class AccountSecurityPostgresContractTest {
    private static final String SCHEMA = "account_security_" + UUID.randomUUID().toString().replace("-", "");
    private static final String JPA_APPLICATION = SCHEMA + "-jpa";
    private static final String PASSWORD = "Account-Test-123";
    private static final String NEW_PASSWORD = "Changed-Test-456";
    private static final String RECOVERY_PHONE = "15500000101";
    private static final String HR = "hr_admin";
    private static final String SUPERVISOR = "workshop_supervisor";
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @ImportAutoConfiguration({
            DataSourceAutoConfiguration.class, JdbcTemplateAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class, TransactionAutoConfiguration.class
    })
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({PermissionServiceImpl.class, PlatformEmployeeModulePermissions.class})
    static class JpaHarness {}

    /** Generate the mapped tables used here, avoiding unrelated legacy schema objects. */
    public static class AccountSchemaFilter implements SchemaFilterProvider {
        private static final Set<String> TABLES = Set.of("users", "factories", "platform_admins", "whitelists",
                "factory_module_configs", "platform_role_permissions", "user_menu_permissions");
        private static final SchemaFilter FILTER = new SchemaFilter() {
            @Override public boolean includeNamespace(Namespace namespace) { return true; }
            @Override public boolean includeTable(Table table) { return TABLES.contains(table.getName()); }
            @Override public boolean includeSequence(Sequence sequence) { return false; }
        };

        @Override public SchemaFilter getCreateFilter() { return FILTER; }
        @Override public SchemaFilter getDropFilter() { return FILTER; }
        @Override public SchemaFilter getTruncatorFilter() { return FILTER; }
        @Override public SchemaFilter getMigrateFilter() { return FILTER; }
        @Override public SchemaFilter getValidateFilter() { return FILTER; }
    }

    @MockBean FactoryConfigService factoryConfigService;
    @MockBean UserModuleAccessService userModuleAccessService;
    @MockBean DataScopeResolver dataScopeResolver;
    @Autowired FactoryRepository factories;
    @Autowired UserRepository users;
    @Autowired WhitelistRepository whitelist;
    @Autowired PlatformAdminRepository admins;
    @Autowired UserService userService;
    @Autowired MobileAuthService authService;
    @Autowired MobilePasswordService passwordService;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired EntityManager entityManager;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @LocalServerPort int port;

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) throws Exception {
        try (Connection connection = connect("account-security-setup");
             Statement statement = connection.createStatement()) {
            assertThat(connection.getMetaData().getDatabaseProductName()).isEqualTo("PostgreSQL");
            statement.execute("CREATE SCHEMA " + SCHEMA);
        }
        registry.add("spring.datasource.url", () -> url(JPA_APPLICATION));
        registry.add("spring.datasource.username", AccountSecurityPostgresContractTest::pgUser);
        registry.add("spring.datasource.password", AccountSecurityPostgresContractTest::pgPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.hbm2ddl.schema_filter_provider",
                () -> AccountSchemaFilter.class.getName());
    }

    @AfterAll
    static void dropSchema() throws Exception {
        try (Connection connection = connect("account-security-teardown");
             Statement statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        }
    }

    @BeforeEach
    void fixtures() {
        jdbc.execute("""
                TRUNCATE whitelists, user_menu_permissions, factory_module_configs,
                         platform_role_permissions, platform_admins, users, factories
                """);
        factories.saveAndFlush(factory("F001"));
        factories.saveAndFlush(factory("F002"));
        var tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            entityManager.persist(PlatformRolePermission.builder().roleCode(HR).moduleCode("hr")
                    .permissionLevel("rw").build());
            entityManager.persist(PlatformRolePermission.builder().roleCode(SUPERVISOR).moduleCode("hr")
                    .permissionLevel("r").build());
        });
        when(factoryConfigService.isModuleEnabled(anyString(), anyString())).thenReturn(true);
        when(userModuleAccessService.canAccessModule(any(), anyString())).thenReturn(true);
        when(dataScopeResolver.resolve(anyLong())).thenReturn(DataScopeContext.builder()
                .factoryId("F001").scope(com.cretas.aims.entity.enums.DataScope.ALL).build());
    }

    private enum Operation {
        EMPLOYEE_CODE("PUT", "/employee-code?employeeCode=043", null, "employee_code", "043", true),
        PROFILE("PUT", "", Map.of("department", "包装"), "department", "包装", true),
        ACTIVATE("POST", "/activate", null, "is_active", true, false),
        DEACTIVATE("POST", "/deactivate", null, "is_active", false, true);

        final String method;
        final String suffix;
        final Map<String, ?> payload;
        final String column;
        final Object value;
        final boolean initiallyActive;

        Operation(String method, String suffix, Map<String, ?> payload, String column, Object value,
                  boolean initiallyActive) {
            this.method = method;
            this.suffix = suffix;
            this.payload = payload;
            this.column = column;
            this.value = value;
            this.initiallyActive = initiallyActive;
        }
    }

    private enum PermissionChange {
        UNCHANGED, DEMOTED, FACTORY_GRANT, PERSONAL_GRANT, PERSONAL_REVOKED
    }

    static Stream<Arguments> operationCases() {
        return Arrays.stream(Operation.values()).flatMap(operation ->
                Arrays.stream(PermissionChange.values()).map(change ->
                        Arguments.of(operation, change)));
    }

    @ParameterizedTest
    @MethodSource("operationCases")
    void httpWritesUseEffectivePermissionAfterFactoryLock(Operation operation, PermissionChange change) throws Exception {
        User caller = account("F001", "hr", HR, true);
        User target = account("F001", "worker", "operator", operation.initiallyActive);
        String token = login("hr").data().path("token").asText();
        Map<String, Object> before = row(target.getId());
        if (change == PermissionChange.FACTORY_GRANT) {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> entityManager.persist(
                    FactoryModuleConfig.builder().factoryId("F001").moduleCode("hr")
                            .roleModuleOverride(Map.of(SUPERVISOR, Map.of("hr", "r"))).build()));
        }
        if (change == PermissionChange.PERSONAL_GRANT || change == PermissionChange.PERSONAL_REVOKED) {
            grantPersonalHr(caller.getId());
        }

        Reply result = whileFactoryLocked(() -> send(operation.method,
                "/F001/users/" + target.getId() + operation.suffix, token, operation.payload), connection -> {
            switch (change) {
                case DEMOTED, PERSONAL_GRANT ->
                        update(connection, "UPDATE users SET role_code = ? WHERE id = ?", SUPERVISOR, caller.getId());
                case FACTORY_GRANT -> {
                    update(connection, "UPDATE users SET role_code = ? WHERE id = ?", SUPERVISOR, caller.getId());
                    update(connection, """
                            UPDATE factory_module_configs SET role_module_override = CAST(? AS jsonb)
                            WHERE factory_id = 'F001' AND module_code = 'hr'
                            """, """
                            {"workshop_supervisor":{"hr":"rw"}}
                            """);
                }
                case PERSONAL_REVOKED -> update(connection, """
                        UPDATE user_menu_permissions SET grant_type = 'REVOKE'
                        WHERE factory_id = 'F001' AND user_id = ? AND menu_code = ?
                        """, caller.getId().toString(), "platform.module.hr.write");
                case UNCHANGED -> { }
            }
        });

        boolean denied = change == PermissionChange.DEMOTED || change == PermissionChange.PERSONAL_REVOKED;
        Map<String, Object> after = row(target.getId());
        assertThat(result.status()).as(result.raw()).isEqualTo(denied ? 403 : 200);
        if (denied) {
            assertThat(result.body().path("errorCode").asText()).isEqualTo("FACTORY_USER_MANAGEMENT_FORBIDDEN");
            assertThat(after).as("no committed write, including the PostgreSQL row version").isEqualTo(before);
        } else {
            assertThat(after.get(operation.column)).isEqualTo(operation.value);
            assertThat(after.get("row_version")).isNotEqualTo(before.get("row_version"));
        }
    }

    private enum SelfWrite { LOGIN, PROFILE, CHANGE_PASSWORD, RECOVER_PASSWORD }

    @ParameterizedTest
    @EnumSource(SelfWrite.class)
    void staleManagedUserCannotOverwriteCommittedRoleOrActivation(SelfWrite write) throws Exception {
        User manager = account("F001", "manager", "factory_super_admin", true);
        User caller = account("F001", "hr", HR, true);
        User target = account("F001", "worker", "operator", true);
        String managerToken = login(manager.getUsername()).data().path("token").asText();
        String callerToken = login(caller.getUsername()).data().path("token").asText();
        String resetToken = write == SelfWrite.RECOVER_PASSWORD ? issueRecoveryToken() : null;
        LocalDateTime previousLogin = users.findById(caller.getId()).orElseThrow().getLastLogin();
        assertThat(previousLogin).isNotNull();
        Map<String, Object> targetBefore = row(target.getId());

        // B's transaction caches HR, then waits synchronously for A's two management requests to commit.
        String attemptToken = new TransactionTemplate(transactionManager).execute(status -> {
            User cached = users.findById(caller.getId()).orElseThrow();
            assertThat(entityManager.contains(cached)).isTrue();
            assertThat(cached.getRoleCode()).isEqualTo(HR);
            assertThat(cached.getIsActive()).isTrue();
            assertThat(send("PUT", "/F001/users/" + caller.getId() + "/role?newRole=" + SUPERVISOR,
                    managerToken, null).status()).isEqualTo(200);
            if (write != SelfWrite.RECOVER_PASSWORD) {
                assertThat(send("POST", "/F001/users/" + caller.getId() + "/deactivate",
                        managerToken, null).status()).isEqualTo(200);
            }
            assertThat(users.findById(caller.getId()).orElseThrow()).isSameAs(cached);
            assertThat(cached.getRoleCode()).isEqualTo(HR);
            assertThat(cached.getIsActive()).isTrue();
            switch (write) {
                case LOGIN -> {
                    var login = authService.unifiedLogin(new MobileDTO.LoginRequest(
                            caller.getUsername(), PASSWORD, "F001", null));
                    assertThat(login.getLastLoginTime()).isAfter(previousLogin);
                    return login.getToken();
                }
                case PROFILE -> {
                    var request = new UpdateMyProfileRequest();
                    request.setFullName("Updated Profile");
                    userService.updateMyProfile("F001", caller.getId(), request);
                }
                case CHANGE_PASSWORD -> passwordService.changePassword(caller.getId(), PASSWORD, NEW_PASSWORD);
                case RECOVER_PASSWORD -> {
                    var request = new MobileDTO.ForgotPasswordRequest();
                    request.setPhoneNumber(cached.getPhone());
                    request.setResetToken(resetToken);
                    request.setNewPassword(NEW_PASSWORD);
                    assertThat(passwordService.forgotPassword(request).getSuccess()).isTrue();
                }
            }
            return callerToken;
        });

        User current = users.findById(caller.getId()).orElseThrow();
        assertThat(current.getRoleCode()).isEqualTo(SUPERVISOR);
        assertThat(current.getIsActive()).isEqualTo(write == SelfWrite.RECOVER_PASSWORD);
        switch (write) {
            case LOGIN -> assertThat(current.getLastLogin()).isAfter(previousLogin);
            case PROFILE -> assertThat(current.getFullName()).isEqualTo("Updated Profile");
            case CHANGE_PASSWORD, RECOVER_PASSWORD ->
                    assertThat(passwordEncoder.matches(NEW_PASSWORD, current.getPasswordHash())).isTrue();
        }
        if (write == SelfWrite.RECOVER_PASSWORD) {
            attemptToken = login("hr", NEW_PASSWORD).data().path("token").asText();
        }
        Reply denied = send("PUT", "/F001/users/" + target.getId() + "/employee-code?employeeCode=043",
                attemptToken, null);
        assertThat(denied.status()).as(denied.raw()).isEqualTo(write == SelfWrite.RECOVER_PASSWORD ? 403 : 401);
        assertThat(row(target.getId())).isEqualTo(targetBefore);
    }

    @Test
    void platformLoginUpdatesTimestampThroughTheRealRepository() {
        PlatformAdmin admin = admins.saveAndFlush(PlatformAdmin.builder().username("platform-login")
                .realName("Platform Login").platformRole(PlatformRole.super_admin)
                .passwordHash(passwordEncoder.encode(PASSWORD)).build());
        assertThat(admin.getLastLoginAt()).isNull();
        Reply login = login(admin.getUsername());
        assertThat(login.data().path("actorType").asText()).isEqualTo("PLATFORM_ADMIN");
        assertThat(login.data().path("lastLoginTime").asText()).isNotBlank();
        assertThat(admins.findById(admin.getId()).orElseThrow().getLastLoginAt()).isNotNull();
    }

    @Test
    void cleanupWaitsForFactoryLockAndDeletesOnlyOldDeletedRowsInThatFactory() throws Exception {
        User caller = account("F001", "hr", HR, true);
        User otherAdmin = account("F002", "other-hr", HR, true);
        var own = invitation("F001", caller.getId(), "15500000001", WhitelistStatus.DELETED, 60);
        var recent = invitation("F001", caller.getId(), "15500000002", WhitelistStatus.DELETED, 1);
        var active = invitation("F001", caller.getId(), "15500000003", WhitelistStatus.ACTIVE, 60);
        var other = invitation("F002", otherAdmin.getId(), "15500000004", WhitelistStatus.DELETED, 60);
        String token = login("hr").data().path("token").asText();
        assertThat(invitationCount("F001")).isEqualTo(3);
        assertThat(invitationCount("F002")).isEqualTo(1);

        Reply result = whileFactoryLocked(() -> send("DELETE", "/F001/whitelist/cleanup?daysOld=30", token, null),
                connection -> { });

        assertThat(result.status()).as(result.raw()).isEqualTo(200);
        assertThat(result.data().asInt()).isEqualTo(1);
        assertThat(invitationCount("F001")).isEqualTo(2);
        assertThat(invitationCount("F002")).isEqualTo(1);
        assertThat(whitelist.findById(own.getId())).isEmpty();
        for (Whitelist retained : new Whitelist[]{recent, active, other}) {
            assertThat(whitelist.findById(retained.getId())).isPresent();
        }
    }

    @Test
    void cleanupRefusesAnHrCallerDemotedWhileWaitingForTheLock() throws Exception {
        User caller = account("F001", "hr", HR, true);
        Whitelist own = invitation("F001", caller.getId(), "15500000001", WhitelistStatus.DELETED, 60);
        String token = login("hr").data().path("token").asText();
        assertThat(invitationCount("F001")).isEqualTo(1);

        Reply result = whileFactoryLocked(() -> send("DELETE", "/F001/whitelist/cleanup?daysOld=30", token, null),
                connection -> update(connection, "UPDATE users SET role_code = ? WHERE id = ?",
                        SUPERVISOR, caller.getId()));

        assertThat(result.status()).as(result.raw()).isEqualTo(403);
        assertThat(invitationCount("F001")).isEqualTo(1);
        assertThat(whitelist.findById(own.getId())).isPresent();
    }

    private Reply whileFactoryLocked(Callable<Reply> request, SqlChange change) throws Exception {
        try (var executor = Executors.newSingleThreadExecutor();
             Connection locker = connect("account-security-locker")) {
            locker.setAutoCommit(false);
            try (Statement lock = locker.createStatement()) {
                lock.execute("SELECT pg_advisory_xact_lock(hashtextextended('user-reporting:F001', 0))");
            }
            var reply = executor.submit(request);
            awaitAdvisoryWait();
            assertThat(reply.isDone()).isFalse();
            change.apply(locker);
            locker.commit();
            return reply.get(15, TimeUnit.SECONDS);
        }
    }

    private void awaitAdvisoryWait() throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            Boolean waiting = jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                        WHERE application_name = ?
                          AND wait_event_type = 'Lock' AND wait_event = 'advisory')
                    """, Boolean.class, JPA_APPLICATION);
            if (Boolean.TRUE.equals(waiting)) return;
            Thread.sleep(25);
        }
        throw new AssertionError("Tomcat request did not reach the PostgreSQL factory lock");
    }

    @FunctionalInterface
    private interface SqlChange {
        void apply(Connection connection) throws Exception;
    }

    private void update(Connection connection, String sql, Object... arguments) throws Exception {
        try (var statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < arguments.length; index++) {
                statement.setObject(index + 1, arguments[index]);
            }
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }

    private void grantPersonalHr(long id) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            for (String action : new String[]{"read", "write"}) {
                UserMenuPermission grant = new UserMenuPermission();
                grant.setFactoryId("F001");
                grant.setUserId(Long.toString(id));
                grant.setMenuCode("platform.module.hr." + action);
                grant.setGrantedBy("PLATFORM_ADMIN:1");
                grant.setGrantType(UserMenuPermission.GrantType.GRANT);
                entityManager.persist(grant);
            }
        });
    }

    private User account(String factoryId, String username, String role, boolean active) {
        User user = new User();
        user.setFactoryId(factoryId);
        user.setUsername(username);
        user.setPasswordHash(passwordEncoder.encode(PASSWORD));
        user.setRoleCode(role);
        user.setIsActive(active);
        user.setEmployeeCode(role.equals("operator") ? "042" : null);
        if ("hr".equals(username)) user.setPhone(RECOVERY_PHONE);
        return users.saveAndFlush(user);
    }

    private String issueRecoveryToken() {
        Reply sent = send("POST", "/auth/send-verification-code", null,
                Map.of("phoneNumber", RECOVERY_PHONE, "verificationType", "password_reset", "factoryId", "F001"));
        assertThat(sent.status()).as(sent.raw()).isEqualTo(200);
        var target = AopTestUtils.getUltimateTargetObject(passwordService);
        var codes = (Map<?, ?>) ReflectionTestUtils.getField(target, "verificationCodes");
        Object entry = codes.get("password_reset|" + RECOVERY_PHONE);
        assertThat(entry).isNotNull();
        String code = (String) ReflectionTestUtils.getField(entry, "code");
        Reply verified = send("POST", "/auth/verify-reset-code", null,
                Map.of("phoneNumber", RECOVERY_PHONE, "verificationCode", code));
        assertThat(verified.status()).as(verified.raw()).isEqualTo(200);
        String token = verified.data().path("resetToken").asText();
        assertThat(token).isNotBlank();
        return token;
    }

    private static Factory factory(String id) {
        Factory factory = new Factory();
        factory.setId(id);
        factory.setName(id);
        factory.setType(FactoryType.FACTORY);
        factory.setLevel(0);
        factory.setIsActive(true);
        factory.setManuallyVerified(false);
        factory.setAiWeeklyQuota(20);
        return factory;
    }

    private Whitelist invitation(String factoryId, Long addedBy, String phone, WhitelistStatus status, int age) {
        Whitelist row = whitelist.saveAndFlush(Whitelist.builder().factoryId(factoryId).phoneNumber(phone)
                .addedBy(addedBy).status(status).build());
        assertThat(jdbc.update("UPDATE whitelists SET updated_at = ? WHERE id = ?",
                LocalDateTime.now().minusDays(age), row.getId())).isEqualTo(1);
        return row;
    }

    private int invitationCount(String factoryId) {
        return jdbc.queryForObject("SELECT count(*) FROM whitelists WHERE factory_id = ?", Integer.class, factoryId);
    }

    private Map<String, Object> row(Long id) {
        return jdbc.queryForMap("SELECT employee_code, department, is_active, xmin::text AS row_version FROM users WHERE id = ?", id);
    }

    private Reply login(String username) {
        return login(username, PASSWORD);
    }

    private Reply login(String username, String password) {
        Reply reply = send("POST", "/auth/unified-login", null,
                Map.of("factoryId", "F001", "username", username, "password", password));
        assertThat(reply.status()).as("login status for %s", username).isEqualTo(200);
        assertThat(reply.data().path("token").asText()).isNotBlank();
        return reply;
    }

    private record Reply(int status, JsonNode body, String raw) {
        JsonNode data() { return body.path("data"); }
    }

    private Reply send(String method, String path, String token, Map<String, ?> body) {
        try {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/mobile" + path))
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/json")
                    .header("X-Client-Type", "mobile")
                    .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            if (token != null) request.header("Authorization", "Bearer " + token);
            var response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Reply(response.statusCode(), json.readTree(response.body()), response.body());
        } catch (Exception failure) {
            throw new AssertionError("HTTP request failed: " + method + " " + path, failure);
        }
    }

    private static Connection connect(String applicationName) throws Exception {
        return DriverManager.getConnection(url(applicationName), pgUser(), pgPassword());
    }

    private static String url(String applicationName) {
        return DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"))
                + "?currentSchema=" + SCHEMA + "&stringtype=unspecified&ApplicationName=" + applicationName;
    }

    private static String pgUser() {
        return System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci");
    }

    private static String pgPassword() {
        return System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
    }
}

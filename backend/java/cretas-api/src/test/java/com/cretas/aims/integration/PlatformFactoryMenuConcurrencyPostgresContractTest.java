package com.cretas.aims.integration;

import com.cretas.aims.entity.FactoryFeatureConfig;
import com.cretas.aims.repository.FactoryFeatureConfigRepository;
import com.cretas.aims.service.platform.FactoryFeatureMenuWriteLock;
import com.cretas.aims.service.platform.PlatformFactoryMenuService;
import com.cretas.aims.controller.FeatureConfigController;
import com.cretas.aims.controller.WarehouseLayoutController;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.service.warehouse.WarehouseLocationCatalog;
import com.cretas.aims.ai.client.PythonLLMClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.cretas.aims.service.module.ModuleSwitchService;
import com.cretas.aims.service.module.ModuleSwitchLayers;
import com.cretas.aims.service.FactoryService;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.utils.JwtUtil;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.context.annotation.Import;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/** Real PostgreSQL proof that the parent factory lock serializes JSON read-before-write operations. */
@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=create", "spring.flyway.enabled=false", "cretas.platform.factory-assembly.enabled=true"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EntityScan("com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
@Import({FactoryFeatureMenuWriteLock.class, PlatformFactoryMenuService.class, FeatureConfigController.class, ModuleSwitchService.class,
        WarehouseLayoutController.class, WarehouseLocationCatalog.class, ObjectMapper.class,
        com.cretas.aims.service.secrecy.FactorySecrecyConfig.class})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@org.springframework.transaction.annotation.Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
class PlatformFactoryMenuConcurrencyPostgresContractTest {
    private static final String SCHEMA = "platform_menu_" + UUID.randomUUID().toString().replace("-", "");

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired PlatformFactoryMenuService menuService;
    @Autowired FeatureConfigController legacyController;
    @Autowired WarehouseLayoutController warehouseLayout;
    @MockBean PythonLLMClient visionClient;
    @Autowired ModuleSwitchService moduleSwitch;
    @SpyBean FactoryFeatureMenuWriteLock lock;
    @Autowired FactoryFeatureConfigRepository features;
    @MockBean FactoryService factoryService;
    @MockBean JwtUtil jwtUtil;
    @MockBean FactoryConfigService factoryConfigService;
    /** P10: FeatureConfigController 的只读外部软件授权行; 本测试只走 update(), 不读它。 */
    @MockBean com.cretas.aims.service.integration.ExternalIntegrationService externalIntegrations;
    /** B355-S1B: FeatureConfigController 的只读上传入口开关行; 本测试只走 update(), 不读它。 */
    @MockBean com.cretas.aims.service.canvas.ThresholdResolverService thresholds;

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(required("CRETAS_WORKFLOW_PG_URL"));
        createSchema(url);
        registry.add("spring.datasource.url", () -> url + (url.contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA);
        registry.add("spring.datasource.username", () -> required("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @AfterAll
    static void dropSchema() {
        String raw = System.getenv("CRETAS_WORKFLOW_PG_URL");
        if (raw == null || raw.isBlank()) return;
        try (Connection c = DriverManager.getConnection(DisposablePostgresTargetGuard.requireSafeUrl(raw),
                required("CRETAS_WORKFLOW_PG_USER"), System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
             Statement s = c.createStatement()) {
            s.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Test
    void parentLockSerializesMenuAndLegacyJsonWritersAndAliasPersists() throws Exception {
        String factory = "PM-" + UUID.randomUUID().toString().substring(0, 8);
        seed(factory);
        when(factoryService.getFactoryById(factory)).thenReturn(com.cretas.aims.dto.platform.FactoryDTO.builder()
                .id(factory).name(factory).type("FACTORY").build());
        CountDownLatch firstLocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch secondAttempted = new CountDownLatch(1);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(invocation -> {
            int attempt = attempts.incrementAndGet();
            if (attempt == 2) secondAttempted.countDown();
            Object result = invocation.callRealMethod();
            if (attempt == 1) {
                firstLocked.countDown();
                if (!release.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("release timeout");
            }
            return result;
        }).when(org.springframework.test.util.AopTestUtils.<FactoryFeatureMenuWriteLock>getUltimateTargetObject(lock)).lock(factory);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                menuService.update(factory, "procurement",
                        new com.cretas.aims.dto.platform.PlatformFactoryMenuDTO.Update(true, java.util.List.of("/procurement/orders")));
                return null;
            }));
            assertThat(firstLocked.await(10, TimeUnit.SECONDS)).isTrue();
            var second = pool.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                // The legacy endpoint replaces non-menu config; its normal UI
                // payload includes the unchanged ordinary fields as well.
                legacyController.update(factory, "procurement", Map.of("enabledForReports", true, "unrelated", "keep"));
                return null;
            }));
            assertThat(secondAttempted.await(10, TimeUnit.SECONDS)).isTrue();
            org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.TimeoutException.class,
                    () -> second.get(250, TimeUnit.MILLISECONDS));
            assertThat(second.isDone()).isFalse();
            release.countDown();
            first.get(20, TimeUnit.SECONDS);
            second.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        Map<String, Object> config = features.findByFactoryIdAndModuleIdAndDeletedAtIsNull(factory, "procurement")
                .orElseThrow().getConfig();
        assertThat(config).containsEntry("menuVisible", true).containsEntry("enabledForReports", true)
                .containsEntry("unrelated", "keep");
    }

    @Test
    void frontendOnlyModuleSwitchAndMenuSaveSerializeInReverseOrder() throws Exception {
        String factory = "PM-" + UUID.randomUUID().toString().substring(0, 8);
        seedModule(factory, "smartbi", true);
        when(factoryService.getFactoryById(factory)).thenReturn(com.cretas.aims.dto.platform.FactoryDTO.builder()
                .id(factory).name(factory).type("FACTORY").build());
        CountDownLatch firstLocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch secondAttempted = new CountDownLatch(1);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(invocation -> {
            int attempt = attempts.incrementAndGet();
            if (attempt == 2) secondAttempted.countDown();
            Object result = invocation.callRealMethod();
            if (attempt == 1) {
                firstLocked.countDown();
                if (!release.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("release timeout");
            }
            return result;
        }).when(org.springframework.test.util.AopTestUtils.<FactoryFeatureMenuWriteLock>getUltimateTargetObject(lock)).lock(factory);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                moduleSwitch.switchModule(factory, "smartbi", false, ModuleSwitchLayers.FRONTEND_ONLY, 7L);
                return null;
            }));
            assertThat(firstLocked.await(10, TimeUnit.SECONDS)).isTrue();
            var second = pool.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                menuService.update(factory, "analytics",
                        new com.cretas.aims.dto.platform.PlatformFactoryMenuDTO.Update(true, java.util.List.of("/analytics/overview")));
                return null;
            }));
            assertThat(secondAttempted.await(10, TimeUnit.SECONDS)).isTrue();
            org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.TimeoutException.class,
                    () -> second.get(250, TimeUnit.MILLISECONDS));
            assertThat(second.isDone()).isFalse();
            release.countDown();
            first.get(20, TimeUnit.SECONDS);
            second.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        FactoryFeatureConfig row = features.findByFactoryIdAndModuleIdAndDeletedAtIsNull(factory, "smartbi").orElseThrow();
        assertThat(row.getEnabled()).isFalse();
        assertThat(row.getConfig()).containsEntry("menuVisible", true).containsEntry("showInSidebar", true)
                .containsEntry("unrelated", "keep");
    }

    private void seed(String factory) {
        seedModule(factory, "procurement", true);
    }

    /**
     * FACTORY-TAIL-REBASE-1202: 库位布局已存在 (version=1) 时两人都拿着 version=1 同时保存。
     * 先到者提交前, 后到者在工厂行锁上真等待 (pg_blocking_pids 读数); 放行后后到者拿到 409 + 刷新提示,
     * 库里留下先到者的内容、version=2, 不丢更新。再用旧版本保存仍 409, 用新版本保存才成功。
     */
    @Test
    void staleConcurrentEditorOnExistingLayoutGets409WithHintAndNoUpdateIsLost() throws Exception {
        String factory = "WL-" + UUID.randomUUID().toString().substring(0, 8);
        new TransactionTemplate(transactions).executeWithoutResult(status -> jdbc.update(
                "INSERT INTO factories (id,name,type,level,is_active,manually_verified,ai_weekly_quota,created_at,updated_at) VALUES (?,?,?,0,TRUE,FALSE,20,NOW(),NOW())",
                factory, "QA-Warehouse-Layout-Existing", "FACTORY"));
        assertThat(warehouseLayout.saveLayout(factory, Map.of("expectedVersion", 0,
                "zones", List.of(Map.of("id", "QA-BASE", "prefix", "AA")))).getData()).containsEntry("version", 1L);
        assertThat(((Number) warehouseLayout.getLayout(factory).getData().get("version")).longValue()).isEqualTo(1L);

        var firstSaved = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var firstPid = new java.util.concurrent.CompletableFuture<Integer>();
        var secondPid = new java.util.concurrent.CompletableFuture<Integer>();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                warehouseLayout.saveLayout(factory, Map.of("expectedVersion", 1,
                        "zones", List.of(Map.of("id", "QA-FIRST", "prefix", "AA"))));
                firstPid.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                firstSaved.countDown();
                try {
                    if (!releaseFirst.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("release timeout");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }));
            try {
                assertThat(firstSaved.await(10, TimeUnit.SECONDS)).isTrue();
                var second = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                    secondPid.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    BusinessException rejected = org.junit.jupiter.api.Assertions.assertThrows(BusinessException.class,
                            () -> warehouseLayout.saveLayout(factory, Map.of("expectedVersion", 1,
                                    "zones", List.of(Map.of("id", "QA-SECOND", "prefix", "BB")))));
                    // 内层 @Transactional 已标记回滚; 外层本地回滚, 不当作提交失败。
                    status.setRollbackOnly();
                    return rejected;
                }));
                int blocker = firstPid.get(10, TimeUnit.SECONDS);
                int waiter = secondPid.get(10, TimeUnit.SECONDS);
                boolean blocked = false;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!blocked && System.nanoTime() < deadline) {
                    blocked = Boolean.TRUE.equals(jdbc.queryForObject(
                            "SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class, blocker, waiter));
                    if (!blocked) Thread.sleep(25);
                }
                assertThat(blocked).as("PostgreSQL 观察到后到的保存在等先到者释放工厂行锁").isTrue();
                releaseFirst.countDown();
                first.get(20, TimeUnit.SECONDS);
                BusinessException conflict = second.get(20, TimeUnit.SECONDS);
                assertThat(conflict.getCode()).isEqualTo(409);
                assertThat(conflict.getErrorCode()).isEqualTo("WAREHOUSE_LAYOUT_VERSION_CONFLICT");
                assertThat(conflict.getActionHint()).isNotBlank();
            } finally {
                releaseFirst.countDown();
            }
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM factory_feature_config WHERE factory_id = ? AND module_id = ?",
                Integer.class, factory, WarehouseLocationCatalog.MODULE_ID)).isEqualTo(1);
        Map<String, Object> afterRace = warehouseLayout.getLayout(factory).getData();
        assertThat(((Number) afterRace.get("version")).longValue()).isEqualTo(2L);
        assertThat(afterRace).containsEntry("zones", List.of(Map.of("id", "QA-FIRST", "prefix", "AA")))
                .doesNotContainKey("expectedVersion");

        BusinessException stale = org.junit.jupiter.api.Assertions.assertThrows(BusinessException.class,
                () -> warehouseLayout.saveLayout(factory, Map.of("expectedVersion", 1,
                        "zones", List.of(Map.of("id", "QA-STALE", "prefix", "CC")))));
        assertThat(stale.getCode()).isEqualTo(409);
        assertThat(stale.getActionHint()).isNotBlank();
        assertThat(warehouseLayout.saveLayout(factory, Map.of("expectedVersion", 2,
                "zones", List.of(Map.of("id", "QA-FRESH", "prefix", "DD")))).getData()).containsEntry("version", 3L);
        Map<String, Object> afterFresh = warehouseLayout.getLayout(factory).getData();
        assertThat(((Number) afterFresh.get("version")).longValue()).isEqualTo(3L);
        assertThat(afterFresh).containsEntry("zones", List.of(Map.of("id", "QA-FRESH", "prefix", "DD")));
    }

    @Test
    void competingFirstLayoutSavesWaitAndOnlyOneCreatesTheRow() throws Exception {
        String factory = "F006";
        new TransactionTemplate(transactions).executeWithoutResult(status -> jdbc.update(
                "INSERT INTO factories (id,name,type,level,is_active,manually_verified,ai_weekly_quota,created_at,updated_at) VALUES (?,?,?,0,TRUE,FALSE,20,NOW(),NOW())",
                factory, "QA-Warehouse-Layout", "FACTORY"));
        assertThat(warehouseLayout.getLayout(factory).getData()).containsEntry("version", 0L);

        var firstSaved = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var secondAtLock = new CountDownLatch(1);
        var lockTarget = org.springframework.test.util.AopTestUtils
                .<FactoryFeatureMenuWriteLock>getUltimateTargetObject(lock);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(call -> {
            if (attempts.incrementAndGet() == 2) secondAtLock.countDown();
            return call.callRealMethod();
        }).when(lockTarget).lock(factory);

        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                warehouseLayout.saveLayout(factory, Map.of("expectedVersion", 0,
                        "zones", List.of(Map.of("id", "QA-FIRST", "prefix", "AA"))));
                firstSaved.countDown();
                try {
                    if (!releaseFirst.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("release timeout");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }));
            try {
                assertThat(firstSaved.await(10, TimeUnit.SECONDS)).isTrue();
                var second = executor.submit(() -> org.junit.jupiter.api.Assertions.assertThrows(BusinessException.class,
                        () -> warehouseLayout.saveLayout(factory, Map.of("expectedVersion", 0,
                                "zones", List.of(Map.of("id", "QA-SECOND", "prefix", "BB"))))));
                assertThat(secondAtLock.await(10, TimeUnit.SECONDS)).isTrue();
                org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.TimeoutException.class,
                        () -> second.get(250, TimeUnit.MILLISECONDS));
                releaseFirst.countDown();
                first.get(20, TimeUnit.SECONDS);
                assertThat(second.get(20, TimeUnit.SECONDS).getErrorCode()).isEqualTo("WAREHOUSE_LAYOUT_VERSION_CONFLICT");
            } finally {
                releaseFirst.countDown();
            }
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM factory_feature_config WHERE factory_id = ? AND module_id = ?",
                Integer.class, factory, WarehouseLocationCatalog.MODULE_ID)).isEqualTo(1);
        assertThat(warehouseLayout.getLayout(factory).getData())
                .containsEntry("zones", List.of(Map.of("id", "QA-FIRST", "prefix", "AA")));
    }

    @Test
    void absentLongWebModulePersistsThroughBoundedAliasWithoutChangingDefaultEnablement() {
        String factory = "PM-" + UUID.randomUUID().toString().substring(0, 8);
        new TransactionTemplate(transactions).executeWithoutResult(status -> jdbc.update(
                "INSERT INTO factories (id,name,type,level,is_active,manually_verified,ai_weekly_quota,created_at,updated_at) VALUES (?,?,?,0,TRUE,FALSE,20,NOW(),NOW())",
                factory, factory, "FACTORY"));
        when(factoryService.getFactoryById(factory)).thenReturn(com.cretas.aims.dto.platform.FactoryDTO.builder()
                .id(factory).name(factory).type("FACTORY").build());
        menuService.update(factory, "procurement",
                new com.cretas.aims.dto.platform.PlatformFactoryMenuDTO.Update(false, java.util.List.of()));
        FactoryFeatureConfig row = features.findByFactoryIdAndModuleIdAndDeletedAtIsNull(factory, "procurement").orElseThrow();
        assertThat(row.getEnabled()).isTrue();
        assertThat(row.getConfig()).containsEntry("menuVisible", false);
    }

    private void seedModule(String factory, String module, boolean enabled) {
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            jdbc.update("INSERT INTO factories (id,name,type,level,is_active,manually_verified,ai_weekly_quota,created_at,updated_at) VALUES (?,?,?,0,TRUE,FALSE,20,NOW(),NOW())", factory, factory, "FACTORY");
            jdbc.update("INSERT INTO factory_feature_config (factory_id,module_id,module_name,enabled,config,created_at,updated_at) VALUES (?,?,?, ?,?::jsonb,NOW(),NOW())", factory, module, module, enabled, "{\"enabledForReports\":false,\"unrelated\":\"keep\"}");
        });
    }

    private static void createSchema(String url) {
        try (Connection c = DriverManager.getConnection(url, required("CRETAS_WORKFLOW_PG_USER"), System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "")); Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA IF NOT EXISTS " + SCHEMA);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException(name + " must be set");
        return value;
    }
}

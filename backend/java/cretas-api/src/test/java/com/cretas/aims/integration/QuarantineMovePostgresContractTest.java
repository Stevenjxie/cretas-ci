package com.cretas.aims.integration;

import com.cretas.aims.blueprint.interview.FactoryBuildQuarantineStep;
import com.cretas.aims.controller.PlatformAssemblyInterviewController.ApplyAIInitRequest;
import com.cretas.aims.controller.PlatformAssemblyInterviewController.ApplyAIInitResult;
import com.cretas.aims.controller.PlatformAssemblyInterviewController.PlannedChange;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.InventoryOwnership;
import com.cretas.aims.entity.enums.TransferItemType;
import com.cretas.aims.entity.enums.TransferStatus;
import com.cretas.aims.entity.enums.TransferType;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.InternalTransfer;
import com.cretas.aims.entity.inventory.InternalTransferItem;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.InternalTransferItemRepository;
import com.cretas.aims.repository.inventory.InternalTransferRepository;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.canvas.FactoryThresholdValueWriter;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy.QuarantineMoveMode;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.inventory.TransferService;
import com.cretas.aims.service.inventory.impl.TransferServiceImpl;
import com.cretas.aims.service.quality.FactoryRecallService;
import com.cretas.aims.service.quality.quarantine.QuarantineMoveService;
import com.cretas.aims.service.quality.quarantine.QuarantineMoveService.MoveResult;
import com.cretas.aims.service.quality.quarantine.QuarantineSettingsService;
import com.cretas.aims.service.quality.release.QcReleaseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * QC-F4-QUARANTINE-WH-1202: 扣着的成品挪进本厂隔离仓 (Steve 12-02 乙方案)。
 *
 * <p>真 Spring 上下文 + 真 PostgreSQL: 调拨服务、移库服务、隔离仓设置、扣留判据、阈值读写、血缘写入都是容器里的 bean;
 * 走真实入口 (普通同厂调拨 confirmTransfer / 专门通道 moveHeldFinishedGoods / 建厂 AI 的预览与落库步骤), 每步提交后用 JDBC 读回。
 *
 * <p>扣留夹具: 成品批次血缘上游的原料在质检中 (INSPECTING), 成品自身状态仍是 AVAILABLE —— 只按状态看不出它被扣着,
 * 新批不继承血缘就会「洗白」; 这正是 INHERIT 要守的东西。
 */
@SpringBootTest(classes = QuarantineMovePostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "management.endpoint.health.validate-group-membership=false"
})
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@DisplayName("QC-F4-QUARANTINE-WH-1202: 扣留成品移入隔离仓 (三种做法 / 未指定 / 守恒 / 并发 / 跨厂 / 建厂 AI)")
class QuarantineMovePostgresContractTest {

    private static final String KEY = ThresholdKeys.QUALITY_HOLD_QUARANTINE_MOVE_MODE;

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({TransferServiceImpl.class, WarehouseResolver.class, QcReleaseService.class,
            com.cretas.aims.service.inventory.FinishedGoodsReservationLock.class,
            com.cretas.aims.service.quality.FinishedGoodsRecallGuard.class,
            com.cretas.aims.service.foodsafety.ccp.CcpOpenDeviationLookup.class,
            com.cretas.aims.service.foodsafety.ccp.CcpDeviationScope.class,
            FactoryDisciplinePolicy.class,
            com.cretas.aims.service.canvas.impl.ThresholdResolverServiceImpl.class,
            FactoryThresholdValueWriter.class,
            QuarantineMoveService.class, QuarantineSettingsService.class, FactoryBuildQuarantineStep.class,
            com.cretas.aims.service.lineage.LineageEdgeRecorder.class,
            com.cretas.aims.service.lineage.LineageEdgeWriter.class,
            com.cretas.aims.service.lineage.FinishedBatchProductionAligner.class,
            com.cretas.aims.service.lineage.LineageEdgeOutbox.class,
            com.cretas.aims.service.inventory.FinishedGoodsInboundLedgerService.class})
    static class Runtime {
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String safe = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        String bound = safe + "?stringtype=unspecified";
        registry.add("spring.datasource.url", () -> bound);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
    }

    @MockBean MaterialBatchService materialBatchService;
    @MockBean InventoryLowStockEventPublisher lowStockEventPublisher;
    /** F4-RECALL-LINK-1202: 召回/退货判定由 QuarantineMoveRecallLinkPostgresContractTest 走真实召回服务覆盖; 本类批次无召回 */
    @MockBean FactoryRecallService factoryRecallService;

    @Autowired TransferService transferService;
    @Autowired QuarantineMoveService moveService;
    @Autowired QuarantineSettingsService settings;
    @Autowired FactoryBuildQuarantineStep buildStep;
    @Autowired FactoryThresholdValueWriter thresholdWriter;
    @Autowired ThresholdResolverService thresholdResolver;
    @Autowired FactoryDisciplinePolicy policy;
    @Autowired WarehouseResolver warehouseResolver;
    @Autowired QcReleaseService releaseService;
    @Autowired JdbcTemplate jdbc;
    @Autowired FactoryRepository factories;
    @Autowired UserRepository users;
    @Autowired ProductTypeRepository productTypes;
    @Autowired FactoryWarehouseRepository warehouses;
    @Autowired FinishedGoodsBatchRepository finishedGoods;
    @Autowired InternalTransferRepository transfers;
    @Autowired InternalTransferItemRepository transferItems;

    private final String factory = "QWH-A-" + UUID.randomUUID().toString().substring(0, 8);
    private final String otherFactory = "QWH-B-" + UUID.randomUUID().toString().substring(0, 8);
    private Long user;
    private String productTypeId;
    private String fgWarehouse;
    private String quarantineWarehouse;
    private String otherWarehouse;
    private String foreignWarehouse;

    @BeforeEach
    void seed() {
        jdbc.execute("DO $$ DECLARE r record; BEGIN FOR r IN SELECT conrelid::regclass AS t, conname FROM pg_constraint "
                + "WHERE contype = 'f' AND conrelid::regclass::text IN ('production_batches', 'material_batches', "
                + "'batch_lineage_edges', 'haccp_monitoring_records') LOOP "
                + "EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', r.t, r.conname); END LOOP; END $$");
        // 与迁移 V20261202_70 同一行: 全局默认 BLOCK (STRING)
        if (jdbc.queryForObject("SELECT count(*) FROM factory_thresholds WHERE factory_id = '*' AND threshold_key = ?"
                + " AND deleted_at IS NULL", Long.class, KEY) == 0) {
            insertRow("factory_thresholds", Map.of("factory_id", "*", "threshold_key", KEY, "category", "QUALITY",
                    "value_type", "STRING", "threshold_value", "BLOCK", "default_value", "BLOCK", "enabled", true));
        }
        thresholdResolver.invalidate("*", KEY);
        user = factoryWithUser(factory);
        factoryWithUser(otherFactory);
        ProductType product = new ProductType();
        product.setFactoryId(factory);
        product.setCode("PT-" + factory);
        product.setName("卤鸭脖");
        product.setUnit("box");
        product.setIsActive(true);
        product.setCreatedBy(user);
        productTypeId = productTypes.saveAndFlush(product).getId();
        fgWarehouse = warehouse(factory, "WH-FG", "成品库");
        quarantineWarehouse = warehouse(factory, "WH-Q", "隔离库");
        otherWarehouse = warehouse(factory, "WH-OTHER", "周转库");
        foreignWarehouse = warehouse(otherFactory, "WH-Q", "别厂隔离库");
    }

    // ------------------------------------------------------------------ 默认 = 原行为

    @Test
    @DisplayName("默认 BLOCK = 原行为: 不配置时读到 BLOCK (全局行与代码兜底都是); 指定了隔离仓也不移库, 专门通道 409, 普通调拨扣着的批 409; 扣留解除后普通调拨照常")
    void defaultIsBlockAndEqualsTheOldBehaviour() {
        assertThat(policy.quarantineMoveMode(factory)).isEqualTo(QuarantineMoveMode.BLOCK);
        // 代码兜底: 没有全局行时也是 BLOCK (存量库没跑迁移也不变)
        jdbc.update("UPDATE factory_thresholds SET deleted_at = now() WHERE factory_id = '*' AND threshold_key = ?"
                + " AND deleted_at IS NULL", KEY);
        try {
            thresholdResolver.invalidate("*", KEY);
            thresholdResolver.invalidate(factory, KEY);
            assertThat(policy.quarantineMoveMode(factory)).as("代码兜底").isEqualTo(QuarantineMoveMode.BLOCK);
        } finally {
            jdbc.update("UPDATE factory_thresholds SET deleted_at = NULL WHERE id = (SELECT id FROM factory_thresholds"
                    + " WHERE factory_id = '*' AND threshold_key = ? ORDER BY deleted_at DESC NULLS LAST LIMIT 1)", KEY);
            thresholdResolver.invalidate("*", KEY);
            thresholdResolver.invalidate(factory, KEY);
        }
        settings.designateQuarantineWarehouse(factory, quarantineWarehouse);
        Held held = heldBatch("FG-DEF", "20");
        Map<String, BigDecimal> before = stockByWarehouse();
        long transfersBefore = transferCount();

        assertThatThrownBy(() -> moveService.moveHeldFinishedGoods(factory, held.stockId, new BigDecimal("5"), null, user))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getErrorCode()).isEqualTo(QuarantineMoveService.CODE_MODE_BLOCKED);
                    assertThat(e.getActionHint()).isNotBlank();
                });
        String ordinary = transfer(held.stockId, quarantineWarehouse, "20");
        assertThatThrownBy(() -> transferService.confirmTransfer(factory, ordinary, user))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        assertThat(stockByWarehouse()).as("各仓数量不动").isEqualTo(before);
        assertThat(transferCount()).as("只有测试自己建的那张普通调拨单").isEqualTo(transfersBefore + 1);

        // 阴性对照 + 必然读数: 扣留解除后同一张普通调拨照常, 隔离仓真的多出 20
        jdbc.update("UPDATE material_batches SET status = 'AVAILABLE' WHERE factory_id = ? AND id = ?", factory, held.rawId);
        transferService.confirmTransfer(factory, ordinary, user);
        assertThat(stockByWarehouse().get(quarantineWarehouse)).isEqualByComparingTo("20");
        // B291: BLOCK 模式下 inheritIntoQuarantine 不接手, 走 TransferServiceImpl 普通调入:
        // 新批只记一行 TRANSFER_IN, 不记任何生产入库; 源批次没有新增流水
        String target = targetBatch(ordinary);
        assertThat(ledgerRows(target)).as("普通调入新批的成品入库流水").singleElement().satisfies(row -> {
            assertThat(row.get("source_type")).isEqualTo("TRANSFER_IN");
            assertThat((BigDecimal) row.get("quantity")).isEqualByComparingTo("20");
            assertThat(row.get("source_ref_type")).isEqualTo("TRANSFER");
        });
        assertThat(productionLedgerRows()).as("调拨不产生生产入库流水").isZero();
        assertThat(ledgerRows(held.stockId)).isEmpty();
    }

    // ------------------------------------------------------------------ INHERIT_AND_ALLOW

    @Test
    @DisplayName("INHERIT 阳性: 普通同厂调拨把扣着的整批调进隔离仓 —— 放行; 新批继承计划/状态/血缘, 读回仍扣着 (发货判据与调拨都 409); 数量守恒、流水成对")
    void inheritLetsAnOrdinaryTransferIntoQuarantineAndTheNewBatchStaysHeld() {
        assertThat(AopUtils.isAopProxy(transferService)).isTrue();
        settings.designateQuarantineWarehouse(factory, quarantineWarehouse);
        thresholdWriter.upsert(factory, KEY, "INHERIT_AND_ALLOW");
        Held held = heldBatch("FG-INH", "20");
        BigDecimal totalBefore = totalStock();
        String ordinary = transfer(held.stockId, quarantineWarehouse, "20");

        transferService.confirmTransfer(factory, ordinary, user);

        String target = targetBatch(ordinary);
        assertThat(produced(held.stockId)).isEqualByComparingTo("0");
        assertThat(produced(target)).isEqualByComparingTo("20");
        assertThat(column(target, "warehouse_id")).isEqualTo(quarantineWarehouse);
        assertThat(column(target, "production_plan_id")).as("继承计划").isEqualTo(held.plan);
        assertThat(column(target, "status")).as("继承原状态").isEqualTo("AVAILABLE");
        assertThat(transferEdges(held.stockId, target)).as("同事务写了 FINISHED_TRANSFER 血缘边").isEqualTo(1);
        assertConserved(totalBefore, ordinary, "20");
        assertStillHeld(target);
        // B291: 普通调拨调入隔离仓经 QuarantineMoveService.inheritIntoQuarantine 落新批,
        // 只记一行 QUARANTINE_IN (移隔离转入), 不记任何生产入库; 源批次没有新增流水
        assertThat(ledgerRows(target)).as("调入隔离仓新批的成品入库流水").singleElement().satisfies(row -> {
            assertThat(row.get("source_type")).isEqualTo("QUARANTINE_IN");
            assertThat((BigDecimal) row.get("quantity")).isEqualByComparingTo("20");
            assertThat(row.get("source_ref_type")).isEqualTo("TRANSFER");
        });
        assertThat(productionLedgerRows()).as("调拨不产生生产入库流水").isZero();
        assertThat(ledgerRows(held.stockId)).isEmpty();
    }

    @Test
    @DisplayName("INHERIT 阴性: 普通调拨把扣着的批调到非隔离仓 409; 专门通道指定非隔离仓 409; 数量都不动")
    void inheritStillRefusesNonQuarantineTargets() {
        settings.designateQuarantineWarehouse(factory, quarantineWarehouse);
        thresholdWriter.upsert(factory, KEY, "INHERIT_AND_ALLOW");
        Held held = heldBatch("FG-INH-NEG", "20");
        Map<String, BigDecimal> before = stockByWarehouse();
        String toOther = transfer(held.stockId, otherWarehouse, "20");

        assertThatThrownBy(() -> transferService.confirmTransfer(factory, toOther, user))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        assertThatThrownBy(() -> moveService.moveHeldFinishedGoods(factory, held.stockId, new BigDecimal("5"),
                otherWarehouse, user))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getErrorCode()).isEqualTo(QuarantineMoveService.CODE_NOT_QUARANTINE_TARGET);
                    assertThat(e.getActionHint()).isNotBlank();
                });
        assertThat(stockByWarehouse()).isEqualTo(before);
    }

    // ------------------------------------------------------------------ QUARANTINE_CHANNEL

    @Test
    @DisplayName("CHANNEL 阳性: 专门通道移 8 (共 20) —— 隔离仓新批 DEFECTIVE、继承计划和血缘, 读回仍扣着; 源批剩 12; 守恒与流水成对")
    void channelMovesIntoQuarantineAsDefective() {
        settings.designateQuarantineWarehouse(factory, quarantineWarehouse);
        thresholdWriter.upsert(factory, KEY, "QUARANTINE_CHANNEL");
        Held held = heldBatch("FG-CH", "20");
        BigDecimal totalBefore = totalStock();

        MoveResult result = moveService.moveHeldFinishedGoods(factory, held.stockId, new BigDecimal("8"), null, user);

        assertThat(result.targetStatus()).isEqualTo("DEFECTIVE");
        assertThat(result.targetWarehouseId()).isEqualTo(quarantineWarehouse);
        assertThat(produced(held.stockId)).isEqualByComparingTo("12");
        assertThat(column(held.stockId, "status")).as("源批没移空, 状态不动").isEqualTo("AVAILABLE");
        assertThat(produced(result.targetBatchId())).isEqualByComparingTo("8");
        assertThat(column(result.targetBatchId(), "status")).isEqualTo("DEFECTIVE");
        assertThat(column(result.targetBatchId(), "production_plan_id")).isEqualTo(held.plan);
        assertThat(transferEdges(held.stockId, result.targetBatchId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM internal_transfers WHERE id = ?", String.class,
                result.transferId())).isEqualTo("CONFIRMED");
        assertConserved(totalBefore, result.transferId(), "8");
        assertStillHeld(result.targetBatchId());
        // B291: 移入隔离仓新批只记一行 QUARANTINE_IN, 不记生产入库
        assertThat(ledgerRows(result.targetBatchId())).singleElement().satisfies(row -> {
            assertThat(row.get("source_type")).isEqualTo("QUARANTINE_IN");
            assertThat((BigDecimal) row.get("quantity")).isEqualByComparingTo("8");
        });
        assertThat(productionLedgerRows()).as("移隔离不产生生产入库流水").isZero();
        assertThat(ledgerRows(held.stockId)).isEmpty();
    }

    @Test
    @DisplayName("B291 同事务: 成品入库流水写不进去时, 专门通道整笔回滚 —— 源批数量不动、不建隔离仓新批、不留调拨单和流水")
    void ledgerWriteFailureRollsBackTheWholeQuarantineMove() {
        settings.designateQuarantineWarehouse(factory, quarantineWarehouse);
        thresholdWriter.upsert(factory, KEY, "QUARANTINE_CHANNEL");
        Held held = heldBatch("FG-LEDGER-FAIL", "20");
        Map<String, BigDecimal> before = stockByWarehouse();
        long transfersBefore = transferCount();
        long batchesBefore = jdbc.queryForObject("SELECT count(*) FROM finished_goods_batches WHERE factory_id = ?",
                Long.class, factory);
        String fn = "b291_fail_" + factory.replace('-', '_').toLowerCase();
        jdbc.execute("CREATE OR REPLACE FUNCTION " + fn + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                + "IF NEW.factory_id = '" + factory + "' THEN RAISE EXCEPTION 'B291 ledger write forced failure'; END IF; "
                + "RETURN NEW; END $$");
        jdbc.execute("CREATE TRIGGER " + fn + " BEFORE INSERT ON finished_goods_inbound_ledger FOR EACH ROW EXECUTE FUNCTION "
                + fn + "()");
        try {
            assertThatThrownBy(() -> moveService.moveHeldFinishedGoods(factory, held.stockId, new BigDecimal("8"), null, user))
                    .hasStackTraceContaining("B291 ledger write forced failure");
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS " + fn + " ON finished_goods_inbound_ledger");
            jdbc.execute("DROP FUNCTION IF EXISTS " + fn + "()");
        }
        assertThat(produced(held.stockId)).as("源批数量回滚").isEqualByComparingTo("20");
        assertThat(stockByWarehouse()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM finished_goods_batches WHERE factory_id = ?", Long.class,
                factory)).as("没有留下隔离仓新批").isEqualTo(batchesBefore);
        assertThat(transferCount()).isEqualTo(transfersBefore);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM finished_goods_inbound_ledger WHERE factory_id = ?",
                Long.class, factory)).isZero();
        // 必然读数: 触发器拿掉后同一笔照常成功, 流水恰好一行
        MoveResult ok = moveService.moveHeldFinishedGoods(factory, held.stockId, new BigDecimal("8"), null, user);
        assertThat(produced(held.stockId)).isEqualByComparingTo("12");
        assertThat(ledgerRows(ok.targetBatchId())).hasSize(1);
    }

    @Test
    @DisplayName("CHANNEL 阴性: 普通调拨扣着的批进隔离仓仍 409 (只能走专门通道); 没扣着的批走专门通道 409; 数量都不动")
    void channelRefusesOrdinaryTransfersAndUnheldBatches() {
        settings.designateQuarantineWarehouse(factory, quarantineWarehouse);
        thresholdWriter.upsert(factory, KEY, "QUARANTINE_CHANNEL");
        Held held = heldBatch("FG-CH-NEG", "20");
        String clean = fgBatch("FG-CLEAN", "10", "PLAN-CLEAN-" + factory);
        Map<String, BigDecimal> before = stockByWarehouse();
        String ordinary = transfer(held.stockId, quarantineWarehouse, "20");

        assertThatThrownBy(() -> transferService.confirmTransfer(factory, ordinary, user))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        assertThatThrownBy(() -> moveService.moveHeldFinishedGoods(factory, clean, new BigDecimal("2"), null, user))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getErrorCode()).isEqualTo(QuarantineMoveService.CODE_NOT_HELD);
                });
        assertThat(stockByWarehouse()).isEqualTo(before);
    }

    // ------------------------------------------------------------------ 三种做法下非隔离仓一律 409

    @ParameterizedTest
    @EnumSource(QuarantineMoveMode.class)
    @DisplayName("三种做法下, 专门通道目标不是本厂隔离仓 (本厂别的仓 / 别厂的隔离仓) 一律 409, 各仓数量不动")
    void nonQuarantineTargetIsRefusedInEveryMode(QuarantineMoveMode mode) {
        settings.designateQuarantineWarehouse(factory, quarantineWarehouse);
        thresholdWriter.upsert(factory, KEY, mode.name());
        Held held = heldBatch("FG-NQ-" + mode.ordinal(), "20");
        Map<String, BigDecimal> before = stockByWarehouse();
        long transfersBefore = transferCount();

        for (String target : List.of(otherWarehouse, foreignWarehouse)) {
            assertThatThrownBy(() -> moveService.moveHeldFinishedGoods(factory, held.stockId, new BigDecimal("5"),
                    target, user))
                    .isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.getCode()).isEqualTo(409);
                        assertThat(e.getErrorCode()).isEqualTo(mode == QuarantineMoveMode.BLOCK
                                ? QuarantineMoveService.CODE_MODE_BLOCKED : QuarantineMoveService.CODE_NOT_QUARANTINE_TARGET);
                    });
        }
        assertThat(stockByWarehouse()).isEqualTo(before);
        assertThat(transferCount()).isEqualTo(transfersBefore);
    }

    // ------------------------------------------------------------------ 没指定隔离仓

    @ParameterizedTest
    @EnumSource(QuarantineMoveMode.class)
    @DisplayName("没指定隔离仓: 三种做法下都不移库, 409「未设置隔离仓，未移库」(中英意), 各仓数量不动、不建调拨单、不替工厂挑仓; 指定后才能移")
    void withoutADesignationNothingMovesAndNoWarehouseIsPicked(QuarantineMoveMode mode) {
        thresholdWriter.upsert(factory, KEY, mode.name());
        Held held = heldBatch("FG-NODES-" + mode.ordinal(), "20");
        assertThat(warehouseResolver.resolveQuarantineWarehouseId(factory)).isEmpty();
        Map<String, BigDecimal> before = stockByWarehouse();
        long transfersBefore = transferCount();

        assertThatThrownBy(() -> moveService.moveHeldFinishedGoods(factory, held.stockId, new BigDecimal("5"), null, user))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getErrorCode()).isEqualTo(QuarantineMoveService.CODE_NOT_DESIGNATED);
                    assertThat(e.getMessage()).contains("未设置隔离仓，未移库");
                    assertThat(e.getActionHint()).isNotBlank();
                });
        // 给了一个本厂的仓也不认: 没指定就是没指定
        assertThatThrownBy(() -> moveService.moveHeldFinishedGoods(factory, held.stockId, new BigDecimal("5"),
                quarantineWarehouse, user))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(QuarantineMoveService.CODE_NOT_DESIGNATED));
        try (var ignored = RequestLocaleContext.bind("en-US")) {
            assertThatThrownBy(() -> moveService.moveHeldFinishedGoods(factory, held.stockId, BigDecimal.ONE, null, user))
                    .hasMessageContaining("No quarantine warehouse is set; nothing was moved");
        }
        try (var ignored = RequestLocaleContext.bind("it-IT")) {
            assertThatThrownBy(() -> moveService.moveHeldFinishedGoods(factory, held.stockId, BigDecimal.ONE, null, user))
                    .hasMessageContaining("Nessun magazzino di quarantena impostato; nessuno spostamento eseguito");
        }
        // 普通调拨进任何仓也照旧被扣留挡住
        String ordinary = transfer(held.stockId, quarantineWarehouse, "20");
        assertThatThrownBy(() -> transferService.confirmTransfer(factory, ordinary, user))
                .isInstanceOf(BusinessException.class);
        assertThat(stockByWarehouse()).as("各仓数量不动").isEqualTo(before);
        assertThat(transferCount()).isEqualTo(transfersBefore + 1);
        assertThat(warehouseResolver.resolveQuarantineWarehouseId(factory)).as("没有替工厂指定").isEmpty();

        // 必然读数: 指定之后 (非 BLOCK) 同一批才真的能移
        if (mode != QuarantineMoveMode.BLOCK) {
            settings.designateQuarantineWarehouse(factory, quarantineWarehouse);
            moveService.moveHeldFinishedGoods(factory, held.stockId, new BigDecimal("5"), null, user);
            assertThat(stockByWarehouse().get(quarantineWarehouse)).isEqualByComparingTo("5");
        }
    }

    // ------------------------------------------------------------------ 并发

    @Test
    @DisplayName("并发: 同一批 20 两个人同时各移 12 进隔离仓 —— 只成一笔, 另一笔 409 数量不够; 本厂总量仍 20, 隔离仓正好 12")
    void concurrentMovesCannotOverdraw() throws Exception {
        settings.designateQuarantineWarehouse(factory, quarantineWarehouse);
        thresholdWriter.upsert(factory, KEY, "QUARANTINE_CHANNEL");
        Held held = heldBatch("FG-CONC", "20");
        BigDecimal totalBefore = totalStock();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                Callable<Object> task = () -> {
                    start.await();
                    try {
                        return moveService.moveHeldFinishedGoods(factory, held.stockId, new BigDecimal("12"), null, user);
                    } catch (BusinessException e) {
                        return e;
                    }
                };
                futures.add(pool.submit(task));
            }
            start.countDown();
            List<Object> outcomes = new ArrayList<>();
            for (Future<Object> f : futures) {
                outcomes.add(f.get(60, TimeUnit.SECONDS));
            }
            assertThat(outcomes).filteredOn(MoveResult.class::isInstance).hasSize(1);
            assertThat(outcomes).filteredOn(BusinessException.class::isInstance).singleElement()
                    .satisfies(o -> {
                        BusinessException e = (BusinessException) o;
                        assertThat(e.getCode()).isEqualTo(409);
                        assertThat(e.getErrorCode()).isEqualTo(QuarantineMoveService.CODE_INSUFFICIENT);
                    });
        } finally {
            pool.shutdownNow();
        }
        assertThat(totalStock()).isEqualByComparingTo(totalBefore);
        assertThat(produced(held.stockId)).isEqualByComparingTo("8");
        assertThat(stockByWarehouse().get(quarantineWarehouse)).isEqualByComparingTo("12");
    }

    // ------------------------------------------------------------------ 跨厂指定

    @Test
    @DisplayName("跨厂: 指定别厂的仓 = 指定不存在的仓, 同一个 404 (同码同文案), 不写任何行; 阴性: 本厂的仓能指定")
    void designatingAnotherFactorysWarehouseIsTheSame404AsAMissingOne() {
        long rowsBefore = defaultRows(factory);
        BusinessException foreign = catchBusiness(() -> settings.designateQuarantineWarehouse(factory, foreignWarehouse));
        BusinessException missing = catchBusiness(() -> settings.designateQuarantineWarehouse(factory,
                UUID.randomUUID().toString()));
        assertThat(foreign.getCode()).isEqualTo(404);
        assertThat(foreign.getErrorCode()).isEqualTo(QuarantineSettingsService.CODE_WAREHOUSE_NOT_FOUND);
        assertThat(missing.getCode()).isEqualTo(foreign.getCode());
        assertThat(missing.getErrorCode()).isEqualTo(foreign.getErrorCode());
        assertThat(missing.getMessage()).isEqualTo(foreign.getMessage());
        assertThat(defaultRows(factory)).isEqualTo(rowsBefore);
        assertThat(warehouseResolver.resolveQuarantineWarehouseId(factory)).isEmpty();

        settings.designateQuarantineWarehouse(factory, quarantineWarehouse);
        assertThat(warehouseResolver.resolveQuarantineWarehouseId(factory)).contains(quarantineWarehouse);
        assertThat(defaultRows(factory)).isEqualTo(rowsBefore + 1);
        assertThat(warehouseResolver.resolveQuarantineWarehouseId(otherFactory)).as("别厂不受影响").isEmpty();
    }

    // ------------------------------------------------------------------ 建厂 AI

    @Test
    @DisplayName("建厂 AI: 预览出一行但一行不写 (取消 = 只预览); 确认后写入, 与配置页同一个方法; 再确认同一个仓不新增行")
    void factoryBuildPreviewWritesNothingAndConfirmWrites() {
        ApplyAIInitRequest.SuggestedData sd = new ApplyAIInitRequest.SuggestedData();
        sd.setWarehouses(List.of());
        sd.setQuarantineWarehouse("隔离库");
        long rowsBefore = defaultRows(factory);
        long thresholdsBefore = thresholdRows(factory);

        // 预览 (= 取消前看到的全部): 必然读数是那一行预览, 零写入读数是两张表的行数
        Optional<PlannedChange> preview = buildStep.preview(factory, sd);
        assertThat(preview).as("预览必然出一行").isPresent();
        assertThat(preview.get().getAction()).isEqualTo("新建");
        assertThat(preview.get().getDetail()).contains("隔离库").contains("WH-Q");
        assertThat(buildStep.problem(factory, sd)).isNull();
        assertThat(defaultRows(factory)).as("预览 / 取消不写").isEqualTo(rowsBefore);
        assertThat(thresholdRows(factory)).isEqualTo(thresholdsBefore);
        assertThat(warehouseResolver.resolveQuarantineWarehouseId(factory)).isEmpty();

        ApplyAIInitResult result = new ApplyAIInitResult();
        buildStep.apply(factory, sd, result);
        assertThat(warehouseResolver.resolveQuarantineWarehouseId(factory)).contains(quarantineWarehouse);
        assertThat(defaultRows(factory)).isEqualTo(rowsBefore + 1);
        assertThat(result.getWrittenWarehouseDefaults()).contains("QUARANTINE_DEFAULT→WH-Q");
        assertThat(buildStep.preview(factory, sd).orElseThrow().getAction()).isEqualTo("跳过");

        // 配置页改指向: 同一行改 warehouse_id, 不新增
        settings.designateQuarantineWarehouse(factory, otherWarehouse);
        assertThat(defaultRows(factory)).isEqualTo(rowsBefore + 1);
        assertThat(warehouseResolver.resolveQuarantineWarehouseId(factory)).contains(otherWarehouse);

        // 对不上: 校验报出来, 落库跳过, ⛔ 不挑仓
        ApplyAIInitRequest.SuggestedData unknown = new ApplyAIInitRequest.SuggestedData();
        unknown.setWarehouses(List.of());
        unknown.setQuarantineWarehouse("后面那个冷库");
        assertThat(buildStep.problem(factory, unknown)).contains("不替你挑仓");
        ApplyAIInitResult skipped = new ApplyAIInitResult();
        buildStep.apply(factory, unknown, skipped);
        assertThat(skipped.getSkippedWarehouseDefaults()).singleElement().asString().contains("没对上");
        assertThat(warehouseResolver.resolveQuarantineWarehouseId(factory)).contains(otherWarehouse);
    }

    // ------------------------------------------------------------------ 断言

    private void assertConserved(BigDecimal totalBefore, String transferId, String qty) {
        assertThat(totalStock()).as("本厂成品总量守恒").isEqualByComparingTo(totalBefore);
        BigDecimal dispatch = jdbc.queryForObject("SELECT COALESCE(sum(quantity), 0) FROM warehouse_transfer_movements"
                + " WHERE factory_id = ? AND transfer_id = ? AND kind = 'DISPATCH'", BigDecimal.class, factory, transferId);
        BigDecimal receipt = jdbc.queryForObject("SELECT COALESCE(sum(quantity), 0) FROM warehouse_transfer_movements"
                + " WHERE factory_id = ? AND transfer_id = ? AND kind = 'RECEIPT'", BigDecimal.class, factory, transferId);
        assertThat(dispatch).as("调出流水").isEqualByComparingTo(qty);
        assertThat(receipt).as("调入流水与调出成对等量").isEqualByComparingTo(dispatch);
    }

    /** 读回仍扣着: 发货用的同一道判据 409, 再从隔离仓调走也 409。 */
    private void assertStillHeld(String targetBatch) {
        FinishedGoodsBatch target = finishedGoods.findById(targetBatch).orElseThrow();
        assertThatThrownBy(() -> releaseService.assertFinishedGoodsHoldsClear(factory, target))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        String away = transfer(targetBatch, quarantineWarehouse, otherWarehouse, "1");
        assertThatThrownBy(() -> transferService.confirmTransfer(factory, away, user))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        assertThat(produced(targetBatch)).as("调不走").isGreaterThan(BigDecimal.ZERO);
    }

    // ------------------------------------------------------------------ 夹具

    private record Held(String stockId, String rawId, String plan) {
    }

    /** 成品 AVAILABLE, 计划无偏离; 血缘上游原料在质检中 (INSPECTING) ⇒ 被扣着。 */
    private Held heldBatch(String number, String qty) {
        String plan = "PLAN-" + number + "-" + factory;
        String stockId = fgBatch(number, qty, plan);
        long producer = productionBatch(plan);
        String raw = materialBatch("INSPECTING");
        edge("PRODUCTION_BATCH", String.valueOf(producer), "FINISHED_BATCH", stockId);
        edge("MATERIAL_BATCH", raw, "PRODUCTION_BATCH", String.valueOf(producer));
        FinishedGoodsBatch batch = finishedGoods.findById(stockId).orElseThrow();
        assertThatThrownBy(() -> releaseService.assertFinishedGoodsHoldsClear(factory, batch))
                .as("夹具前提: 这批确实被扣着").isInstanceOf(BusinessException.class);
        return new Held(stockId, raw, plan);
    }

    private static BusinessException catchBusiness(Runnable action) {
        try {
            action.run();
        } catch (BusinessException e) {
            return e;
        }
        throw new AssertionError("应当抛 BusinessException");
    }

    private Long factoryWithUser(String factoryId) {
        Factory f = new Factory();
        f.setId(factoryId);
        f.setName("隔离仓 " + factoryId);
        factories.saveAndFlush(f);
        User u = new User();
        u.setFactoryId(factoryId);
        u.setUsername("qwh-" + factoryId);
        u.setPasswordHash("$2a$10$dummyHashForTesting");
        u.setFullName("仓管");
        u.setIsActive(true);
        return users.saveAndFlush(u).getId();
    }

    private String warehouse(String factoryId, String code, String name) {
        FactoryWarehouse w = new FactoryWarehouse();
        w.setFactoryId(factoryId);
        w.setCode(code);
        w.setName(name);
        w.setType(FactoryWarehouse.WarehouseType.FINISHED);
        w.setIsActive(true);
        return warehouses.saveAndFlush(w).getId();
    }

    private String fgBatch(String number, String qty, String plan) {
        FinishedGoodsBatch batch = new FinishedGoodsBatch();
        batch.setFactoryId(factory);
        batch.setBatchNumber(number + "-" + factory);
        batch.setProductTypeId(productTypeId);
        batch.setProducedQuantity(new BigDecimal(qty));
        batch.setShippedQuantity(BigDecimal.ZERO);
        batch.setReservedQuantity(BigDecimal.ZERO);
        batch.setUnit("box");
        batch.setWarehouseId(fgWarehouse);
        batch.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
        batch.setProductionDate(LocalDate.now().minusDays(2));
        batch.setExpireDate(LocalDate.now().plusDays(180));
        batch.setOwnership(InventoryOwnership.COMPANY_OWNED);
        batch.setProductionPlanId(plan);
        return finishedGoods.saveAndFlush(batch).getId();
    }

    private String transfer(String sourceBatchId, String targetWarehouseId, String qty) {
        return transfer(sourceBatchId, fgWarehouse, targetWarehouseId, qty);
    }

    private String transfer(String sourceBatchId, String sourceWarehouseId, String targetWarehouseId, String qty) {
        InternalTransfer t = new InternalTransfer();
        t.setTransferNumber("TRF-QWH-" + UUID.randomUUID().toString().substring(0, 8));
        t.setTransferType(TransferType.WAREHOUSE_TO_WAREHOUSE);
        t.setSourceFactoryId(factory);
        t.setTargetFactoryId(factory);
        t.setSourceWarehouseId(sourceWarehouseId);
        t.setTargetWarehouseId(targetWarehouseId);
        t.setTransferDate(LocalDate.now());
        t.setStatus(TransferStatus.APPROVED);
        String id = transfers.saveAndFlush(t).getId();
        InternalTransferItem item = new InternalTransferItem();
        item.setTransferId(id);
        item.setItemType(TransferItemType.FINISHED_GOODS);
        item.setProductTypeId(productTypeId);
        item.setItemName("卤鸭脖");
        item.setUnit("box");
        item.setQuantity(new BigDecimal(qty));
        item.setSourceBatchId(sourceBatchId);
        transferItems.saveAndFlush(item);
        return id;
    }

    private long productionBatch(String plan) {
        long id = jdbc.queryForObject("SELECT COALESCE(max(id), 900000) + 1 FROM production_batches", Long.class);
        insertRow("production_batches", Map.of("id", id, "factory_id", factory, "batch_number", "LOT-" + id,
                "product_type_id", productTypeId, "product_name", "卤鸭脖", "production_plan_id", plan,
                "status", "COMPLETED", "quantity", 10, "unit", "kg"));
        return id;
    }

    private String materialBatch(String status) {
        String id = "RAW-" + UUID.randomUUID().toString().substring(0, 8);
        insertRow("material_batches", Map.ofEntries(Map.entry("id", id), Map.entry("factory_id", factory),
                Map.entry("batch_number", id), Map.entry("material_type_id", "M1"),
                Map.entry("receipt_quantity", new BigDecimal("10")), Map.entry("used_quantity", BigDecimal.ZERO),
                Map.entry("reserved_quantity", BigDecimal.ZERO), Map.entry("quantity_unit", "kg"),
                Map.entry("status", status), Map.entry("source_doc_type", "MANUAL_ADJUST"),
                Map.entry("unit_price", BigDecimal.ONE), Map.entry("warehouse_id", otherWarehouse),
                Map.entry("ownership", "COMPANY_OWNED"),
                Map.entry("expire_date", java.sql.Date.valueOf(LocalDate.now().plusDays(30)))));
        return id;
    }

    private void edge(String sourceType, String sourceId, String targetType, String targetId) {
        insertRow("batch_lineage_edges", Map.of("id", UUID.randomUUID().toString(), "factory_id", factory,
                "edge_type", "TEST_LINEAGE", "source_type", sourceType, "source_id", sourceId,
                "target_type", targetType, "target_id", targetId));
    }

    /** 其余 NOT NULL 且没有默认值的列按类型补中性值: 夹具只写与断言有关的列。 */
    private void insertRow(String table, Map<String, Object> values) {
        Map<String, Object> row = new java.util.LinkedHashMap<>(values);
        for (Map<String, Object> column : jdbc.queryForList("SELECT column_name, data_type FROM information_schema.columns "
                + "WHERE table_schema = current_schema() AND table_name = ? AND is_nullable = 'NO' "
                + "AND column_default IS NULL AND is_identity = 'NO'", table)) {
            row.computeIfAbsent((String) column.get("column_name"), name -> switch ((String) column.get("data_type")) {
                case "numeric", "bigint", "integer", "double precision", "real", "smallint" -> 0;
                case "boolean" -> false;
                case "date" -> java.sql.Date.valueOf(LocalDate.now());
                case "timestamp without time zone", "timestamp with time zone" ->
                        java.sql.Timestamp.valueOf(java.time.LocalDateTime.now());
                case "jsonb", "json" -> "{}";
                case "uuid" -> UUID.randomUUID();
                default -> "X";
            });
        }
        jdbc.update("INSERT INTO " + table + " (" + String.join(", ", row.keySet()) + ") VALUES ("
                + String.join(", ", java.util.Collections.nCopies(row.size(), "?")) + ")", row.values().toArray());
    }

    private List<Map<String, Object>> ledgerRows(String batchId) {
        return jdbc.queryForList("SELECT source_type, quantity, unit, source_ref_type FROM finished_goods_inbound_ledger"
                + " WHERE factory_id = ? AND finished_goods_batch_id = ? AND deleted_at IS NULL ORDER BY id", factory, batchId);
    }

    private long productionLedgerRows() {
        return jdbc.queryForObject("SELECT count(*) FROM finished_goods_inbound_ledger WHERE factory_id = ?"
                + " AND source_type IN ('PRODUCTION_RECEIPT', 'PRODUCTION_RECEIPT_APPEND')", Long.class, factory);
    }

    private BigDecimal produced(String stockId) {
        return jdbc.queryForObject("SELECT produced_quantity FROM finished_goods_batches WHERE factory_id = ? AND id = ?",
                BigDecimal.class, factory, stockId);
    }

    private String column(String stockId, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM finished_goods_batches WHERE factory_id = ? AND id = ?",
                String.class, factory, stockId);
    }

    /** 本厂各仓在库量 (produced - shipped), 按仓。 */
    private Map<String, BigDecimal> stockByWarehouse() {
        Map<String, BigDecimal> out = new TreeMap<>();
        jdbc.query("SELECT warehouse_id, sum(produced_quantity - shipped_quantity) AS q FROM finished_goods_batches"
                + " WHERE factory_id = ? GROUP BY warehouse_id", rs -> {
            out.put(rs.getString("warehouse_id"), rs.getBigDecimal("q").stripTrailingZeros());
        }, factory);
        return out;
    }

    private BigDecimal totalStock() {
        return jdbc.queryForObject("SELECT COALESCE(sum(produced_quantity - shipped_quantity), 0)"
                + " FROM finished_goods_batches WHERE factory_id = ?", BigDecimal.class, factory);
    }

    private long transferCount() {
        return jdbc.queryForObject("SELECT count(*) FROM internal_transfers WHERE source_factory_id = ?", Long.class, factory);
    }

    private String targetBatch(String transferId) {
        String target = jdbc.queryForObject("SELECT target_batch_id FROM internal_transfer_items WHERE transfer_id = ?",
                String.class, transferId);
        assertThat(target).as("隔离仓新建了批次").isNotNull();
        return target;
    }

    private long transferEdges(String sourceBatch, String targetBatch) {
        return jdbc.queryForObject("SELECT count(*) FROM batch_lineage_edges WHERE factory_id = ? AND edge_type = ?"
                        + " AND source_type = 'FINISHED_BATCH' AND source_id = ? AND target_type = 'FINISHED_BATCH'"
                        + " AND target_id = ?", Long.class, factory,
                com.cretas.aims.service.lineage.LineageEdgeRecorder.EDGE_FINISHED_TRANSFER, sourceBatch, targetBatch);
    }

    private long defaultRows(String factoryId) {
        return jdbc.queryForObject("SELECT count(*) FROM factory_warehouse_default WHERE factory_id = ?"
                + " AND purpose = 'QUARANTINE_DEFAULT' AND deleted_at IS NULL", Long.class, factoryId);
    }

    private long thresholdRows(String factoryId) {
        return jdbc.queryForObject("SELECT count(*) FROM factory_thresholds WHERE factory_id = ?", Long.class, factoryId);
    }
}

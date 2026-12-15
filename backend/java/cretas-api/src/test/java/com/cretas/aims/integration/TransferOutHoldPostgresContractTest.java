package com.cretas.aims.integration;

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
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.InternalTransferItemRepository;
import com.cretas.aims.repository.inventory.InternalTransferRepository;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.inventory.TransferService;
import com.cretas.aims.service.inventory.impl.TransferServiceImpl;
import com.cretas.aims.service.quality.release.QcReleaseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * QC-B290-R3: 调拨调出与发货同一道扣留检查。
 *
 * <p>跨厂调拨的成品分支原本直接改 shippedQuantity, 不走发货的 {@code applyShipment}; 候选只按
 * status='AVAILABLE' 过滤。入库后才出现的 CCP 偏离、血缘上游扣留都不改成品状态, 批次就能调到别的厂,
 * 调入方新建的 AVAILABLE 批次查不到本厂的偏离和血缘, 可以直接发给客户。
 *
 * <p>真 Spring 上下文 + 真 PostgreSQL: 调拨服务、扣留服务、偏离查询都是容器里的 bean, 走真实入口
 * shipTransfer / receiveTransfer / confirmTransfer, 每步提交后用 JDBC 读回。检查只在调出方用调出方
 * factoryId 做, 不从调入方反查。
 */
@SpringBootTest(classes = TransferOutHoldPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "management.endpoint.health.validate-group-membership=false"
})
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@DisplayName("QC-B290-R3: 调拨调出前检查扣留 (跨厂 / 同厂, 成品 / 原料)")
class TransferOutHoldPostgresContractTest {

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({TransferServiceImpl.class, WarehouseResolver.class, QcReleaseService.class,
            com.cretas.aims.service.inventory.FinishedGoodsReservationLock.class,
            com.cretas.aims.service.quality.FinishedGoodsRecallGuard.class,
            com.cretas.aims.service.foodsafety.ccp.CcpOpenDeviationLookup.class,
            com.cretas.aims.service.foodsafety.ccp.CcpDeviationScope.class})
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

    // 调拨主链之外的协作者 (移动加权价重算 / 低库存告警), 各有自己的测试
    @MockBean MaterialBatchService materialBatchService;
    @MockBean InventoryLowStockEventPublisher lowStockEventPublisher;

    @Autowired TransferService transferService;
    @Autowired JdbcTemplate jdbc;
    @Autowired FactoryRepository factories;
    @Autowired UserRepository users;
    @Autowired ProductTypeRepository productTypes;
    @Autowired FactoryWarehouseRepository warehouses;
    @Autowired FinishedGoodsBatchRepository finishedGoods;
    @Autowired InternalTransferRepository transfers;
    @Autowired InternalTransferItemRepository transferItems;
    @Autowired com.cretas.aims.repository.MaterialBatchRepository materialBatches;

    private final String sourceFactory = "TRHOLD-A-" + UUID.randomUUID().toString().substring(0, 8);
    private final String targetFactory = "TRHOLD-B-" + UUID.randomUUID().toString().substring(0, 8);
    private Long sourceUser;
    private Long targetUser;
    private String productTypeId;
    private String sourceWarehouse;
    private String sourceSecondWarehouse;
    private String targetWarehouse;

    @BeforeEach
    void seed() {
        sourceUser = factoryWithUser(sourceFactory);
        targetUser = factoryWithUser(targetFactory);
        ProductType product = new ProductType();
        product.setFactoryId(sourceFactory);
        product.setCode("PT-" + sourceFactory);
        product.setName("卤猪蹄");
        product.setUnit("box");
        product.setIsActive(true);
        product.setCreatedBy(sourceUser);
        productTypeId = productTypes.saveAndFlush(product).getId();
        sourceWarehouse = warehouse(sourceFactory, "WH-FG-A");
        sourceSecondWarehouse = warehouse(sourceFactory, "WH-LOG-A");
        targetWarehouse = warehouse(targetFactory, "WH-FG-B");
        // 这些表只为扣留夹具写入: 去掉外键, 夹具只写与断言有关的行
        jdbc.execute("DO $$ DECLARE r record; BEGIN FOR r IN SELECT conrelid::regclass AS t, conname FROM pg_constraint "
                + "WHERE contype = 'f' AND conrelid::regclass::text IN ('production_batches', 'material_batches', "
                + "'batch_lineage_edges', 'haccp_monitoring_records') LOOP "
                + "EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', r.t, r.conname); END LOOP; END $$");
    }

    // ------------------------------------------------------------------ 跨厂: 入库后才出现的 CCP 偏离

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("阳性: 已入库仍 AVAILABLE、入库后计划出了未处理 CCP 偏离 —— 跨厂调出 409, 源批次不动, 调入方不建批; 偏离处理后照常调")
    void crossFactoryTransferOfBatchWithPostStockInDeviationIsBlocked(boolean preselected) {
        assertThat(AopUtils.isAopProxy(transferService)).as("调拨服务必须是容器里的事务代理").isTrue();
        String stockId = fgBatch(sourceFactory, sourceWarehouse, "FG-CCP", "20", 180);
        setPlan(stockId, "PLAN-" + sourceFactory);
        String transferId = transfer(sourceFactory, targetFactory, TransferItemType.FINISHED_GOODS, "6",
                preselected ? stockId : null);
        planDeviation("PLAN-" + sourceFactory);
        assertThat(fgStatus(stockId)).as("偏离不改成品状态: 仍是 AVAILABLE, 原来只按状态过滤就会被调走")
                .isEqualTo("AVAILABLE");
        long targetBatchesBefore = fgCount(targetFactory);

        assertThatThrownBy(() -> transferService.shipTransfer(sourceFactory, transferId, sourceUser))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    if (preselected) {
                        assertThat(e.getErrorCode()).isEqualTo(QcReleaseService.CODE_BLOCKED_BY_CCP);
                        assertThat(e.getActionHint()).contains("CCP").contains("改选其他可用批次");
                    } else {
                        assertThat(e.getMessage()).contains("扣留已跳过").contains("FG-CCP-" + sourceFactory);
                        assertThat(e.getActionHint()).contains("质量管理");
                    }
                });
        assertThat(shipped(stockId)).isEqualByComparingTo("0");
        assertThat(produced(stockId)).isEqualByComparingTo("20");
        assertThat(transferStatus(transferId)).isEqualTo("APPROVED");
        assertThat(fgCount(targetFactory)).as("调入方没有新批次").isEqualTo(targetBatchesBefore);

        // 阴性对照 + 必然读数: 偏离处理后同一张单走完跨厂全链, 调入方真的多出一个成品批次、数量对
        jdbc.update("UPDATE haccp_monitoring_records SET deviation_handled_at = now() WHERE factory_id = ?", sourceFactory);
        shipReceiveConfirm(transferId);
        assertThat(shipped(stockId)).isEqualByComparingTo("6");
        assertThat(fgCount(targetFactory)).isEqualTo(targetBatchesBefore + 1);
        assertThat(targetBatchQuantity(transferId)).isEqualByComparingTo("6");
    }

    // ------------------------------------------------------------------ 跨厂: 血缘上游扣留

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("阳性: 成品血缘上游原料在质检扣留 (INSPECTING) —— 跨厂调出 409, 源批次不动, 调入方不建批")
    void crossFactoryTransferOfBatchWithHeldUpstreamIsBlocked(boolean preselected) {
        String stockId = fgBatch(sourceFactory, sourceWarehouse, "FG-UP", "20", 180);
        long producer = productionBatch("FG-PLAN-" + sourceFactory);
        String raw = materialBatch(sourceFactory, sourceSecondWarehouse, "INSPECTING", "10", 30);
        edge("PRODUCTION_BATCH", String.valueOf(producer), "FINISHED_BATCH", stockId);
        edge("MATERIAL_BATCH", raw, "PRODUCTION_BATCH", String.valueOf(producer));
        String transferId = transfer(sourceFactory, targetFactory, TransferItemType.FINISHED_GOODS, "6",
                preselected ? stockId : null);
        long targetBatchesBefore = fgCount(targetFactory);

        assertThatThrownBy(() -> transferService.shipTransfer(sourceFactory, transferId, sourceUser))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    if (preselected) {
                        assertThat(e.getErrorCode()).isEqualTo(QcReleaseService.CODE_BLOCKED_BY_QC_FAILED);
                        assertThat(e.getMessage()).contains(raw);
                        assertThat(e.getActionHint()).contains("改选其他可用批次");
                    } else {
                        assertThat(e.getMessage()).contains("扣留已跳过").contains("FG-UP-" + sourceFactory);
                    }
                });
        assertThat(shipped(stockId)).isEqualByComparingTo("0");
        assertThat(transferStatus(transferId)).isEqualTo("APPROVED");
        assertThat(fgCount(targetFactory)).isEqualTo(targetBatchesBefore);
    }

    /**
     * QC-B290-N3-R2 F-2 (Steve 12-01 定 B) 真实调拨入口: 成品血缘上游的在制批次是退样隔离 (DEFECTIVE, 报损前)
     * ⇒ 跨厂调出 409 带提示、源批次不动、调入方不建批; 退回量全部报损后转为报废 (SCRAPPED) ⇒ 照常调出、调入方 +1。
     */
    @ParameterizedTest
    @ValueSource(strings = {"DEFECTIVE", "SCRAPPED"})
    @DisplayName("N3-R2 F-2: 上游在制批次退样隔离未报损 ⇒ 跨厂调出 409; 全部报损转报废 ⇒ 放行")
    void crossFactoryTransferBlockedByUpstreamWipSampleReturnQuarantineUntilWrittenOff(String wipStatus) {
        String stockId = fgBatch(sourceFactory, sourceWarehouse, "FG-WIP", "20", 180);
        long producer = productionBatch("FG-PLAN-" + sourceFactory);
        String wip = materialBatch(sourceFactory, sourceSecondWarehouse, wipStatus, "2", 30);
        long wipProducer = productionBatch("WIP-PLAN-" + sourceFactory);
        assertThat(jdbc.update("UPDATE material_batches SET source_doc_type = 'PRODUCTION_BATCH', source_doc_id = ?,"
                + " used_quantity = receipt_quantity WHERE id = ?", String.valueOf(wipProducer), wip)).isEqualTo(1);
        edge("PRODUCTION_BATCH", String.valueOf(producer), "FINISHED_BATCH", stockId);
        insertRow("batch_lineage_edges", Map.of("id", UUID.randomUUID().toString(), "factory_id", sourceFactory,
                "edge_type", "WIP_CONSUME", "source_type", "MATERIAL_BATCH", "source_id", wip,
                "target_type", "PRODUCTION_BATCH", "target_id", String.valueOf(producer)));
        String transferId = transfer(sourceFactory, targetFactory, TransferItemType.FINISHED_GOODS, "6", stockId);
        long targetBatchesBefore = fgCount(targetFactory);

        if ("SCRAPPED".equals(wipStatus)) {
            shipReceiveConfirm(transferId);
            assertThat(shipped(stockId)).isEqualByComparingTo("6");
            assertThat(fgCount(targetFactory)).isEqualTo(targetBatchesBefore + 1);
        } else {
            assertThatThrownBy(() -> transferService.shipTransfer(sourceFactory, transferId, sourceUser))
                    .isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.getCode()).isEqualTo(409);
                        assertThat(e.getErrorCode()).isEqualTo(QcReleaseService.CODE_BLOCKED_BY_QC_FAILED);
                        assertThat(e.getMessage()).contains(wip);
                        assertThat(e.getActionHint()).contains("改选其他可用批次");
                    });
            assertThat(shipped(stockId)).isEqualByComparingTo("0");
            assertThat(transferStatus(transferId)).isEqualTo("APPROVED");
            assertThat(fgCount(targetFactory)).isEqualTo(targetBatchesBefore);
        }
    }

    // ------------------------------------------------------------------ 阴性对照 + 必然读数

    @Test
    @DisplayName("阴性 + 必然读数: 正常批次跨厂调拨成功, 调入方成品批次 +1 且数量 = 调拨量, 源批次 shipped = 调拨量")
    void normalBatchTransfersAndTargetFactoryReallyGetsANewBatch() {
        String stockId = fgBatch(sourceFactory, sourceWarehouse, "FG-OK", "20", 180);
        setPlan(stockId, "PLAN-" + sourceFactory);
        String transferId = transfer(sourceFactory, targetFactory, TransferItemType.FINISHED_GOODS, "6", null);
        long targetBatchesBefore = fgCount(targetFactory);

        shipReceiveConfirm(transferId);

        assertThat(shipped(stockId)).isEqualByComparingTo("6");
        assertThat(transferStatus(transferId)).isEqualTo("CONFIRMED");
        assertThat(fgCount(targetFactory)).isEqualTo(targetBatchesBefore + 1);
        assertThat(targetBatchQuantity(transferId)).isEqualByComparingTo("6");
        assertThat(jdbc.queryForObject("SELECT factory_id FROM finished_goods_batches WHERE id = "
                + "(SELECT target_batch_id FROM internal_transfer_items WHERE transfer_id = ?)", String.class, transferId))
                .isEqualTo(targetFactory);
    }

    // ------------------------------------------------------------------ FEFO 跳过

    @Test
    @DisplayName("FEFO: 排第一的批次被扣留、后一批够 —— 调拨用后一批, 被扣留的批次一点不动")
    void fefoSkipsHeldFirstBatchAndUsesLaterOne() {
        String heldStock = fgBatch(sourceFactory, sourceWarehouse, "FG-FEFO-HELD", "20", 30);
        String laterStock = fgBatch(sourceFactory, sourceWarehouse, "FG-FEFO-LATER", "20", 90);
        setPlan(heldStock, "HELD-PLAN-" + sourceFactory);
        planDeviation("HELD-PLAN-" + sourceFactory);
        // 阳性对照: 调拨用的同一条 FEFO 查询里被扣留的批次排第一 (到期更早), 不跳过就会先扣它
        assertThat(finishedGoods.findAvailableBatchesByWarehouse(sourceFactory, productTypeId, sourceWarehouse))
                .extracting(FinishedGoodsBatch::getId).containsExactly(heldStock, laterStock);
        String transferId = transfer(sourceFactory, targetFactory, TransferItemType.FINISHED_GOODS, "6", null);

        shipReceiveConfirm(transferId);

        assertThat(shipped(heldStock)).as("被扣留的批次数量不动").isEqualByComparingTo("0");
        assertThat(produced(heldStock)).isEqualByComparingTo("20");
        assertThat(shipped(laterStock)).isEqualByComparingTo("6");
        assertThat(jdbc.queryForObject("SELECT source_batch_id FROM internal_transfer_items WHERE transfer_id = ?",
                String.class, transferId)).isEqualTo(laterStock);
        assertThat(targetBatchQuantity(transferId)).isEqualByComparingTo("6");
    }

    // ------------------------------------------------------------------ 原料分支

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("原料: AVAILABLE 原料批次有未处理 CCP 偏离 —— 跨厂调出 409, 源批次用量不动; 处理后照常调")
    void crossFactoryRawMaterialWithOpenDeviationIsBlocked(boolean preselected) {
        String raw = materialBatch(sourceFactory, sourceWarehouse, "AVAILABLE", "10", 30);
        jdbc.update("INSERT INTO haccp_monitoring_records (factory_id, checkpoint_id, batch_number, monitoring_time,"
                + " measured_value, operator_user_id, is_deviation, created_at, updated_at)"
                + " VALUES (?, 1, ?, now(), 1, ?, true, now(), now())", sourceFactory, raw, sourceUser);
        String transferId = transfer(sourceFactory, targetFactory, TransferItemType.RAW_MATERIAL, "4",
                preselected ? raw : null);
        long targetBefore = materialCount(targetFactory);

        assertThatThrownBy(() -> transferService.shipTransfer(sourceFactory, transferId, sourceUser))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    if (preselected) {
                        assertThat(e.getErrorCode()).isEqualTo(QcReleaseService.CODE_BLOCKED_BY_CCP);
                        assertThat(e.getActionHint()).contains("改选其他可用批次");
                    } else {
                        assertThat(e.getMessage()).contains("扣留已跳过").contains(raw);
                    }
                });
        assertThat(materialUsed(raw)).isEqualByComparingTo("0");
        assertThat(transferStatus(transferId)).isEqualTo("APPROVED");

        jdbc.update("UPDATE haccp_monitoring_records SET deviation_handled_at = now() WHERE factory_id = ?", sourceFactory);
        shipReceiveConfirm(transferId);
        assertThat(materialUsed(raw)).isEqualByComparingTo("4");
        assertThat(materialCount(targetFactory)).isEqualTo(targetBefore + 1);
    }

    @Test
    @DisplayName("原料 FEFO: 排第一的原料批次血缘上游被扣留、后一批够 —— 用后一批, 被扣留的不动")
    void rawMaterialFefoSkipsHeldBatch() {
        String upstream = materialBatch(sourceFactory, sourceSecondWarehouse, "DEFECTIVE", "10", 10);
        String heldRaw = materialBatch(sourceFactory, sourceWarehouse, "AVAILABLE", "10", 30);
        String laterRaw = materialBatch(sourceFactory, sourceWarehouse, "AVAILABLE", "10", 90);
        edge("MATERIAL_BATCH", upstream, "MATERIAL_BATCH", heldRaw);
        // 阳性对照: 调拨用的同一条 FEFO 查询里被扣留的批次排第一
        assertThat(materialBatches.findAvailableBatchesFEFOByWarehouse(sourceFactory, "M1", sourceWarehouse))
                .extracting(com.cretas.aims.entity.MaterialBatch::getId).containsExactly(heldRaw, laterRaw);
        String transferId = transfer(sourceFactory, targetFactory, TransferItemType.RAW_MATERIAL, "4", null);

        shipReceiveConfirm(transferId);

        assertThat(materialUsed(heldRaw)).as("被扣留的批次数量不动").isEqualByComparingTo("0");
        assertThat(materialUsed(laterRaw)).isEqualByComparingTo("4");
    }

    // ------------------------------------------------------------------ 同厂移仓

    @Test
    @DisplayName("同厂移仓: 被扣留的成品不能靠移仓洗掉扣留 (新批次不带计划和血缘) —— 409, 不建新批; 处理后照常移")
    void intraFactoryMoveOfHeldBatchIsBlocked() {
        String stockId = fgBatch(sourceFactory, sourceWarehouse, "FG-INTRA", "20", 180);
        setPlan(stockId, "PLAN-" + sourceFactory);
        planDeviation("PLAN-" + sourceFactory);
        String transferId = transfer(sourceFactory, sourceFactory, TransferItemType.FINISHED_GOODS, "6", stockId);
        long before = fgCount(sourceFactory);

        assertThatThrownBy(() -> transferService.confirmTransfer(sourceFactory, transferId, sourceUser))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getErrorCode()).isEqualTo(QcReleaseService.CODE_BLOCKED_BY_CCP);
                });
        assertThat(produced(stockId)).isEqualByComparingTo("20");
        assertThat(fgCount(sourceFactory)).isEqualTo(before);

        jdbc.update("UPDATE haccp_monitoring_records SET deviation_handled_at = now() WHERE factory_id = ?", sourceFactory);
        transferService.confirmTransfer(sourceFactory, transferId, sourceUser);
        assertThat(produced(stockId)).isEqualByComparingTo("14");
        assertThat(fgCount(sourceFactory)).isEqualTo(before + 1);
        assertThat(targetBatchQuantity(transferId)).isEqualByComparingTo("6");
    }

    // ------------------------------------------------------------------ 夹具

    @Test
    void workshopReturnCannotMoveStockReservedAfterDrafting() {
        sourceWarehouse = warehouse(sourceFactory, "WH-WKS");
        sourceSecondWarehouse = warehouse(sourceFactory, "WH-LOG");
        String stock = fgBatch(sourceFactory, sourceWarehouse, "QA-461", "10", 180);
        String move = transfer(sourceFactory, sourceFactory, TransferItemType.FINISHED_GOODS, "6", null);
        jdbc.update("UPDATE finished_goods_batches SET reserved_quantity = 6 WHERE id = ?", stock);
        assertThatThrownBy(() -> transferService.confirmTransfer(sourceFactory, move, sourceUser))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        assertThat(produced(stock)).isEqualByComparingTo("10");
        jdbc.update("UPDATE finished_goods_batches SET reserved_quantity = 4 WHERE id = ?", stock);
        transferService.confirmTransfer(sourceFactory, move, sourceUser);
        assertThat(produced(stock)).isEqualByComparingTo("4");
        assertThat(targetBatchQuantity(move)).isEqualByComparingTo("6");
    }

    private void shipReceiveConfirm(String transferId) {
        transferService.shipTransfer(sourceFactory, transferId, sourceUser);
        transferService.receiveTransfer(targetFactory, transferId, targetUser);
        transferService.confirmTransfer(targetFactory, transferId, targetUser);
    }

    private Long factoryWithUser(String factoryId) {
        Factory factory = new Factory();
        factory.setId(factoryId);
        factory.setName("调拨扣留 " + factoryId);
        factories.saveAndFlush(factory);
        User user = new User();
        user.setFactoryId(factoryId);
        user.setUsername("trhold-" + factoryId);
        user.setPasswordHash("$2a$10$dummyHashForTesting");
        user.setFullName("仓管");
        user.setIsActive(true);
        return users.saveAndFlush(user).getId();
    }

    private String warehouse(String factoryId, String code) {
        FactoryWarehouse warehouse = new FactoryWarehouse();
        warehouse.setFactoryId(factoryId);
        warehouse.setCode(code);
        warehouse.setName(code);
        warehouse.setType(FactoryWarehouse.WarehouseType.FINISHED);
        warehouse.setIsActive(true);
        return warehouses.saveAndFlush(warehouse).getId();
    }

    private String fgBatch(String factoryId, String warehouseId, String number, String qty, int expireInDays) {
        FinishedGoodsBatch batch = new FinishedGoodsBatch();
        batch.setFactoryId(factoryId);
        batch.setBatchNumber(number + "-" + factoryId);
        batch.setProductTypeId(productTypeId);
        batch.setProducedQuantity(new BigDecimal(qty));
        batch.setShippedQuantity(BigDecimal.ZERO);
        batch.setReservedQuantity(BigDecimal.ZERO);
        batch.setUnit("box");
        batch.setWarehouseId(warehouseId);
        batch.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
        batch.setProductionDate(LocalDate.now().minusDays(2));
        batch.setExpireDate(LocalDate.now().plusDays(expireInDays));
        batch.setOwnership(InventoryOwnership.COMPANY_OWNED);
        return finishedGoods.saveAndFlush(batch).getId();
    }

    private String transfer(String from, String to, TransferItemType type, String qty, String sourceBatchId) {
        InternalTransfer transfer = new InternalTransfer();
        transfer.setTransferNumber("TRF-HOLD-" + UUID.randomUUID().toString().substring(0, 8));
        transfer.setTransferType(from.equals(to) ? TransferType.WAREHOUSE_TO_WAREHOUSE : TransferType.BRANCH_TO_BRANCH);
        transfer.setSourceFactoryId(from);
        transfer.setTargetFactoryId(to);
        transfer.setSourceWarehouseId(sourceWarehouse);
        transfer.setTargetWarehouseId(from.equals(to) ? sourceSecondWarehouse : targetWarehouse);
        transfer.setTransferDate(LocalDate.now());
        transfer.setStatus(TransferStatus.APPROVED);
        String id = transfers.saveAndFlush(transfer).getId();
        InternalTransferItem item = new InternalTransferItem();
        item.setTransferId(id);
        item.setItemType(type);
        if (type == TransferItemType.FINISHED_GOODS) {
            item.setProductTypeId(productTypeId);
            item.setItemName("卤猪蹄");
            item.setUnit("box");
        } else {
            item.setMaterialTypeId("M1");
            item.setItemName("猪蹄原料");
            item.setUnit("kg");
        }
        item.setQuantity(new BigDecimal(qty));
        item.setSourceBatchId(sourceBatchId);
        transferItems.saveAndFlush(item);
        return id;
    }

    private void setPlan(String stockId, String plan) {
        assertThat(jdbc.update("UPDATE finished_goods_batches SET production_plan_id = ? WHERE factory_id = ? AND id = ?",
                plan, sourceFactory, stockId)).isEqualTo(1);
    }

    /** 入库之后才登记的计划级 CCP 偏离 (未处理)。 */
    private void planDeviation(String plan) {
        jdbc.update("INSERT INTO haccp_monitoring_records (factory_id, checkpoint_id, batch_number, monitoring_time,"
                + " measured_value, operator_user_id, is_deviation, production_plan_id, created_at, updated_at)"
                + " VALUES (?, 1, 'POST-STOCK-IN-LOT', now(), 1, ?, true, ?, now(), now())",
                sourceFactory, sourceUser, plan);
    }

    private long productionBatch(String plan) {
        long id = jdbc.queryForObject("SELECT COALESCE(max(id), 900000) + 1 FROM production_batches", Long.class);
        insertRow("production_batches", Map.of("id", id, "factory_id", sourceFactory, "batch_number", "LOT-" + id,
                "product_type_id", productTypeId, "product_name", "卤猪蹄", "production_plan_id", plan,
                "status", "COMPLETED", "quantity", 10, "unit", "kg"));
        return id;
    }

    private String materialBatch(String factoryId, String warehouseId, String status, String qty, int expireInDays) {
        String id = "RAW-" + UUID.randomUUID().toString().substring(0, 8);
        insertRow("material_batches", Map.ofEntries(Map.entry("id", id), Map.entry("factory_id", factoryId),
                Map.entry("batch_number", id), Map.entry("material_type_id", "M1"),
                Map.entry("receipt_quantity", new BigDecimal(qty)), Map.entry("used_quantity", BigDecimal.ZERO),
                Map.entry("reserved_quantity", BigDecimal.ZERO), Map.entry("quantity_unit", "kg"),
                Map.entry("status", status), Map.entry("source_doc_type", "MANUAL_ADJUST"),
                Map.entry("unit_price", BigDecimal.ONE), Map.entry("warehouse_id", warehouseId),
                Map.entry("ownership", "COMPANY_OWNED"),
                Map.entry("expire_date", java.sql.Date.valueOf(LocalDate.now().plusDays(expireInDays)))));
        return id;
    }

    private void edge(String sourceType, String sourceId, String targetType, String targetId) {
        insertRow("batch_lineage_edges", Map.of("id", UUID.randomUUID().toString(), "factory_id", sourceFactory,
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
                default -> "X";
            });
        }
        jdbc.update("INSERT INTO " + table + " (" + String.join(", ", row.keySet()) + ") VALUES ("
                + String.join(", ", java.util.Collections.nCopies(row.size(), "?")) + ")", row.values().toArray());
    }

    private BigDecimal shipped(String stockId) {
        return jdbc.queryForObject("SELECT shipped_quantity FROM finished_goods_batches WHERE factory_id = ? AND id = ?",
                BigDecimal.class, sourceFactory, stockId);
    }

    private BigDecimal produced(String stockId) {
        return jdbc.queryForObject("SELECT produced_quantity FROM finished_goods_batches WHERE factory_id = ? AND id = ?",
                BigDecimal.class, sourceFactory, stockId);
    }

    private String fgStatus(String stockId) {
        return jdbc.queryForObject("SELECT status FROM finished_goods_batches WHERE factory_id = ? AND id = ?",
                String.class, sourceFactory, stockId);
    }

    private long fgCount(String factoryId) {
        return jdbc.queryForObject("SELECT count(*) FROM finished_goods_batches WHERE factory_id = ?", Long.class, factoryId);
    }

    private long materialCount(String factoryId) {
        return jdbc.queryForObject("SELECT count(*) FROM material_batches WHERE factory_id = ?", Long.class, factoryId);
    }

    private BigDecimal materialUsed(String batchId) {
        return jdbc.queryForObject("SELECT used_quantity FROM material_batches WHERE factory_id = ? AND id = ?",
                BigDecimal.class, sourceFactory, batchId);
    }

    private String transferStatus(String transferId) {
        return jdbc.queryForObject("SELECT status FROM internal_transfers WHERE id = ?", String.class, transferId);
    }

    /** 调入方按这张单新建的批次的数量 (成品或原料)。 */
    private BigDecimal targetBatchQuantity(String transferId) {
        String target = jdbc.queryForObject("SELECT target_batch_id FROM internal_transfer_items WHERE transfer_id = ?",
                String.class, transferId);
        assertThat(target).as("调入方新建了批次").isNotNull();
        List<BigDecimal> fg = jdbc.queryForList("SELECT produced_quantity FROM finished_goods_batches WHERE id = ?",
                BigDecimal.class, target);
        return fg.isEmpty()
                ? jdbc.queryForObject("SELECT receipt_quantity FROM material_batches WHERE id = ?", BigDecimal.class, target)
                : fg.get(0);
    }
}

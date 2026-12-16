package com.cretas.aims.integration;

import com.cretas.aims.controller.sales.SalesDeliveryBatchAllocationController;
import com.cretas.aims.controller.warehouse.WarehouseDeliveryController;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.quality.release.QcReleaseService;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.hamcrest.Matchers.containsString;

import com.cretas.aims.dto.inventory.CreateDeliveryShipmentRequest;
import com.cretas.aims.dto.inventory.CreateDeliveryRequest;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.canvas.FactoryThreshold;
import com.cretas.aims.entity.canvas.ThresholdCategory;
import com.cretas.aims.entity.canvas.ThresholdValueType;
import com.cretas.aims.entity.enums.CustomerStockFulfillmentMode;
import com.cretas.aims.entity.enums.InventoryOwnership;
import com.cretas.aims.entity.enums.MaterialSupplyMode;
import com.cretas.aims.entity.enums.SalesDeliveryStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.enums.SalesProcessingMode;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.canvas.FactoryThresholdRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryItemRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.canvas.impl.ThresholdResolverServiceImpl;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.finance.ProductionCostConsistency;
import com.cretas.aims.service.inventory.FgReservationLedgerService;
import com.cretas.aims.service.inventory.SalesOrderSuppliedMaterialRequirementService;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.service.inventory.impl.SalesServiceImpl;
import com.cretas.aims.service.product.ProductPackagingSpecService;
import com.cretas.aims.service.sales.OperationalQuoteOrderGuard;
import com.cretas.aims.service.sales.impl.SalesDeliveryBatchAllocationServiceImpl;
import com.cretas.aims.service.warehouse.WarehouseLocationCatalog;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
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
 * Q3 (2026-11-09): 只剩规格不一致的库存时, 建子发运单不能整单失败。
 *
 * <p>根因是事务边界: {@code SalesServiceImpl.createDeliveryShipment} 是外层事务,
 * 预填调 {@code SalesDeliveryBatchAllocationServiceImpl.autoAllocateFifo} (自己也是 @Transactional, 加入外层),
 * 它抛 409 BATCH_PACKAGING_SPEC_MISMATCH 穿过代理时把外层标成 rollback-only; 外层 catch 住继续,
 * 提交时 UnexpectedRollbackException —— 子单整单回滚。⛔ 直接 new 出来调方法 (没有代理) 测不出这件事
 * (AutoFifoPrefillOnShipmentCreateTest 的「预填抛异常也成功」就是这样绿的)。
 *
 * <p>所以这里是真 Spring 上下文: 两个服务都是容器里的事务代理 (断言里先证明这一点), 真 JPA, 提交后用 JDBC 读回。
 * 默认跑 H2 (PR 车道 / 本地); 设了 CRETAS_WORKFLOW_PG_URL 时跑真 PostgreSQL (postgres-reversal-concurrency 车道)。
 */
@SpringBootTest(classes = ShipmentPrefillPackagingMismatchTransactionContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "management.endpoint.health.validate-group-membership=false"
})
@ActiveProfiles("test")
@DisplayName("Q3: 只剩规格不一致库存时子发运单照样建成, 原因可见")
class ShipmentPrefillPackagingMismatchTransactionContractTest {

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    // Bind the entity listener to this fixture's mapping context in a shared test JVM.
    @EnableJpaAuditing
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({SalesServiceImpl.class, com.cretas.aims.service.production.PendingProductionCost.class, SalesDeliveryBatchAllocationServiceImpl.class, WarehouseResolver.class,
            ThresholdResolverServiceImpl.class, com.cretas.aims.service.quality.release.QcReleaseService.class,
            com.cretas.aims.service.quality.FinishedGoodsRecallGuard.class,
            com.cretas.aims.service.foodsafety.ccp.CcpOpenDeviationLookup.class,
            com.cretas.aims.service.foodsafety.ccp.CcpDeviationScope.class})
    static class Runtime {
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = System.getenv("CRETAS_WORKFLOW_PG_URL");
        if (url == null || url.isBlank()) {
            registry.add("spring.datasource.url", () -> "jdbc:h2:mem:q3shipment;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;"
                    + "DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=MONTH,YEAR,VALUE");
            registry.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
            return;
        }
        String safe = DisposablePostgresTargetGuard.requireSafeUrl(url);
        String bound = safe.contains("stringtype=") ? safe : safe + (safe.contains("?") ? "&" : "?") + "stringtype=unspecified";
        registry.add("spring.datasource.url", () -> bound);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
    }

    // 子发运创建路径之外的协作者: 本合约只测事务边界与预填结果, 它们各有自己的测试
    @MockBean WarehouseLocationCatalog locationCatalog;
    @MockBean SalesOrderSuppliedMaterialRequirementService suppliedMaterialRequirementService;
    @MockBean OperationalQuoteOrderGuard operationalQuoteOrderGuard;
    @MockBean ProductionCostConsistency productionCostConsistency;
    @MockBean ArApService arApService;
    @MockBean ProductPackagingSpecService productPackagingSpecService;
    @MockBean FgReservationLedgerService reservationLedgerService;

    @Autowired QcReleaseService release;
    @Autowired SalesService salesService;
    @Autowired com.cretas.aims.service.sales.SalesDeliveryBatchAllocationService allocationService;
    @Autowired JdbcTemplate jdbc;
    @Autowired ThresholdResolverService thresholds;
    @Autowired FactoryThresholdRepository thresholdRepository;
    @Autowired FactoryRepository factories;
    @Autowired UserRepository users;
    @Autowired CustomerRepository customers;
    @Autowired ProductTypeRepository productTypes;
    @Autowired FactoryWarehouseRepository warehouses;
    @Autowired SalesOrderRepository orders;
    @Autowired SalesOrderItemRepository orderItems;
    @Autowired SalesDeliveryRecordRepository deliveries;
    @Autowired SalesDeliveryItemRepository deliveryItems;
    @Autowired FinishedGoodsBatchRepository finishedGoods;

    private final String factoryId = "Q3SHIP-" + UUID.randomUUID().toString().substring(0, 8);
    private Long userId;
    private String customerId;
    private String productTypeId;
    private String warehouseId;

    @BeforeEach
    void seed() {
        // 没有预留：本单能发的就是未预留量。
        org.mockito.Mockito.when(reservationLedgerService.shippableIn(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenAnswer(call ->
                call.getArgument(1, com.cretas.aims.entity.inventory.FinishedGoodsBatch.class).getAvailableQuantity());
        Factory factory = new Factory();
        factory.setId(factoryId);
        factory.setName("Q3 shipment " + factoryId);
        factories.saveAndFlush(factory);

        User user = new User();
        user.setFactoryId(factoryId);
        user.setUsername("q3-" + factoryId);
        user.setPasswordHash("$2a$10$dummyHashForTesting");
        user.setFullName("Q3 销售");
        user.setIsActive(true);
        userId = users.saveAndFlush(user).getId();

        Customer customer = new Customer();
        customer.setFactoryId(factoryId);
        customer.setCode("CUST-" + factoryId);
        customer.setCustomerCode("CUST-" + factoryId);
        customer.setName("客户Q3");
        customer.setIsActive(true);
        customer.setCreatedBy(userId);
        customerId = customers.saveAndFlush(customer).getId();

        ProductType product = new ProductType();
        product.setFactoryId(factoryId);
        product.setCode("PT-" + factoryId);
        product.setName("卤猪蹄");
        product.setUnit("box");
        product.setIsActive(true);
        product.setCreatedBy(userId);
        productTypeId = productTypes.saveAndFlush(product).getId();

        FactoryWarehouse warehouse = new FactoryWarehouse();
        warehouse.setFactoryId(factoryId);
        warehouse.setCode("WH-FG");
        warehouse.setName("成品仓");
        warehouse.setType(FactoryWarehouse.WarehouseType.FINISHED);
        warehouse.setIsActive(true);
        warehouseId = warehouses.saveAndFlush(warehouse).getId();
    }

    @Test
    @DisplayName("只剩规格不一致的批次: 子单提交成功、没写任何分配、响应里有规格不一致的原因; 推荐里看得到那批 (确认入口)")
    void childShipmentCommitsWithPackagingMismatchNotice() {
        assertThat(AopUtils.isAopProxy(salesService)).as("销售服务必须是容器里的事务代理").isTrue();
        assertThat(AopUtils.isAopProxy(allocationService)).as("分配服务必须是容器里的事务代理").isTrue();
        String mismatched = batch("FG-Q3-10", "20", "10");

        SalesDeliveryRecord shipment = createShipment("12", "6");

        assertThat(shipment.getAllocationNotices()).hasSize(1);
        Map<String, Object> notice = shipment.getAllocationNotices().get(0);
        assertThat(notice.get("code")).isEqualTo("BATCH_PACKAGING_SPEC_MISMATCH");
        assertThat(String.valueOf(notice.get("message"))).contains("规格").contains("不一致");
        assertThat(notice.get("productName")).isEqualTo("卤猪蹄");
        // 提交后另起连接读回: 子单与行真的落库了, 分配一行没写
        assertThat(jdbc.queryForObject("select count(*) from sales_delivery_records where id = ? and record_role = 'SHIPMENT'",
                Long.class, shipment.getId())).isEqualTo(1L);
        Long lineId = shipment.getItems().get(0).getId();
        assertThat(jdbc.queryForObject("select count(*) from sales_delivery_items where id = ?", Long.class, lineId))
                .isEqualTo(1L);
        assertThat(jdbc.queryForObject("select count(*) from sales_delivery_item_batch_allocations where delivery_item_id = ?",
                Long.class, String.valueOf(lineId))).isZero();
        // 确认入口: 分配对话框的推荐里那批货在, 标着规格不一致 (前端据此问「确认换算」再带 packagingConversionConfirmed 提交)
        List<Map<String, Object>> recommended = allocationService.recommendFifo(factoryId, String.valueOf(lineId),
                productTypeId, new BigDecimal("6"), "box", null);
        assertThat(recommended).extracting(r -> r.get("batchId")).containsExactly(mismatched);
        assertThat(recommended.get(0).get("packagingMismatch")).isEqualTo(true);
    }

    @Test
    @DisplayName("阳性对照: 规格一致的批次照常自动预填, 没有说明")
    void matchingSpecIsPrefilledWithoutNotice() {
        String matching = batch("FG-Q3-12", "20", "12");

        SalesDeliveryRecord shipment = createShipment("12", "6");

        assertThat(shipment.getAllocationNotices()).isNullOrEmpty();
        Long lineId = shipment.getItems().get(0).getId();
        assertThat(jdbc.queryForObject("select finished_goods_batch_id from sales_delivery_item_batch_allocations "
                + "where delivery_item_id = ?", String.class, String.valueOf(lineId))).isEqualTo(matching);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
    void selectedShipmentBatchWithOwnPlanDeviationCannotBeDeducted() {
        org.mockito.Mockito.when(reservationLedgerService.activeReservedForLine(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn(BigDecimal.ZERO);
        String stockId = batch("FG-Q3-CCP", "20", "12");
        SalesDeliveryRecord shipment = createShipment("12", "6");
        jdbc.update("UPDATE sales_delivery_records SET delivery_date = current_date WHERE factory_id = ? AND id = ?",
                factoryId, shipment.getId());
        jdbc.update("UPDATE finished_goods_batches SET production_plan_id = ? WHERE factory_id = ? AND id = ?",
                "CCP-PLAN", factoryId, stockId);
        jdbc.update("INSERT INTO haccp_monitoring_records (factory_id, checkpoint_id, batch_number, monitoring_time,"
                        + " measured_value, operator_user_id, is_deviation, production_plan_id, created_at, updated_at)"
                        + " VALUES (?, 1, 'UPSTREAM-LOT', now(), 1, ?, true, 'CCP-PLAN', now(), now())",
                factoryId, userId);
        assertThatThrownBy(() -> salesService.shipDelivery(factoryId, shipment.getId(), userId))
                .isInstanceOfSatisfying(com.cretas.aims.exception.BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getErrorCode()).isEqualTo(
                            com.cretas.aims.service.quality.release.QcReleaseService.CODE_BLOCKED_BY_CCP);
                    assertThat(e.getActionHint()).contains("CCP");
                });
        assertThat(finishedGoods.findByFactoryIdAndIdIn(factoryId, List.of(stockId)).getFirst().getShippedQuantity())
                .isEqualByComparingTo("0");
        jdbc.update("UPDATE haccp_monitoring_records SET deviation_handled_at = now() WHERE factory_id = ?", factoryId);
        assertThat(salesService.shipDelivery(factoryId, shipment.getId(), userId).getStatus())
                .isEqualTo(SalesDeliveryStatus.SHIPPED);
        assertThat(finishedGoods.findByFactoryIdAndIdIn(factoryId, List.of(stockId)).getFirst().getShippedQuantity())
                .isEqualByComparingTo("6");
    }

    // ------------------------------------------------------------------ QC-B290 R2: 血缘上游扣留

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
    @DisplayName("偏离只挂在血缘上游的生产批 (另一个计划), 成品计划干净: 指定批次发货 409; 断开那条血缘边后照常发货")
    void selectedShipmentBatchWithDeviationOnlyOnUpstreamLineageCannotBeDeducted() {
        noLedgerReservation();
        String stockId = batch("FG-UP-CCP", "20", "12");
        SalesDeliveryRecord shipment = createShipment("12", "6");
        assertThat(allocatedBatchIds(shipment)).containsExactly(stockId);
        String ownPlan = "FG-PLAN-" + factoryId;
        setPlan(stockId, ownPlan);
        long producer = productionBatch(ownPlan);
        long upstream = productionBatch("UP-PLAN-" + factoryId);
        edge("PRODUCTION_BATCH", String.valueOf(producer), "FINISHED_BATCH", stockId);
        edge("PRODUCTION_BATCH", String.valueOf(upstream), "PRODUCTION_BATCH", String.valueOf(producer));
        deviation("UP-PLAN-" + factoryId, null, upstream, "LOT-" + upstream);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM haccp_monitoring_records WHERE factory_id = ? "
                + "AND (production_plan_id = ? OR batch_number = ?)", Long.class, factoryId, ownPlan,
                "FG-UP-CCP-" + factoryId)).as("成品自己的计划和批号上没有偏离").isZero();

        assertThatThrownBy(() -> salesService.shipDelivery(factoryId, shipment.getId(), userId))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getErrorCode()).isEqualTo(
                            com.cretas.aims.service.quality.release.QcReleaseService.CODE_BLOCKED_BY_CCP);
                    assertThat(e.getActionHint()).contains("CCP").contains("其他可发批次");
                });
        assertThat(shipped(stockId)).isEqualByComparingTo("0");

        assertThat(jdbc.update("DELETE FROM batch_lineage_edges WHERE factory_id = ? AND source_id = ? "
                + "AND target_id = ?", factoryId, String.valueOf(upstream), String.valueOf(producer))).isEqualTo(1);
        assertThat(salesService.shipDelivery(factoryId, shipment.getId(), userId).getStatus())
                .isEqualTo(SalesDeliveryStatus.SHIPPED);
        assertThat(shipped(stockId)).isEqualByComparingTo("6");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"SCRAPPED", "INSPECTING", "DEFECTIVE"})
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
    @DisplayName("B1: 上游原料已报废 (终态) 不扣下游成品发货; 冻结待检 / 不良品待处置 409")
    void upstreamRawMaterialOnlyBlocksShipmentWhileUnhandled(String materialStatus) {
        noLedgerReservation();
        String stockId = batch("FG-UP-RAW", "20", "12");
        SalesDeliveryRecord shipment = createShipment("12", "6");
        String ownPlan = "FG-PLAN-" + factoryId;
        setPlan(stockId, ownPlan);
        long producer = productionBatch(ownPlan);
        String raw = material(materialStatus);
        edge("PRODUCTION_BATCH", String.valueOf(producer), "FINISHED_BATCH", stockId);
        edge("MATERIAL_BATCH", raw, "PRODUCTION_BATCH", String.valueOf(producer));

        if ("SCRAPPED".equals(materialStatus)) {
            assertThat(salesService.shipDelivery(factoryId, shipment.getId(), userId).getStatus())
                    .isEqualTo(SalesDeliveryStatus.SHIPPED);
            assertThat(shipped(stockId)).isEqualByComparingTo("6");
        } else {
            assertThatThrownBy(() -> salesService.shipDelivery(factoryId, shipment.getId(), userId))
                    .isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.getCode()).isEqualTo(409);
                        assertThat(e.getErrorCode()).isEqualTo("QC_RELEASE_BLOCKED_BY_QC_FAILED");
                        assertThat(e.getMessage()).contains(raw);
                        assertThat(e.getActionHint()).contains("其他可发批次");
                    });
            assertThat(shipped(stockId)).isEqualByComparingTo("0");
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
    @DisplayName("B2: 跨计划血缘 —— 上游计划里别的批次在同一道偏离不扣本批下游成品; 本批偏离才扣 (#1371)")
    void upstreamProductionBatchIsHeldOnlyByDeviationsCoveringItself(boolean deviationOnLineageBatch) {
        noLedgerReservation();
        String stockId = batch("FG-UP-PLAN", "20", "12");
        SalesDeliveryRecord shipment = createShipment("12", "6");
        String ownPlan = "FG-PLAN-" + factoryId;
        String upstreamPlan = "Q-PLAN-" + factoryId;
        setPlan(stockId, ownPlan);
        long producer = productionBatch(ownPlan);
        long lineageBatch = productionBatch(upstreamPlan);
        long siblingBatch = productionBatch(upstreamPlan);
        sheetRow(upstreamPlan, lineageBatch, 2);
        sheetRow(upstreamPlan, siblingBatch, 2);
        edge("PRODUCTION_BATCH", String.valueOf(producer), "FINISHED_BATCH", stockId);
        edge("PRODUCTION_BATCH", String.valueOf(lineageBatch), "PRODUCTION_BATCH", String.valueOf(producer));
        long deviated = deviationOnLineageBatch ? lineageBatch : siblingBatch;
        deviation(upstreamPlan, 2, deviated, "LOT-" + deviated);

        if (deviationOnLineageBatch) {
            assertThatThrownBy(() -> salesService.shipDelivery(factoryId, shipment.getId(), userId))
                    .isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.getCode()).isEqualTo(409);
                        assertThat(e.getErrorCode()).isEqualTo(
                                com.cretas.aims.service.quality.release.QcReleaseService.CODE_BLOCKED_BY_CCP);
                    });
            assertThat(shipped(stockId)).isEqualByComparingTo("0");
        } else {
            assertThat(salesService.shipDelivery(factoryId, shipment.getId(), userId).getStatus())
                    .isEqualTo(SalesDeliveryStatus.SHIPPED);
            assertThat(shipped(stockId)).isEqualByComparingTo("6");
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
    @DisplayName("N1: 自动 FEFO 排在最前的批次被上游扣留 —— 跳过它从后面的批次发; 后面不够时报缺货并说明跳过了哪批")
    void automaticFefoSkipsHeldBatchAndExplainsShortfall(boolean laterBatchIsEnough) {
        noLedgerReservation();
        String heldStock = batch("FG-FEFO-HELD", "20", "12");
        String laterStock = batch("FG-FEFO-LATER", laterBatchIsEnough ? "20" : "4", "12");
        jdbc.update("UPDATE finished_goods_batches SET expire_date = current_date + 30 WHERE factory_id = ? AND id = ?",
                factoryId, heldStock);
        jdbc.update("UPDATE finished_goods_batches SET expire_date = current_date + 90 WHERE factory_id = ? AND id = ?",
                factoryId, laterStock);
        long producer = productionBatch("FG-PLAN-" + factoryId);
        String raw = material("INSPECTING");
        edge("PRODUCTION_BATCH", String.valueOf(producer), "FINISHED_BATCH", heldStock);
        edge("MATERIAL_BATCH", raw, "PRODUCTION_BATCH", String.valueOf(producer));
        // 阳性对照: 自动分配的 FEFO 候选 (recommend 用的同一条查询) 里这一批排第一 (到期更早), 不跳过就会先挑它。
        // (recommendFifo 不带发货行时按箱规换算不了袋装批次, 返回空, 不能当对照)
        assertThat(finishedGoods.findAvailableBatchesFefoAllWarehousesExcluding(
                        factoryId, productTypeId, com.cretas.aims.entity.factory.WarehouseCodes.WH_RD))
                .extracting(FinishedGoodsBatch::getId).containsExactly(heldStock, laterStock);

        SalesDeliveryRecord shipment = createShipment("12", "6");

        if (laterBatchIsEnough) {
            assertThat(shipment.getAllocationNotices()).isNullOrEmpty();
            assertThat(allocatedBatchIds(shipment)).containsExactly(laterStock);
            assertThat(salesService.shipDelivery(factoryId, shipment.getId(), userId).getStatus())
                    .isEqualTo(SalesDeliveryStatus.SHIPPED);
            assertThat(shipped(laterStock)).isEqualByComparingTo("6");
        } else {
            assertThat(allocatedBatchIds(shipment)).isEmpty();
            assertThatThrownBy(() -> salesService.shipDelivery(factoryId, shipment.getId(), userId))
                    .isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.getCode()).isEqualTo(409);
                        assertThat(e.getMessage()).contains("扣留已跳过").contains("FG-FEFO-HELD-" + factoryId);
                        assertThat(e.getActionHint()).contains("质量管理");
                    });
            assertThat(shipped(laterStock)).isEqualByComparingTo("0");
        }
        assertThat(shipped(heldStock)).as("被扣留的批次数量不动").isEqualByComparingTo("0");
        assertThat(jdbc.queryForObject("SELECT produced_quantity - shipped_quantity FROM finished_goods_batches "
                + "WHERE factory_id = ? AND id = ?", BigDecimal.class, factoryId, heldStock)).isEqualByComparingTo("20");
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
    void partialStockAndPendingInspectionRejectWholeShipment() {
        noLedgerReservation();
        String available = batch("FG-PART", "4", "12");
        String pending = pendingBatch();
        SalesDeliveryRecord shipment = createShipment("12", "6");
        assertThatThrownBy(() -> salesService.warehouseConfirmDelivery(factoryId, shipment.getId(), Map.of(), userId))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getMessage()).contains("可用库存不足", "FG-PART-", "还差 2", "FG-PENDING-" + factoryId,
                            "100 盒", "待检", "质检放行");
                });
        assertThat(allocatedBatchIds(shipment)).isEmpty();
        assertThat(shipped(available)).isZero();
        assertThat(shipped(pending)).isZero();
        assertThat(deliveries.findById(shipment.getId()).orElseThrow().getStatus()).isEqualTo(shipment.getStatus());
    }

    private final com.cretas.aims.service.PermissionService permissions =
            org.mockito.Mockito.mock(com.cretas.aims.service.PermissionService.class);

    @org.junit.jupiter.api.AfterEach
    void clearMockMvcRequest() {
        org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
    }

    private MockMvc shipmentApi() {
        MobileService mobile = org.mockito.Mockito.mock(MobileService.class);
        UserDTO actor = org.mockito.Mockito.mock(UserDTO.class);
        org.mockito.Mockito.when(actor.getId()).thenReturn(userId);
        org.mockito.Mockito.when(mobile.getUserFromToken(org.mockito.ArgumentMatchers.anyString())).thenReturn(actor);
        return MockMvcBuilders.standaloneSetup(new WarehouseDeliveryController(salesService, mobile),
                new SalesDeliveryBatchAllocationController(allocationService))
                .setControllerAdvice(new GlobalExceptionHandler(),
                        new com.cretas.aims.controller.FinishedGoodsFeedback(finishedGoods, users, permissions)).build();
    }

    private String allocationUrl(SalesDeliveryRecord shipment) {
        return "/api/mobile/" + factoryId + "/sales-deliveries/items/" + shipment.getItems().getFirst().getId()
                + "/batch-allocations";
    }

    private String confirmUrl(SalesDeliveryRecord shipment) {
        return "/api/mobile/" + factoryId + "/warehouse/deliveries/" + shipment.getId() + "/confirm";
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
    void heldOnlyExplainsThroughEndpointsThenSameRequestsSucceedAfterRelease() throws Exception {
        noLedgerReservation();
        String pending = pendingBatch();
        SalesDeliveryRecord shipment = createShipment("12", "6");
        var mvc = shipmentApi();
        String url = allocationUrl(shipment);
        String payload = "{\"allocations\":[{\"finishedGoodsBatchId\":\"" + pending + "\",\"allocatedQty\":6}]}";
        String batchNo = "FG-PENDING-" + factoryId;
        mvc.perform(post(confirmUrl(shipment)).header("Authorization", "Bearer test"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message", containsString(batchNo)))
                .andExpect(jsonPath("$.message", containsString("100 盒")))
                .andExpect(jsonPath("$.heldBatches[0].batchId").value(pending))
                .andExpect(jsonPath("$.heldBatches[0].quantity").value(100))
                .andExpect(jsonPath("$.heldBatches[0].releasePath").doesNotExist())
                .andExpect(jsonPath("$.message", containsString("待检")))
                .andExpect(jsonPath("$.message", containsString("质检放行")))
                .andExpect(jsonPath("$.actionHint", containsString("质量管理")));
        mvc.perform(get(url + "/recommend-fifo").param("productTypeId", productTypeId).param("requiredQty", "6"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty())
                .andExpect(jsonPath("$.actionHint", containsString(batchNo)))
                .andExpect(jsonPath("$.actionHint", containsString("质检放行")));
        var actor = new com.cretas.aims.security.AuthenticatedActor(
                com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, userId, factoryId, "quality_inspector");
        for (boolean allowed : List.of(false, true)) {
            org.mockito.Mockito.when(permissions.hasAnyPermission(org.mockito.ArgumentMatchers.any(User.class),
                    org.mockito.ArgumentMatchers.eq("quality:read_write"))).thenReturn(allowed);
            var result = mvc.perform(get(url + "/recommend-fifo").param("productTypeId", productTypeId)
                            .param("requiredQty", "6").requestAttr(actor.REQUEST_ATTRIBUTE, actor))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.heldBatches[0].batchNumber").value(batchNo));
            if (allowed) result.andExpect(jsonPath("$.heldBatches[0].releasePath").value("/quality/release?batchId=" + pending));
            else result.andExpect(jsonPath("$.heldBatches[0].releasePath").doesNotExist());
        }
        mvc.perform(post(url).requestAttr("userId", userId).contentType("application/json").content(payload))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message", containsString("100 盒")))
                .andExpect(jsonPath("$.errorCode").value("FINISHED_GOODS_PENDING_INSPECTION"))
                .andExpect(jsonPath("$.actionHint", containsString("质量管理")));
        assertThat(shipped(pending)).isZero();
        assertThat(allocatedBatchIds(shipment)).isEmpty();
        release.decide(factoryId, new QcReleaseService.DecisionCommand("FINISHED_GOODS", pending,
                "RELEASED", "成品质检合格"), userId, "QC");
        mvc.perform(get(url + "/recommend-fifo").param("productTypeId", productTypeId).param("requiredQty", "6"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].batchId").value(pending))
                .andExpect(jsonPath("$.actionHint").doesNotExist());
        mvc.perform(post(url).requestAttr("userId", userId).contentType("application/json").content(payload))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.fullyAllocated").value(true));
        mvc.perform(post(confirmUrl(shipment)).header("Authorization", "Bearer test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("SHIPPED"));
        assertThat(shipped(pending)).isEqualByComparingTo("6");
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
    void noStockOrOnlyForeignHeldStockStaysPlain() throws Exception {
        noLedgerReservation();
        var shipment = createShipment("12", "6");
        var mvc = shipmentApi();
        for (boolean foreign : List.of(false, true)) {
            if (foreign) {
                Factory other = new Factory();
                other.setId("X-" + factoryId);
                other.setName(other.getId());
                factories.saveAndFlush(other);
                assertThat(jdbc.update("UPDATE finished_goods_batches SET factory_id = ? WHERE id = ?",
                        other.getId(), pendingBatch())).isOne();
            }
            mvc.perform(post(confirmUrl(shipment)).header("Authorization", "Bearer test"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.message", containsString("可用库存不足")))
                    .andExpect(jsonPath("$.message", org.hamcrest.Matchers.not(containsString("FG-PENDING"))))
                    .andExpect(jsonPath("$.message", org.hamcrest.Matchers.not(containsString("待检"))));
            mvc.perform(get(allocationUrl(shipment) + "/recommend-fifo").param("productTypeId", productTypeId)
                            .param("requiredQty", "6")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isEmpty()).andExpect(jsonPath("$.actionHint").doesNotExist());
        }
    }

    private String pendingBatch() {
        String id = batch("FG-PENDING", "100", "12");
        assertThat(jdbc.update("UPDATE finished_goods_batches SET status = 'PENDING_INSPECTION' WHERE factory_id = ? AND id = ?",
                factoryId, id)).isOne();
        return id;
    }

    private void noLedgerReservation() {
        org.mockito.Mockito.when(reservationLedgerService.activeReservedForLine(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn(BigDecimal.ZERO);
        // 这些表只为血缘夹具写入: 去掉外键, 夹具只写与断言有关的行
        jdbc.execute("DO $$ DECLARE r record; BEGIN FOR r IN SELECT conrelid::regclass AS t, conname FROM pg_constraint "
                + "WHERE contype = 'f' AND conrelid::regclass::text IN ('production_batches', 'material_batches', "
                + "'batch_lineage_edges', 'process_sheet_rows', 'haccp_monitoring_records') LOOP "
                + "EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', r.t, r.conname); END LOOP; END $$");
    }

    private List<String> allocatedBatchIds(SalesDeliveryRecord shipment) {
        return jdbc.queryForList("SELECT finished_goods_batch_id FROM sales_delivery_item_batch_allocations "
                + "WHERE delivery_item_id = ?", String.class, String.valueOf(shipment.getItems().get(0).getId()));
    }

    private BigDecimal shipped(String stockId) {
        return jdbc.queryForObject("SELECT shipped_quantity FROM finished_goods_batches WHERE factory_id = ? AND id = ?",
                BigDecimal.class, factoryId, stockId);
    }

    private void setPlan(String stockId, String plan) {
        assertThat(jdbc.update("UPDATE finished_goods_batches SET production_plan_id = ? WHERE factory_id = ? AND id = ?",
                plan, factoryId, stockId)).isEqualTo(1);
    }

    private long productionBatch(String plan) {
        long id = jdbc.queryForObject("SELECT COALESCE(max(id), 800000) + 1 FROM production_batches", Long.class);
        insertRow("production_batches", Map.of("id", id, "factory_id", factoryId, "batch_number", "LOT-" + id,
                "product_type_id", productTypeId, "product_name", "卤猪蹄", "production_plan_id", plan,
                "status", "COMPLETED", "quantity", 10, "unit", "kg"));
        return id;
    }

    /**
     * QC-B290-N3-R2 F-2 (Steve 12-01 定 B) 真实发货入口: 上游在制批次是退样隔离 (DEFECTIVE, 报损前) ⇒ 发货 409 带提示、
     * 库存不动; 退回量全部报损后转为报废 (SCRAPPED) ⇒ 同一张发运单发得出去。
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"DEFECTIVE", "SCRAPPED"})
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
    @DisplayName("N3-R2 F-2: 上游在制批次退样隔离未报损 ⇒ 发货 409; 全部报损转报废 ⇒ 放行")
    void upstreamWipSampleReturnQuarantineBlocksShipmentUntilWrittenOff(String wipStatus) {
        noLedgerReservation();
        String stockId = batch("FG-UP-WIP", "20", "12");
        SalesDeliveryRecord shipment = createShipment("12", "6");
        String ownPlan = "FG-PLAN-" + factoryId;
        setPlan(stockId, ownPlan);
        long producer = productionBatch(ownPlan);
        String wip = wipMaterial(wipStatus, productionBatch("WIP-PLAN-" + factoryId));
        edge("PRODUCTION_BATCH", String.valueOf(producer), "FINISHED_BATCH", stockId);
        insertRow("batch_lineage_edges", Map.of("id", UUID.randomUUID().toString(), "factory_id", factoryId,
                "edge_type", "WIP_CONSUME", "source_type", "MATERIAL_BATCH", "source_id", wip,
                "target_type", "PRODUCTION_BATCH", "target_id", String.valueOf(producer)));

        if ("SCRAPPED".equals(wipStatus)) {
            assertThat(salesService.shipDelivery(factoryId, shipment.getId(), userId).getStatus())
                    .isEqualTo(SalesDeliveryStatus.SHIPPED);
            assertThat(shipped(stockId)).isEqualByComparingTo("6");
        } else {
            assertThatThrownBy(() -> salesService.shipDelivery(factoryId, shipment.getId(), userId))
                    .isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.getCode()).isEqualTo(409);
                        assertThat(e.getErrorCode()).isEqualTo("QC_RELEASE_BLOCKED_BY_QC_FAILED");
                        assertThat(e.getMessage()).contains(wip);
                        assertThat(e.getActionHint()).contains("其他可发批次");
                    });
            assertThat(shipped(stockId)).isEqualByComparingTo("0");
        }
    }

    /** 在制批次 (生产批次产出, source_doc_type = PRODUCTION_BATCH, 来源生产批次 = producer)。 */
    private String wipMaterial(String status, long producer) {
        String id = "WIP-" + UUID.randomUUID().toString().substring(0, 8);
        insertRow("material_batches", Map.ofEntries(Map.entry("id", id), Map.entry("factory_id", factoryId),
                Map.entry("batch_number", id), Map.entry("product_type_id", productTypeId),
                Map.entry("receipt_quantity", new BigDecimal("2")), Map.entry("used_quantity", new BigDecimal("2")),
                Map.entry("quantity_unit", "kg"), Map.entry("status", status),
                Map.entry("source_doc_type", "PRODUCTION_BATCH"), Map.entry("source_doc_id", String.valueOf(producer)),
                Map.entry("unit_price", 1)));
        return id;
    }

    private String material(String status) {
        String id = "RAW-" + UUID.randomUUID().toString().substring(0, 8);
        insertRow("material_batches", Map.of("id", id, "factory_id", factoryId, "batch_number", id,
                "material_type_id", "M1", "receipt_quantity", new BigDecimal("10"), "quantity_unit", "kg",
                "status", status, "source_doc_type", "MANUAL_ADJUST", "unit_price", 1));
        return id;
    }

    private void edge(String sourceType, String sourceId, String targetType, String targetId) {
        insertRow("batch_lineage_edges", Map.of("id", UUID.randomUUID().toString(), "factory_id", factoryId,
                "edge_type", "TEST_LINEAGE", "source_type", sourceType, "source_id", sourceId,
                "target_type", targetType, "target_id", targetId));
    }

    private void sheetRow(String plan, long batchId, int processOrder) {
        insertRow("process_sheet_rows", Map.of("factory_id", factoryId, "plan_id", plan, "process_code", "luzhu",
                "process_order", processOrder, "client_row_id", UUID.randomUUID().toString(), "batch_id", batchId,
                "batch_number", "LOT-" + batchId, "row_payload", "{}", "row_status", "SAVED",
                "submission_status", "LEGACY"));
    }

    private void deviation(String plan, Integer processOrder, long productionBatchId, String batchNumber) {
        Map<String, Object> row = new java.util.LinkedHashMap<>(Map.of("factory_id", factoryId, "checkpoint_id", 1,
                "batch_number", batchNumber, "monitoring_time", java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()),
                "measured_value", 1, "operator_user_id", userId, "is_deviation", true,
                "production_plan_id", plan, "production_batch_id", productionBatchId));
        if (processOrder != null) {
            row.put("process_order", processOrder);
        }
        insertRow("haccp_monitoring_records", row);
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

    @Test
    @DisplayName("一批都没有: 子单照样建成, 说明是库存不够 (不是规格问题)")
    void noStockAtAllSaysShortfall() {
        SalesDeliveryRecord shipment = createShipment("12", "6");

        assertThat(shipment.getAllocationNotices()).hasSize(1);
        assertThat(shipment.getAllocationNotices().get(0).get("code")).isEqualTo("FIFO_STOCK_SHORTFALL");
        assertThat(jdbc.queryForObject("select count(*) from sales_delivery_records where id = ?",
                Long.class, shipment.getId())).isEqualTo(1L);
    }

    // ------------------------------------------------------------------ fixtures

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
    void disablingTheOnlyEffectiveOverShipCapAllowsAboveOrderQuantity() {
        SalesOrderItem orderItem = seedOrder("10");
        org.mockito.Mockito.when(productPackagingSpecService.resolveSelection(factoryId, productTypeId, "box", null))
                .thenReturn(new ProductPackagingSpecService.PackagingSelection(null, false));
        String key = ThresholdKeys.SALES_DELIVERY_OVER_SHIP_RATE;
        var threshold = new FactoryThreshold();
        threshold.setFactoryId(factoryId);
        threshold.setThresholdKey(key);
        threshold.setCategory(ThresholdCategory.SALES);
        threshold.setValueType(ThresholdValueType.DECIMAL);
        threshold.setThresholdValue("0.10");
        threshold.setDefaultValue("0.10");
        threshold.setEnabled(true);
        thresholdRepository.saveAndFlush(threshold);

        assertThatThrownBy(() -> salesService.createDeliveryRecord(factoryId, overShipRequest(orderItem), userId))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo("DELIVERY_QUANTITY_EXCEEDS_REMAINING");
                    assertThat(error.getMessage()).contains("11");
                });
        assertThat(deliveries.findBySalesOrderId(orderItem.getSalesOrderId())).isEmpty();

        threshold.setEnabled(false);
        thresholdRepository.saveAndFlush(threshold);
        thresholds.invalidate(factoryId, key);
        var delivery = salesService.createDeliveryRecord(factoryId, overShipRequest(orderItem), userId);
        assertThat(jdbc.queryForObject("SELECT delivered_quantity FROM sales_delivery_items WHERE delivery_record_id = ?",
                BigDecimal.class, delivery.getId())).isEqualByComparingTo("12");
    }

    private CreateDeliveryRequest overShipRequest(SalesOrderItem orderItem) {
        var line = new CreateDeliveryRequest.DeliveryItemDTO();
        line.setSalesOrderItemId(orderItem.getId());
        line.setProductTypeId(productTypeId);
        line.setProductName(orderItem.getProductName());
        line.setUnit("box");
        line.setUnitPrice(BigDecimal.ONE);
        line.setDeliveredQuantity(new BigDecimal("12"));
        var request = new CreateDeliveryRequest();
        request.setCustomerId(customerId);
        request.setSalesOrderId(orderItem.getSalesOrderId());
        request.setDeliveryDate(LocalDate.now());
        request.setDeliveryAddress("测试地址");
        request.setItems(List.of(line));
        return request;
    }

    /** 成品批: 1箱 = factor 袋。 */
    private String batch(String number, String qty, String bagsPerBox) {
        FinishedGoodsBatch batch = new FinishedGoodsBatch();
        batch.setFactoryId(factoryId);
        batch.setBatchNumber(number + "-" + factoryId);
        batch.setProductTypeId(productTypeId);
        batch.setProducedQuantity(new BigDecimal(qty));
        batch.setShippedQuantity(BigDecimal.ZERO);
        batch.setReservedQuantity(BigDecimal.ZERO);
        batch.setUnit("box");
        batch.setPackagingUnit("box");
        batch.setPackagingBaseUnit("bag");
        batch.setPackagingFactor(new BigDecimal(bagsPerBox));
        batch.setWarehouseId(warehouseId);
        batch.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
        batch.setProductionDate(LocalDate.now().minusDays(2));
        batch.setExpireDate(LocalDate.now().plusDays(180));
        batch.setOwnership(InventoryOwnership.COMPANY_OWNED);
        return finishedGoods.saveAndFlush(batch).getId();
    }

    private SalesOrderItem seedOrder(String qty) {
        SalesOrder order = new SalesOrder();
        order.setFactoryId(factoryId);
        order.setOrderNumber("SO-Q3-" + UUID.randomUUID());
        order.setCustomerId(customerId);
        order.setOrderDate(LocalDate.now());
        order.setStatus(SalesOrderStatus.FINANCE_APPROVED);
        order.setProcessingMode(SalesProcessingMode.STANDARD_SALE);
        order.setMaterialSupplyMode(MaterialSupplyMode.FACTORY_SUPPLIED);
        order.setCustomerStockFulfillmentMode(CustomerStockFulfillmentMode.ORDER_DRIVEN);
        order.setCreatedBy(userId);
        order = orders.saveAndFlush(order);

        SalesOrderItem orderItem = new SalesOrderItem();
        orderItem.setSalesOrderId(order.getId());
        orderItem.setProductTypeId(productTypeId);
        orderItem.setProductName("卤猪蹄");
        orderItem.setUnit("box");
        orderItem.setQuantity(new BigDecimal(qty));
        orderItem.setProcessingMode(order.getProcessingMode());
        orderItem.setMaterialSupplyMode(order.getMaterialSupplyMode());
        return orderItems.saveAndFlush(orderItem);
    }

    /** 母发货单一行 (规格 1箱 = lineBagsPerBox 袋), 然后走真实入口建子发运单。 */
    private SalesDeliveryRecord createShipment(String lineBagsPerBox, String qty) {
        SalesOrderItem orderItem = seedOrder(qty);
        SalesDeliveryRecord master = new SalesDeliveryRecord();
        master.setFactoryId(factoryId);
        master.setDeliveryNumber("DLV-Q3-" + UUID.randomUUID().toString().substring(0, 8));
        master.setRecordRole("MASTER");
        master.setSalesOrderId(orderItem.getSalesOrderId());
        master.setCustomerId(customerId);
        master.setDeliveryDate(LocalDate.now());
        master.setDeliveryAddress("测试地址");
        master.setStatus(SalesDeliveryStatus.DRAFT);
        master.setShippedBy(userId);
        master.setTotalAmount(BigDecimal.ZERO);
        master = deliveries.saveAndFlush(master);

        SalesDeliveryItem masterItem = new SalesDeliveryItem();
        masterItem.setDeliveryRecordId(master.getId());
        masterItem.setSalesOrderItemId(orderItem.getId());
        masterItem.setProductTypeId(productTypeId);
        masterItem.setProductName("卤猪蹄");
        masterItem.setDeliveredQuantity(new BigDecimal(qty));
        masterItem.setUnit("box");
        masterItem.setPackagingUnit("box");
        masterItem.setPackagingBaseUnit("bag");
        masterItem.setPackagingFactor(new BigDecimal(lineBagsPerBox));
        Long masterItemId = deliveryItems.saveAndFlush(masterItem).getId();

        CreateDeliveryShipmentRequest.Item item = new CreateDeliveryShipmentRequest.Item();
        item.setParentDeliveryItemId(masterItemId);
        item.setQuantity(new BigDecimal(qty));
        CreateDeliveryShipmentRequest request = new CreateDeliveryShipmentRequest();
        request.setIdempotencyKey("q3-" + UUID.randomUUID());
        request.setDeliveryMode("FULL");
        request.setDeliveryMethod("SELF_PICKUP");
        request.setDeliveryAddress("测试地址");
        request.setPlannedShipmentDate(LocalDate.now());
        request.setItems(List.of(item));
        return salesService.createDeliveryShipment(factoryId, master.getId(), request, userId);
    }
}

package com.cretas.aims.integration;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.impl.quality.QualityReturnCreateTool;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;

import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.product.ProductPackagingSpecRepository;
import com.cretas.aims.support.FinishedGoodsPackagingFixture;

import com.cretas.aims.dto.outsource.OutsourceDtos.*;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.QualityReturnOrder;
import com.cretas.aims.entity.QualityInspection;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.WorkProcess;
import com.cretas.aims.entity.User;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.controller.OutsourceOrderController;
import com.cretas.aims.controller.QualityReturnOrderController;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.repository.QualityInspectionRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.WorkProcessRepository;
import com.cretas.aims.service.QualityReturnOrderService.SourceLink;
import com.cretas.aims.entity.Supplier;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.entity.enums.QualityReturnStatus;
import com.cretas.aims.entity.enums.QualityReturnTargetType;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.workprocess.WorkProcessTask;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.ResourceNotFoundException;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.QualityReturnOrderRepository;
import com.cretas.aims.repository.SupplierRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.repository.workprocess.WorkProcessTaskRepository;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.finance.AccountingPeriodService;
import com.cretas.aims.service.finance.impl.ArApServiceImpl;
import com.cretas.aims.service.impl.QualityReturnOrderServiceImpl;
import com.cretas.aims.service.lineage.FinishedBatchProductionAligner;
import com.cretas.aims.service.lineage.LineageEdgeOutbox;
import com.cretas.aims.service.lineage.LineageEdgeRecorder;
import com.cretas.aims.service.lineage.LineageEdgeWriter;
import com.cretas.aims.service.outsource.OutsourceService;
import com.cretas.aims.service.outsource.OutsourceOrderExport;
import com.cretas.aims.utils.ExcelUtil;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import com.cretas.aims.service.quality.release.MaterialBatchHoldService;
import com.cretas.aims.service.quality.release.QcInspectionPolicy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真 PostgreSQL: 委外闭环 (设计 docs/specs/outsource-closed-loop-design.md 第 8 节验收清单)。
 *
 * <ol>
 *   <li>守恒: 每种物料「源批次减少量 = 委外仓净增 + 耗用 + 损耗」, 结单时委外仓结存为 0。</li>
 *   <li>血缘: 委外仓批次 → 产出批次的 OUTSOURCE_PROCESS 边真的落库, 闭包能从产出追到原始源批次 (depth 2)。</li>
 *   <li>超发对平: 超发后直接结单 409 并列出剩余批次; 退料 + 损耗之后才能结单。</li>
 *   <li>加工费: 合格数 × 单价 = AP_INVOICE = 行累计; 不良不计费; 同一 clientRequestId 不重复挂账;
 *       退货产生待审负数 AP_ADJUSTMENT, 审批前供应商余额不变。</li>
 *   <li>阴性对照: 发料超结存 409 且源批次不动 / 耗用超结存 409 / 新收超剩余应收 409 / 同批重复耗用 409 /
 *       缺 clientRequestId 400 / 跨厂 404。</li>
 *   <li>返工: 返工回货不计加工费; 返工成品批次的血缘追到原始源批次; 委外仓批次扣留→放行仍是 RESERVED。</li>
 *   <li>质检退回委外: 未关联任务行照原行为发出; 已关联的发出即走委外退货。</li>
 *   <li>工序委外: 下达后工序 is_outsourced; 收货累加实际产量; 结单后工序 COMPLETED。</li>
 * </ol>
 *
 * <p>schema: 实体由 Hibernate create-drop 建; 委外三张表与加列<b>换成迁移原文</b> (含 CHECK 约束与部分唯一索引),
 * 血缘两张表也用迁移原文 (含闭包触发器)。外键全部摘掉 (一次性库)。业务调用不包事务 ⇒ afterCommit 真的触发。
 *
 * <p>开关: {@code CRETAS_WORKFLOW_PG_VERIFY=true} + {@code CRETAS_WORKFLOW_PG_URL} (库名前缀守卫见
 * {@link DisposablePostgresTargetGuard})。本机跑法: {@code scripts/ci/run-with-test-postgres.sh}。
 */
@SpringBootTest(classes = OutsourceClosedLoopPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class OutsourceClosedLoopPostgresContractTest {

    static final String F = "OS-PG";
    static final String OTHER = "OS-PG-OTHER";
    static final Long USER = 20001L;
    /** 财务审批人 (四眼: 与提交人不同)。 */
    static final Long APPROVER = 20002L;

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({OutsourceService.class, OutsourceOrderExport.class, ExcelUtil.class,
            LineageEdgeRecorder.class, LineageEdgeWriter.class, LineageEdgeOutbox.class,
            FinishedBatchProductionAligner.class, WarehouseResolver.class, QcInspectionPolicy.class,
            ArApServiceImpl.class, QualityReturnOrderServiceImpl.class, MaterialBatchHoldService.class,
            UnitContractServiceImpl.class, ToolRegistry.class, QualityReturnCreateTool.class,
            com.cretas.aims.service.finance.FinancePaymentReferenceLock.class,
            com.cretas.aims.service.inventory.FinishedGoodsInboundLedgerService.class})
    static class Runtime {
        @Bean
        com.cretas.aims.service.governance.ToolSimilarityService toolSimilarityService() {
            return Mockito.mock(com.cretas.aims.service.governance.ToolSimilarityService.class);
        }

        /** 会计期间闸不在本测试范围: 一律开放。 */
        @Bean
        AccountingPeriodService accountingPeriodService() {
            return Mockito.mock(AccountingPeriodService.class);
        }
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password",
                () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired OutsourceService outsource;
    @Autowired OutsourceOrderExport orderExport;
    @Autowired FinishedGoodsBatchRepository finishedGoods;
    @Autowired ProductPackagingSpecRepository packagingSpecs;
    @Autowired QualityReturnOrderServiceImpl qualityReturns;
    @Autowired ToolRegistry tools;
    @Autowired ArApServiceImpl arAp;
    @Autowired MaterialBatchRepository batches;
    @Autowired SupplierRepository suppliers;
    @Autowired ProductTypeRepository productTypes;
    @Autowired ProductionPlanRepository plans;
    @Autowired FactoryWarehouseRepository warehouses;
    @Autowired WorkProcessTaskRepository tasks;
    @Autowired QualityReturnOrderRepository qros;
    @Autowired QualityInspectionRepository inspections;
    @Autowired ProductionBatchRepository productionBatches;
    @Autowired WorkProcessRepository workProcesses;
    @Autowired MaterialBatchHoldService holds;
    @Autowired PlatformTransactionManager txManager;

    @BeforeAll
    void schema() throws Exception {
        for (String t : new String[]{"outsource_movements", "outsource_order_lines", "outsource_orders", "quality_return_orders",
                "batch_lineage_closure", "batch_lineage_edges"}) {
            jdbc.execute("DROP TABLE IF EXISTS " + t + " CASCADE");
        }
        jdbc.execute(migration("db/flyway/V20260821_02__batch_lineage_schema.sql"));
        jdbc.execute(migration("db/flyway/V20261101_43__batch_lineage_edges_refkey_unique.sql"));
        jdbc.execute(migration("db/flyway/V20260603_12__quality_return_orders.sql"));
        jdbc.execute(migration("db/flyway/V20261115_31__outsource_orders.sql"));
        jdbc.execute(migration("db/flyway/V20261127_31__quality_return_resolution.sql"));
        jdbc.execute("DO $$ DECLARE r record; BEGIN "
                + "FOR r IN SELECT conrelid::regclass AS t, conname FROM pg_constraint "
                + "WHERE contype = 'f' AND connamespace = 'public'::regnamespace LOOP "
                + "EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', r.t, r.conname); END LOOP; END $$");
        seed();
    }

    // ==================== 1. 整单委外 (成品): 守恒 + 超发对平 + 加工费 + 退货返工 ====================

    @Test
    @Order(1)
    void wholeOrderClosedLoopConservesStockAndChargesFeeOnGoodOnly() {
        OrderDetail d = outsource.create(F, new CreateOrderRequest("OS-SUP", LocalDate.now().plusDays(7), "PG",
                List.of(new CreateLineRequest("WHOLE", null, null, "FINISHED", "OS-FIN", "包",
                        new BigDecimal("40"), new BigDecimal("0.60"), null))), USER);
        String orderId = d.id();
        String lineId = d.lines().get(0).id();
        outsource.release(F, orderId, USER);
        String whId = jdbc.queryForObject("select outsource_warehouse_id from outsource_orders where id = ?",
                String.class, orderId);
        assertThat(jdbc.queryForObject("select type from factory_warehouses where id = ?", String.class, whId))
                .isEqualTo("OUTSOURCE");

        // 阴性对照: 发料超过源批次结存 → 409, 源批次不动
        assertThatThrownBy(() -> outsource.issue(F, orderId, lineId, new IssueRequest("REQ-ISSUE-BAD", null,
                List.of(new BatchQuantity("OS-RAW", new BigDecimal("1000")))), USER))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", "OUTSOURCE_ISSUE_INSUFFICIENT_STOCK");
        assertThat(used("OS-RAW")).isEqualByComparingTo("0");

        // 超发: 计划 40 包, 发 60kg 原料 + 50 个包材
        outsource.issue(F, orderId, lineId, new IssueRequest("REQ-ISSUE-1", null, List.of(
                new BatchQuantity("OS-RAW", new BigDecimal("60")),
                new BatchQuantity("OS-PACK", new BigDecimal("50")))), USER);
        assertThat(used("OS-RAW")).isEqualByComparingTo("60");
        List<Map<String, Object>> osBatches = jdbc.queryForList(
                "select id, material_type_id, status, receipt_quantity from material_batches "
                        + "where factory_id = ? and source_doc_type = 'OUTSOURCE_ISSUE' and source_doc_id = ?", F, lineId);
        assertThat(osBatches).hasSize(2).allSatisfy(r -> {
            // D13: 委外厂手里的料不是 AVAILABLE
            assertThat(r.get("status")).isEqualTo(MaterialBatchStatus.RESERVED.name());
        });
        String osRaw = idOf(osBatches, "MT-RAW");
        String osPack = idOf(osBatches, "MT-PACK");
        // 「一定会发生」: 发料的 MATERIAL_TRANSFER 边真的落库 (afterCommit 真跑了)
        assertThat(count("select count(*) from batch_lineage_edges where factory_id = ? and edge_type = 'MATERIAL_TRANSFER'"))
                .isEqualTo(2);

        // 中7: 委外仓批次被扣留 (AI 冻结入口) 再放行, 必须回 RESERVED, 不能变 AVAILABLE 被领料 / FEFO 选中
        String osRawNo = batches.findById(osRaw).orElseThrow().getBatchNumber();
        assertThat(holds.freeze(F, osRawNo, "PG 扣留", USER).held()).isTrue();
        assertThat(status(osRaw)).isEqualTo(MaterialBatchStatus.INSPECTING.name());
        BigDecimal heldQuantity = current(osRaw);
        int heldOutputs = count("select count(*) from finished_goods_batches where factory_id = ?");
        int heldMoves = count("select count(*) from outsource_movements where factory_id = ?");
        int heldConsumptions = count("select count(*) from material_consumptions where factory_id = ?");
        assertThatThrownBy(() -> outsource.registerLoss(F, orderId, lineId,
                new LossRequest("HELD-LOSS", null, List.of(new BatchQuantity(osRaw, BigDecimal.ONE)), "损耗"), USER))
                .isInstanceOf(BusinessException.class).hasFieldOrPropertyWithValue("errorCode", "MATERIAL_BATCH_INSPECTING");
        assertThatThrownBy(() -> outsource.receive(F, orderId, lineId,
                new ReceiveRequest("HELD-RECEIVE", null, BigDecimal.ONE, BigDecimal.ZERO,
                        List.of(new BatchQuantity(osRaw, BigDecimal.ONE))), USER))
                .isInstanceOf(BusinessException.class).hasFieldOrPropertyWithValue("errorCode", "MATERIAL_BATCH_INSPECTING");
        assertThat(current(osRaw)).isEqualByComparingTo(heldQuantity);
        assertThat(status(osRaw)).isEqualTo(MaterialBatchStatus.INSPECTING.name());
        assertThat(count("select count(*) from finished_goods_batches where factory_id = ?")).isEqualTo(heldOutputs);
        assertThat(count("select count(*) from outsource_movements where factory_id = ?")).isEqualTo(heldMoves);
        assertThat(count("select count(*) from material_consumptions where factory_id = ?")).isEqualTo(heldConsumptions);
        MaterialBatch held = batches.findById(osRaw).orElseThrow();
        held.setStatus(MaterialBatchHoldService.releaseTarget(held, MaterialBatchStatus.AVAILABLE));
        batches.saveAndFlush(held);
        assertThat(status(osRaw)).isEqualTo(MaterialBatchStatus.RESERVED.name());
        List<String> fefo = batches.findAvailableBatchesFEFO(F, "MT-RAW").stream().map(MaterialBatch::getId).toList();
        assertThat(fefo).as("阳性对照: 我方仓原料批次照常可选").contains("OS-RAW").doesNotContain(osRaw);

        // 中6: 写接口不带 clientRequestId → 400, 不落任何收发
        int movesBefore = count("select count(*) from outsource_movements where factory_id = ?");
        assertThatThrownBy(() -> outsource.receive(F, orderId, lineId, new ReceiveRequest(null, null,
                new BigDecimal("1"), BigDecimal.ZERO, List.of(new BatchQuantity(osRaw, new BigDecimal("1")))), USER))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", "OUTSOURCE_REQUEST_ID_REQUIRED");
        assertThat(count("select count(*) from outsource_movements where factory_id = ?")).isEqualTo(movesBefore);

        // 中3: 新收超过剩余应收 (计划 40, 收合格 10000) → 409, 不建产出批次、不挂应付
        assertThatThrownBy(() -> outsource.receive(F, orderId, lineId, new ReceiveRequest("REQ-RC-OVER", null,
                new BigDecimal("10000"), BigDecimal.ZERO, List.of(new BatchQuantity(osRaw, new BigDecimal("0.001")))), USER))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", "OUTSOURCE_RECEIVE_EXCEEDS_REMAINING");
        assertThatThrownBy(() -> outsource.receive(F, orderId, lineId, new ReceiveRequest("REQ-RC-OVER2", null,
                new BigDecimal("39"), new BigDecimal("2"), List.of(new BatchQuantity(osRaw, new BigDecimal("1")))), USER))
                .as("边界: 合格 39 + 不良 2 = 41 > 40")
                .hasFieldOrPropertyWithValue("errorCode", "OUTSOURCE_RECEIVE_EXCEEDS_REMAINING");
        assertThat(count("select count(*) from finished_goods_batches where factory_id = ?")).isZero();
        assertThat(count("select count(*) from ar_ap_transactions where factory_id = ?")).isZero();

        // 中4: 同一委外仓批次两条耗用 (40 + 40 > 结存 60, 每条单看都没超) → 409 而不是撞库约束 500
        assertThatThrownBy(() -> outsource.receive(F, orderId, lineId, new ReceiveRequest("REQ-RC-DUP", null,
                new BigDecimal("38"), new BigDecimal("2"), List.of(new BatchQuantity(osRaw, new BigDecimal("40")),
                        new BatchQuantity(osRaw, new BigDecimal("40")))), USER))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", "OUTSOURCE_CONSUMPTION_DUPLICATED");
        assertThat(current(osRaw)).isEqualByComparingTo("60");

        // 阴性对照: 耗用超过委外仓结存 → 409
        assertThatThrownBy(() -> outsource.receive(F, orderId, lineId, new ReceiveRequest("REQ-RC-BAD", null,
                new BigDecimal("38"), new BigDecimal("2"),
                List.of(new BatchQuantity(osRaw, new BigDecimal("61")))), USER))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", "OUTSOURCE_BALANCE_INSUFFICIENT");

        BigDecimal supplierBefore = supplierBalance();
        var carton = packagingSpecs.saveAndFlush(
                FinishedGoodsPackagingFixture.carton(F, "OS-FIN", "包"));
        ReceiveRequest rc = new ReceiveRequest("REQ-RC-1", null, new BigDecimal("38"), new BigDecimal("2"),
                List.of(new BatchQuantity(osRaw, new BigDecimal("50")), new BatchQuantity(osPack, new BigDecimal("40"))));
        outsource.receive(F, orderId, lineId, rc, USER);
        outsource.receive(F, orderId, lineId, rc, USER);   // 重复提交: 幂等命中, 不重复挂账也不重复耗料

        // 加工费 = 合格 38 × 0.60 = 22.80; 不良 2 不计费
        List<Map<String, Object>> ap = jdbc.queryForList("select amount, transaction_type from ar_ap_transactions "
                + "where factory_id = ? and source_type = 'OUTSOURCE_RECEIVE'", F);
        assertThat(ap).hasSize(1);
        assertThat((BigDecimal) ap.get(0).get("amount")).isEqualByComparingTo("22.80");
        assertThat(ap.get(0).get("transaction_type")).isEqualTo("AP_INVOICE");
        assertThat(lineFee(lineId)).isEqualByComparingTo("22.80");
        assertThat(supplierBalance().subtract(supplierBefore)).isEqualByComparingTo("22.80");
        assertThat(sumConsumption(osRaw, "OUTSOURCE_RECEIVE")).isEqualByComparingTo("50");
        assertThat(count("select count(*) from material_consumptions where factory_id = ? and production_plan_id is not null"))
                .as("委外耗用不挂计划 (成本随产出单价传递, 挂了会被计划成本再算一次)").isZero();

        // 产出: 合格成品批次单价 = (耗用成本 × 38/40 + 22.80) / 38; 耗用成本 = 50×2.00 + 40×0.10 = 104
        Map<String, Object> good = jdbc.queryForMap("select id, produced_quantity, unit_cost, status from finished_goods_batches "
                + "where factory_id = ? and status <> 'DEFECTIVE' and remark like '委外收货%'", F);
        assertThat((BigDecimal) good.get("produced_quantity")).isEqualByComparingTo("38");
        assertThat((BigDecimal) good.get("unit_cost")).isEqualByComparingTo("3.2000");   // (98.8 + 22.8) / 38
        Map<String, Object> defect = jdbc.queryForMap("select id, produced_quantity, unit_cost from finished_goods_batches "
                + "where factory_id = ? and status = 'DEFECTIVE'", F);
        assertThat((BigDecimal) defect.get("produced_quantity")).isEqualByComparingTo("2");
        assertThat((BigDecimal) defect.get("unit_cost")).isEqualByComparingTo("2.6000");  // 104 / 40
        String goodId = (String) good.get("id");
        // B291: each outsource output batch writes one OUTSOURCE_RECEIPT row (not production); the replay adds none
        assertThat(jdbc.queryForList("select source_type || ':' || trim(trailing '.' from trim(trailing '0' from quantity::text))"
                + " from finished_goods_inbound_ledger where factory_id = ? and finished_goods_batch_id in (?, ?)"
                + " and deleted_at is null order by quantity desc", String.class, F, goodId, defect.get("id")))
                .containsExactly("OUTSOURCE_RECEIPT:38", "OUTSOURCE_RECEIPT:2");
        FinishedGoodsPackagingFixture.assertSnapshot(finishedGoods.findById(goodId).orElseThrow(), carton);
        FinishedGoodsPackagingFixture.assertSnapshot(
                finishedGoods.findById((String) defect.get("id")).orElseThrow(), carton);
        packagingSpecs.delete(carton);

        // 血缘: 原始源批次 OS-RAW 是合格成品的 depth-2 祖先 (OS-RAW → 委外仓批次 → 成品)
        assertThat(count("select count(*) from batch_lineage_edges where factory_id = ? and edge_type = 'OUTSOURCE_PROCESS'"))
                .isEqualTo(4);   // 2 个委外仓批次 × (合格 + 不良)
        List<Map<String, Object>> anc = jdbc.queryForList("select ancestor_id, depth from batch_lineage_closure "
                + "where factory_id = ? and descendant_type = 'FINISHED_BATCH' and descendant_id = ? and depth > 0", F, goodId);
        assertThat(anc).anySatisfy(r -> {
            assertThat(r.get("ancestor_id")).isEqualTo("OS-RAW");
            assertThat(((Number) r.get("depth")).intValue()).isEqualTo(2);
        });

        // 退货返工 5 包: 加工费冲减 3.00 挂待审调整, 审批前供应商余额不变
        BigDecimal beforeReturn = supplierBalance();
        outsource.returnGoods(F, orderId, lineId, new GoodsReturnRequest("REQ-GR-1", null, goodId,
                new BigDecimal("5"), "封口不良"), USER, null);
        Map<String, Object> adj = jdbc.queryForMap("select id, amount, approval_status, transaction_type from ar_ap_transactions "
                + "where factory_id = ? and source_type = 'OUTSOURCE_GOODS_RETURN'", F);
        assertThat((BigDecimal) adj.get("amount")).isEqualByComparingTo("-3.00");
        assertThat(adj.get("approval_status")).isEqualTo("PENDING");
        assertThat(adj.get("transaction_type")).isEqualTo("AP_ADJUSTMENT");
        assertThat(supplierBalance()).isEqualByComparingTo(beforeReturn);
        // 复审 中2: 冲减还待审 ⇒ 行上 (毛额) 与展示的有效加工费都还是 22.80, 不在退货当时就扣
        assertThat(lineFee(lineId)).isEqualByComparingTo("22.80");
        assertThat(detailFee(orderId)).as("[待审不扣] 退货当时有效加工费不变").isEqualByComparingTo("22.80");
        // 财务驳回: 实际照原额付 ⇒ 有效加工费仍 22.80, 供应商余额不动
        arAp.rejectAdjustment(F, (String) adj.get("id"), APPROVER, "PG 驳回: 委外厂不认");
        assertThat(jdbc.queryForObject("select approval_status from ar_ap_transactions where id = ?", String.class,
                adj.get("id"))).isEqualTo("REJECTED");
        assertThat(detailFee(orderId)).as("[驳回] 有效加工费 = 毛额").isEqualByComparingTo("22.80");
        assertThat(supplierBalance()).isEqualByComparingTo(beforeReturn);

        // 超发对平 (阴性对照): 委外厂还剩 原料 10 + 包材 10, 另有返工待收 5 → 结单 409 并逐批列出
        assertThatThrownBy(() -> outsource.close(F, orderId, USER))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", "OUTSOURCE_CLOSE_BALANCE_NOT_ZERO")
                .hasMessageContaining("还剩 10")
                .hasMessageContaining("返工待收 5");

        // 返工回货 5: 不耗料, 不再计加工费 (中5: 退货冲减已挂待审调整, 返工再计费 = 驳回时多付一笔)
        BigDecimal rawBalanceBefore = current(osRaw);
        outsource.receive(F, orderId, lineId, new ReceiveRequest("REQ-RC-RW", null, new BigDecimal("5"),
                BigDecimal.ZERO, null), USER);
        assertThat(current(osRaw)).isEqualByComparingTo(rawBalanceBefore);
        assertThat(lineFee(lineId)).isEqualByComparingTo("22.80");
        assertThat(detailFee(orderId)).isEqualByComparingTo("22.80");
        assertThat(jdbc.queryForObject("select coalesce(sum(amount), 0) from ar_ap_transactions "
                + "where factory_id = ? and source_type = 'OUTSOURCE_RECEIVE'", BigDecimal.class, F))
                .as("返工回货不新挂应付").isEqualByComparingTo("22.80");

        // 高2: 返工回来的新成品批次能追到原始源批次 (OS-RAW / OS-PACK → 委外仓批次 → 返工成品, depth 2)
        String reworkId = jdbc.queryForObject("select id from finished_goods_batches where factory_id = ? "
                + "and status <> 'DEFECTIVE' and remark like '委外收货%' and id <> ?", String.class, F, goodId);
        FinishedGoodsPackagingFixture.assertNoSnapshot(finishedGoods.findById(reworkId).orElseThrow());
        FinishedGoodsPackagingFixture.assertSnapshot(finishedGoods.findById(goodId).orElseThrow(), carton);
        assertThat(count("select count(*) from batch_lineage_edges where factory_id = ? and edge_type = 'OUTSOURCE_PROCESS' "
                + "and target_type = 'FINISHED_BATCH' and target_id = '" + reworkId + "'"))
                .as("返工成品批次的上游边 = 被退批次耗用的 2 个委外仓批次").isEqualTo(2);
        List<Map<String, Object>> reworkAnc = jdbc.queryForList("select ancestor_id, depth from batch_lineage_closure "
                + "where factory_id = ? and descendant_type = 'FINISHED_BATCH' and descendant_id = ? and depth > 0",
                F, reworkId);
        assertThat(reworkAnc).anySatisfy(r -> {
            assertThat(r.get("ancestor_id")).isEqualTo("OS-RAW");
            assertThat(((Number) r.get("depth")).intValue()).isEqualTo(2);
        }).anySatisfy(r -> assertThat(r.get("ancestor_id")).isEqualTo("OS-PACK"));

        // 退料 6 原料 (回到原批次) + 损耗 原料 4 / 包材 10 (原因必填)
        outsource.returnMaterial(F, orderId, lineId, new MaterialReturnRequest("REQ-MR-1", null,
                List.of(new BatchQuantity(osRaw, new BigDecimal("6")))), USER);
        assertThat(used("OS-RAW")).isEqualByComparingTo("54");
        assertThatThrownBy(() -> outsource.registerLoss(F, orderId, lineId, new LossRequest("REQ-LS-BAD", null,
                List.of(new BatchQuantity(osRaw, new BigDecimal("4"))), " "), USER))
                .hasFieldOrPropertyWithValue("errorCode", "OUTSOURCE_LOSS_REASON_REQUIRED");
        outsource.registerLoss(F, orderId, lineId, new LossRequest("REQ-LS-1", null, List.of(
                new BatchQuantity(osRaw, new BigDecimal("4")), new BatchQuantity(osPack, new BigDecimal("10"))),
                "委外厂报损: 封口试机"), USER);

        OrderDetail closed = outsource.close(F, orderId, USER);
        assertThat(closed.status()).isEqualTo("CLOSED");
        assertThat(closed.lines().get(0).status()).isEqualTo("COMPLETED");

        // 守恒: 源批次减少量 = 委外仓净增(0) + 耗用 + 损耗
        assertThat(used("OS-RAW")).isEqualByComparingTo(
                sumConsumption(osRaw, "OUTSOURCE_RECEIVE").add(sumConsumption(osRaw, "OUTSOURCE_LOSS")).add(current(osRaw)));
        assertThat(used("OS-PACK")).isEqualByComparingTo(
                sumConsumption(osPack, "OUTSOURCE_RECEIVE").add(sumConsumption(osPack, "OUTSOURCE_LOSS")).add(current(osPack)));
        assertThat(current(osRaw)).isEqualByComparingTo("0");
        assertThat(current(osPack)).isEqualByComparingTo("0");

        // 跨厂 404
        assertThatThrownBy(() -> outsource.detail(OTHER, orderId)).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> outsource.close(OTHER, orderId, USER)).isInstanceOf(ResourceNotFoundException.class);
    }

    // ==================== 2. 工序委外 (半成品): 工序任务状态与产量 ====================

    @Test
    @Order(2)
    void processOutsourceDrivesWorkProcessTask() {
        OrderDetail d = outsource.create(F, new CreateOrderRequest("OS-SUP", null, null,
                List.of(new CreateLineRequest("PROCESS", "OS-PLAN", 9001L, "SEMI", "OS-SEMI", "kg",
                        new BigDecimal("10"), new BigDecimal("1.50"), null))), USER);
        String orderId = d.id();
        String lineId = d.lines().get(0).id();
        outsource.release(F, orderId, USER);
        WorkProcessTask t = tasks.findById(9001L).orElseThrow();
        assertThat(t.getIsOutsourced()).isTrue();
        assertThat(t.getOutsourceLineId()).isEqualTo(lineId);

        outsource.issue(F, orderId, lineId, new IssueRequest("REQ-P-ISSUE", null,
                List.of(new BatchQuantity("OS-RAW2", new BigDecimal("12")))), USER);
        assertThat(tasks.findById(9001L).orElseThrow().getStatus()).isEqualTo(WorkProcessTask.Status.IN_PROGRESS);
        String os = jdbc.queryForObject("select id from material_batches where source_doc_type = 'OUTSOURCE_ISSUE' "
                + "and source_doc_id = ?", String.class, lineId);

        outsource.receive(F, orderId, lineId, new ReceiveRequest("REQ-P-RC", null, new BigDecimal("10"),
                BigDecimal.ZERO, List.of(new BatchQuantity(os, new BigDecimal("12")))), USER);
        assertThat(tasks.findById(9001L).orElseThrow().getActualQuantity()).isEqualByComparingTo("10");
        // 半成品批次: 车间仓, 单价 = (12 × 3.00 + 10 × 1.50) / 10 = 5.10
        Map<String, Object> semi = jdbc.queryForMap("select id, unit_price, product_type_id, warehouse_id, status "
                + "from material_batches where source_doc_type = 'OUTSOURCE_RECEIVE' and source_doc_id = ?", lineId);
        assertThat((BigDecimal) semi.get("unit_price")).isEqualByComparingTo("5.10");
        assertThat(semi.get("product_type_id")).isEqualTo("OS-SEMI");
        assertThat(semi.get("warehouse_id")).isEqualTo("WH-WKS-ID");
        assertThat(count("select count(*) from batch_lineage_edges where factory_id = ? and edge_type = 'OUTSOURCE_PROCESS' "
                + "and target_type = 'MATERIAL_BATCH' and target_id = '" + semi.get("id") + "'")).isEqualTo(1);

        outsource.close(F, orderId, USER);
        WorkProcessTask done = tasks.findById(9001L).orElseThrow();
        assertThat(done.getStatus()).isEqualTo(WorkProcessTask.Status.COMPLETED);
        assertThat(done.getOutsourceFeeAmount()).isEqualByComparingTo("15.00");
        // 复审 低2: 销售订单加工费 (processingFeeForPlans) 走批量查; 没有委外行的计划 ⇒ null 不伪造 0
        assertThat(outsource.processingFeeForPlans(F, List.of("OS-PLAN", "NO-SUCH-PLAN"))).isEqualByComparingTo("15.00");
        assertThat(outsource.processingFeeForPlans(F, List.of("NO-SUCH-PLAN"))).isNull();
    }

    // ==================== 3. 质检退回委外: 未关联任务行保持原行为 (高1: 关联入口未接上前不收紧) ====================

    @Test
    @Order(3)
    void subcontractQualityReturnWithoutLineStillShipsAsBefore() {
        QualityReturnOrder q = new QualityReturnOrder();
        q.setId("OS-QRO-1");
        q.setFactoryId(F);
        q.setReturnNumber("QR-OS-1");
        q.setQualityInspectionId("QI-X");
        q.setTargetType(QualityReturnTargetType.SUBCONTRACT);
        q.setTargetId("OS-SUP");
        q.setQuantity(new BigDecimal("1"));
        q.setStatus(QualityReturnStatus.CONFIRMED);
        q.setCreatedBy(USER);
        qros.saveAndFlush(q);
        int movesBefore = count("select count(*) from outsource_movements where factory_id = ?");
        qualityReturns.ship(F, "OS-QRO-1", "SF123", USER);
        assertThat(qros.findById("OS-QRO-1").orElseThrow().getStatus()).isEqualTo(QualityReturnStatus.SHIPPED);
        assertThat(count("select count(*) from outsource_movements where factory_id = ?"))
                .as("未关联: 只记单发出, 不动委外库存").isEqualTo(movesBefore);
    }

    // ==================== 4. 质检退回委外: 已关联任务行 → 发出即退货返工 ====================

    @Test
    @Order(4)
    void linkedSubcontractQualityReturnShipsThroughOutsourceReturn() throws Exception {
        OrderDetail d = outsource.create(F, new CreateOrderRequest("OS-SUP", null, null,
                List.of(new CreateLineRequest("WHOLE", null, null, "FINISHED", "OS-FIN", "包",
                        new BigDecimal("10"), new BigDecimal("1.00"), null))), USER);
        String orderId = d.id();
        String lineId = d.lines().get(0).id();
        outsource.release(F, orderId, USER);
        outsource.issue(F, orderId, lineId, new IssueRequest("REQ-Q-ISSUE", null,
                List.of(new BatchQuantity("OS-RAW2", new BigDecimal("5")))), USER);
        String os = jdbc.queryForObject("select id from material_batches where source_doc_type = 'OUTSOURCE_ISSUE' "
                + "and source_doc_id = ?", String.class, lineId);
        OrderDetail rc = outsource.receive(F, orderId, lineId, new ReceiveRequest("REQ-Q-RC", null, new BigDecimal("10"),
                BigDecimal.ZERO, List.of(new BatchQuantity(os, new BigDecimal("5")))), USER);
        String fg = rc.movements().stream().filter(m -> "RECEIVE".equals(m.movementType()) && m.parentMovementId() == null)
                .map(MovementView::targetBatchId).findFirst().orElseThrow();

        String inspectedNumber = finishedGoods.findById(fg).orElseThrow().getBatchNumber();
        var inspection = failedInspection(productionBatch(inspectedNumber), null);
        var otherInspection = failedInspection(productionBatch("QI-WRONG-BATCH"), null);
        assertThat(qualityReturns.targets(F, inspection.getId()))
                .singleElement().satisfies(target -> {
                    assertThat(target.id()).isEqualTo(orderId);
                    assertThat(target.outsourceLineId()).isEqualTo(lineId);
                    assertThat(target.sourceBatchId()).isEqualTo(fg);
                    assertThat(target.maxQuantity()).isEqualByComparingTo("10");
                });
        assertConflict(() -> qualityReturns.createDraft(F, otherInspection.getId(),
                QualityReturnTargetType.SUBCONTRACT, orderId, null, null, new BigDecimal("2"), "包", null,
                new SourceLink(lineId, fg), USER));
        var input = new HashMap<String, Object>(java.util.Map.of(
                "qualityInspectionId", inspection.getId(), "targetType", "SUBCONTRACT",
                "quantity", 2, "unit", "包"));
        var missingSource = java.util.Map.of(
                "zh-CN", "来源委外单号",
                "en-US", "outsource order number",
                "it-IT", "numero dell’ordine");
        int draftsBefore = count("select count(*) from quality_return_orders where factory_id = ?");
        for (var translation : missingSource.entrySet()) {
            try (var ignored = RequestLocaleContext.bind(translation.getKey())) {
                var denied = executeQualityReturnTool(input);
                assertThat(denied.path("success").asBoolean()).isFalse();
                assertThat(denied.toString()).contains(translation.getValue());
            }
        }
        assertThat(count("select count(*) from quality_return_orders where factory_id = ?")).isEqualTo(draftsBefore);
        jdbc.update("""
                INSERT INTO outsource_orders
                    (id, factory_id, order_no, supplier_id, status, created_by, created_at, updated_at)
                VALUES ('QI-FOREIGN-ORDER', ?, 'QI-FOREIGN-ORDER-NO', 'OS-SUP', 'DRAFT', ?, NOW(), NOW())
                """, OTHER, USER);
        input.put("sourceOrderNo", "QI-FOREIGN-ORDER-NO");
        var crossFactory = executeQualityReturnTool(input);
        assertThat(crossFactory.path("errorCode").asInt()).isEqualTo(409);
        assertThat(crossFactory.path("success").asBoolean()).isFalse();
        assertThat(count("select count(*) from quality_return_orders where factory_id = ?")).isEqualTo(draftsBefore);
        input.put("sourceOrderNo", d.orderNo());
        var created = executeQualityReturnTool(input);
        assertThat(created.path("success").asBoolean()).as(created.toString()).isTrue();
        assertThat(created.path("data").path("message").asText()).contains(d.orderNo());
        String draftId = created.path("data").path("id").asText();
        var aiDraft = qros.findById(draftId).orElseThrow();
        assertThat(aiDraft.getFactoryId()).isEqualTo(F);
        assertThat(aiDraft.getCreatedBy()).isEqualTo(USER);
        assertThat(aiDraft.getStatus()).isEqualTo(QualityReturnStatus.DRAFT);
        assertThat(aiDraft.getTargetId()).isEqualTo(orderId);
        assertThat(aiDraft.getOutsourceLineId()).isEqualTo(lineId);
        assertThat(aiDraft.getSourceBatchId()).isEqualTo(fg);
        input.put("qualityInspectionId", otherInspection.getId());
        assertThat(executeQualityReturnTool(input).path("errorCode").asInt()).isEqualTo(409);
        assertThat(count("select count(*) from quality_return_orders where factory_id = ?")).isEqualTo(draftsBefore + 1);
        input.put("qualityInspectionId", inspection.getId());
        input.remove("sourceOrderNo");
        input.put("targetId", orderId);
        input.put("outsourceLineId", lineId);
        input.put("sourceBatchId", fg);
        var linkedDraft = executeQualityReturnTool(input);
        assertThat(linkedDraft.path("success").asBoolean()).as(linkedDraft.toString()).isTrue();
        assertThat(qros.findById(linkedDraft.path("data").path("id").asText()).orElseThrow()
                .getSourceBatchId()).isEqualTo(fg);

        var q = qualityReturns.createDraft(F, inspection.getId(), QualityReturnTargetType.SUBCONTRACT,
                orderId, null, null, new BigDecimal("2"), "包", "返工", new SourceLink(lineId, fg), USER);
        assertThat(q.getStatus()).isEqualTo(QualityReturnStatus.DRAFT);
        assertThat(q.getOutsourceLineId()).isEqualTo(lineId);
        assertThat(q.getSourceBatchId()).isEqualTo(fg);
        assertThatThrownBy(() -> qualityReturns.confirm(OTHER, q.getId(), USER))
                .isInstanceOf(ResourceNotFoundException.class);
        qualityReturns.confirm(F, q.getId(), USER);
        assertConflict(() -> qualityReturns.ship(F, q.getId(), "SF456", USER));
        var permissionService = Mockito.mock(PermissionService.class);
        var users = Mockito.mock(UserRepository.class);
        var mobileService = Mockito.mock(MobileService.class);
        var user = new User();
        user.setId(USER);
        user.setFactoryId(F);
        Mockito.when(users.findById(USER)).thenReturn(java.util.Optional.of(user));
        Mockito.when(mobileService.getUserFromToken("test-token")).thenReturn(UserDTO.builder().id(USER).build());
        Mockito.when(permissionService.hasAnyPermission(user, "quality:read_write")).thenReturn(true);
        var mvc = MockMvcBuilders.standaloneSetup(new QualityReturnOrderController(qualityReturns, mobileService))
                .addInterceptors(new PermissionInterceptor(permissionService, users, new com.fasterxml.jackson.databind.ObjectMapper()))
                .build();
        var request = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(
                        "/api/mobile/{factoryId}/quality-return-orders/{id}/ship-for-rework", F, q.getId())
                .requestAttr("userId", USER).header("Authorization", "Bearer test-token")
                .contentType("application/json").content("{\"shippingTrackingNo\":\"SF456\"}");
        mvc.perform(request).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
        assertThat(qualityReturns.get(F, q.getId()).getStatus()).isEqualTo(QualityReturnStatus.CONFIRMED);
        assertThat(goodsReturnAdjCount(lineId)).isZero();
        Mockito.when(permissionService.hasAllPermissions(user, "quality:read_write", "production:read_write")).thenReturn(true);
        mvc.perform(request).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        assertConflict(() -> qualityReturns.shipForRework(F, q.getId(), "SF456", USER));
        assertConflict(() -> qualityReturns.voidConfirmed(F, q.getId(), "误建", USER));
        assertThat(qros.findById(q.getId()).orElseThrow().getStatus()).isEqualTo(QualityReturnStatus.SHIPPED);
        assertThat(jdbc.queryForObject("select quantity from outsource_movements where movement_type = 'GOODS_RETURN' "
                + "and quality_return_order_id = ? and factory_id = ? and line_id = ? and source_batch_id = ? and unit = ?",
                BigDecimal.class, q.getId(), F, lineId, fg, "包")).isEqualByComparingTo("2");
        assertThat(goodsReturnAdjCount(lineId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select rework_pending_quantity from outsource_order_lines where id = ?",
                BigDecimal.class, lineId)).isEqualByComparingTo("2");
        assertThat(jdbc.queryForObject("select produced_quantity from finished_goods_batches where id = ?",
                BigDecimal.class, fg)).isEqualByComparingTo("8");
        qualityReturns.close(F, q.getId(), "返工已交接", USER);
        assertThat(qualityReturns.get(F, q.getId()).getResolution()).isEqualTo("返工已交接");
    }

    @Test
    @Order(40)
    void supplierAndWorkshopReturnThroughConfirmedAndTerminalStates() {
        Long batchId = productionBatch("QI-INTERNAL");
        var material = batches.findById("OS-RAW2").orElseThrow();
        material.setSupplierId("OS-SUP");
        batches.saveAndFlush(material);
        var supplierInspection = failedInspection(batchId, material.getId());
        var badTarget = new SourceLink(null, "OS-RAW3");
        assertConflict(() -> qualityReturns.createDraft(F, supplierInspection.getId(), QualityReturnTargetType.SUPPLIER,
                "OS-SUP", null, null, BigDecimal.ONE, null, null, badTarget, USER));
        var supplier = qualityReturns.createDraft(F, supplierInspection.getId(), QualityReturnTargetType.SUPPLIER,
                "OS-SUP", null, null, BigDecimal.ONE, "公斤", null, USER);
        assertThat(supplier.getSourceBatchId()).isEqualTo(material.getId());
        assertThat(supplier.getUnit()).isEqualTo("kg");
        assertThatThrownBy(() -> qualityReturns.createDraft(F, supplierInspection.getId(), QualityReturnTargetType.SUPPLIER,
                "OS-SUP", null, null, BigDecimal.ONE, "g", null, USER))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(400));
        jdbc.update("update quality_return_orders set source_batch_id = null where id = ? and factory_id = ?",
                supplier.getId(), F);
        var unitHints = java.util.Map.of("zh-CN", "请使用来源", "en-US", "source unit", "it-IT", "unità di origine");
        for (var translation : unitHints.entrySet()) {
            try (var ignored = RequestLocaleContext.bind(translation.getKey())) {
                assertThatThrownBy(() -> qualityReturns.updateDraft(F, supplier.getId(), null,
                        null, null, null, null, "g", null, null))
                        .isInstanceOfSatisfying(BusinessException.class, failure -> {
                            assertThat(failure.getCode()).isEqualTo(400);
                            assertThat(failure.getActionHint()).contains(translation.getValue(), "kg");
                        });
                assertThat(qros.findById(supplier.getId()).orElseThrow().getUnit()).isEqualTo("kg");
            }
        }
        assertThat(qualityReturns.updateDraft(F, supplier.getId(), null,
                null, null, null, null, "公斤", null, null).getUnit()).isEqualTo("kg");
        qualityReturns.confirm(F, supplier.getId(), USER);
        qualityReturns.ship(F, supplier.getId(), "TRACK-SUP", USER);
        assertConflict(() -> qualityReturns.ship(F, supplier.getId(), "TRACK-SUP", USER));
        assertThat(qualityReturns.get(F, supplier.getId()).getShippingTrackingNo()).isEqualTo("TRACK-SUP");
        var process = workProcesses.saveAndFlush(WorkProcess.builder().id("QRO-PACK").factoryId(F)
                .processName("包装").defaultOutputMaterialKind(
                        com.cretas.aims.entity.enums.WorkProcessOutputMaterialKind.SEMI_FINISHED).build());
        var task = tasks.saveAndFlush(WorkProcessTask.builder().factoryId(F).productionBatchId(batchId)
                .workProcessId(process.getId()).productTypeId("OS-FIN").processOrder(1).plannedUnit("箱").build());
        var inspection = failedInspection(batchId, null);
        var other = failedInspection(productionBatch("QI-OTHER-INTERNAL"), null);
        assertConflict(() -> qualityReturns.createDraft(F, other.getId(), QualityReturnTargetType.WORK_PROCESS,
                task.getId().toString(), null, null, BigDecimal.ONE, null, null, USER));
        var workshop = qualityReturns.createDraft(F, inspection.getId(), QualityReturnTargetType.WORK_PROCESS,
                task.getId().toString(), null, null, BigDecimal.ONE, null, null, USER);
        assertThatThrownBy(() -> qualityReturns.updateDraft(F, workshop.getId(), null,
                null, null, null, null, "kg", null, null))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(400);
                    assertThat(failure.getActionHint()).contains("箱");
                });
        assertThat(qros.findById(workshop.getId()).orElseThrow().getUnit()).isEqualTo("箱");
        int movements = count("select count(*) from outsource_movements where factory_id = ?");
        assertConflict(() -> qualityReturns.close(F, workshop.getId(), "已检查", USER));
        qualityReturns.confirm(F, workshop.getId(), USER);
        assertConflict(() -> qualityReturns.ship(F, workshop.getId(), "TRACK-WRONG", USER));
        qualityReturns.close(F, workshop.getId(), "已检查", USER);
        assertConflict(() -> qualityReturns.close(F, workshop.getId(), "不可覆盖", USER));
        var closed = qualityReturns.get(F, workshop.getId());
        assertThat(closed.getStatus()).isEqualTo(QualityReturnStatus.CLOSED);
        assertThat(closed.getResolution()).isEqualTo("已检查");
        assertThat(closed.getResolvedBy()).isEqualTo(USER);
        assertThat(closed.getResolvedAt()).isNotNull();
        var canceled = qualityReturns.createDraft(F, inspection.getId(), QualityReturnTargetType.WORK_PROCESS,
                task.getId().toString(), null, null, BigDecimal.ONE, null, null, USER);
        qualityReturns.confirm(F, canceled.getId(), USER);
        qualityReturns.voidConfirmed(F, canceled.getId(), "登记有误", USER);
        assertThat(qualityReturns.get(F, canceled.getId()).getStatus()).isEqualTo(QualityReturnStatus.VOIDED);
        assertThat(qualityReturns.get(F, canceled.getId()).getResolution()).isEqualTo("登记有误");
        assertThat(count("select count(*) from outsource_movements where factory_id = ?")).isEqualTo(movements);
        assertThat(batches.findById(material.getId()).orElseThrow().getUsedQuantity())
                .isEqualByComparingTo(material.getUsedQuantity());
    }

    @Test
    @Order(41)
    void outsourceProcessReceiptUsesExactProductionTaskBatch() {
        Long batchId = productionBatch("QI-OUTSOURCE-TASK");
        var task = tasks.saveAndFlush(WorkProcessTask.builder().factoryId(F).productionBatchId(batchId)
                .workProcessId("OS-QRO-EXTERNAL-PROCESS").productTypeId("OS-FIN").processOrder(1).build());
        var order = outsource.create(F, new CreateOrderRequest("OS-SUP", null, null, List.of(
                new CreateLineRequest("PROCESS", "OS-PLAN", task.getId(), "FINISHED", "OS-FIN", "包",
                        BigDecimal.ONE, BigDecimal.ONE, null))), USER);
        String lineId = order.lines().getFirst().id();
        outsource.release(F, order.id(), USER);
        outsource.issue(F, order.id(), lineId, new IssueRequest("QRO-PROCESS-ISSUE", null,
                List.of(new BatchQuantity("OS-RAW2", BigDecimal.ONE))), USER);
        String issued = jdbc.queryForObject("select id from material_batches where source_doc_type = 'OUTSOURCE_ISSUE' "
                + "and source_doc_id = ?", String.class, lineId);
        var received = outsource.receive(F, order.id(), lineId, new ReceiveRequest("QRO-PROCESS-RECEIVE",
                null, BigDecimal.ONE, BigDecimal.ZERO, List.of(new BatchQuantity(issued, BigDecimal.ONE))), USER);
        String goods = received.movements().stream().filter(m -> "RECEIVE".equals(m.movementType()) && m.parentMovementId() == null)
                .map(MovementView::targetBatchId).findFirst().orElseThrow();
        var inspection = failedInspection(batchId, null);
        assertThat(qualityReturns.targets(F, inspection.getId())).singleElement()
                .satisfies(target -> assertThat(target.sourceBatchId()).isEqualTo(goods));
        var q = qualityReturns.createDraft(F, inspection.getId(), QualityReturnTargetType.SUBCONTRACT,
                order.id(), null, null, BigDecimal.ONE, "pack", "工序委外返工", new SourceLink(lineId, goods), USER);
        assertThat(q.getUnit()).isEqualTo("包");
        qualityReturns.confirm(F, q.getId(), USER);
        qualityReturns.shipForRework(F, q.getId(), "TRACK-PROCESS", USER);
        assertThat(finishedGoods.findById(goods).orElseThrow().getProducedQuantity()).isEqualByComparingTo("0");
        assertThat(goodsReturnAdjCount(lineId)).isEqualTo(1);
    }

    private Long productionBatch(String batchNumber) {
        return productionBatches.saveAndFlush(ProductionBatch.builder().factoryId(F)
                .batchNumber(batchNumber).productTypeId("OS-FIN").quantity(BigDecimal.TEN).unit("包").build()).getId();
    }

    private QualityInspection failedInspection(Long productionBatchId, String materialBatchId) {
        return inspections.saveAndFlush(QualityInspection.builder().factoryId(F).productionBatchId(productionBatchId)
                .materialBatchId(materialBatchId).inspectorId(USER).inspectionDate(LocalDate.now())
                .sampleSize(BigDecimal.ONE).failCount(BigDecimal.ONE).passCount(BigDecimal.ZERO).result("FAIL").build());
    }

    private com.fasterxml.jackson.databind.JsonNode executeQualityReturnTool(java.util.Map<String, Object> input)
            throws Exception {
        String toolName = "quality_return_create";
        var mapper = new ObjectMapper();
        var call = ToolCall.builder().id("quality-return-pg")
                .function(ToolCall.FunctionCall.builder().name(toolName)
                        .arguments(mapper.writeValueAsString(input)).build())
                .build();
        String result = tools.getExecutor(toolName).orElseThrow()
                .execute(call, java.util.Map.of("factoryId", F, "userId", USER));
        return mapper.readTree(result);
    }

    private static void assertConflict(org.assertj.core.api.ThrowableAssert.ThrowingCallable operation) {
        assertThatThrownBy(operation).isInstanceOfSatisfying(BusinessException.class, failure -> {
            assertThat(failure.getCode()).isEqualTo(409);
            assertThat(failure.getActionHint()).isNotBlank();
        });
    }

    // ==================== 5. 代加工 (客户料): 只收返工不改物权 / 返工批次再退不二次冲费 / 批准后才扣有效加工费 ====================

    @Test
    @Order(5)
    void customerOwnedReworkKeepsOwnershipAndFeeIsChargedOnce() {
        OrderDetail d = outsource.create(F, new CreateOrderRequest("OS-SUP", null, null,
                List.of(new CreateLineRequest("WHOLE", null, null, "FINISHED", "OS-FIN", "包",
                        new BigDecimal("10"), new BigDecimal("1.00"), null))), USER);
        String orderId = d.id();
        String lineId = d.lines().get(0).id();
        outsource.release(F, orderId, USER);
        outsource.issue(F, orderId, lineId, new IssueRequest("REQ-C-ISSUE", null,
                List.of(new BatchQuantity("OS-CRAW", new BigDecimal("10")))), USER);
        String os = jdbc.queryForObject("select id from material_batches where source_doc_type = 'OUTSOURCE_ISSUE' "
                + "and source_doc_id = ?", String.class, lineId);
        assertThat(jdbc.queryForObject("select ownership from material_batches where id = ?", String.class, os))
                .as("前提: 委外仓批次继承客户料物权").isEqualTo("CUSTOMER_OWNED");

        // 复审 低4: 同一编号先用于发料, 再拿来收货 ⇒ 409, 不当成重放静默返回
        int movesBefore = count("select count(*) from outsource_movements where factory_id = ?");
        assertThatThrownBy(() -> outsource.receive(F, orderId, lineId, new ReceiveRequest("REQ-C-ISSUE", null,
                new BigDecimal("10"), BigDecimal.ZERO, List.of(new BatchQuantity(os, new BigDecimal("10")))), USER))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", "OUTSOURCE_REQUEST_ID_CONFLICT");
        // 复审 低2: 耗用明细缺批次 ⇒ 400 (不是 500)
        assertThatThrownBy(() -> outsource.receive(F, orderId, lineId, new ReceiveRequest("REQ-C-NOBATCH", null,
                new BigDecimal("10"), BigDecimal.ZERO, List.of(new BatchQuantity(null, new BigDecimal("10")))), USER))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", "OUTSOURCE_CONSUMPTION_INVALID");
        assertThat(count("select count(*) from outsource_movements where factory_id = ?")).isEqualTo(movesBefore);

        OrderDetail rc = outsource.receive(F, orderId, lineId, new ReceiveRequest("REQ-C-RC", null, new BigDecimal("10"),
                BigDecimal.ZERO, List.of(new BatchQuantity(os, new BigDecimal("10")))), USER);
        String fg = rc.movements().stream().filter(m -> "RECEIVE".equals(m.movementType()) && m.parentMovementId() == null)
                .map(MovementView::targetBatchId).findFirst().orElseThrow();
        assertThat(ownerOf(fg)).as("前提: 首次收货的成品批次是客户的").containsExactly("CUSTOMER_OWNED", "CUST-OS-1");
        assertThat(detailFee(orderId)).isEqualByComparingTo("10.00");

        // 退 4 ⇒ 冲减 -4.00 待审; 财务批准后有效加工费才变 6.00 (复审 中2)
        outsource.returnGoods(F, orderId, lineId, new GoodsReturnRequest("REQ-C-GR-1", null, fg,
                new BigDecimal("4"), "封口不良"), USER, null);
        String adjId = jdbc.queryForObject("select ap_transaction_id from outsource_movements where line_id = ? "
                + "and movement_type = 'GOODS_RETURN'", String.class, lineId);
        assertThat(detailFee(orderId)).as("[待审不扣] 待审冲减不算").isEqualByComparingTo("10.00");
        arAp.approveAdjustment(F, adjId, APPROVER, null);
        assertThat(detailFee(orderId)).as("[批准] 有效加工费 = 10 - 4").isEqualByComparingTo("6.00");
        // 复审 低2: 列表页走批量查, 口径与详情一致 (批准后 6.00, 委外结存 0)
        OrderSummary row = summaryOf(orderId);
        assertThat(row.feeAmount()).as("[列表批量] 有效加工费").isEqualByComparingTo("6.00");
        assertThat(row.outsourceBalance()).isEqualByComparingTo("0");

        // 复审 低2: 只收返工却传了耗用 ⇒ 400
        assertThatThrownBy(() -> outsource.receive(F, orderId, lineId, new ReceiveRequest("REQ-C-RW-BAD", null,
                new BigDecimal("4"), BigDecimal.ZERO, List.of(new BatchQuantity(os, new BigDecimal("1")))), USER))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", "OUTSOURCE_REWORK_CONSUMPTION_NOT_ALLOWED");

        // 复审 高1: 只收返工 (不耗料) ⇒ 返工成品批次的物权 / 客户编号与被退批次相同, 不能变成我方库存
        outsource.receive(F, orderId, lineId, new ReceiveRequest("REQ-C-RW-1", null, new BigDecimal("4"),
                BigDecimal.ZERO, null), USER);
        String rework1 = jdbc.queryForObject("select target_batch_id from outsource_movements where line_id = ? "
                + "and movement_type = 'CONSUME' and reason = 'REWORK' and source_batch_id = ?", String.class, lineId, fg);
        assertThat(ownerOf(rework1)).as("[返工物权] 返工批次 = 被退批次的物权与客户")
                .containsExactly("CUSTOMER_OWNED", "CUST-OS-1");

        // 复审 中1: 再退返工回来的批次 ⇒ 返工本来没计费, 不再挂负数调整, 有效加工费不变
        int adjBefore = count("select count(*) from ar_ap_transactions where factory_id = ? "
                + "and source_type = 'OUTSOURCE_GOODS_RETURN'");
        outsource.returnGoods(F, orderId, lineId, new GoodsReturnRequest("REQ-C-GR-2", null, rework1,
                new BigDecimal("4"), "返工仍不良"), USER, null);
        assertThat(count("select count(*) from ar_ap_transactions where factory_id = ? "
                + "and source_type = 'OUTSOURCE_GOODS_RETURN'"))
                .as("[二次冲减] 退返工批次不新挂加工费冲减").isEqualTo(adjBefore);
        assertThat(jdbc.queryForObject("select amount from outsource_movements where line_id = ? "
                + "and movement_type = 'GOODS_RETURN' and source_batch_id = ?", BigDecimal.class, lineId, rework1))
                .isEqualByComparingTo("0");
        assertThat(detailFee(orderId)).as("[二次冲减] 有效加工费仍 = 10 - 4").isEqualByComparingTo("6.00");
        assertThat(lineFee(lineId)).as("行上存毛额").isEqualByComparingTo("10.00");

        // 再收返工 4: 源是返工批次, 物权仍是客户的; 之后能结单
        outsource.receive(F, orderId, lineId, new ReceiveRequest("REQ-C-RW-2", null, new BigDecimal("4"),
                BigDecimal.ZERO, null), USER);
        String rework2 = jdbc.queryForObject("select target_batch_id from outsource_movements where line_id = ? "
                + "and movement_type = 'CONSUME' and reason = 'REWORK' and source_batch_id = ?", String.class, lineId, rework1);
        assertThat(ownerOf(rework2)).containsExactly("CUSTOMER_OWNED", "CUST-OS-1");
        assertThat(outsource.close(F, orderId, USER).status()).isEqualTo("CLOSED");
    }

    // ==================== 6. 同一编号 + 同一单 + 同一动作用在另一行 ⇒ 409 (复审 低3) / 列表多行结存 (低2) ====================

    @Test
    @Order(6)
    void sameRequestIdOnAnotherLineIsConflictNotReplay() {
        OrderDetail d = outsource.create(F, new CreateOrderRequest("OS-SUP", null, null, List.of(
                new CreateLineRequest("WHOLE", null, null, "FINISHED", "OS-FIN", "包",
                        new BigDecimal("5"), new BigDecimal("1.00"), null),
                new CreateLineRequest("WHOLE", null, null, "FINISHED", "OS-FIN", "包",
                        new BigDecimal("5"), new BigDecimal("1.00"), null))), USER);
        String orderId = d.id();
        String line1 = d.lines().get(0).id();
        String line2 = d.lines().get(1).id();
        outsource.release(F, orderId, USER);
        outsource.issue(F, orderId, line1, new IssueRequest("REQ-ML-ISSUE", null,
                List.of(new BatchQuantity("OS-ML", new BigDecimal("3")))), USER);
        assertThat(used("OS-ML")).isEqualByComparingTo("3");
        int movesBefore = count("select count(*) from outsource_movements where factory_id = ?");

        // 阳性对照: 同一行同号重放 ⇒ 静默返回, 不重复发料
        outsource.issue(F, orderId, line1, new IssueRequest("REQ-ML-ISSUE", null,
                List.of(new BatchQuantity("OS-ML", new BigDecimal("3")))), USER);
        assertThat(used("OS-ML")).isEqualByComparingTo("3");
        assertThat(count("select count(*) from outsource_movements where factory_id = ?")).isEqualTo(movesBefore);

        // 低3: 同号拿去发第 2 行 ⇒ 409, 第 2 行没有任何委外仓批次 / 收发
        assertThatThrownBy(() -> outsource.issue(F, orderId, line2, new IssueRequest("REQ-ML-ISSUE", null,
                List.of(new BatchQuantity("OS-ML", new BigDecimal("2")))), USER))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", "OUTSOURCE_REQUEST_ID_CONFLICT")
                .hasMessageContaining("另一行");
        assertThat(used("OS-ML")).isEqualByComparingTo("3");
        assertThat(count("select count(*) from outsource_movements where factory_id = ?")).isEqualTo(movesBefore);
        assertThat(jdbc.queryForObject("select count(*) from material_batches where source_doc_type = 'OUTSOURCE_ISSUE' "
                + "and source_doc_id = ?", Integer.class, line2)).isZero();

        // 换新号发第 2 行照常; 列表页两行结存按行合计 (批量查, 复审 低2)
        outsource.issue(F, orderId, line2, new IssueRequest("REQ-ML-ISSUE-2", null,
                List.of(new BatchQuantity("OS-ML", new BigDecimal("2")))), USER);
        assertThat(summaryOf(orderId).outsourceBalance()).as("[列表批量] 3 + 2").isEqualByComparingTo("5");
    }

    // ==================== 7. 并发同号撞唯一索引 ⇒ 409 而不是 500 (复审 低7) ====================

    @Test
    @Order(7)
    void concurrentSameRequestIdOnTwoOrdersHitsUniqueIndexAs409() throws Exception {
        String orderA = releasedSingleLineOrder();
        String orderB = releasedSingleLineOrder();
        String lineA = outsource.detail(F, orderA).lines().get(0).id();
        String lineB = outsource.detail(F, orderB).lines().get(0).id();
        TransactionTemplate tx = new TransactionTemplate(txManager);
        CountDownLatch aWrote = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // A: 发料落库但先不提交 (事务挂住)
            Future<?> a = pool.submit(() -> tx.executeWithoutResult(st -> {
                outsource.issue(F, orderA, lineA, new IssueRequest("REQ-RACE", null,
                        List.of(new BatchQuantity("OS-RACE-A", new BigDecimal("1")))), USER);
                aWrote.countDown();
                try {
                    releaseA.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(aWrote.await(30, TimeUnit.SECONDS)).isTrue();
            // B: 别的单同号; A 未提交 ⇒ replayed 查不到, 只能靠部分唯一索引挡 (B 的 insert 等 A 提交)
            Future<Throwable> b = pool.submit(() -> {
                try {
                    outsource.issue(F, orderB, lineB, new IssueRequest("REQ-RACE", null,
                            List.of(new BatchQuantity("OS-RACE-B", new BigDecimal("1")))), USER);
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            });
            Thread.sleep(1500);
            assertThat(b.isDone()).as("前提: B 被唯一索引挂住, 等 A 提交").isFalse();
            releaseA.countDown();
            a.get(30, TimeUnit.SECONDS);
            Throwable err = b.get(30, TimeUnit.SECONDS);
            assertThat(err).isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", "OUTSOURCE_REQUEST_ID_CONFLICT");
            assertThat(((BusinessException) err).getCode()).isEqualTo(409);
        } finally {
            releaseA.countDown();
            pool.shutdownNow();
        }
        // A 落库, B 整个回滚: B 的源批次没被扣, B 单没有收发
        assertThat(used("OS-RACE-A")).isEqualByComparingTo("1");
        assertThat(used("OS-RACE-B")).isEqualByComparingTo("0");
        assertThat(jdbc.queryForObject("select count(*) from outsource_movements where order_id = ?",
                Integer.class, orderB)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from outsource_movements where order_id = ? "
                + "and client_request_id = 'REQ-RACE'", Integer.class, orderA)).isEqualTo(1);
    }

    // ==================== 8/9. 返工件再退的加工费 (#1723 低4, Steve 定口径 B) ====================

    @Test
    @Order(8)
    void reworkReturnAfterUpstreamRejectedIsCharged() {
        String[] ol = receivedTen("OS-L4A", "L4A");
        String orderId = ol[0], lineId = ol[1], fg = ol[2];
        outsource.returnGoods(F, orderId, lineId, new GoodsReturnRequest("REQ-L4A-GR-1", null, fg,
                new BigDecimal("4"), "封口不良"), USER, null);
        String upstream = adjOf(lineId, fg);
        arAp.rejectAdjustment(F, upstream, APPROVER, "PG 驳回: 委外厂不认");
        assertThat(goodsReturnAdjCount(lineId)).as("前提: 只有上游那一笔 (已驳回), 首次退货之后没有补冲减").isEqualTo(1);
        outsource.receive(F, orderId, lineId, new ReceiveRequest("REQ-L4A-RW", null, new BigDecimal("4"),
                BigDecimal.ZERO, null), USER);
        String rework = reworkOf(lineId, fg);

        // 复审 L4: 返工批次结存被手工加多 (4 → 7), 退 7 件 ⇒ 409 并说清只能追到 4 件、多出的走盘点/调整; 不动任何东西
        jdbc.update("update finished_goods_batches set produced_quantity = produced_quantity + 3 where id = ?", rework);
        int movesBefore = count("select count(*) from outsource_movements where factory_id = ?");
        assertThatThrownBy(() -> outsource.returnGoods(F, orderId, lineId, new GoodsReturnRequest("REQ-L4A-GR-BIG", null,
                rework, new BigDecimal("7"), "超量"), USER, null))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", "OUTSOURCE_REWORK_MISMATCH")
                .hasMessageContaining("只能追到 4 件")
                .hasMessageContaining("盘点或手工调整");
        assertThat(count("select count(*) from outsource_movements where factory_id = ?")).isEqualTo(movesBefore);
        jdbc.update("update finished_goods_batches set produced_quantity = produced_quantity - 3 where id = ?", rework);

        // 规则 2: 上游冲减已驳回 ⇒ 再退返工件按件数冲 4 × 1.00, 挂新的待审冲减
        outsource.returnGoods(F, orderId, lineId, new GoodsReturnRequest("REQ-L4A-GR-2", null, rework,
                new BigDecimal("4"), "返工仍不良"), USER, null);
        assertThat(goodsReturnAdjCount(lineId)).as("[规则2] 新挂一笔冲减").isEqualTo(2);
        String second = adjOf(lineId, rework);
        assertThat(jdbc.queryForObject("select amount from ar_ap_transactions where id = ?", BigDecimal.class, second))
                .isEqualByComparingTo("-4.00");
        assertThat(detailFee(orderId)).as("[规则2] 待审不扣").isEqualByComparingTo("10.00");
        arAp.approveAdjustment(F, second, APPROVER, null);
        assertThat(detailFee(orderId)).as("[规则2] 批准后 = 10 - 4 (只冲一次)").isEqualByComparingTo("6.00");
    }

    @Test
    @Order(9)
    void upstreamRejectedAfterReworkReturnGetsCompensatedOnce() {
        String[] ol = receivedTen("OS-L4B", "L4B");
        String orderId = ol[0], lineId = ol[1], fg = ol[2];
        outsource.returnGoods(F, orderId, lineId, new GoodsReturnRequest("REQ-L4B-GR-1", null, fg,
                new BigDecimal("4"), "封口不良"), USER, null);
        String upstream = adjOf(lineId, fg);
        outsource.receive(F, orderId, lineId, new ReceiveRequest("REQ-L4B-RW-1", null, new BigDecimal("4"),
                BigDecimal.ZERO, null), USER);
        String rework1 = reworkOf(lineId, fg);

        // 规则 1 (待审): 上游还在待审 ⇒ 再退返工件不冲
        outsource.returnGoods(F, orderId, lineId, new GoodsReturnRequest("REQ-L4B-GR-2", null, rework1,
                new BigDecimal("4"), "返工仍不良"), USER, null);
        assertThat(goodsReturnAdjCount(lineId)).as("[规则1 待审] 不新挂冲减").isEqualTo(1);
        assertThat(detailFee(orderId)).isEqualByComparingTo("10.00");

        // 复审 L2: 提交人自己驳回 ⇒ 预检报四眼 403 (真正原因), 不进委外侧、不补冲减, 上游仍待审
        assertThatThrownBy(() -> arAp.rejectAdjustment(F, upstream, USER, "自己驳回"))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ArApServiceImpl.ADJUSTMENT_FOUR_EYES);
        assertThat(goodsReturnAdjCount(lineId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select approval_status from ar_ap_transactions where id = ?", String.class,
                upstream)).isEqualTo("PENDING");

        // 规则 3: 之后上游被驳回 ⇒ 驳回那一刻给这次再退补一笔等额待审冲减
        arAp.rejectAdjustment(F, upstream, APPROVER, "PG 驳回: 委外厂不认");
        // 复审 L1: 详情收发里补冲减带 parent + UPSTREAM_REJECTED: 前缀 (前端据此显示「补冲减（上游驳回）」不显示件数)
        assertThat(outsource.detail(F, orderId).movements()).filteredOn(mv -> mv.reason() != null
                        && mv.reason().equals("UPSTREAM_REJECTED:" + upstream))
                .singleElement()
                .satisfies(mv -> {
                    assertThat(mv.movementType()).isEqualTo("GOODS_RETURN");
                    assertThat(mv.parentMovementId()).isNotNull();
                });
        assertThat(goodsReturnAdjCount(lineId)).as("[规则3] 补一笔").isEqualTo(2);
        Map<String, Object> comp = jdbc.queryForMap("select m.quantity, m.amount, t.amount as adj_amount, "
                + "t.approval_status from outsource_movements m join ar_ap_transactions t on t.id = m.ap_transaction_id "
                + "where m.line_id = ? and m.parent_movement_id is not null and m.reason like 'UPSTREAM_REJECTED:%'", lineId);
        assertThat((BigDecimal) comp.get("quantity")).isEqualByComparingTo("4");
        assertThat((BigDecimal) comp.get("adj_amount")).isEqualByComparingTo("-4.00");
        assertThat(comp.get("approval_status")).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("select rework_pending_quantity from outsource_order_lines where id = ?",
                BigDecimal.class, lineId)).as("补冲减不计入返工待收").isEqualByComparingTo("4");

        // 再下游: 返工再收、再退 ⇒ 靠的是这笔补冲减 (待审), 不重复补也不重复冲
        outsource.receive(F, orderId, lineId, new ReceiveRequest("REQ-L4B-RW-2", null, new BigDecimal("4"),
                BigDecimal.ZERO, null), USER);
        String rework2 = reworkOf(lineId, rework1);
        outsource.returnGoods(F, orderId, lineId, new GoodsReturnRequest("REQ-L4B-GR-3", null, rework2,
                new BigDecimal("4"), "还是不良"), USER, null);
        assertThat(goodsReturnAdjCount(lineId)).as("[规则1 靠补冲减] 不新挂").isEqualTo(2);

        String compAdj = jdbc.queryForObject("select ap_transaction_id from outsource_movements where line_id = ? "
                + "and reason like 'UPSTREAM_REJECTED:%'", String.class, lineId);
        // 补冲减的提交人 = 驳回上游的人 (真实操作者), 四眼: 只能由另一个人批准
        assertThat(jdbc.queryForObject("select operated_by from ar_ap_transactions where id = ?", Long.class, compAdj))
                .isEqualTo(APPROVER);
        assertThatThrownBy(() -> arAp.approveAdjustment(F, compAdj, APPROVER, null))
                .isInstanceOf(BusinessException.class).hasMessageContaining("4 眼");
        arAp.approveAdjustment(F, compAdj, USER, null);
        assertThat(detailFee(orderId)).as("[规则3] 最终 = 10 - 4, 与先驳回后再退一致").isEqualByComparingTo("6.00");
        assertThat(summaryOf(orderId).feeAmount()).isEqualByComparingTo("6.00");
    }

    // ==================== 10. 并发驳回同一笔上游冲减 ⇒ 补冲减只有 1 条 (#1755 复审附注) ====================

    @Test
    @Order(10)
    void concurrentRejectOfSameUpstreamCompensatesOnce() throws Exception {
        String[] ol = receivedTen("OS-L4C", "L4C");
        String orderId = ol[0], lineId = ol[1], fg = ol[2];
        outsource.returnGoods(F, orderId, lineId, new GoodsReturnRequest("REQ-L4C-GR-1", null, fg,
                new BigDecimal("4"), "封口不良"), USER, null);
        String upstream = adjOf(lineId, fg);
        outsource.receive(F, orderId, lineId, new ReceiveRequest("REQ-L4C-RW-1", null, new BigDecimal("4"),
                BigDecimal.ZERO, null), USER);
        outsource.returnGoods(F, orderId, lineId, new GoodsReturnRequest("REQ-L4C-GR-2", null, reworkOf(lineId, fg),
                new BigDecimal("4"), "返工仍不良"), USER, null);
        assertThat(goodsReturnAdjCount(lineId)).isEqualTo(1);

        TransactionTemplate tx = new TransactionTemplate(txManager);
        CountDownLatch aDone = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Throwable errB;
        try {
            // A: 驳回 (含补冲减) 做完但先不提交, 一直持有委外单锁
            Future<?> a = pool.submit(() -> tx.executeWithoutResult(st -> {
                arAp.rejectAdjustment(F, upstream, APPROVER, "PG 并发驳回 A");
                aDone.countDown();
                try {
                    releaseA.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(aDone.await(30, TimeUnit.SECONDS)).isTrue();
            // B: 同一笔再驳回; 预检时 A 未提交仍是待审 ⇒ 过预检进委外侧, 卡在委外单锁上
            Future<Throwable> b = pool.submit(() -> {
                try {
                    arAp.rejectAdjustment(F, upstream, APPROVER, "PG 并发驳回 B");
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            });
            Thread.sleep(1500);
            assertThat(b.isDone()).as("前提: B 被委外单锁挂住, 等 A 提交").isFalse();
            releaseA.countDown();
            a.get(30, TimeUnit.SECONDS);
            errB = b.get(30, TimeUnit.SECONDS);
        } finally {
            releaseA.countDown();
            pool.shutdownNow();
        }
        assertThat(errB).as("B 拿到锁后看到已驳回 ⇒ 409").isInstanceOf(BusinessException.class)
                .hasMessageContaining("只能驳回 PENDING");
        assertThat(count("select count(*) from outsource_movements where factory_id = ? and line_id = '" + lineId
                + "' and reason like 'UPSTREAM_REJECTED:%'")).as("补冲减只有 1 条").isEqualTo(1);
        assertThat(goodsReturnAdjCount(lineId)).isEqualTo(2);
    }

    /** 新单 10 包 × 1.00, 发 10kg 原料并收合格 10 ⇒ [orderId, lineId, 合格成品批次]。 */
    private String[] receivedTen(String rawBatch, String tag) {
        OrderDetail d = outsource.create(F, new CreateOrderRequest("OS-SUP", null, null, List.of(
                new CreateLineRequest("WHOLE", null, null, "FINISHED", "OS-FIN", "包",
                        new BigDecimal("10"), new BigDecimal("1.00"), null))), USER);
        String orderId = d.id();
        String lineId = d.lines().get(0).id();
        outsource.release(F, orderId, USER);
        outsource.issue(F, orderId, lineId, new IssueRequest("REQ-" + tag + "-ISSUE", null,
                List.of(new BatchQuantity(rawBatch, new BigDecimal("10")))), USER);
        String os = jdbc.queryForObject("select id from material_batches where source_doc_type = 'OUTSOURCE_ISSUE' "
                + "and source_doc_id = ?", String.class, lineId);
        OrderDetail rc = outsource.receive(F, orderId, lineId, new ReceiveRequest("REQ-" + tag + "-RC", null,
                new BigDecimal("10"), BigDecimal.ZERO, List.of(new BatchQuantity(os, new BigDecimal("10")))), USER);
        String fg = rc.movements().stream().filter(m -> "RECEIVE".equals(m.movementType()) && m.parentMovementId() == null)
                .map(MovementView::targetBatchId).findFirst().orElseThrow();
        assertThat(detailFee(orderId)).isEqualByComparingTo("10.00");
        return new String[]{orderId, lineId, fg};
    }

    private String adjOf(String lineId, String returnedBatchId) {
        return jdbc.queryForObject("select ap_transaction_id from outsource_movements where line_id = ? "
                + "and movement_type = 'GOODS_RETURN' and parent_movement_id is null and source_batch_id = ?",
                String.class, lineId, returnedBatchId);
    }

    private String reworkOf(String lineId, String returnedBatchId) {
        return jdbc.queryForObject("select target_batch_id from outsource_movements where line_id = ? "
                + "and movement_type = 'CONSUME' and reason = 'REWORK' and source_batch_id = ?",
                String.class, lineId, returnedBatchId);
    }

    private int goodsReturnAdjCount(String lineId) {
        return jdbc.queryForObject("select count(*) from ar_ap_transactions t join outsource_movements m "
                + "on m.ap_transaction_id = t.id where m.line_id = ? and t.source_type = 'OUTSOURCE_GOODS_RETURN'",
                Integer.class, lineId);
    }

    private String releasedSingleLineOrder() {
        OrderDetail d = outsource.create(F, new CreateOrderRequest("OS-SUP", null, null, List.of(
                new CreateLineRequest("WHOLE", null, null, "FINISHED", "OS-FIN", "包",
                        new BigDecimal("5"), new BigDecimal("1.00"), null))), USER);
        outsource.release(F, d.id(), USER);
        return d.id();
    }

    private OrderSummary summaryOf(String orderId) {
        return outsource.list(F, null, List.of("RELEASED", "CLOSED"), null, 1, 200).getContent().stream()
                .filter(r -> r.id().equals(orderId)).findFirst().orElseThrow();
    }

    // ==================== helpers ====================

    @Test
    @Order(100)
    void exportDownloadsEveryFilteredOrderFromCurrentFactory() throws Exception {
        jdbc.update("""
                INSERT INTO outsource_orders
                    (id, factory_id, order_no, supplier_id, status, created_by, created_at, updated_at)
                SELECT 'EX-A-' || LPAD(n::text, 3, '0'), ?, 'EX-MATCH-' || LPAD(n::text, 3, '0'), 'OS-SUP', 'DRAFT', ?,
                       CASE WHEN n = 201 THEN TIMESTAMP '2026-11-27 17:00:00'
                            ELSE TIMESTAMP '2026-11-27 16:00:00' END, NOW()
                FROM generate_series(1, 201) n
                """, F, USER);
        jdbc.update("""
                INSERT INTO outsource_orders
                    (id, factory_id, order_no, supplier_id, status, created_by, created_at, updated_at)
                VALUES ('EX-OTHER-FACTORY', ?, 'EX-MATCH-OTHER-FACTORY', 'OS-SUP', 'DRAFT', ?, NOW(), NOW()),
                       ('EX-OTHER-SUPPLIER', ?, 'EX-MATCH-OTHER-SUPPLIER', 'EX-SUP', 'DRAFT', ?, NOW(), NOW()),
                       ('EX-OTHER-STATUS', ?, 'EX-MATCH-OTHER-STATUS', 'OS-SUP', 'CANCELLED', ?, NOW(), NOW()),
                       ('EX-OTHER-KEYWORD', ?, 'EX-OTHER-KEYWORD', 'OS-SUP', 'DRAFT', ?, NOW(), NOW())
                """, OTHER, USER, F, USER, F, USER, F, USER);
        jdbc.update("""
                INSERT INTO outsource_order_lines
                    (id, factory_id, order_id, line_no, outsource_type, output_kind, product_type_id,
                     unit, planned_quantity, unit_fee, received_good_quantity, fee_amount, status)
                VALUES ('EX-LINE-SAME', ?, 'EX-A-001', 1, 'WHOLE', 'FINISHED', 'OS-FIN', '包', 12, 2, 4, 8, 'OPEN'),
                       ('EX-LINE-OTHER', ?, 'EX-A-001', 2, 'WHOLE', 'FINISHED', 'OS-FIN', '包', 99, 3, 99, 297, 'OPEN')
                """, F, OTHER);
        var permissionService = Mockito.mock(PermissionService.class);
        var users = Mockito.mock(UserRepository.class);
        var user = new User();
        user.setId(USER);
        user.setFactoryId(F);
        Mockito.when(users.findById(USER)).thenReturn(java.util.Optional.of(user));
        var controller = new OutsourceOrderController(outsource, orderExport);
        var priceMask = Mockito.mock(com.cretas.aims.security.PriceMaskResolver.class);
        Mockito.when(priceMask.shouldMaskPrice(Mockito.any())).thenReturn(false);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "priceMaskResolver", priceMask);
        var mvc = MockMvcBuilders.standaloneSetup(controller)
                .addInterceptors(new PermissionInterceptor(permissionService, users, new com.fasterxml.jackson.databind.ObjectMapper()))
                .build();
        var request = org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get("/api/mobile/{factoryId}/outsource-orders/export", F)
                .requestAttr("userId", USER)
                .param("supplierId", "OS-SUP").param("status", "DRAFT").param("keyword", "ex-match");
        mvc.perform(request).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
        Mockito.when(permissionService.hasAnyPermission(user, "production:read_write", "production:read")).thenReturn(true);
        var response = mvc.perform(request).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("Content-Disposition")).contains("outsource-orders.xlsx");
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(response.getContentAsByteArray()))) {
            var sheet = workbook.getSheetAt(0);
            assertThat(sheet.getRow(0).getCell(0).getStringCellValue()).isEqualTo("委外单号");
            var orderNumbers = new java.util.ArrayList<String>();
            for (int row = 1; row <= sheet.getLastRowNum(); row++) {
                orderNumbers.add(sheet.getRow(row).getCell(0).getStringCellValue());
            }
            assertThat(orderNumbers).hasSize(201).doesNotContain("EX-MATCH-OTHER-FACTORY",
                    "EX-MATCH-OTHER-SUPPLIER", "EX-MATCH-OTHER-STATUS", "EX-OTHER-KEYWORD");
            assertThat(orderNumbers.getFirst()).isEqualTo("EX-MATCH-201");
            assertThat(orderNumbers.subList(1, 201)).containsExactlyElementsOf(
                    java.util.stream.IntStream.rangeClosed(1, 200).mapToObj(n -> "EX-MATCH-%03d".formatted(n)).toList());
            var sameFactory = sheet.getRow(2);
            assertThat(sameFactory.getCell(3).getNumericCellValue()).isEqualTo(1);
            assertThat(sameFactory.getCell(4).getNumericCellValue()).isEqualTo(4);
            assertThat(sameFactory.getCell(5).getNumericCellValue()).isEqualTo(12);
            assertThat(sameFactory.getCell(7).getNumericCellValue()).isEqualTo(8);
        }
        // B641: without price permission the fee column is blank, other columns unchanged.
        Mockito.when(priceMask.shouldMaskPrice(Mockito.any())).thenReturn(true);
        var masked = mvc.perform(request).andReturn().getResponse();
        assertThat(masked.getStatus()).isEqualTo(200);
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(masked.getContentAsByteArray()))) {
            var sameFactory = workbook.getSheetAt(0).getRow(2);
            assertThat(sameFactory.getCell(5).getNumericCellValue()).isEqualTo(12);
            var fee = sameFactory.getCell(7);
            assertThat(fee == null || fee.getCellType() == org.apache.poi.ss.usermodel.CellType.BLANK
                    || (fee.getCellType() == org.apache.poi.ss.usermodel.CellType.STRING && fee.getStringCellValue().isEmpty()))
                    .as("masked fee cell must be empty").isTrue();
        }
    }

    @Test
    @Order(99)
    void expiredAvailableBookkeepingSucceedsAndBlockedReceiveAndLossRollBack() {
        batch("OS-GATE-R2", "MT-RAW", "10", "kg", "2.00");
        OrderDetail d = outsource.create(F, new CreateOrderRequest("OS-SUP", LocalDate.now().plusDays(7), "gate-r2",
                List.of(new CreateLineRequest("WHOLE", null, null, "FINISHED", "OS-FIN", "包",
                        new BigDecimal("10"), new BigDecimal("0.60"), null))), USER);
        String orderId = d.id();
        String lineId = d.lines().get(0).id();
        outsource.release(F, orderId, USER);
        outsource.issue(F, orderId, lineId, new IssueRequest("R2-ISSUE", null,
                List.of(new BatchQuantity("OS-GATE-R2", new BigDecimal("10")))), USER);
        String os = jdbc.queryForObject("select id from material_batches where factory_id = ? and source_doc_type = 'OUTSOURCE_ISSUE' and source_doc_id = ?", String.class, F, lineId);
        jdbc.update("update material_batches set status = 'AVAILABLE', expire_date = ? where id = ?", LocalDate.now().minusDays(2), os);
        int outputs = count("select count(*) from finished_goods_batches where factory_id = ?");
        int moves = count("select count(*) from outsource_movements where factory_id = ?");
        int consumptions = count("select count(*) from material_consumptions where factory_id = ?");
        for (String blocked : List.of("SCRAPPED", "INSPECTING")) {
            jdbc.update("update material_batches set status = ? where id = ?", blocked, os);
            assertThatThrownBy(() -> outsource.receive(F, orderId, lineId,
                    new ReceiveRequest("R2-BLOCK-R-" + blocked, null, BigDecimal.ONE, BigDecimal.ZERO,
                            List.of(new BatchQuantity(os, BigDecimal.ONE))), USER))
                    .isInstanceOf(BusinessException.class).hasFieldOrPropertyWithValue("errorCode", "MATERIAL_BATCH_" + blocked);
            assertThatThrownBy(() -> outsource.registerLoss(F, orderId, lineId,
                    new LossRequest("R2-BLOCK-L-" + blocked, null, List.of(new BatchQuantity(os, BigDecimal.ONE)), "损耗"), USER))
                    .isInstanceOf(BusinessException.class).hasFieldOrPropertyWithValue("errorCode", "MATERIAL_BATCH_" + blocked);
            assertThat(current(os)).isEqualByComparingTo("10");
            assertThat(status(os)).isEqualTo(blocked);
            assertThat(count("select count(*) from finished_goods_batches where factory_id = ?")).isEqualTo(outputs);
            assertThat(count("select count(*) from outsource_movements where factory_id = ?")).isEqualTo(moves);
            assertThat(count("select count(*) from material_consumptions where factory_id = ?")).isEqualTo(consumptions);
        }
        jdbc.update("update material_batches set status = 'AVAILABLE' where id = ?", os);
        outsource.receive(F, orderId, lineId, new ReceiveRequest("R2-RECEIVE", null, BigDecimal.ONE, BigDecimal.ZERO,
                List.of(new BatchQuantity(os, new BigDecimal("2")))), USER);
        assertThat(current(os)).isEqualByComparingTo("8");
        assertThat(sumConsumption(os, "OUTSOURCE_RECEIVE")).isEqualByComparingTo("2");
        assertThat(count("select count(*) from finished_goods_batches where factory_id = ?")).isEqualTo(outputs + 1);
        outsource.registerLoss(F, orderId, lineId, new LossRequest("R2-LOSS", null,
                List.of(new BatchQuantity(os, new BigDecimal("3"))), "损耗"), USER);
        assertThat(current(os)).isEqualByComparingTo("5");
        assertThat(sumConsumption(os, "OUTSOURCE_LOSS")).isEqualByComparingTo("3");
        outsource.returnMaterial(F, orderId, lineId, new MaterialReturnRequest("R2-RETURN", null,
                List.of(new BatchQuantity(os, new BigDecimal("4")))), USER);
        assertThat(current(os)).isEqualByComparingTo("1");
        assertThat(used("OS-GATE-R2")).isEqualByComparingTo("6");
        assertThat(status("OS-GATE-R2")).isEqualTo("AVAILABLE");
        assertThat(jdbc.queryForObject("select count(*) from outsource_movements where line_id = ? and movement_type in ('RECEIVE','CONSUME','LOSS','MATERIAL_RETURN')", Integer.class, lineId)).isEqualTo(4);
        assertThat(jdbc.queryForObject("select quantity from outsource_movements where line_id = ? and movement_type = 'RECEIVE'", BigDecimal.class, lineId)).isEqualByComparingTo("1");
        assertThat(jdbc.queryForObject("select quantity from outsource_movements where line_id = ? and movement_type = 'CONSUME'", BigDecimal.class, lineId)).isEqualByComparingTo("2");
        assertThat(jdbc.queryForObject("select quantity from outsource_movements where line_id = ? and movement_type = 'LOSS'", BigDecimal.class, lineId)).isEqualByComparingTo("3");
        assertThat(jdbc.queryForObject("select quantity from outsource_movements where line_id = ? and movement_type = 'MATERIAL_RETURN'", BigDecimal.class, lineId)).isEqualByComparingTo("4");
        // 过期任务写入 EXPIRED 后，仍允许补记已发生的耗用和损耗。
        jdbc.update("update material_batches set status = 'EXPIRED' where id = ?", os);
        List<BatchQuantity> half = List.of(new BatchQuantity(os, new BigDecimal("0.5")));
        outsource.receive(F, orderId, lineId, new ReceiveRequest("R4-EXPIRED-RECEIVE", null,
                BigDecimal.ONE, BigDecimal.ZERO, half), USER);
        assertThat(current(os)).isEqualByComparingTo("0.5");
        assertThat(sumConsumption(os, "OUTSOURCE_RECEIVE")).isEqualByComparingTo("2.5");
        assertThat(count("select count(*) from finished_goods_batches where factory_id = ?")).isEqualTo(outputs + 2);
        assertThat(status(os)).isEqualTo("EXPIRED");
        outsource.registerLoss(F, orderId, lineId, new LossRequest("R4-EXPIRED-LOSS", null, half, "损耗"), USER);
        assertThat(current(os)).isEqualByComparingTo("0");
        assertThat(sumConsumption(os, "OUTSOURCE_LOSS")).isEqualByComparingTo("3.5");
    }

    @ParameterizedTest
    @ValueSource(strings = {"INSPECTING", "SCRAPPED"})
    @Order(99)
    void blockedReturnDoesNotRestoreAvailableStock(String blocked) {
        String origin = "OS-R4-" + blocked;
        batch(origin, "MT-RAW", "10", "kg", "2.00");
        OrderDetail d = outsource.create(F, new CreateOrderRequest("OS-SUP", LocalDate.now().plusDays(7), "gate-r4",
                List.of(new CreateLineRequest("WHOLE", null, null, "FINISHED", "OS-FIN", "包",
                        BigDecimal.ONE, new BigDecimal("0.60"), null))), USER);
        String lineId = d.lines().get(0).id();
        outsource.release(F, d.id(), USER);
        outsource.issue(F, d.id(), lineId, new IssueRequest("R4-ISSUE-" + blocked, null,
                List.of(new BatchQuantity(origin, BigDecimal.ONE))), USER);
        String os = jdbc.queryForObject("select id from material_batches where factory_id = ? "
                + "and source_doc_type = 'OUTSOURCE_ISSUE' and source_doc_id = ?", String.class, F, lineId);
        jdbc.update("update material_batches set status = ? where id = ?", blocked, os);
        assertThat(status(origin)).isEqualTo("AVAILABLE");
        assertThat(used(origin)).isEqualByComparingTo("1");
        assertThat(current(os)).isEqualByComparingTo("1");
        int moves = count("select count(*) from outsource_movements where factory_id = ?");
        int consumptions = count("select count(*) from material_consumptions where factory_id = ?");
        int inbound = count("select count(*) from finished_goods_inbound_ledger where factory_id = ?");

        assertThatThrownBy(() -> outsource.returnMaterial(F, d.id(), lineId,
                new MaterialReturnRequest("R4-RETURN-" + blocked, null, List.of(new BatchQuantity(os, BigDecimal.ONE))), USER))
                .isInstanceOf(BusinessException.class).hasFieldOrPropertyWithValue("errorCode", "MATERIAL_BATCH_" + blocked);
        assertThat(used(origin)).isEqualByComparingTo("1");
        assertThat(status(origin)).isEqualTo("AVAILABLE");
        assertThat(current(os)).isEqualByComparingTo("1");
        assertThat(status(os)).isEqualTo(blocked);
        assertThat(count("select count(*) from outsource_movements where factory_id = ?")).isEqualTo(moves);
        assertThat(count("select count(*) from material_consumptions where factory_id = ?")).isEqualTo(consumptions);
        assertThat(count("select count(*) from finished_goods_inbound_ledger where factory_id = ?")).isEqualTo(inbound);
    }

    @Test
    @Order(100)
    void issueRejectsExpiredAvailableSourceAndAcceptsValidSource() {
        batch("OS-GATE-R3", "MT-RAW", "10", "kg", "2.00");
        jdbc.update("update material_batches set expire_date = ? where id = ?", LocalDate.now().minusDays(2), "OS-GATE-R3");
        OrderDetail d = outsource.create(F, new CreateOrderRequest("OS-SUP", LocalDate.now().plusDays(7), "gate-r3",
                List.of(new CreateLineRequest("WHOLE", null, null, "FINISHED", "OS-FIN", "包",
                        new BigDecimal("10"), new BigDecimal("0.60"), null))), USER);
        String orderId = d.id();
        String lineId = d.lines().get(0).id();
        outsource.release(F, orderId, USER);
        int batchesBefore = count("select count(*) from material_batches where factory_id = ? and source_doc_type = 'OUTSOURCE_ISSUE'");
        int movesBefore = count("select count(*) from outsource_movements where factory_id = ?");
        assertThat(status("OS-GATE-R3")).isEqualTo("AVAILABLE");
        assertThatThrownBy(() -> outsource.issue(F, orderId, lineId, new IssueRequest("R3-EXPIRED", null,
                List.of(new BatchQuantity("OS-GATE-R3", BigDecimal.ONE))), USER))
                .isInstanceOf(BusinessException.class).hasFieldOrPropertyWithValue("errorCode", "MATERIAL_BATCH_EXPIRED");
        assertThat(current("OS-GATE-R3")).isEqualByComparingTo("10");
        assertThat(count("select count(*) from material_batches where factory_id = ? and source_doc_type = 'OUTSOURCE_ISSUE'")).isEqualTo(batchesBefore);
        assertThat(count("select count(*) from outsource_movements where factory_id = ?")).isEqualTo(movesBefore);
        jdbc.update("update material_batches set expire_date = ? where id = ?", LocalDate.now().plusDays(2), "OS-GATE-R3");
        outsource.issue(F, orderId, lineId, new IssueRequest("R3-VALID", null,
                List.of(new BatchQuantity("OS-GATE-R3", BigDecimal.ONE))), USER);
        assertThat(current("OS-GATE-R3")).isEqualByComparingTo("9");
        assertThat(count("select count(*) from material_batches where factory_id = ? and source_doc_type = 'OUTSOURCE_ISSUE'")).isEqualTo(batchesBefore + 1);
        assertThat(count("select count(*) from outsource_movements where factory_id = ?")).isEqualTo(movesBefore + 1);
    }

    private void seed() {
        Supplier s = new Supplier();
        s.setId("OS-SUP");
        s.setFactoryId(F);
        s.setCode("OSSUP");
        s.setSupplierCode("OSSUP");
        s.setName("测试委外厂");
        s.setCurrentBalance(BigDecimal.ZERO);
        s.setIsActive(true);
        s.setCreatedBy(USER);
        suppliers.saveAndFlush(s);

        product("OS-FIN", "委外成品", "FINISHED_PRODUCT", "包");
        product("OS-SEMI", "委外半成品", "SEMI_FINISHED", "kg");

        warehouse("WH-LOG-ID", "WH-LOG", FactoryWarehouse.WarehouseType.LOGISTICS);
        warehouse("WH-WKS-ID", "WH-WKS", FactoryWarehouse.WarehouseType.WORKSHOP);
        warehouse("WH-FG-ID", "WH-FG", FactoryWarehouse.WarehouseType.FINISHED);

        batch("OS-RAW", "MT-RAW", "100", "kg", "2.00");
        batch("OS-PACK", "MT-PACK", "50", "个", "0.10");
        batch("OS-RAW2", "MT-RAW", "20", "kg", "3.00");
        batch("OS-CRAW", "MT-RAW", "10", "kg", "1.00");
        batch("OS-ML", "MT-RAW", "10", "kg", "1.00");
        batch("OS-RACE-A", "MT-RAW", "5", "kg", "1.00");
        batch("OS-RACE-B", "MT-RAW", "5", "kg", "1.00");
        batch("OS-L4A", "MT-RAW", "10", "kg", "1.00");
        batch("OS-L4B", "MT-RAW", "10", "kg", "1.00");
        batch("OS-L4C", "MT-RAW", "10", "kg", "1.00");
        jdbc.update("update material_batches set ownership = 'CUSTOMER_OWNED', owner_customer_id = 'CUST-OS-1' "
                + "where id = 'OS-CRAW'");

        ProductionPlan plan = new ProductionPlan();
        plan.setId("OS-PLAN");
        plan.setFactoryId(F);
        plan.setPlanNumber("OS-PLAN-1");
        plan.setProductTypeId("OS-SEMI");
        plan.setPlannedQuantity(new BigDecimal("10"));
        plan.setPlannedUnit("kg");
        plan.setStatus(ProductionPlanStatus.PENDING);
        plan.setCreatedBy(USER);
        plan.setIsLocked(false);
        plan.setSkipProcessReporting(false);
        plan.setCreatedAt(LocalDateTime.now());
        plan.setUpdatedAt(LocalDateTime.now());
        plans.saveAndFlush(plan);

        // 工序任务 (id 固定, 生产批次用假 id: 外键已摘, 服务对查不到的批次只跳过工单一致性核对)
        jdbc.update("insert into work_process_tasks (id, factory_id, production_batch_id, work_process_id, "
                + "product_type_id, process_order, status, is_outsourced, created_at, updated_at) "
                + "values (9001, ?, 88001, 'WP-SEAL', 'OS-SEMI', 2, 'PENDING', false, now(), now())", F);
    }

    private void product(String id, String name, String category, String unit) {
        ProductType p = new ProductType();
        p.setId(id);
        p.setFactoryId(F);
        p.setCode(id);
        p.setName(name);
        p.setCategory(category);
        p.setProductCategory(category);
        p.setUnit(unit);
        p.setIsActive(true);
        p.setCreatedBy(USER);
        productTypes.saveAndFlush(p);
    }

    private void warehouse(String id, String code, FactoryWarehouse.WarehouseType type) {
        FactoryWarehouse w = new FactoryWarehouse();
        w.setId(id);
        w.setFactoryId(F);
        w.setCode(code);
        w.setName(code);
        w.setType(type);
        w.setIsActive(true);
        warehouses.saveAndFlush(w);
    }

    private void batch(String id, String materialTypeId, String qty, String unit, String price) {
        MaterialBatch b = new MaterialBatch();
        b.setId(id);
        b.setFactoryId(F);
        b.setBatchNumber(id + "-NO");
        b.setMaterialTypeId(materialTypeId);
        b.setWarehouseId("WH-LOG-ID");
        b.setReceiptQuantity(new BigDecimal(qty));
        b.setQuantityUnit(unit);
        b.setUsedQuantity(BigDecimal.ZERO);
        b.setReservedQuantity(BigDecimal.ZERO);
        b.setUnitPrice(new BigDecimal(price));
        b.setStatus(MaterialBatchStatus.AVAILABLE);
        b.setReceiptDate(LocalDate.now());
        b.setCreatedBy(USER);
        batches.saveAndFlush(b);
    }

    private static String idOf(List<Map<String, Object>> rows, String materialTypeId) {
        return rows.stream().filter(r -> materialTypeId.equals(r.get("material_type_id")))
                .map(r -> (String) r.get("id")).findFirst().orElseThrow();
    }

    private BigDecimal used(String batchId) {
        return jdbc.queryForObject("select used_quantity from material_batches where id = ?", BigDecimal.class, batchId);
    }

    private String status(String batchId) {
        return jdbc.queryForObject("select status from material_batches where id = ?", String.class, batchId);
    }

    private BigDecimal current(String batchId) {
        return jdbc.queryForObject("select receipt_quantity - used_quantity - reserved_quantity from material_batches "
                + "where id = ?", BigDecimal.class, batchId);
    }

    private BigDecimal sumConsumption(String batchId, String sourceType) {
        return jdbc.queryForObject("select coalesce(sum(quantity), 0) from material_consumptions "
                + "where batch_id = ? and source_type = ?", BigDecimal.class, batchId, sourceType);
    }

    private BigDecimal lineFee(String lineId) {
        return jdbc.queryForObject("select fee_amount from outsource_order_lines where id = ?", BigDecimal.class, lineId);
    }

    private List<Object> ownerOf(String finishedBatchId) {
        Map<String, Object> r = jdbc.queryForMap("select ownership, owner_customer_id from finished_goods_batches "
                + "where id = ?", finishedBatchId);
        return java.util.Arrays.asList(r.get("ownership"), r.get("owner_customer_id"));
    }

    private BigDecimal detailFee(String orderId) {
        return outsource.detail(F, orderId).lines().get(0).feeAmount();
    }

    private BigDecimal supplierBalance() {
        return jdbc.queryForObject("select coalesce(current_balance, 0) from suppliers where id = 'OS-SUP'",
                BigDecimal.class);
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class, F);
    }

    private static String migration(String path) throws Exception {
        return new String(new ClassPathResource(path).getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }
}

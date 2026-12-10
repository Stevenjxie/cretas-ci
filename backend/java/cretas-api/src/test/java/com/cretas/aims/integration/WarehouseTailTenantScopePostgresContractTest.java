package com.cretas.aims.integration;

import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.entity.inventory.FinishedGoodsAdjustmentLog;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.source.SourceIndividual;
import com.cretas.aims.exception.ResourceNotFoundException;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.datacenter.OperationLogRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsAdjustmentLogRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.repository.source.SourceIndividualRepository;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.inventory.impl.SalesServiceImpl;
import com.cretas.aims.service.source.SourceIndividualService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * FACTORY-TAIL-REBASE-1202 (B024): 成品调整记录与源头个体导出在<b>真 PostgreSQL</b> 上按工厂取数。
 *
 * <ol>
 *   <li>调整记录: 工厂与批次都在 SQL 里过滤; 别厂的批次编号与不存在的编号抛同一个 404 (同类型、同文案)。</li>
 *   <li>源头个体导出: 只导出本厂个体 (关键词命中别厂同名个体也不导), 表头只有档案字段、没有成本/价格列。</li>
 * </ol>
 * 开关与清单同其它 PG 类: 只在 {@code CRETAS_WORKFLOW_PG_VERIFY=true} 时跑, 类名登记在
 * scripts/ci/java-gate-pg-tests.txt 与 floor 清单; 库地址必须过 {@link DisposablePostgresTargetGuard}。
 * 不跑在测试事务里: 数据真提交, 每条用例独立 factoryId。
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class WarehouseTailTenantScopePostgresContractTest {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username",
                () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci"));
        registry.add("spring.datasource.password",
                () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.hikari.data-source-properties.stringtype", () -> "unspecified");
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "5");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");
        registry.add("spring.flyway.enabled", () -> "false");
        registry.add("spring.sql.init.mode", () -> "never");
    }

    @Autowired FinishedGoodsBatchRepository finishedGoods;
    @Autowired ProductTypeRepository productTypes;
    @Autowired FinishedGoodsAdjustmentLogRepository adjustmentLogs;
    @Autowired SourceIndividualRepository individuals;
    @Autowired OperationLogRepository operationLogs;
    @Autowired PlatformTransactionManager txManager;
    @Autowired JdbcTemplate jdbc;
    @PersistenceContext EntityManager entityManager;

    private TransactionTemplate tx;
    private SalesServiceImpl sales;
    private SourceIndividualService sourceIndividuals;

    @BeforeEach
    void setUp() {
        // 仪器自检: 真连在 PostgreSQL 上。
        assertThat(jdbc.queryForObject("SELECT version()", String.class)).startsWith("PostgreSQL");
        tx = new TransactionTemplate(txManager);
        sales = new SalesServiceImpl(mock(SalesOrderRepository.class), mock(SalesOrderItemRepository.class),
                mock(SalesDeliveryRecordRepository.class), finishedGoods, mock(CustomerRepository.class),
                mock(ProductTypeRepository.class), mock(ArApService.class), mock(ApplicationEventPublisher.class));
        ReflectionTestUtils.setField(sales, "finishedGoodsAdjustmentLogRepository", adjustmentLogs);
        sourceIndividuals = new SourceIndividualService(individuals, operationLogs);
    }

    @Test
    void productWeightLookupRequiresMatchingFactory() {
        Tenant a = newTenant("UTA");
        Tenant b = newTenant("UTB");
        assertThat(productTypes.findByIdAndFactoryId(a.product(), a.id())).isPresent();
        assertThat(productTypes.findByIdAndFactoryId(a.product(), b.id())).isEmpty();
        assertThat(productTypes.findByFactoryIdAndIdIn(a.id(), List.of(a.product(), b.product())))
                .extracting(ProductType::getId).containsExactly(a.product());
    }

    @Test
    void adjustmentHistoryIsFactoryScopedAndForeignBatchLooksExactlyLikeMissing() {
        Tenant a = newTenant("FTA");
        Tenant b = newTenant("FTB");
        String batchA = newBatch(a, "FG-QA-1");
        String batchB = newBatch(b, "FG-QA-1");
        LocalDateTime base = LocalDateTime.of(2026, 12, 2, 9, 0);
        log(a, batchA, "-1", "A-older", base);
        log(a, batchA, "-2", "A-newer", base.plusMinutes(5));
        log(a, batchA, "-3", "A-same-time-later-id", base.plusMinutes(5));
        // 脏数据: 别厂行挂着本厂批次编号 —— 必须靠 SQL 里的 factory_id 过滤挡掉。
        log(b, batchA, "-9", "B-on-A-batch", base.plusMinutes(10));
        log(b, batchB, "-3", "B-own", base.plusMinutes(1));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM finished_goods_adjustment_log WHERE batch_id = ?",
                Integer.class, batchA)).as("阳性对照: 本厂批次编号下确实有别厂的行").isEqualTo(4);

        List<FinishedGoodsAdjustmentLog> history = tx.execute(s -> sales.getFinishedGoodsAdjustmentHistory(a.id(), batchA));
        assertThat(history).extracting(FinishedGoodsAdjustmentLog::getReason).containsExactly("A-same-time-later-id", "A-newer", "A-older");
        assertThat(history).allMatch(row -> a.id().equals(row.getFactoryId()) && batchA.equals(row.getBatchId()));

        List<FinishedGoodsAdjustmentLog> historyB = tx.execute(s -> sales.getFinishedGoodsAdjustmentHistory(b.id(), batchB));
        assertThat(historyB)
                .extracting(FinishedGoodsAdjustmentLog::getReason).containsExactly("B-own");

        ResourceNotFoundException foreign = assertThrows(ResourceNotFoundException.class,
                () -> tx.execute(s -> sales.getFinishedGoodsAdjustmentHistory(b.id(), batchA)));
        ResourceNotFoundException missing = assertThrows(ResourceNotFoundException.class,
                () -> tx.execute(s -> sales.getFinishedGoodsAdjustmentHistory(b.id(), "FG-MISSING-" + UUID.randomUUID())));
        assertThat(foreign.getMessage()).isEqualTo(missing.getMessage()).doesNotContain(batchA);
        assertThat(foreign.getClass()).isEqualTo(missing.getClass());
    }

    @Test
    void finishedGoodsPagesUseDescendingIdWhenTimestampsTie() {
        Tenant tenant = newTenant("FTP");
        List<String> ids = List.of(newBatch(tenant, "FG-PAGE-1"), newBatch(tenant, "FG-PAGE-2"),
                newBatch(tenant, "FG-PAGE-3"));
        jdbc.update("UPDATE finished_goods_batches SET created_at = ? WHERE factory_id = ?",
                java.sql.Timestamp.valueOf(LocalDateTime.of(2026, 1, 1, 0, 0)), tenant.id());
        List<String> expected = ids.stream().sorted(java.util.Comparator.reverseOrder()).toList();
        List<String> actual = new ArrayList<>();
        for (int page = 1; page <= 3; page++) {
            int selectedPage = page;
            actual.addAll(tx.execute(s -> sales.getFinishedGoodsBatches(tenant.id(), selectedPage, 1))
                    .getContent().stream().map(FinishedGoodsBatch::getId).toList());
        }
        assertThat(actual).containsExactlyElementsOf(expected);
    }

    @Test
    void sourceIndividualExportOnlyCarriesOwnFactoryRowsAndNoCostColumns() throws Exception {
        Tenant a = newTenant("SIA");
        Tenant b = newTenant("SIB");
        individual(a, "QA-KW-A1", "TAG-A1", "QA-Farm-A");
        individual(a, "QA-KW-A2", "TAG-A2", "QA-Farm-A");
        individual(a, "QA-OTHER-A3", "TAG-A3", "Farm-Plain");
        individual(b, "QA-KW-A1", "TAG-B1", "QA-Farm-B");
        individual(b, "QA-KW-B2", "TAG-B2", "QA-Farm-B");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM source_individuals WHERE individual_code LIKE 'QA-KW-%' "
                + "AND factory_id IN (?, ?)", Integer.class, a.id(), b.id()))
                .as("阳性对照: 关键词在两个工厂都能命中").isEqualTo(4);

        Sheet keyword = sheet(tx.execute(s -> export(a.id(), " qa-kw ")));
        assertThat(codes(keyword)).containsExactlyInAnyOrder("QA-KW-A1", "QA-KW-A2");
        assertThat(column(keyword, 1)).containsExactlyInAnyOrder("TAG-A1", "TAG-A2");

        Sheet all = sheet(tx.execute(s -> export(a.id(), null)));
        assertThat(codes(all)).containsExactlyInAnyOrder("QA-KW-A1", "QA-KW-A2", "QA-OTHER-A3");
        assertThat(column(all, 1)).doesNotContain("TAG-B1", "TAG-B2");

        Sheet foreign = sheet(tx.execute(s -> export(b.id(), "QA-KW")));
        assertThat(codes(foreign)).containsExactlyInAnyOrder("QA-KW-A1", "QA-KW-B2");
        assertThat(column(foreign, 1)).containsExactlyInAnyOrder("TAG-B1", "TAG-B2");

        Row header = all.getRow(0);
        List<String> headers = new ArrayList<>();
        header.forEach(cell -> headers.add(cell.getStringCellValue()));
        assertThat(headers).hasSize(10).first().isEqualTo("档案编号");
        assertThat(headers).noneMatch(h -> h.contains("成本") || h.contains("价") || h.contains("金额")
                || h.toLowerCase().contains("cost") || h.toLowerCase().contains("price"));
    }

    private byte[] export(String factoryId, String keyword) {
        try {
            return sourceIndividuals.export(factoryId, keyword);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Sheet sheet(byte[] bytes) throws Exception {
        assertThat(bytes).isNotEmpty();
        return WorkbookFactory.create(new ByteArrayInputStream(bytes)).getSheetAt(0);
    }

    private static List<String> codes(Sheet sheet) {
        return column(sheet, 0);
    }

    private static List<String> column(Sheet sheet, int index) {
        List<String> values = new ArrayList<>();
        for (int r = 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row != null && row.getCell(index) != null) values.add(row.getCell(index).getStringCellValue());
        }
        return values;
    }

    private record Tenant(String id, String product, Long operator) { }

    private Tenant newTenant(String prefix) {
        return tx.execute(s -> {
            Factory factory = new Factory();
            factory.setId(prefix + "-" + UUID.randomUUID().toString().substring(0, 8));
            factory.setName("warehouse tail " + factory.getId());
            factory.setType(FactoryType.FACTORY);
            factory.setLevel(0);
            factory.setIsActive(true);
            factory.setManuallyVerified(false);
            factory.setAiWeeklyQuota(20);
            entityManager.persist(factory);
            User user = new User();
            user.setFactoryId(factory.getId());
            user.setUsername("wt-" + UUID.randomUUID());
            user.setPasswordHash("unused-test-fixture");
            user.setIsActive(true);
            entityManager.persist(user);
            entityManager.flush();
            ProductType sku = new ProductType();
            sku.setId("SKU-" + factory.getId());
            sku.setFactoryId(factory.getId());
            sku.setCode(sku.getId());
            sku.setName(sku.getId());
            sku.setUnit("盒");
            sku.setCreatedBy(user.getId());
            entityManager.persist(sku);
            entityManager.flush();
            return new Tenant(factory.getId(), sku.getId(), user.getId());
        });
    }

    private String newBatch(Tenant tenant, String number) {
        FinishedGoodsBatch batch = new FinishedGoodsBatch();
        batch.setFactoryId(tenant.id());
        batch.setBatchNumber(number);
        batch.setProductTypeId(tenant.product());
        batch.setUnit("盒");
        batch.setWarehouseId("WH-LOG");
        batch.setProducedQuantity(BigDecimal.TEN);
        batch.setUnitCost(new BigDecimal("3.25"));
        batch.setCreatedBy(tenant.operator());
        return finishedGoods.saveAndFlush(batch).getId();
    }

    private void log(Tenant tenant, String batchId, String quantity, String reason, LocalDateTime at) {
        adjustmentLogs.saveAndFlush(FinishedGoodsAdjustmentLog.builder()
                .factoryId(tenant.id()).batchId(batchId)
                .adjustmentQuantity(new BigDecimal(quantity))
                .beforeProduced(BigDecimal.TEN).afterProduced(BigDecimal.TEN.add(new BigDecimal(quantity)))
                .reason(reason).referenceType("MANUAL").operatorId(tenant.operator()).createdAt(at)
                .build());
    }

    private void individual(Tenant tenant, String code, String tag, String farm) {
        individuals.saveAndFlush(SourceIndividual.builder()
                .id(UUID.randomUUID().toString()).factoryId(tenant.id())
                .individualCode(code).tagNumber(tag).originFarm(farm).species("QA-Species")
                .individualType("LIVE").build());
    }
}

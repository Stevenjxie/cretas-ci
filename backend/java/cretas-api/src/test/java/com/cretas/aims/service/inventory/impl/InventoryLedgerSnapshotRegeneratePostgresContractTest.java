package com.cretas.aims.service.inventory.impl;

import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.enums.SnapshotType;
import com.cretas.aims.entity.enums.VoucherType;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.finance.AccountingPeriod;
import com.cretas.aims.entity.finance.Voucher;
import com.cretas.aims.entity.inventory.InventoryLedgerSnapshot;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.service.inventory.InventoryLedgerSnapshotService;
import com.cretas.aims.service.finance.AccountingPeriodService;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.finance.IncomeStatementService;
import com.cretas.aims.service.finance.ClosingReadinessService;
import com.cretas.aims.service.finance.MonthCloseService;
import com.cretas.aims.service.finance.impl.MonthCloseServiceImpl;
import com.cretas.aims.dto.finance.report.IncomeStatementDTO;
import org.springframework.boot.test.mock.mockito.MockBean;
import static org.mockito.Mockito.when;
import com.cretas.aims.testutil.FactoryCatalogJpaFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真 PostgreSQL + 真 Hibernate + 真台账 (InventoryLedgerServiceImpl): 已结账期间的期末快照重算。
 *
 * <p>每个用例自己造数据, 跑在 @DataJpaTest 的事务里, 结束回滚。表由 ddl-auto 建 (实体不声明唯一键),
 * 所以 {@link #setUp} 先放回 V20261011_21 的全量唯一键, 再<b>原样执行</b>迁移 V20261211_70:
 * 「软删旧行再插同键新行」能不能成立, 取决于迁移里那条部分唯一索引, 不抄一份 DDL。
 *
 * <p>「没有被动到」的读数 (别的工厂的快照 / 期间状态 / 凭证数 / 批次数) 都配了一条「一定会动」的读数
 * (本期活行被替换 + operation_logs 多一行), 否则前者在调用根本没跑完时也成立。
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan("com.cretas.aims.entity")
@EnableJpaRepositories("com.cretas.aims.repository")
@Import({WarehouseLedgerTestConfiguration.class, InventoryLedgerSnapshotServiceImpl.class,
        MonthCloseServiceImpl.class, com.fasterxml.jackson.databind.ObjectMapper.class})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class InventoryLedgerSnapshotRegeneratePostgresContractTest {
    private static final String FACTORY = "F006";
    private static final String OTHER = "F007";
    private static final String FEB = "REGEN-P-FEB";
    private static final String MAR = "REGEN-P-MAR";
    private static final String OTHER_MAR = "REGEN-P-MAR-F007";
    private static final String WAREHOUSE = "REGEN-WH";
    private static final LocalDate MAR_START = LocalDate.of(2026, 3, 1);
    private static final LocalDate MAR_END = LocalDate.of(2026, 3, 31);
    private static final Path MIGRATION = Path.of(
            "src/main/resources/db/flyway/V20261211_70__inventory_ledger_snapshots_unique_live_only.sql");
    private static final Path OWNERSHIP_MIGRATION = Path.of(
            "src/main/resources/db/flyway/V20261214_675__inventory_ledger_snapshot_customer_closing_qty.sql");
    private static final String FULL_KEYS = """
            SELECT count(*) FROM pg_index ix
            WHERE ix.indrelid = 'inventory_ledger_snapshots'::regclass
              AND ix.indisunique AND NOT ix.indisprimary AND ix.indpred IS NULL
            """;

    @Autowired EntityManager em;
    @Autowired JdbcTemplate jdbc;
    @Autowired InventoryLedgerSnapshotService service;
    @Autowired InventoryLedgerServiceImpl ledger;
    @Autowired MonthCloseService monthClose;
    @MockBean AccountingPeriodService periods;
    @MockBean IncomeStatementService income;
    @MockBean ArApService arAp;
    @MockBean ClosingReadinessService readiness;

    private Long operator;

    @DynamicPropertySource
    static void configurePostgres(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", () -> System.getenv("CRETAS_WORKFLOW_PG_PASSWORD"));
        registry.add("spring.datasource.hikari.data-source-properties.stringtype", () -> "unspecified");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");
        registry.add("spring.flyway.enabled", () -> "false");
        registry.add("spring.sql.init.mode", () -> "never");
    }

    @BeforeEach
    void setUp() throws IOException {
        assertThat(jdbc.queryForObject("SELECT version()", String.class)).startsWith("PostgreSQL");
        // 迁移前的形态: 把软删行也算进去的全量键 (名字由 PG 自动起, 迁移按列集合找到它)。
        jdbc.execute("ALTER TABLE inventory_ledger_snapshots "
                + "ADD UNIQUE (factory_id, accounting_period_id, material_type_id, snapshot_type)");
        assertThat(jdbc.queryForObject(FULL_KEYS, Long.class))
                .as("阳性对照: 迁移执行前全量唯一键确实在").isEqualTo(1L);
        jdbc.execute(Files.readString(MIGRATION, StandardCharsets.UTF_8));

        var owners = FactoryCatalogJpaFixtures.seed(em);
        operator = owners.first();
        material("M1", FACTORY, owners.first());
        material("M2", FACTORY, owners.first());
        material("M3", FACTORY, owners.first());
        material("MB", OTHER, owners.second());
        FactoryWarehouse warehouse = new FactoryWarehouse();
        warehouse.setId(WAREHOUSE);
        warehouse.setFactoryId(FACTORY);
        warehouse.setName(WAREHOUSE);
        warehouse.setCode(WAREHOUSE);
        warehouse.setType(FactoryWarehouse.WarehouseType.RAW);
        em.persist(warehouse);
        em.flush();
    }

    // ------------------------------------------------------------------ 1 + 2 + 3

    @Test
    void badReversalOnlySuppressesItsOwnMaterialAndSnapshot() throws Exception {
        seedWithPreviousSnapshots(AccountingPeriod.Status.CLOSED);
        jdbc.update("""
                INSERT INTO material_settlement_reversals
                    (id,factory_id,material_type_id,batch_id,posted_at,reversed_at,posted_qty,restored_qty,interim,net_posted_qty)
                VALUES ('bad',?, 'M1','REGEN-M1-MAR','2026-03-12','2026-03-13',1,1,false,1)
                """, FACTORY);
        var controller = new com.cretas.aims.controller.inventory.InventoryLedgerController(ledger, null, null);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/mobile/{factoryId}/inventory/ledger", FACTORY)
                        .param("startDate", MAR_START.toString()).param("endDate", MAR_END.toString()))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        var rows = controller.getLedger(FACTORY, MAR_START, MAR_END, null).getBody().getData().getLines();
        var bad = rows.stream().filter(row -> "M1".equals(row.getMaterialTypeId())).findFirst().orElseThrow();
        assertThat(bad.isQuantityUnknown()).isTrue();
        assertThat(bad.isAmountUnknown()).isTrue();
        assertThat(bad.getUnknownReason()).isEqualTo("INVALID_SETTLEMENT_REVERSAL");
        assertThat(bad.getOpeningQty()).isNull();
        assertThat(bad.getClosingQty()).isNull();
        assertThat(bad.getClosingAmount()).isNull();
        var good = rows.stream().filter(row -> "M2".equals(row.getMaterialTypeId())).findFirst().orElseThrow();
        assertThat(good.isQuantityUnknown()).isFalse();
        assertThat(good.getOpeningQty()).isEqualByComparingTo("50");
        assertThat(good.getClosingQty()).isEqualByComparingTo("50");

        try (var ignored = com.cretas.aims.i18n.RequestLocaleContext.bind("zh-CN")) {
            var out = new java.io.ByteArrayOutputStream();
            ledger.exportInventoryLedger(FACTORY, MAR_START, MAR_END, "M1", false, out);
            try (var book = org.apache.poi.ss.usermodel.WorkbookFactory.create(
                    new java.io.ByteArrayInputStream(out.toByteArray()))) {
                var sheet = book.getSheetAt(0);
                int reason = sheet.getRow(0).getLastCellNum() - 1;
                assertThat(sheet.getRow(0).getCell(reason).getStringCellValue()).isEqualTo("数量未知原因");
                assertThat(sheet.getRow(1).getCell(reason).getStringCellValue()).contains("结算撤回");
                for (int i = 3; i < reason; i++) {
                    var cell = sheet.getRow(1).getCell(i);
                    assertThat(cell == null || cell.toString().isBlank()).isTrue();
                }
            }
        }

        regenerate(FACTORY, MAR);
        assertThat(liveClosing(FACTORY, MAR)).containsExactlyInAnyOrderEntriesOf(Map.of(
                "M2", "50.000000", "M3", "0.000000"));
        assertThat(count("SELECT count(*) FROM operation_logs WHERE factory_id='F006' "
                + "AND new_value->'skippedMaterials'->>'M1' = 'INVALID_SETTLEMENT_REVERSAL'")).isOne();
        period("REGEN-APR", FACTORY, 4, AccountingPeriod.Status.CLOSED);
        em.flush();
        regenerate(FACTORY, "REGEN-APR");
        assertThat(liveClosing(FACTORY, "REGEN-APR")).containsExactlyInAnyOrderEntriesOf(Map.of(
                "M2", "50.000000", "M3", "0.000000"));

        // Correct the fixture to a valid interim reversal, posted and restored within March.
        assertThat(jdbc.update("UPDATE material_settlement_reversals SET interim=true "
                + "WHERE factory_id=? AND id='bad'", FACTORY)).isOne();
        assertThatThrownBy(() -> regenerate(FACTORY, "REGEN-APR"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("factory material catalog");
        regenerate(FACTORY, MAR);
        regenerate(FACTORY, "REGEN-APR");
        for (var month : List.of(MAR, "REGEN-APR")) {
            assertThat(liveClosing(FACTORY, month)).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "M1", "140.000000", "M2", "50.000000", "M3", "0.000000"));
        }
    }

    @Test
    void missingPreviousSnapshotWithoutInvalidReversalStillFailsBeforeReplacement() {
        seedWithPreviousSnapshots(AccountingPeriod.Status.CLOSED);
        var before = liveFigures(FACTORY, MAR);
        assertThat(jdbc.update("UPDATE inventory_ledger_snapshots SET deleted_at=now() "
                + "WHERE factory_id=? AND id='FEB-M1'", FACTORY)).isOne();
        assertThatThrownBy(() -> regenerate(FACTORY, MAR))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("factory material catalog");
        assertThat(liveFigures(FACTORY, MAR)).isEqualTo(before);
    }

    @Test
    void staleRowsAreSoftDeletedAndReplacedWhileOtherFactoriesPeriodsVouchersAndBatchesStayAsTheyWere() {
        seedWithPreviousSnapshots(AccountingPeriod.Status.CLOSED);
        var otherFactoryBefore = rows("SELECT * FROM inventory_ledger_snapshots WHERE factory_id <> 'F006' ORDER BY id");
        var previousPeriodBefore = rows("SELECT * FROM inventory_ledger_snapshots "
                + "WHERE factory_id = 'F006' AND accounting_period_id = '" + FEB + "' ORDER BY id");
        var periodsBefore = rows("SELECT * FROM accounting_periods ORDER BY id");
        long vouchersBefore = count("SELECT count(*) FROM vouchers");
        long batchesBefore = count("SELECT count(*) FROM material_batches");
        var batchRowsBefore = rows("SELECT * FROM material_batches ORDER BY id");
        assertThat(otherFactoryBefore).hasSize(2);
        assertThat(vouchersBefore).isEqualTo(1);
        assertThat(batchesBefore).isEqualTo(1);
        assertThat(heldFactoryCloseLocks(FACTORY)).as("对照: 调用前本事务没有持有工厂级结账锁").isZero();

        var result = regenerate(FACTORY, MAR);

        // 与 confirmClose 同一把工厂级事务锁 (ProductionCostConsistency.lockFactory), 到外层事务结束前都持有;
        // 别的工厂的那把没有被拿。
        assertThat(heldFactoryCloseLocks(FACTORY)).as("重算持有本工厂的结账锁").isEqualTo(1);
        assertThat(heldFactoryCloseLocks(OTHER)).as("别的工厂的结账锁没有被拿").isZero();

        // 一定会动的: 三条旧行软删, 三条新行, 两条期末数量变了 (M1 -5→140, M3 7→0; M2 仍是 50)。
        assertThat(result).isEqualTo(new InventoryLedgerSnapshotService.RegenerateResult(
                MAR, "2026-03", 3, 3, 2, InventoryLedgerSnapshotService.OPENING_PREVIOUS_PERIOD_SNAPSHOT));
        assertThat(liveClosing(FACTORY, MAR)).containsExactlyInAnyOrderEntriesOf(Map.of(
                "M1", "140.000000", "M2", "50.000000", "M3", "0.000000"));
        assertThat(rows("SELECT id FROM inventory_ledger_snapshots WHERE factory_id = 'F006' "
                + "AND accounting_period_id = '" + MAR + "' AND deleted_at IS NULL "
                + "AND id IN ('STALE-M1', 'STALE-M2', 'STALE-M3')")).isEmpty();
        assertThat(rows("SELECT id, closing_qty::text AS closing FROM inventory_ledger_snapshots "
                + "WHERE id IN ('STALE-M1', 'STALE-M2', 'STALE-M3') AND deleted_at IS NOT NULL ORDER BY id"))
                .as("旧行原值保留, 只是被软删")
                .containsExactly(Map.of("id", "STALE-M1", "closing", "-5.000000"),
                        Map.of("id", "STALE-M2", "closing", "50.000000"),
                        Map.of("id", "STALE-M3", "closing", "7.000000"));
        var audit = rows("SELECT user_id, entity_type, entity_id, old_value::text AS old_value, "
                + "new_value::text AS new_value, success FROM operation_logs WHERE factory_id = 'F006' "
                + "AND module = 'FINANCE' AND action = 'REGENERATE_INVENTORY_SNAPSHOTS'");
        assertThat(audit).hasSize(1);
        assertThat(audit.get(0)).containsEntry("user_id", operator).containsEntry("entity_type", "AccountingPeriod")
                .containsEntry("entity_id", MAR).containsEntry("success", true);
        assertThat((String) audit.get(0).get("old_value")).contains("\"liveSnapshotRows\": 3");
        assertThat((String) audit.get(0).get("new_value")).contains("\"liveSnapshotRows\": 3")
                .contains("\"changedClosingQtyRows\": 2").contains("\"month\": \"2026-03\"")
                .contains("\"openingSource\": \"PREVIOUS_PERIOD_SNAPSHOT\"");
        assertThat(count("SELECT count(*) FROM operation_logs WHERE factory_id = 'F006' AND created_at IS NOT NULL "
                + "AND module = 'FINANCE'")).isEqualTo(1);

        // 没有被动到的: 别的工厂的快照逐行相同 (含一条挂着本期间 id 的串厂行), 上一期快照、期间、凭证、批次。
        assertThat(rows("SELECT * FROM inventory_ledger_snapshots WHERE factory_id <> 'F006' ORDER BY id"))
                .isEqualTo(otherFactoryBefore);
        assertThat(rows("SELECT * FROM inventory_ledger_snapshots WHERE factory_id = 'F006' "
                + "AND accounting_period_id = '" + FEB + "' ORDER BY id")).isEqualTo(previousPeriodBefore);
        assertThat(rows("SELECT * FROM accounting_periods ORDER BY id")).isEqualTo(periodsBefore);
        assertThat(rows("SELECT status FROM accounting_periods WHERE id = '" + MAR + "'"))
                .containsExactly(Map.of("status", "CLOSED"));
        assertThat(count("SELECT count(*) FROM vouchers")).isEqualTo(vouchersBefore);
        assertThat(count("SELECT count(*) FROM material_batches")).isEqualTo(batchesBefore);
        assertThat(rows("SELECT * FROM material_batches ORDER BY id")).isEqualTo(batchRowsBefore);
    }

    // ------------------------------------------------------------------ 4

    @Test
    void aSecondCallReportsZeroChangedRowsAndLeavesTheSameLiveRows() {
        seedWithPreviousSnapshots(AccountingPeriod.Status.CLOSED);

        var first = regenerate(FACTORY, MAR);
        var liveAfterFirst = liveFigures(FACTORY, MAR);
        var second = regenerate(FACTORY, MAR);

        assertThat(first.changedRows()).isEqualTo(2);
        assertThat(second).isEqualTo(new InventoryLedgerSnapshotService.RegenerateResult(
                MAR, "2026-03", 3, 3, 0, InventoryLedgerSnapshotService.OPENING_PREVIOUS_PERIOD_SNAPSHOT));
        assertThat(liveAfterFirst).hasSize(3);
        assertThat(liveFigures(FACTORY, MAR)).isEqualTo(liveAfterFirst);
        assertThat(count("SELECT count(*) FROM inventory_ledger_snapshots WHERE factory_id = 'F006' "
                + "AND accounting_period_id = '" + MAR + "' AND deleted_at IS NULL")).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM inventory_ledger_snapshots WHERE factory_id = 'F006' "
                + "AND accounting_period_id = '" + MAR + "' AND deleted_at IS NOT NULL")).isEqualTo(6);
        assertThat(count("SELECT count(*) FROM operation_logs WHERE factory_id = 'F006' "
                + "AND action = 'REGENERATE_INVENTORY_SNAPSHOTS'")).isEqualTo(2);
    }

    // ------------------------------------------------------------------ 5

    @Test
    void withoutAPreviousSnapshotTheOpeningIsTheLedgersNoSnapshotResolutionAndEqualsWhatRepairInserts() {
        period(FEB, FACTORY, 2, AccountingPeriod.Status.CLOSED);
        period(MAR, FACTORY, 3, AccountingPeriod.Status.CLOSED);
        snapshot("STALE-M1", FACTORY, MAR, "M1", "-5");
        snapshot("STALE-M2", FACTORY, MAR, "M2", "50");
        snapshot("STALE-M3", FACTORY, MAR, "M3", "7");
        batch("REGEN-M1-OLD", "M1", LocalDate.of(2026, 1, 10), "100", null);
        batch("REGEN-M1-MAR", "M1", LocalDate.of(2026, 3, 10), "40", "OPENING");
        batch("REGEN-M2-OLD", "M2", LocalDate.of(2026, 1, 12), "50", null);
        em.flush();
        em.clear();

        // 台账自己的无快照期初 (批次余额倒推到 3 月 1 日): 这三个数就是重算必须用的期初。
        Map<String, String> noSnapshotOpening = new LinkedHashMap<>();
        ledger.getLedger(FACTORY, MAR_START, MAR_END, null).forEach(line -> noSnapshotOpening.put(
                line.getMaterialTypeId(), line.getOpeningQty().stripTrailingZeros().toPlainString()));
        assertThat(noSnapshotOpening).containsExactlyInAnyOrderEntriesOf(Map.of("M1", "100", "M2", "50", "M3", "0"));

        var result = regenerate(FACTORY, MAR);

        assertThat(result).isEqualTo(new InventoryLedgerSnapshotService.RegenerateResult(
                MAR, "2026-03", 3, 3, 2, InventoryLedgerSnapshotService.OPENING_LEDGER_NO_SNAPSHOT));
        assertThat(liveClosing(FACTORY, MAR)).containsExactlyInAnyOrderEntriesOf(Map.of(
                "M1", "140.000000", "M2", "50.000000", "M3", "0.000000"));
        var regenerated = liveFigures(FACTORY, MAR);

        // 对照 repair: 把同一组期初写成上一期快照、把本期清空, repair 在空期间里插入的行必须与重算结果相同。
        jdbc.update("UPDATE inventory_ledger_snapshots SET deleted_at = now() WHERE factory_id = 'F006' "
                + "AND accounting_period_id = '" + MAR + "' AND deleted_at IS NULL");
        noSnapshotOpening.forEach((material, opening) -> snapshot("FEB-" + material, FACTORY, FEB, material, opening));
        em.flush();
        em.clear();
        var repaired = service.repairMissingInventorySnapshots(FACTORY, MAR);
        em.flush();
        em.clear();

        assertThat(repaired.created()).isEqualTo(3);
        assertThat(repaired.existing()).isZero();
        assertThat(liveFigures(FACTORY, MAR)).isEqualTo(regenerated);
    }

    @Test
    void repairKeepsAnAllOwnedLegacySnapshotWhenHistoryRulesOutCustomerStock() {
        seedWithPreviousSnapshots(AccountingPeriod.Status.CLOSED);
        jdbc.update("""
                UPDATE inventory_ledger_snapshots
                SET closing_qty = CASE material_type_id WHEN 'M1' THEN 140 WHEN 'M2' THEN 50 ELSE 0 END,
                    customer_closing_qty = NULL
                WHERE factory_id = ? AND accounting_period_id = ?
                """, FACTORY, MAR);
        var before = liveFigures(FACTORY, MAR);
        assertThat(before).hasSize(3).allSatisfy(row -> assertThat(row).containsEntry("customer_closing_qty", null));

        service.createForPeriod(FACTORY, MAR);
        em.flush();
        assertThat(liveFigures(FACTORY, MAR)).isEqualTo(before);
        var result = service.repairMissingInventorySnapshots(FACTORY, MAR);

        assertThat(result.created()).isZero();
        assertThat(result.existing()).isEqualTo(3);
        assertThat(liveFigures(FACTORY, MAR)).isEqualTo(before);
    }

    @Test
    void monthCloseRecordsUnresolvedMaterialAndFreezesNormalStock() {
        period(MAR, FACTORY, 3, AccountingPeriod.Status.PENDING_CLOSE);
        batch("UNKNOWN-MAR", "M1", MAR_START, "5", null);
        em.find(MaterialBatch.class, "UNKNOWN-MAR").setOwnership(null);
        batch("NORMAL-MAR", "M2", MAR_START, "10", "OPENING", "2.50");
        em.flush();
        when(periods.findPeriod(FACTORY, 2026, 3)).thenReturn(java.util.Optional.of(em.find(AccountingPeriod.class, MAR)));
        when(income.generate(FACTORY, 2026, 3, 2026, 3)).thenReturn(new IncomeStatementDTO());
        when(arAp.getPendingAdjustments(FACTORY, 1, 1)).thenReturn(new com.cretas.aims.dto.common.PageResponse<>());

        var result = monthClose.executeClose(FACTORY, 2026, 3, operator);
        em.flush();
        em.clear();
        assertThat(result.getPeriod().getStatus()).isEqualTo(AccountingPeriod.Status.CLOSED);
        assertThat(em.find(AccountingPeriod.class, MAR).getStatus()).isEqualTo(AccountingPeriod.Status.CLOSED);
        assertThat(liveFigures(FACTORY, MAR)).noneMatch(row -> "M1".equals(row.get("material_type_id")))
                .anySatisfy(row -> assertThat(row).containsEntry("material_type_id", "M2")
                        .containsEntry("closing_qty", new BigDecimal("10.000000"))
                        .containsEntry("closing_amount", new BigDecimal("25.00")));
        assertThat(count("SELECT count(*) FROM operation_logs WHERE factory_id='F006' "
                + "AND action='CREATE_INVENTORY_SNAPSHOTS' AND new_value->>'accountingPeriodId'='REGEN-P-MAR' "
                + "AND new_value->'skippedMaterials'->>'M1'='OWNERSHIP_UNRESOLVED'")).isOne();
    }

    @Test
    void snapshotFreezesAdjustedOwnBalancePriceAndLedgerDisplaysIt() {
        period("PRICE-JAN", FACTORY, 1, AccountingPeriod.Status.CLOSED);
        period(FEB, FACTORY, 2, AccountingPeriod.Status.CLOSED);
        var day = LocalDate.of(2026, 2, 1);
        batch("PRICE-BASE", "M1", day, "10", "OPENING", "1");
        batch("PRICE-GAIN", "M1", day, "10", "OPENING", "3");
        batch("PRICE-CUSTOMER", "M1", day, "5", "CUSTOMER_MATERIAL_ARRIVAL", null);
        em.find(MaterialBatch.class, "PRICE-GAIN").setOriginalReceiptQuantity(BigDecimal.ZERO);
        var gain = new com.cretas.aims.entity.MaterialBatchAdjustment();
        gain.setId("PRICE-ADJ");
        gain.setMaterialBatchId("PRICE-GAIN");
        gain.setAdjustmentType("increase");
        gain.setQuantityBefore(BigDecimal.ZERO);
        gain.setQuantityAfter(BigDecimal.TEN);
        gain.setAdjustmentQuantity(BigDecimal.TEN);
        gain.setAdjustmentTime(day.atTime(10, 0));
        gain.setAdjustedBy(operator);
        gain.setReason("Stock count");
        em.persist(gain);
        em.flush();
        assertThat(ledger.getLedger(FACTORY, day, day, "M1").getFirst().getMovingAvgUnitPrice())
                .isEqualByComparingTo("2");
        regenerate(FACTORY, FEB);
        assertThat(liveFigures(FACTORY, FEB).getFirst())
                .containsEntry("closing_qty", new BigDecimal("25.000000"))
                .containsEntry("customer_closing_qty", new BigDecimal("5.000000"))
                .containsEntry("closing_amount", new BigDecimal("40.00"))
                .containsEntry("closing_unit_price", new BigDecimal("2.0000"));
    }

    @Test
    void regenerationInMonthOrderReplacesLegacyOwnershipAndCarriesBothBalances() {
        period("REGEN-P-JAN", FACTORY, 1, AccountingPeriod.Status.CLOSED);
        period(FEB, FACTORY, 2, AccountingPeriod.Status.CLOSED);
        period(MAR, FACTORY, 3, AccountingPeriod.Status.CLOSED);
        snapshot("LEGACY-FEB-M1", FACTORY, FEB, "M1", "50", null);
        snapshot("FEB-M2", FACTORY, FEB, "M2", "0");
        snapshot("FEB-M3", FACTORY, FEB, "M3", "0");
        snapshot("STALE-MAR-M1", FACTORY, MAR, "M1", "60");
        snapshot("MAR-M2", FACTORY, MAR, "M2", "0");
        snapshot("MAR-M3", FACTORY, MAR, "M3", "0");
        batch("OWN-FEB", "M1", LocalDate.of(2026, 2, 10), "30", "OPENING", "2.50");
        batch("CUSTOMER-FEB", "M1", LocalDate.of(2026, 2, 11), "20", "CUSTOMER_MATERIAL_ARRIVAL", null);
        batch("OWN-MAR", "M1", LocalDate.of(2026, 3, 10), "4", "OPENING", "2.50");
        batch("CUSTOMER-MAR", "M1", LocalDate.of(2026, 3, 11), "6", "CUSTOMER_MATERIAL_ARRIVAL", null);
        em.flush();
        em.clear();

        var marchBefore = liveFigures(FACTORY, MAR);
        service.createForPeriod(FACTORY, MAR);
        em.flush();
        assertThat(count("SELECT count(*) FROM operation_logs WHERE action='CREATE_INVENTORY_SNAPSHOTS' "
                + "AND new_value->'skippedMaterials'->>'M1'='LEGACY_OWNERSHIP_UNKNOWN'")).isOne();
        assertThat(liveFigures(FACTORY, MAR)).isEqualTo(marchBefore);
        assertThatThrownBy(() -> regenerate(FACTORY, MAR))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("LEGACY_OWNERSHIP_UNKNOWN");
        assertThat(liveFigures(FACTORY, MAR)).isEqualTo(marchBefore);
        assertThat(count("SELECT count(*) FROM operation_logs WHERE action = 'REGENERATE_INVENTORY_SNAPSHOTS'"))
                .isZero();

        var february = regenerate(FACTORY, FEB);
        assertThat(february.openingSource()).isEqualTo(InventoryLedgerSnapshotService.OPENING_LEDGER_NO_SNAPSHOT);
        assertThat(february.changedRows()).isEqualTo(1);
        assertThat(liveFigures(FACTORY, FEB).getFirst())
                .containsEntry("material_type_id", "M1")
                .containsEntry("closing_qty", new BigDecimal("50.000000"))
                .containsEntry("customer_closing_qty", new BigDecimal("20.000000"))
                .containsEntry("closing_amount", new BigDecimal("75.00"))
                .containsEntry("closing_unit_price", new BigDecimal("2.5000"));
        assertThat(liveFigures(FACTORY, MAR)).isEqualTo(marchBefore);

        var marchLine = ledger.getLedger(FACTORY, MAR_START, MAR_END, null).stream()
                .filter(line -> line.getMaterialTypeId().equals("M1")).findFirst().orElseThrow();
        assertThat(marchLine.getOpeningQty()).isEqualByComparingTo("50");
        assertThat(marchLine.getCustomerOpeningQty()).isEqualByComparingTo("20");
        assertThat(marchLine.getOpeningQty().subtract(marchLine.getCustomerOpeningQty()))
                .isEqualByComparingTo("30");
        assertThat(marchLine.getOpeningAmount()).isEqualByComparingTo("75");
        assertThatThrownBy(() -> service.repairMissingInventorySnapshots(FACTORY, MAR))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("customer closing quantity");
        assertThat(liveFigures(FACTORY, MAR)).isEqualTo(marchBefore);

        var march = regenerate(FACTORY, MAR);
        assertThat(march.openingSource()).isEqualTo(InventoryLedgerSnapshotService.OPENING_PREVIOUS_PERIOD_SNAPSHOT);
        assertThat(march.changedRows()).isEqualTo(1);
        assertThat(liveFigures(FACTORY, MAR).getFirst())
                .containsEntry("material_type_id", "M1")
                .containsEntry("closing_qty", new BigDecimal("60.000000"))
                .containsEntry("customer_closing_qty", new BigDecimal("26.000000"))
                .containsEntry("closing_amount", new BigDecimal("85.00"))
                .containsEntry("closing_unit_price", new BigDecimal("2.5000"));
        assertThat(count("SELECT count(*) FROM operation_logs WHERE action = 'REGENERATE_INVENTORY_SNAPSHOTS'"))
                .isEqualTo(2);
    }

    // ------------------------------------------------------------------ 6

    @Test
    void aPeriodThatIsNotClosedIsRejectedAndNothingIsWritten() {
        seedWithPreviousSnapshots(AccountingPeriod.Status.PENDING_CLOSE);
        var snapshotsBefore = rows("SELECT * FROM inventory_ledger_snapshots ORDER BY id");
        assertThat(snapshotsBefore).hasSize(8);

        assertThatThrownBy(() -> regenerate(FACTORY, MAR))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Inventory snapshot regeneration requires a CLOSED accounting period");

        assertThat(rows("SELECT * FROM inventory_ledger_snapshots ORDER BY id")).isEqualTo(snapshotsBefore);
        assertThat(count("SELECT count(*) FROM operation_logs WHERE action = 'REGENERATE_INVENTORY_SNAPSHOTS'"))
                .isZero();
    }

    // ------------------------------------------------------------------ 租户

    @Test
    void aPeriodOfAnotherFactoryIsRejectedInBothDirectionsAndNothingIsWritten() {
        seedWithPreviousSnapshots(AccountingPeriod.Status.CLOSED);
        var snapshotsBefore = rows("SELECT * FROM inventory_ledger_snapshots ORDER BY id");

        assertThatThrownBy(() -> regenerate(FACTORY, OTHER_MAR)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> regenerate(OTHER, MAR)).isInstanceOf(IllegalArgumentException.class);

        assertThat(rows("SELECT * FROM inventory_ledger_snapshots ORDER BY id")).isEqualTo(snapshotsBefore);
        assertThat(count("SELECT count(*) FROM operation_logs WHERE action = 'REGENERATE_INVENTORY_SNAPSHOTS'"))
                .isZero();
    }

    // ------------------------------------------------------------------ 迁移

    @Test
    void theMigrationLeavesOneUniqueKeyThatOnlyGuardsLiveRows() {
        assertThat(jdbc.queryForObject(FULL_KEYS, Long.class)).as("全量唯一键已被迁移摘掉").isZero();
        assertThat(rows("SELECT pg_get_expr(ix.indpred, ix.indrelid) AS predicate FROM pg_index ix "
                + "JOIN pg_class i ON i.oid = ix.indexrelid WHERE ix.indisunique "
                + "AND i.relname = 'uk_ils_live_factory_period_material_type' "
                + "AND ix.indrelid = 'inventory_ledger_snapshots'::regclass"))
                .containsExactly(Map.of("predicate", "(deleted_at IS NULL)"));
        period(MAR, FACTORY, 3, AccountingPeriod.Status.CLOSED);
        snapshot("KEY-OLD", FACTORY, MAR, "M1", "1");
        em.flush();
        jdbc.update("UPDATE inventory_ledger_snapshots SET deleted_at = now() WHERE id = 'KEY-OLD'");
        // 软删后同键可以再建 (迁移前会被全量键挡住) ……
        snapshot("KEY-NEW", FACTORY, MAR, "M1", "2");
        em.flush();
        assertThat(liveClosing(FACTORY, MAR)).containsExactlyEntriesOf(Map.of("M1", "2.000000"));
        // …… 而第二条活行仍然被拒。放在最后: PG 里失败的语句会让本事务作废。
        assertThatThrownBy(() -> jdbc.update("INSERT INTO inventory_ledger_snapshots "
                + "(id, factory_id, accounting_period_id, material_type_id, snapshot_type, closing_qty, created_at, updated_at) "
                + "VALUES ('KEY-DUP', 'F006', '" + MAR + "', 'M1', 'PERIOD_CLOSE', 3, now(), now())"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void ownershipMigrationKeepsOldRowsUnsplitAndMatchesPhysicalQuantityType() throws IOException {
        period(FEB, FACTORY, 2, AccountingPeriod.Status.CLOSED);
        snapshot("BEFORE-OWNERSHIP-M1", FACTORY, FEB, "M1", "50", null);
        em.flush();
        em.clear();
        jdbc.execute("ALTER TABLE inventory_ledger_snapshots DROP COLUMN customer_closing_qty");

        jdbc.execute(Files.readString(OWNERSHIP_MIGRATION, StandardCharsets.UTF_8));

        assertThat(liveFigures(FACTORY, FEB)).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("closing_qty", new BigDecimal("50.000000"));
            assertThat(row).containsEntry("customer_closing_qty", null);
        });
        assertThat(rows("""
                SELECT format_type(customer.atttypid, customer.atttypmod) AS customer_type,
                       format_type(total.atttypid, total.atttypmod) AS total_type,
                       customer.attnotnull AS required, customer.atthasdef AS has_default
                FROM pg_attribute customer
                JOIN pg_attribute total ON total.attrelid = customer.attrelid AND total.attname = 'closing_qty'
                WHERE customer.attrelid = 'inventory_ledger_snapshots'::regclass
                  AND customer.attname = 'customer_closing_qty'
                """)).singleElement().satisfies(row -> assertThat(row).containsEntry("customer_type", "numeric(18,6)")
                .containsEntry("total_type", "numeric(18,6)")
                .containsEntry("required", false)
                .containsEntry("has_default", false));
    }

    // ------------------------------------------------------------------ fixtures

    /**
     * F006: 2 月 (已结账) 快照 M1=100 / M2=50 / M3=0; 3 月快照冻结在旧值 M1=-5 / M2=50 / M3=7;
     * 3 月有一笔 OPENING 批次入库 M1 +40, 所以严格台账的 3 月期末是 140 / 50 / 0。
     * F007: 自己的 3 月期间和一条快照, 外加一条挂着 F006 的 3 月期间 id 的串厂行。
     */
    private void seedWithPreviousSnapshots(AccountingPeriod.Status targetStatus) {
        period(FEB, FACTORY, 2, AccountingPeriod.Status.CLOSED);
        period(MAR, FACTORY, 3, targetStatus);
        period(OTHER_MAR, OTHER, 3, AccountingPeriod.Status.CLOSED);
        snapshot("FEB-M1", FACTORY, FEB, "M1", "100");
        snapshot("FEB-M2", FACTORY, FEB, "M2", "50");
        snapshot("FEB-M3", FACTORY, FEB, "M3", "0");
        snapshot("STALE-M1", FACTORY, MAR, "M1", "-5");
        snapshot("STALE-M2", FACTORY, MAR, "M2", "50");
        snapshot("STALE-M3", FACTORY, MAR, "M3", "7");
        snapshot("F007-OWN", OTHER, OTHER_MAR, "MB", "11");
        snapshot("F007-CROSS", OTHER, MAR, "MB", "13");
        batch("REGEN-M1-MAR", "M1", LocalDate.of(2026, 3, 10), "40", "OPENING");
        Voucher voucher = new Voucher();
        voucher.setId("REGEN-VOUCHER");
        voucher.setFactoryId(FACTORY);
        voucher.setVoucherNumber("REGEN-V-1");
        voucher.setVoucherType(VoucherType.SALES_RECEIPT);
        voucher.setVoucherDate(LocalDate.of(2026, 3, 15));
        voucher.setSourceBusinessType("REGEN_TEST");
        voucher.setSourceBusinessId("REGEN-1");
        voucher.setTotalDebit(new BigDecimal("10.00"));
        voucher.setTotalCredit(new BigDecimal("10.00"));
        em.persist(voucher);
        em.flush();
        em.clear();
    }

    private InventoryLedgerSnapshotService.RegenerateResult regenerate(String factoryId, String periodId) {
        em.flush();
        em.clear();
        var result = service.regenerateInventorySnapshots(factoryId, periodId, operator);
        em.flush();
        em.clear();
        return result;
    }

    private Map<String, String> liveClosing(String factoryId, String periodId) {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.queryForList("SELECT material_type_id, closing_qty::text AS closing FROM inventory_ledger_snapshots "
                        + "WHERE factory_id = ? AND accounting_period_id = ? AND snapshot_type = 'PERIOD_CLOSE' "
                        + "AND deleted_at IS NULL ORDER BY material_type_id", factoryId, periodId)
                .forEach(row -> out.put((String) row.get("material_type_id"), (String) row.get("closing")));
        return out;
    }

    /** 活行里业务上有意义的列 (不含 id 与时间戳: 重算每次换新行)。 */
    private List<Map<String, Object>> liveFigures(String factoryId, String periodId) {
        return jdbc.queryForList("SELECT material_type_id, material_code, material_name, unit, closing_qty, "
                + "customer_closing_qty, closing_unit_price, closing_amount, snapshot_type FROM inventory_ledger_snapshots "
                + "WHERE factory_id = ? AND accounting_period_id = ? AND deleted_at IS NULL "
                + "ORDER BY material_type_id", factoryId, periodId);
    }

    /** 本连接持有的、键与 ProductionCostConsistency.lockFactory 相同的事务级 advisory 锁数 (bigint 键: classid 高 32 位, objid 低 32 位, objsubid=1)。 */
    private long heldFactoryCloseLocks(String factoryId) {
        Long held = jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' "
                + "AND pid = pg_backend_pid() AND granted AND objsubid = 1 "
                + "AND ((classid::bigint << 32) | objid::bigint) = hashtextextended(?, 0)",
                Long.class, "production-cost-finance:" + factoryId);
        return held == null ? -1 : held;
    }

    private List<Map<String, Object>> rows(String sql) {
        return jdbc.queryForList(sql);
    }

    private long count(String sql) {
        Long value = jdbc.queryForObject(sql, Long.class);
        return value == null ? -1 : value;
    }

    private void material(String id, String factoryId, Long owner) {
        RawMaterialType material = new RawMaterialType();
        material.setId(id);
        material.setFactoryId(factoryId);
        material.setCreatedBy(owner);
        material.setCode(id);
        material.setName("重算测试物料 " + id);
        material.setUnit("kg");
        material.setMinStock(null);
        em.persist(material);
    }

    private void period(String id, String factoryId, int month, AccountingPeriod.Status status) {
        AccountingPeriod period = new AccountingPeriod();
        period.setId(id);
        period.setFactoryId(factoryId);
        period.setYear(2026);
        period.setMonth(month);
        period.setStatus(status);
        em.persist(period);
    }

    private void snapshot(String id, String factoryId, String periodId, String materialTypeId, String closing) {
        snapshot(id, factoryId, periodId, materialTypeId, closing, BigDecimal.ZERO);
    }

    private void snapshot(String id, String factoryId, String periodId, String materialTypeId, String closing,
                          BigDecimal customerClosing) {
        InventoryLedgerSnapshot snapshot = new InventoryLedgerSnapshot();
        snapshot.setId(id);
        snapshot.setFactoryId(factoryId);
        snapshot.setAccountingPeriodId(periodId);
        snapshot.setMaterialTypeId(materialTypeId);
        snapshot.setMaterialCode(materialTypeId);
        snapshot.setMaterialName("重算测试物料 " + materialTypeId);
        snapshot.setUnit("kg");
        snapshot.setClosingQty(new BigDecimal(closing));
        snapshot.setCustomerClosingQty(customerClosing);
        snapshot.setSnapshotType(SnapshotType.PERIOD_CLOSE);
        em.persist(snapshot);
    }

    private void batch(String id, String materialTypeId, LocalDate receiptDate, String receipt, String sourceDocType) {
        batch(id, materialTypeId, receiptDate, receipt, sourceDocType, null);
    }

    private void batch(String id, String materialTypeId, LocalDate receiptDate, String receipt, String sourceDocType,
                       String unitPrice) {
        MaterialBatch batch = new MaterialBatch();
        batch.setId(id);
        batch.setBatchNumber(id);
        batch.setFactoryId(FACTORY);
        batch.setMaterialTypeId(materialTypeId);
        batch.setSupplierId("SUP-F006");
        batch.setCreatedBy(operator);
        batch.setWarehouseId(WAREHOUSE);
        batch.setReceiptDate(receiptDate);
        batch.setReceiptQuantity(new BigDecimal(receipt));
        batch.setUnitPrice(unitPrice == null ? null : new BigDecimal(unitPrice));
        batch.setUsedQuantity(BigDecimal.ZERO);
        batch.setQuantityUnit("kg");
        batch.setStatus(MaterialBatchStatus.AVAILABLE);
        batch.setSourceDocType(sourceDocType);
        em.persist(batch);
    }
}

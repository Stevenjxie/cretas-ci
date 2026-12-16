package com.cretas.aims.integration;

import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.controller.ProcessTimeLimitController;
import com.cretas.aims.controller.ProcessingController;
import com.cretas.aims.dto.processentry.ProcessSheetRowRequest;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.ProductionReport;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.entity.SemiFinishedInventoryTransaction;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.foodsafety.ProcessTimeLimitEvent;
import com.cretas.aims.entity.processentry.ProcessSheetRow;
import com.cretas.aims.entity.workflow.ProductionWorkflowInstance;
import com.cretas.aims.entity.workflow.WorkflowTaskPort;
import com.cretas.aims.entity.workprocess.WorkProcessTask;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.ProcessSheetRowRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;
import com.cretas.aims.repository.SemiFinishedInventoryTransactionRepository;
import com.cretas.aims.repository.workflow.ProductionWorkflowInstanceRepository;
import com.cretas.aims.repository.workflow.WorkflowTaskPortRepository;
import com.cretas.aims.repository.workprocess.WorkProcessTaskRepository;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.foodsafety.timelimit.ProcessTimeLimitEventWriter;
import com.cretas.aims.service.foodsafety.timelimit.ProcessTimeLimitService;
import com.cretas.aims.service.lineage.ReworkPoolProducerAttribution;
import com.cretas.aims.service.processentry.IntermediateOwnershipGuard;
import com.cretas.aims.service.quality.release.QcReleaseService;
import com.cretas.aims.service.yield.PendingInterimFeedService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * B323 (Steve 2026-12-01「全按推荐」), 真 Spring + PostgreSQL:
 * <ol>
 *   <li>回料继承原批开工时的起点链: 原批 start_time → 该批首次报工 → 所属计划开工 → 都没有才 START_MISSING
 *       (⛔ 不按当日 00:00)。每一级都核起算点、截止点和超没超时; 有 start_time 的批次与原来完全一样。</li>
 *   <li>拦截档 START_MISSING 强制放行: 没原因 409 零写入; 有原因放行并能读回留痕 (谁 / 何时 / 原因);
 *       只警告厂照旧; 跨厂与不存在同一回应; 放行不豁免超时计时; 之后入库的新料不在覆盖范围内。</li>
 * </ol>
 */
@SpringBootTest(classes = ReworkClockStartChainPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never", "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.driver-class-name=org.postgresql.Driver",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class ReworkClockStartChainPostgresContractTest {
    private static final BigDecimal ONE = BigDecimal.ONE;
    private static final String SKU = "CLOCK-CHAIN";
    private static final String IN_PORT = "in:p2:0";
    private static final int LIMIT = 30;

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({ProcessTimeLimitService.class, ProcessTimeLimitEventWriter.class, ReworkPoolProducerAttribution.class})
    static class Runtime {}

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",
                () -> DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL")));
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
    }

    @MockBean WarehouseResolver warehouseResolver;
    @MockBean QcReleaseService qcRelease;
    @MockBean IntermediateOwnershipGuard ownership;
    @MockBean FactoryDisciplinePolicy discipline;
    /** 按笔规则要查「已认领未扣」的待扣投料; 这里没有逐道录入待扣行, 给空快照 (不是被测行为)。 */
    @MockBean PendingInterimFeedService pendingFeeds;
    @Autowired ProcessTimeLimitService limits;
    @Autowired ProductionBatchRepository batches;
    @Autowired ProductionPlanRepository plans;
    @Autowired ProductionReportRepository reports;
    @Autowired ProductionWorkflowInstanceRepository instances;
    @Autowired WorkProcessTaskRepository tasks;
    @Autowired WorkflowTaskPortRepository ports;
    @Autowired SemiFinishedInventoryRepository inventory;
    @Autowired SemiFinishedInventoryTransactionRepository ledger;
    @Autowired ProcessSheetRowRepository rows;
    @Autowired JdbcTemplate jdbc;

    private LocalDateTime posted;
    private String factory;
    /** 领料的计划 (没有计划行, 不给原批当第三级起点)。 */
    private String plan;
    /** 原生产批所属的计划。 */
    private String originPlan;
    private WorkProcessTask task;

    @BeforeEach
    void setUp() {
        // 一次性 create-drop 库: 计划夹具不建产品/用户主数据, 去掉外键 (同 ApprovedSalesOrderCancelPostgresContractTest)。
        // 跨厂隔离由起点链查询自己的 factory_id 条件保证, 不依赖外键。
        jdbc.execute("DO $$ DECLARE r record; BEGIN "
                + "FOR r IN SELECT conrelid::regclass AS t, conname FROM pg_constraint "
                + "WHERE contype = 'f' AND connamespace = current_schema()::regnamespace LOOP "
                + "EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', r.t, r.conname); END LOOP; END $$");
        factory = "CHAIN-" + UUID.randomUUID().toString().substring(0, 8);
        plan = UUID.randomUUID().toString();
        originPlan = UUID.randomUUID().toString();
        posted = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS).minusMinutes(2);
        ProductionBatch consumer = batch(factory, plan, posted);
        var instance = instances.save(ProductionWorkflowInstance.create(factory, consumer.getId(), SKU, 11L,
                1, "[]", "[]", posted));
        task = tasks.save(WorkProcessTask.builder().factoryId(factory).productionBatchId(consumer.getId())
                .workProcessId("CHAIN-P2").productTypeId(SKU).workflowInstanceId(instance.getId())
                .workflowNodeId("p2").processOrder(2).build());
        var port = new WorkflowTaskPort();
        port.setFactoryId(factory);
        port.setWorkflowInstanceId(instance.getId());
        port.setTaskId(task.getId());
        port.setWorkflowPortId(IN_PORT);
        port.setDirection(WorkflowTaskPort.Direction.INPUT);
        port.setOrdinal(0);
        port.setMaterialNodeId("m:rework");
        port.setMaterialKind("SEMI_FINISHED");
        port.setSkuId(SKU);
        port.setUnit("kg");
        port.setUnitCode("kg");
        port.setTimeLimitConfig(Map.of("maxMinutes", LIMIT, "startEvent", "OUTPUT_POSTED",
                "reworkRule", "INHERIT_BATCH_START"));
        ports.saveAndFlush(port);
        when(ownership.ofPlanId(anyString(), anyString())).thenReturn(IntermediateOwnershipGuard.Owner.COMPANY);
        when(ownership.ofProductionBatch(anyString(), anyLong())).thenReturn(IntermediateOwnershipGuard.Owner.COMPANY);
        when(discipline.timeLimitBlockOnExceed(factory)).thenReturn(true);
        when(pendingFeeds.pendingSemiFeedSnapshot(anyString())).thenReturn(PendingInterimFeedService.Snapshot.empty());
    }

    // ===================== 起点链 =====================

    @Test
    void rungOneOpeningTimeStillWinsOverEarlierReportsAndPlanStart() {
        LocalDateTime opened = posted.minusMinutes(10);
        ProductionBatch origin = batch(factory, originPlan, opened);
        // 更早的报工和计划开工都在, 有开工时间就不看它们 (阴性对照: 与改动前完全一样)
        report(factory, origin.getId(), posted.minusHours(9), ProductionReport.Status.SUBMITTED);
        sheetRow(factory, origin.getId(), "early-row", posted.minusHours(8), ProcessSheetRow.SUBMISSION_SUBMITTED);
        originPlan(posted.minusHours(7));
        var semi = rework(factory, origin.getId());

        var status = status(semi);
        assertThat(status.startAt()).isEqualTo(opened);
        assertThat(status.deadlineAt()).isEqualTo(opened.plusMinutes(LIMIT));
        assertThat(status.state()).isEqualTo("OK");
        assertThat(limits.assertWebFeed(factory, plan, webFeed(semi), null, 7L)).isEmpty();

        origin.setStartTime(posted.minusHours(3));
        batches.saveAndFlush(origin);
        var expired = status(semi);
        assertThat(expired.startAt()).isEqualTo(posted.minusHours(3));
        assertThat(expired.state()).isEqualTo("EXPIRED");
        assertThatThrownBy(() -> limits.assertWebFeed(factory, plan, webFeed(semi), null, 7L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("TIME_LIMIT_EXCEEDED"));
    }

    @Test
    void rungTwoNoOpeningTimeStartsAtTheBatchsFirstReportNotMidnightOrPlan() {
        ProductionBatch origin = batch(factory, originPlan, null);
        LocalDateTime firstReport = posted.minusHours(4);
        report(factory, origin.getId(), firstReport, ProductionReport.Status.APPROVED);
        sheetRow(factory, origin.getId(), "later-row", posted.minusHours(1), ProcessSheetRow.SUBMISSION_SUBMITTED);
        // 不算的: 草稿报工 / 驳回报工 / 草稿录入行 / 已删报工 / 别厂同 id 报工, 都比首次报工更早
        report(factory, origin.getId(), posted.minusHours(9), ProductionReport.Status.DRAFT);
        report(factory, origin.getId(), posted.minusHours(9), ProductionReport.Status.REJECTED);
        sheetRow(factory, origin.getId(), "draft-row", posted.minusHours(9), ProcessSheetRow.SUBMISSION_DRAFT);
        var deleted = report(factory, origin.getId(), posted.minusHours(9), ProductionReport.Status.SUBMITTED);
        jdbc.update("UPDATE production_reports SET deleted_at = now() WHERE id = ?", deleted.getId());
        report(factory + "-B", origin.getId(), posted.minusHours(9), ProductionReport.Status.SUBMITTED);
        originPlan(posted.minusHours(10));
        var semi = rework(factory, origin.getId());

        var status = status(semi);
        assertThat(status.startAt()).isEqualTo(firstReport);
        assertThat(status.deadlineAt()).isEqualTo(firstReport.plusMinutes(LIMIT));
        assertThat(status.state()).isEqualTo("EXPIRED");
        assertThat(status.remainingMinutes()).isLessThanOrEqualTo(-(4 * 60 - LIMIT) + 1L);
        assertThatThrownBy(() -> limits.assertWebFeed(factory, plan, webFeed(semi), null, 7L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("TIME_LIMIT_EXCEEDED"));

        // 逐道录入行同样算报工: 只剩一条 10 分钟前的录入行 → 窗口内, 照常投料
        jdbc.update("UPDATE production_reports SET deleted_at = now() WHERE batch_id = ?", origin.getId());
        jdbc.update("UPDATE process_sheet_rows SET created_at = ? WHERE factory_id = ? AND client_row_id = ?",
                Timestamp.valueOf(posted.minusMinutes(10)), factory, "later-row");
        var recent = status(semi);
        assertThat(recent.startAt()).isEqualTo(posted.minusMinutes(10));
        assertThat(recent.state()).isEqualTo("OK");
        assertThat(limits.assertWebFeed(factory, plan, webFeed(semi), null, 7L)).isEmpty();
    }

    @Test
    void rungThreeNoOpeningTimeNoReportStartsAtThePlansStartTime() {
        ProductionBatch origin = batch(factory, originPlan, null);
        LocalDateTime planStart = posted.minusHours(6);
        originPlan(planStart);
        report(factory, origin.getId(), posted.minusHours(9), ProductionReport.Status.DRAFT);
        var semi = rework(factory, origin.getId());

        var status = status(semi);
        assertThat(status.startAt()).isEqualTo(planStart);
        assertThat(status.deadlineAt()).isEqualTo(planStart.plusMinutes(LIMIT));
        assertThat(status.state()).isEqualTo("EXPIRED");
        assertThatThrownBy(() -> limits.assertWebFeed(factory, plan, webFeed(semi), null, 7L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("TIME_LIMIT_EXCEEDED"));

        jdbc.update("UPDATE production_plans SET start_time = ? WHERE id = ?",
                Timestamp.valueOf(posted.minusMinutes(5)), originPlan);
        var inWindow = status(semi);
        assertThat(inWindow.startAt()).isEqualTo(posted.minusMinutes(5));
        assertThat(inWindow.state()).isEqualTo("OK");
    }

    @Test
    void rungFourNothingKnownIsStartMissingNeverMidnight() {
        ProductionBatch origin = batch(factory, originPlan, null);
        originPlan(null);   // 计划在, 但没开工时间
        var semi = rework(factory, origin.getId());

        var status = status(semi);
        assertThat(status.state()).isEqualTo("START_MISSING");
        assertThat(status.startAt()).isNull();
        assertThat(status.deadlineAt()).isNull();
        assertThatThrownBy(() -> limits.assertWebFeed(factory, plan, webFeed(semi), null, 7L))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("TIME_LIMIT_START_MISSING");
                    assertThat(e.getActionHint()).contains("强制放行");
                });
        when(discipline.timeLimitBlockOnExceed(factory)).thenReturn(false);
        assertThat(limits.assertWebFeed(factory, plan, webFeed(semi), null, 7L)).singleElement()
                .satisfies(w -> assertThat(w).doesNotContain("强制放行"));
        assertThat(limits.listRecent(factory)).singleElement()
                .satisfies(e -> assertThat(e.getRecordKind()).isEqualTo("WARN_START_MISSING"));
    }

    @Test
    void reportOfAnotherFactorysBatchCannotLendAStart() {
        ProductionBatch foreign = batch(factory + "-B", originPlan, null);
        report(factory + "-B", foreign.getId(), posted.minusHours(1), ProductionReport.Status.SUBMITTED);
        report(factory, foreign.getId(), posted.minusHours(1), ProductionReport.Status.SUBMITTED);
        var semi = rework(factory, foreign.getId());
        assertThat(status(semi).state()).isEqualTo("START_MISSING");
    }

    // ===================== 强制放行 =====================

    @Test
    void forceReleaseNeedsAReasonAndWritesNothingWithoutOne() {
        var semi = startMissing();
        for (String reason : new String[]{null, "", "   "}) {
            assertThatThrownBy(() -> limits.forceReleaseStartMissing(factory, command(semi, reason), 7L, "张三"))
                    .isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.getCode()).isEqualTo(409);
                        assertThat(e.getErrorCode()).isEqualTo("TIME_LIMIT_FORCE_REASON_REQUIRED");
                        assertThat(e.getActionHint()).isNotBlank();
                    });
        }
        assertThat(eventRows()).isZero();
        assertThatThrownBy(() -> limits.assertWebFeed(factory, plan, webFeed(semi), null, 7L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("TIME_LIMIT_START_MISSING"));
    }

    @Test
    void forceReleaseWithReasonLetsTheFeedThroughAndLeavesAReadableTrail() {
        var semi = startMissing();
        var saved = limits.forceReleaseStartMissing(factory, command(semi, "  原批纸质记录 08:00 开工, 班长王五确认  "),
                7L, "张三");

        assertThat(eventRows()).isEqualTo(1);
        assertThat(limits.listOpen(factory)).isEmpty();
        assertThat(limits.listRecent(factory)).singleElement().satisfies(e -> {
            assertThat(e.getId()).isEqualTo(saved.getId());
            assertThat(e.getRecordKind()).isEqualTo(ProcessTimeLimitEvent.RecordKind.FORCED_START_MISSING);
            assertThat(e.getStatus()).isEqualTo("RELEASED");
            assertThat(e.getConclusion()).isEqualTo("原批纸质记录 08:00 开工, 班长王五确认");
            assertThat(e.getDecidedBy()).isEqualTo(7L);
            assertThat(e.getDecidedByName()).isEqualTo("张三");
            assertThat(e.getBlockedBy()).isEqualTo(7L);
            assertThat(e.getDecidedAt()).isNotNull();
            assertThat(e.getTargetType()).isEqualTo("SEMI_FINISHED");
            assertThat(e.getTargetId()).isEqualTo(String.valueOf(semi.getId()));
            assertThat(e.getBatchNumber()).isEqualTo(semi.getIntermediateBatchNo());
            assertThat(e.getWorkflowPortId()).isEqualTo(IN_PORT);
            assertThat(e.getFactoryId()).isEqualTo(factory);
        });
        assertThat(limits.assertWebFeed(factory, plan, webFeed(semi), null, 7L)).singleElement()
                .satisfies(w -> assertThat(w).contains("强制放行").contains("班长王五确认"));
        assertThat(limits.assertSemiFeedForTask(factory, task, semi, ONE, 7L)).hasSize(1);
        // 再点一次不重复留痕
        assertThat(limits.forceReleaseStartMissing(factory, command(semi, "again"), 8L, "李四").getId())
                .isEqualTo(saved.getId());
        assertThat(eventRows()).isEqualTo(1);
    }

    @Test
    void forceReleaseCoversOnlyStockAlreadyThereAndNeverWaivesALaterKnownClock() {
        var semi = startMissing();
        limits.forceReleaseStartMissing(factory, command(semi, "纸质记录"), 7L, "张三");
        assertThat(limits.assertWebFeed(factory, plan, webFeed(semi), null, 7L)).hasSize(1);

        // 放行之后又入库的新料: 不在覆盖范围内, 照样拦
        semi.setProducedQuantity(BigDecimal.valueOf(2));
        semi.setAvailableQuantity(BigDecimal.valueOf(2));
        var grown = inventory.saveAndFlush(semi);
        intake(grown, LocalDateTime.now().plusMinutes(1));
        assertThatThrownBy(() -> limits.assertWebFeed(factory, plan, webFeed(grown), null, 7L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("TIME_LIMIT_START_MISSING"));

        // 后来查到了开工时间且已超时: 强制放行不是复检, 不豁免
        ProductionBatch origin = batches.findById(grown.getBatchId()).orElseThrow();
        origin.setStartTime(posted.minusHours(5));
        batches.saveAndFlush(origin);
        assertThat(status(grown).state()).isEqualTo("EXPIRED");
        assertThatThrownBy(() -> limits.assertWebFeed(factory, plan, webFeed(grown), null, 7L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("TIME_LIMIT_EXCEEDED"));
    }

    /**
     * 审查 H1: 同一回料里 A 笔有起点且已超时、B 笔三级起点都找不到。强制放行只豁免 B,
     * A 的超时量照常拦 (按笔: 只能投 B 的量)。对照: 只有缺起点的笔时, 放行后整笔可投。
     */
    @Test
    void forceReleaseCoversOnlyTheLotsWithoutAStartAndTheOverdueLotStaysBlocked() {
        perLotPort();
        originPlan(null);
        ProductionBatch overdueOrigin = batch(factory, originPlan, posted.minusHours(5));
        ProductionBatch unknownOrigin = batch(factory, originPlan, null);
        var overdueReport = report(factory, overdueOrigin.getId(), posted.minusHours(5),
                ProductionReport.Status.SUBMITTED);
        var semi = inventory.saveAndFlush(SemiFinishedInventory.builder().factoryId(factory)
                .intermediateBatchNo("RW-" + UUID.randomUUID().toString().substring(0, 12))
                .productTypeId(SKU).unit("kg").isRework(true).batchId(unknownOrigin.getId())
                .producedQuantity(BigDecimal.valueOf(5)).availableQuantity(BigDecimal.valueOf(5))
                .consumedQuantity(BigDecimal.ZERO).build());
        // A 笔 2kg: 报工记在已超时的原批上; B 笔 3kg: 不带报工, 落到半成品行记的原批 (起点全缺)
        ledger.saveAndFlush(SemiFinishedInventoryTransaction.builder().factoryId(factory)
                .semiFinishedId(semi.getId()).txnType("IN").sourceType("PRODUCTION_OUTPUT")
                .sourceRef(semi.getIntermediateBatchNo()).reportId(overdueReport.getId())
                .quantity(BigDecimal.valueOf(2)).createdAt(posted).build());
        ledger.saveAndFlush(SemiFinishedInventoryTransaction.builder().factoryId(factory)
                .semiFinishedId(semi.getId()).txnType("IN").sourceType("PRODUCTION_OUTPUT")
                .sourceRef(semi.getIntermediateBatchNo()).quantity(BigDecimal.valueOf(3))
                .createdAt(posted.plusSeconds(1)).build());

        var before = status(semi);
        assertThat(before.state()).isEqualTo("START_MISSING");
        assertThat(before.expiredQuantity()).isEqualByComparingTo("2");
        assertThat(before.drawableQuantity()).isEqualByComparingTo("3");
        assertThatThrownBy(() -> limits.assertWebFeed(factory, plan, webFeed(semi, BigDecimal.valueOf(3)), null, 7L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("TIME_LIMIT_START_MISSING"));

        limits.forceReleaseStartMissing(factory, command(semi, "B 笔原批纸质记录确认"), 7L, "张三");
        long trail = eventRows();

        // 只投 B 的量: 放行
        assertThat(limits.assertWebFeed(factory, plan, webFeed(semi, BigDecimal.valueOf(3)), null, 7L))
                .singleElement().satisfies(w -> assertThat(w).contains("强制放行"));
        // 连 A 的超时量一起投: 仍 409 超时, 并像普通超时一样留一条待处置记录
        assertThatThrownBy(() -> limits.assertWebFeed(factory, plan, webFeed(semi, BigDecimal.valueOf(4)), null, 7L))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getErrorCode()).isEqualTo("TIME_LIMIT_EXCEEDED");
                    assertThat(e.getMessage()).contains("已超时");
                    assertThat(e.getActionHint()).contains("复检放行");
                });
        assertThat(limits.listOpen(factory)).singleElement()
                .satisfies(e -> assertThat(e.getRecordKind()).isEqualTo(ProcessTimeLimitEvent.RecordKind.BLOCKED));
        assertThat(eventRows()).isEqualTo(trail + 1);
        // 量折算不了 (null) 按最严判
        assertThatThrownBy(() -> limits.assertSemiFeedForTask(factory, task, semi, null, 7L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("TIME_LIMIT_EXCEEDED"));

        // 对照: 只有缺起点的笔, 放行后整笔可投
        var onlyMissing = rework(factory, batch(factory, originPlan, null).getId());
        assertThat(status(onlyMissing).state()).isEqualTo("START_MISSING");
        assertThat(status(onlyMissing).expiredQuantity()).isEqualByComparingTo("0");
        limits.forceReleaseStartMissing(factory, command(onlyMissing, "纸质记录"), 7L, "张三");
        assertThat(limits.assertWebFeed(factory, plan, webFeed(onlyMissing, ONE), null, 7L))
                .singleElement().satisfies(w -> assertThat(w).contains("强制放行"));
    }

    @Test
    void warnOnlyFactoryBehavesAsBeforeAndNeedsNoForceRelease() {
        var semi = startMissing();
        when(discipline.timeLimitBlockOnExceed(factory)).thenReturn(false);
        assertThatThrownBy(() -> limits.forceReleaseStartMissing(factory, command(semi, "纸质记录"), 7L, "张三"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getErrorCode()).isEqualTo("TIME_LIMIT_FORCE_NOT_APPLICABLE");
                    assertThat(e.getActionHint()).isNotBlank();
                });
        assertThat(eventRows()).isZero();
        assertThat(limits.assertWebFeed(factory, plan, webFeed(semi), null, 7L)).hasSize(1);
        assertThat(limits.listRecent(factory)).singleElement()
                .satisfies(e -> assertThat(e.getRecordKind()).isEqualTo("WARN_START_MISSING"));
    }

    @Test
    void batchWithAKnownClockCannotBeForceReleased() {
        var semi = rework(factory, batch(factory, originPlan, posted.minusHours(5)).getId());
        assertThatThrownBy(() -> limits.forceReleaseStartMissing(factory, command(semi, "纸质记录"), 7L, "张三"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("TIME_LIMIT_FORCE_NOT_APPLICABLE");
                    assertThat(e.getActionHint()).contains("复检放行");
                });
        assertThat(eventRows()).isZero();
    }

    @Test
    void crossFactoryTargetAnswersExactlyLikeAMissingOne() {
        String other = factory + "-B";
        var foreign = rework(other, batch(other, originPlan, null).getId());
        BusinessException crossFactory = catchBusiness(() ->
                limits.forceReleaseStartMissing(factory, command(foreign, "纸质记录"), 7L, "张三"));
        var absent = new ProcessTimeLimitService.ForceReleaseCommand("SEMI_FINISHED", "987654321", IN_PORT,
                task.getId(), null, "纸质记录");
        BusinessException missing = catchBusiness(() -> limits.forceReleaseStartMissing(factory, absent, 7L, "张三"));
        assertThat(crossFactory.getCode()).isEqualTo(404).isEqualTo(missing.getCode());
        assertThat(crossFactory.getErrorCode()).isEqualTo(missing.getErrorCode());
        assertThat(crossFactory.getMessage()).startsWith("批次不存在或不属于本厂");
        assertThat(missing.getMessage()).startsWith("批次不存在或不属于本厂");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM process_time_limit_events WHERE factory_id IN (?, ?)",
                Long.class, factory, other)).isZero();
    }

    @Test
    void forceReleasePermissionIsExactlyTheForcedStartPermission() throws Exception {
        RequirePermission release = ProcessTimeLimitController.class.getMethod("forceReleaseStartMissing",
                String.class, ProcessTimeLimitService.ForceReleaseCommand.class, Long.class, String.class)
                .getAnnotation(RequirePermission.class);
        RequirePermission forcedStart = ProcessingController.class.getMethod("startProduction",
                String.class, String.class, Integer.class, String.class).getAnnotation(RequirePermission.class);
        assertThat(release).isNotNull();
        assertThat(forcedStart).isNotNull();
        assertThat(release.value()).containsExactly(forcedStart.value());
        assertThat(release.value()).containsExactly("production:read_write");
    }

    // ===================== 夹具 =====================

    private SemiFinishedInventory startMissing() {
        ProductionBatch origin = batch(factory, originPlan, null);
        var semi = rework(factory, origin.getId());
        assertThat(status(semi).state()).isEqualTo("START_MISSING");
        return semi;
    }

    /** 这道投入端口改成按笔 (PER_LOT): 超时量与可投量分开算。 */
    private void perLotPort() {
        WorkflowTaskPort port = ports.findAll().stream()
                .filter(p -> factory.equals(p.getFactoryId()) && IN_PORT.equals(p.getWorkflowPortId()))
                .findFirst().orElseThrow();
        port.setTimeLimitConfig(Map.of("maxMinutes", LIMIT, "startEvent", "OUTPUT_POSTED",
                "reworkRule", "INHERIT_BATCH_START", "mixRule", "PER_LOT"));
        ports.saveAndFlush(port);
    }

    private ProcessTimeLimitService.ForceReleaseCommand command(SemiFinishedInventory semi, String reason) {
        return new ProcessTimeLimitService.ForceReleaseCommand("SEMI_FINISHED", String.valueOf(semi.getId()),
                IN_PORT, task.getId(), null, reason);
    }

    private long eventRows() {
        return jdbc.queryForObject("SELECT count(*) FROM process_time_limit_events WHERE factory_id = ?",
                Long.class, factory);
    }

    private static BusinessException catchBusiness(Runnable call) {
        try {
            call.run();
        } catch (BusinessException e) {
            return e;
        }
        throw new AssertionError("expected BusinessException");
    }

    private ProductionBatch batch(String owner, String planId, LocalDateTime start) {
        var batch = new ProductionBatch();
        batch.setFactoryId(owner);
        batch.setProductionPlanId(planId);
        batch.setBatchNumber(UUID.randomUUID().toString());
        batch.setProductTypeId(SKU);
        batch.setQuantity(ONE);
        batch.setUnit("kg");
        batch.setStatus(ProductionBatchStatus.IN_PROGRESS);
        batch.setStartTime(start);
        return batches.saveAndFlush(batch);
    }

    private void originPlan(LocalDateTime start) {
        var p = new ProductionPlan();
        p.setId(originPlan);
        p.setFactoryId(factory);
        p.setPlanNumber("PP-" + UUID.randomUUID().toString().substring(0, 12));
        p.setProductTypeId(SKU);
        p.setPlannedQuantity(ONE);
        p.setPlannedUnit("kg");
        p.setCreatedBy(1L);
        p.setPlannedDate(LocalDate.now());
        p.setStartTime(start);
        plans.saveAndFlush(p);
    }

    private ProductionReport report(String owner, Long batchId, LocalDateTime at, ProductionReport.Status status) {
        var saved = reports.saveAndFlush(ProductionReport.builder().factoryId(owner).batchId(batchId).workerId(1L)
                .reportType(ProductionReport.ReportType.PROGRESS).reportDate(at.toLocalDate())
                .status(status).createdAt(at).build());
        jdbc.update("UPDATE production_reports SET created_at = ? WHERE id = ?", Timestamp.valueOf(at), saved.getId());
        return saved;
    }

    private void sheetRow(String owner, Long batchId, String key, LocalDateTime at, String submission) {
        var row = new ProcessSheetRow();
        row.setFactoryId(owner);
        row.setPlanId(originPlan);
        row.setProcessCode("cut");
        row.setProcessOrder(1);
        row.setClientRowId(key);
        row.setRowStatus("SAVED");
        row.setSubmissionStatus(submission);
        row.setBatchId(batchId);
        row.setRowPayload("{\"outputQuantity\":1,\"unit\":\"kg\"}");
        rows.saveAndFlush(row);
        jdbc.update("UPDATE process_sheet_rows SET created_at = ? WHERE factory_id = ? AND client_row_id = ?",
                Timestamp.valueOf(at), owner, key);
    }

    /** 回料 (不是文员回料池): 单行半成品, 记着原生产批 id, 一笔入库在 posted。 */
    private SemiFinishedInventory rework(String owner, Long originBatchId) {
        var semi = inventory.saveAndFlush(SemiFinishedInventory.builder().factoryId(owner)
                .intermediateBatchNo("RW-" + UUID.randomUUID().toString().substring(0, 12))
                .productTypeId(SKU).unit("kg").isRework(true).batchId(originBatchId).producedQuantity(ONE)
                .availableQuantity(ONE).consumedQuantity(BigDecimal.ZERO).build());
        intake(semi, posted);
        return semi;
    }

    private void intake(SemiFinishedInventory semi, LocalDateTime at) {
        ledger.saveAndFlush(SemiFinishedInventoryTransaction.builder().factoryId(semi.getFactoryId())
                .semiFinishedId(semi.getId()).txnType("IN").sourceType("PRODUCTION_OUTPUT")
                .sourceRef(semi.getIntermediateBatchNo()).quantity(ONE).createdAt(at).build());
    }

    private ProcessTimeLimitService.SourceStatus status(SemiFinishedInventory semi) {
        return limits.statusForPlan(factory, plan, 2).stream()
                .filter(s -> semi.getIntermediateBatchNo().equals(s.batchNumber())).findFirst().orElseThrow();
    }

    private static ProcessSheetRowRequest webFeed(SemiFinishedInventory semi) {
        return webFeed(semi, ONE);
    }

    private static ProcessSheetRowRequest webFeed(SemiFinishedInventory semi, BigDecimal quantity) {
        var req = new ProcessSheetRowRequest();
        req.setProcessOrder(2);
        req.setUnit("kg");
        var ref = new ProcessSheetRowRequest.UpstreamRef();
        ref.setSemiFinished(true);
        ref.setSourceBatchNumber(semi.getIntermediateBatchNo());
        ref.setFeedQuantityKg(quantity);
        ref.setWorkflowPortId(IN_PORT);
        req.setUpstreamSources(java.util.List.of(ref));
        return req;
    }
}

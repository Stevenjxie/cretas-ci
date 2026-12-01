package com.cretas.aims.integration;

import com.cretas.aims.dto.processentry.ProcessSheetRowRequest;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.entity.SemiFinishedInventoryTransaction;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.processentry.ProcessSheetRow;
import com.cretas.aims.entity.workflow.ProductionWorkflowInstance;
import com.cretas.aims.entity.workflow.WorkflowTaskPort;
import com.cretas.aims.entity.workprocess.WorkProcessTask;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.ProcessSheetRowRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@SpringBootTest(classes = ReworkClockPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never", "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.driver-class-name=org.postgresql.Driver",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class ReworkClockPostgresContractTest {
    private static final BigDecimal ONE = BigDecimal.ONE;
    private static final String SKU = "CLOCK-REWORK";
    private static final String IN_PORT = "in:p2:0";
    private static final String INHERIT = "INHERIT_BATCH_START";
    private static final String FRESH = "FROM_REWORK_OUTPUT";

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
    @Autowired ProcessTimeLimitService limits;
    @Autowired ProductionBatchRepository batches;
    @Autowired ProductionWorkflowInstanceRepository instances;
    @Autowired WorkProcessTaskRepository tasks;
    @Autowired WorkflowTaskPortRepository ports;
    @Autowired SemiFinishedInventoryRepository inventory;
    @Autowired SemiFinishedInventoryTransactionRepository ledger;
    @Autowired ProcessSheetRowRepository rows;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    private LocalDateTime posted;
    private String factory;
    private String plan;
    private WorkProcessTask task;
    private WorkflowTaskPort port;

    @BeforeEach
    void setUp() {
        factory = "CLOCK-" + UUID.randomUUID().toString().substring(0, 8);
        plan = UUID.randomUUID().toString();
        posted = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS).minusMinutes(2);
        ProductionBatch batch = batch(factory, posted);
        var instance = instances.save(ProductionWorkflowInstance.create(factory, batch.getId(), SKU, 11L,
                1, "[]", "[]", posted));
        task = tasks.save(WorkProcessTask.builder().factoryId(factory).productionBatchId(batch.getId())
                .workProcessId("CLOCK-P2").productTypeId(SKU).workflowInstanceId(instance.getId())
                .workflowNodeId("p2").processOrder(2).build());
        port = new WorkflowTaskPort();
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
        rule(INHERIT);
        when(ownership.ofPlanId(anyString(), anyString())).thenReturn(IntermediateOwnershipGuard.Owner.COMPANY);
        when(ownership.ofProductionBatch(anyString(), anyLong())).thenReturn(IntermediateOwnershipGuard.Owner.COMPANY);
        when(discipline.timeLimitBlockOnExceed(factory)).thenReturn(true);
    }

    @Test
    void mixedClerkPoolExpiresAtEarliestProducerStartAcrossEntryPoints() {
        var semi = anchor(factory, true, 2);
        // First registered group opened recently. The second group opened much earlier.
        recordGroup(factory, semi, "recent", batch(factory, posted.minusMinutes(1)).getId());
        LocalDateTime earliest = posted.minusHours(5);
        recordGroup(factory, semi, "early", batch(factory, earliest).getId());

        var status = status(semi);
        assertThat(status.startAt()).isEqualTo(earliest);
        assertThat(status.state()).isEqualTo("EXPIRED");
        assertThat(status.expiredQuantity()).isEqualByComparingTo("2");
        when(discipline.timeLimitBlockOnExceed(factory)).thenReturn(false);
        var consumer = new ProductionPlan();
        consumer.setId(plan);
        assertThat(limits.assertSemiFeedForPlan(factory, consumer, semi, ONE, 7L)).hasSize(1);
        assertThat(limits.listRecent(factory)).singleElement().satisfies(event -> {
            assertThat(event.getRecordKind()).isEqualTo("WARN_EXCEEDED");
            assertThat(event.getStartAt()).isEqualTo(earliest);
        });
        when(discipline.timeLimitBlockOnExceed(factory)).thenReturn(true);
        assertThatThrownBy(() -> limits.assertWebFeed(factory, plan, webFeed(semi), null, 7L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("TIME_LIMIT_EXCEEDED"));
        assertThatThrownBy(() -> limits.assertSemiFeedForTask(factory, task, semi, ONE, 7L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("TIME_LIMIT_EXCEEDED"));
    }

    @Test
    void unknownProducerIsStartMissingEvenInPartiallyResolvedPoolAndCannotBorrowOtherFactory() {
        var semi = anchor(factory, true, 2);
        recordGroup(factory, semi, "known", batch(factory, posted.minusMinutes(1)).getId());
        recordGroup(factory, semi, "unresolved", batch(factory + "-B", posted.minusHours(5)).getId());
        recordGroup(factory + "-B", semi, "unresolved", batch(factory + "-B", posted.minusHours(6)).getId());

        var status = status(semi);
        assertThat(status.state()).isEqualTo("START_MISSING");
        assertThat(status.startAt()).isNull();
        assertThat(status.reason()).contains("原生产批次").doesNotContain("解冻");
        assertThatThrownBy(() -> limits.assertWebFeed(factory, plan, webFeed(semi), null, 7L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("TIME_LIMIT_START_MISSING"));
        when(discipline.timeLimitBlockOnExceed(factory)).thenReturn(false);
        assertThat(limits.assertWebFeed(factory, plan, webFeed(semi), null, 7L)).hasSize(1);
        assertThat(limits.listRecent(factory)).singleElement().satisfies(event ->
                assertThat(event.getRecordKind()).isEqualTo("WARN_START_MISSING"));
        assertThat(limits.listRecent(factory + "-B")).isEmpty();
    }

    /**
     * B323 (Steve 2026-12-01) 改了期望: 原批没有开工时间时不再一律 START_MISSING, 而是从该批首次报工算
     * (这一组的产出行本身就是该批的报工)。仍然不能从批次创建 / 入账时刻起算, 也不按当日 00:00;
     * 起点链各级与「都没有才 START_MISSING」见 ReworkClockStartChainPostgresContractTest。
     */
    @Test
    void associatedBatchWithoutAnOpeningTimeStartsAtItsFirstReportNotCreationOrPosting() {
        var semi = anchor(factory, true, 1);
        var producer = recordGroup(factory, semi, "no-opening", batch(factory, null).getId());
        LocalDateTime reported = posted.minusHours(3);
        jdbc.update("UPDATE process_sheet_rows SET created_at = ? WHERE id = ?",
                java.sql.Timestamp.valueOf(reported), producer.getId());
        var status = status(semi);
        assertThat(status.startAt()).isEqualTo(reported);
        assertThat(status.state()).isEqualTo("EXPIRED");
        assertThatThrownBy(() -> limits.assertWebFeed(factory, plan, webFeed(semi), null, 7L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("TIME_LIMIT_EXCEEDED"));
    }

    @Test
    void unmatchedStockFromAnOldWithdrawalCannotInheritOnlyTheNewerRemainingRow() {
        var semi = anchor(factory, true, 2);
        recordGroup(factory, semi, "still-active", batch(factory, posted.minusMinutes(1)).getId());
        var status = status(semi);
        assertThat(status.state()).isEqualTo("START_MISSING");
        assertThat(status.startAt()).isNull();
    }

    @Test
    void roundedPoolClockAcceptsCompleteLedgerButRejectsOneMissingSource() {
        var semi = anchor(factory, true, 2);
        semi.setProducedQuantity(new BigDecimal("0.68"));
        semi.setAvailableQuantity(new BigDecimal("0.68"));
        inventory.saveAndFlush(semi);
        var credits = ledger.findBySemiFinishedIdOrderByCreatedAtAsc(semi.getId());
        credits.forEach(credit -> credit.setQuantity(new BigDecimal("0.335")));
        ledger.saveAllAndFlush(credits);
        recordGroup(factory, semi, "rounded-first", batch(factory, posted.minusHours(2)).getId());
        recordGroup(factory, semi, "rounded-second", batch(factory, posted.minusMinutes(2)).getId());
        var inputs = rows.findByFactoryIdAndBatchNumberAndRowStatus(
                factory, semi.getIntermediateBatchNo(), ProcessSheetRow.STATUS_SAVED_SFI);
        inputs.forEach(row -> row.setRowPayload(
                row.getRowPayload().replaceFirst("\"outputQuantity\"\\s*:\\s*1", "\"outputQuantity\":0.335")));
        rows.saveAllAndFlush(inputs);
        assertThat(status(semi).state()).isEqualTo("EXPIRED");
        inputs.getFirst().setDeletedAt(LocalDateTime.now());
        rows.saveAndFlush(inputs.getFirst());
        assertThat(status(semi).state()).isEqualTo("START_MISSING");
    }

    @Test
    void withdrawingNoncarrierDoesNotMoveTheRemainingPoolsOpeningTime() {
        var semi = anchor(factory, true, 1);
        recordGroup(factory, semi, "group", batch(factory, posted.minusMinutes(2)).getId());
        LocalDateTime early = posted.minusHours(2);
        var earlier = batch(factory, early);
        var secondary = row(factory, "group#2", "SAVED");
        secondary.setBatchId(earlier.getId());
        secondary.setRowPayload("{\"outputQuantity\":1,\"unit\":\"kg\",\"multiOutputMember\":true,"
                + "\"multiOutputBaseRowId\":\"group\"}");
        rows.saveAndFlush(secondary);
        assertThat(status(semi).startAt()).isEqualTo(early);
        secondary.setDeletedAt(LocalDateTime.now());
        rows.saveAndFlush(secondary);
        earlier.setDeletedAt(LocalDateTime.now());
        batches.saveAndFlush(earlier);
        assertThat(status(semi).startAt()).isEqualTo(early);
        assertThat(status(semi).state()).isEqualTo("EXPIRED");
    }

    @Test
    void independentSamePrefixRowCannotStandInForMissingGroupProducer() {
        var semi = anchor(factory, true, 1);
        var retired = recordGroup(factory, semi, "group", batch(factory, posted.minusHours(2)).getId());
        retired.setDeletedAt(LocalDateTime.now());
        rows.saveAndFlush(retired);
        var unrelated = row(factory, "group#2", "SAVED");
        unrelated.setBatchId(batch(factory, posted.minusMinutes(1)).getId());
        rows.saveAndFlush(unrelated);
        assertThat(status(semi).state()).isEqualTo("START_MISSING");
    }

    @Test
    void laterPoolCreditDoesNotInheritTheEarlierQualityRelease() {
        var semi = anchor(factory, true, 1);
        recordGroup(factory, semi, "reviewed", batch(factory, posted.minusHours(5)).getId());
        assertThatThrownBy(() -> limits.assertWebFeed(factory, plan, webFeed(semi), null, 7L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("TIME_LIMIT_EXCEEDED"));
        var event = limits.listOpen(factory).getFirst();
        var approved = limits.decide(factory, event.getId(),
                new ProcessTimeLimitService.DecisionCommand("RELEASED", "rechecked"),
                8L, "QC");
        assertThat(status(semi).state()).isEqualTo("RELEASED");
        assertThat(limits.assertWebFeed(factory, plan, webFeed(semi), null, 7L)).isEmpty();

        recordGroup(factory, semi, "new-credit", batch(factory, posted.plusMinutes(1)).getId());
        semi.setProducedQuantity(BigDecimal.valueOf(2));
        semi.setAvailableQuantity(BigDecimal.valueOf(2));
        var mixed = inventory.saveAndFlush(semi);
        appendIntake(mixed, approved.getDecidedAt().plusSeconds(1));
        assertThat(status(mixed).state()).isEqualTo("EXPIRED");
        assertThatThrownBy(() -> limits.assertWebFeed(factory, plan, webFeed(mixed), null, 7L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("TIME_LIMIT_EXCEEDED"));
        assertThat(limits.listOpen(factory)).hasSize(1);
    }

    @Test
    void freshRuleAndOrdinaryOutputKeepPostingTimeAndInWindowInheritanceStillPasses() {
        var semi = anchor(factory, true, 1);
        LocalDateTime start = posted.minusMinutes(5);
        recordGroup(factory, semi, "in-window", batch(factory, start).getId());
        assertThat(status(semi).startAt()).isEqualTo(start);
        assertThat(status(semi).state()).isEqualTo("OK");
        assertThat(limits.assertWebFeed(factory, plan, webFeed(semi), null, 7L)).isEmpty();

        rule(FRESH);
        assertThat(status(semi).startAt()).isEqualTo(posted);
        assertThat(limits.assertWebFeed(factory, plan, webFeed(semi), null, 7L)).isEmpty();
        assertThat(limits.listRecent(factory)).isEmpty();

        rule(INHERIT);
        var ordinary = anchor(factory, false, 1);
        assertThat(status(ordinary).startAt()).isEqualTo(posted);
        assertThat(status(ordinary).state()).isEqualTo("OK");
    }

    private void rule(String rule) {
        port.setTimeLimitConfig(Map.of("maxMinutes", 30, "startEvent", "OUTPUT_POSTED", "reworkRule", rule));
        ports.saveAndFlush(port);
    }

    private ProductionBatch batch(String owner, LocalDateTime start) {
        var batch = new ProductionBatch();
        batch.setFactoryId(owner);
        batch.setProductionPlanId(plan);
        batch.setBatchNumber(UUID.randomUUID().toString());
        batch.setProductTypeId(SKU);
        batch.setQuantity(ONE);
        batch.setUnit("kg");
        batch.setStatus(ProductionBatchStatus.IN_PROGRESS);
        batch.setStartTime(start);
        return batches.saveAndFlush(batch);
    }

    private SemiFinishedInventory anchor(String owner, boolean rework, int lotCount) {
        BigDecimal quantity = BigDecimal.valueOf(lotCount);
        var semi = inventory.saveAndFlush(SemiFinishedInventory.builder().factoryId(owner)
                .intermediateBatchNo("CLK-SEMI-" + UUID.randomUUID().toString().substring(0, 12))
                .productTypeId(SKU).unit("kg").isRework(rework).producedQuantity(quantity)
                .availableQuantity(quantity).consumedQuantity(BigDecimal.ZERO).build());
        for (int i = 0; i < lotCount; i++) {
            appendIntake(semi, posted);
        }
        return semi;
    }

    private void appendIntake(SemiFinishedInventory semi, LocalDateTime at) {
        ledger.saveAndFlush(SemiFinishedInventoryTransaction.builder().factoryId(semi.getFactoryId())
                .semiFinishedId(semi.getId()).txnType("IN").sourceType("PRODUCTION_OUTPUT")
                .sourceRef(semi.getIntermediateBatchNo()).quantity(ONE).createdAt(at).build());
    }

    private ProcessSheetRow recordGroup(String owner, SemiFinishedInventory semi, String key, Long batchId) {
        var primary = row(owner, key + "#0", "SAVED");
        primary.setBatchId(batchId);
        var rework = row(owner, key + "#1", ProcessSheetRow.STATUS_SAVED_SFI);
        rework.setBatchNumber(semi.getIntermediateBatchNo());
        String payload = "{\"outputQuantity\":1,\"unit\":\"kg\",\"multiOutputMember\":true,"
                + "\"multiOutputBaseRowId\":\"" + key + "\"}";
        primary.setRowPayload(payload);
        rework.setRowPayload(payload);
        return rows.saveAllAndFlush(List.of(primary, rework)).getFirst();
    }

    private ProcessSheetRow row(String owner, String key, String status) {
        var row = new ProcessSheetRow();
        row.setFactoryId(owner);
        row.setPlanId(plan);
        row.setProcessCode("cut");
        row.setProcessOrder(1);
        row.setClientRowId(key);
        row.setRowStatus(status);
        row.setSubmissionStatus(ProcessSheetRow.SUBMISSION_SUBMITTED);
        row.setRowPayload("{\"outputQuantity\":1,\"unit\":\"kg\"}");
        return row;
    }

    private ProcessTimeLimitService.SourceStatus status(SemiFinishedInventory semi) {
        return limits.statusForPlan(factory, plan, 2).stream()
                .filter(s -> semi.getIntermediateBatchNo().equals(s.batchNumber())).findFirst().orElseThrow();
    }

    private static ProcessSheetRowRequest webFeed(SemiFinishedInventory semi) {
        var req = new ProcessSheetRowRequest();
        req.setProcessOrder(2);
        req.setUnit("kg");
        var ref = new ProcessSheetRowRequest.UpstreamRef();
        ref.setSemiFinished(true);
        ref.setSourceBatchNumber(semi.getIntermediateBatchNo());
        ref.setFeedQuantityKg(ONE);
        ref.setWorkflowPortId(IN_PORT);
        req.setUpstreamSources(List.of(ref));
        return req;
    }
}

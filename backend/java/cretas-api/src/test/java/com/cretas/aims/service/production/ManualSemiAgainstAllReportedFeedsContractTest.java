package com.cretas.aims.service.production;

import com.cretas.aims.dto.processentry.ProcessSheetRowRequest;
import com.cretas.aims.dto.production.ProductionSettlementRequest;
import com.cretas.aims.dto.report.PlanCostVarianceDTO;
import com.cretas.aims.dto.yield.BatchYieldDTO;
import com.cretas.aims.dto.yield.StepYieldDTO;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.ProductionReport;
import com.cretas.aims.entity.ProductionSettlement;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.entity.SemiFinishedInventoryTransaction;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.processentry.ProcessSheetRow;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.ProcessSheetRowRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.ProductionSettlementConsumptionRepository;
import com.cretas.aims.repository.ProductionSettlementLaborRepository;
import com.cretas.aims.repository.ProductionSettlementRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;
import com.cretas.aims.repository.SemiFinishedInventoryTransactionRepository;
import com.cretas.aims.repository.bom.BomVersionRepository;
import com.cretas.aims.repository.production.PlanStandardCostLineRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.UnitConversionService;
import com.cretas.aims.service.impl.ProductionPlanServiceImpl;
import com.cretas.aims.service.inventory.FinishedGoodsFeedService;
import com.cretas.aims.service.processentry.IntermediateOwnershipGuard;
import com.cretas.aims.service.wip.WipInventoryService;
import com.cretas.aims.service.yield.OrderCostBreakdownService;
import com.cretas.aims.service.yield.YieldReportService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Constructor;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * R3 (2026-11-09): 结单手工半成品量要和<b>全部</b>已报比 —— 逐道录入 (结单时才扣的 + 提交时已扣的)
 * 加 App 报工过账从来源扣掉的量。此前只比结单时才扣的逐道行: App 已报 30、再手工填 30, 来源共扣 60。
 *
 * <p>真入口 {@code settleProduction} (人工补录 + 预览两条路), 仓储是桩。
 */
class ManualSemiAgainstAllReportedFeedsContractTest {

    private static final String F = "F006";
    private static final String PLAN = "PLAN-R3";
    private static final Long SEMI_ID = 7L;
    private static final String SEMI_NO = "SFI-R3";
    private static final ObjectMapper JSON = new ObjectMapper();

    private ProductionPlanServiceImpl service;
    private ProductionPlanRepository plans;
    private ProductionBatchRepository batches;
    private ProductionReportRepository reports;
    private ProcessSheetRowRepository rows;
    private SemiFinishedInventoryRepository semis;
    private SemiFinishedInventoryTransactionRepository ledger;
    private WipInventoryService wip;
    private ProductionSettlementRepository settlements;
    private SemiFinishedInventory semi;

    private com.cretas.aims.security.AuthenticatedActor.ActorScope actorScope;

    @org.junit.jupiter.api.AfterEach
    void clearActor() {
        actorScope.close();
    }

    @BeforeEach
    void setUp() throws Exception {
        actorScope = com.cretas.aims.security.AuthenticatedActor.trustedAsyncScope(
                new com.cretas.aims.security.AuthenticatedActor(com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, 10L, F, "production_manager"));
        Constructor<?> ctor = Arrays.stream(ProductionPlanServiceImpl.class.getConstructors())
                .max(Comparator.comparingInt(Constructor::getParameterCount)).orElseThrow();
        Object[] args = Arrays.stream(ctor.getParameterTypes()).map(type -> (Object) mock(type)).toArray();
        service = (ProductionPlanServiceImpl) ctor.newInstance(args);
        plans = (ProductionPlanRepository) ReflectionTestUtils.getField(service, "productionPlanRepository");
        batches = (ProductionBatchRepository) ReflectionTestUtils.getField(service, "productionBatchRepository");
        PermissionService permissions = mock(PermissionService.class);
        when(permissions.hasPermission(any(), anyString())).thenReturn(true);
        ReflectionTestUtils.setField(service, "permissionService", permissions);
        com.cretas.aims.repository.UserRepository users =
                (com.cretas.aims.repository.UserRepository) ReflectionTestUtils.getField(service, "userRepository");
        when(users.findById(any())).thenReturn(Optional.of(new com.cretas.aims.entity.User()));
        org.mockito.Mockito.lenient().when(users.findByIdAndFactoryId(10L, F))
                .thenAnswer(invocation -> users.findById(10L));

        settlements = mock(ProductionSettlementRepository.class);
        when(settlements.save(any(ProductionSettlement.class))).thenAnswer(inv -> inv.getArgument(0));
        ReflectionTestUtils.setField(service, "productionSettlementRepository", settlements);
        ProductionSettlementConsumptionRepository lines = mock(ProductionSettlementConsumptionRepository.class);
        when(lines.saveAll(anyList())).thenAnswer(inv -> {
            List<com.cretas.aims.entity.ProductionSettlementConsumption> saved = inv.getArgument(0);
            long id = 1;
            for (var line : saved) {
                line.setId(id++);
            }
            return saved;
        });
        ReflectionTestUtils.setField(service, "productionSettlementConsumptionRepository", lines);
        ReflectionTestUtils.setField(service, "productionSettlementLaborRepository",
                mock(ProductionSettlementLaborRepository.class));
        rows = mock(ProcessSheetRowRepository.class);
        ReflectionTestUtils.setField(service, "processSheetRowRepository", rows);
        wip = mock(WipInventoryService.class);
        when(wip.resolveSemiFeedQtyInSourceUnit(eq(F), eq(SEMI_NO), any())).thenAnswer(inv -> inv.getArgument(2));
        ReflectionTestUtils.setField(service, "wipInventoryService", wip);
        ReflectionTestUtils.setField(service, "finishedGoodsFeedService", mock(FinishedGoodsFeedService.class));
        ReflectionTestUtils.setField(service, "intermediateOwnershipGuard", mock(IntermediateOwnershipGuard.class));
        semis = mock(SemiFinishedInventoryRepository.class);
        ReflectionTestUtils.setField(service, "semiFinishedInventoryRepository", semis);
        ledger = mock(SemiFinishedInventoryTransactionRepository.class);
        when(ledger.save(any(SemiFinishedInventoryTransaction.class))).thenAnswer(inv -> inv.getArgument(0));
        ReflectionTestUtils.setField(service, "semiFinishedInventoryTransactionRepository", ledger);
        reports = mock(ProductionReportRepository.class);
        ReflectionTestUtils.setField(service, "productionReportRepository", reports);

        ProductionPlan plan = new ProductionPlan();
        plan.setId(PLAN);
        plan.setFactoryId(F);
        plan.setPlanNumber("P-R3");
        plan.setProductTypeId("PT-1");
        plan.setPlannedQuantity(new BigDecimal("100"));
        plan.setStatus(ProductionPlanStatus.IN_PROGRESS);
        when(plans.findByIdForUpdate(PLAN)).thenReturn(Optional.of(plan));
        when(plans.findByIdAndFactoryId(PLAN, F)).thenReturn(Optional.of(plan));
        when(plans.save(any(ProductionPlan.class))).thenAnswer(inv -> inv.getArgument(0));

        ProductionBatch batch = new ProductionBatch();
        batch.setId(31L);
        batch.setFactoryId(F);
        batch.setProductionPlanId(PLAN);
        when(batches.findByFactoryIdAndProductionPlanId(F, PLAN)).thenReturn(new ArrayList<>(List.of(batch)));
        when(rows.findByFactoryIdAndPlanId(F, PLAN)).thenReturn(List.of());
        when(reports.findYieldReportsByBatch(F, 31L)).thenReturn(List.of());

        semi = SemiFinishedInventory.builder().id(SEMI_ID).factoryId(F).intermediateBatchNo(SEMI_NO).unit("kg")
                .producedQuantity(new BigDecimal("100")).consumedQuantity(new BigDecimal("30"))
                .availableQuantity(new BigDecimal("70")).status(SemiFinishedInventory.Status.AVAILABLE).build();
        when(semis.findByIdForUpdate(SEMI_ID)).thenReturn(Optional.of(semi));
        when(semis.save(any(SemiFinishedInventory.class))).thenAnswer(inv -> inv.getArgument(0));
        SemiFinishedInventoryRepository.SourceRef ref = new SemiFinishedInventoryRepository.SourceRef() {
            public Long getId() { return SEMI_ID; }
            public String getFactoryId() { return F; }
            public String getIntermediateBatchNo() { return SEMI_NO; }
            public String getProductTypeId() { return "SEMI-1"; }
            public String getUnit() { return "kg"; }
        };
        when(semis.findSourceRefById(SEMI_ID)).thenReturn(Optional.of(ref));
    }

    /** App 在本计划批次 31 上报工, 过账时从 SFI-R3 扣掉 qty。 */
    private void appReported(String qty) {
        ProductionReport report = new ProductionReport();
        report.setId(501L);
        report.setBatchId(31L);
        when(reports.findYieldReportsByBatch(F, 31L)).thenReturn(List.of(report));
        SemiFinishedInventoryTransaction out = SemiFinishedInventoryTransaction.builder()
                .factoryId(F).semiFinishedId(SEMI_ID).reportId(501L)
                .txnType(SemiFinishedInventoryTransaction.TxnType.OUT)
                .sourceType(SemiFinishedInventoryTransaction.SourceType.SECONDARY_CONSUME)
                .quantity(new BigDecimal(qty).negate()).build();
        when(ledger.findByFactoryIdAndReportId(F, 501L)).thenReturn(List.of(out));
    }

    private ProcessSheetRow rowFeed(String kg, boolean consumedAtSubmit) throws Exception {
        ProcessSheetRowRequest.UpstreamRef ref = new ProcessSheetRowRequest.UpstreamRef();
        ref.setSourceBatchNumber(SEMI_NO);
        ref.setFeedQuantityKg(new BigDecimal(kg));
        ref.setSemiFinished(true);
        ref.setStockConsumedAtSubmit(consumedAtSubmit);
        if (consumedAtSubmit) {
            ref.setSemiFeedDeduction(new ProcessSheetRowRequest.SemiFeedDeduction(new BigDecimal(kg), BigDecimal.ONE));
        }
        ProcessSheetRowRequest req = new ProcessSheetRowRequest();
        req.setClientRowId("r3-row");
        req.setUpstreamSources(List.of(ref));
        ProcessSheetRow row = new ProcessSheetRow();
        row.setId(41L);
        row.setFactoryId(F);
        row.setPlanId(PLAN);
        row.setBatchId(31L);
        row.setBatchNumber("FG-R3");
        row.setRowStatus("SAVED");
        row.setSubmissionStatus(ProcessSheetRow.SUBMISSION_SUBMITTED);
        row.setRowPayload(JSON.writeValueAsString(req));
        when(rows.findByFactoryIdAndPlanId(F, PLAN)).thenReturn(List.of(row));
        return row;
    }

    private ProductionSettlementRequest manual(String qty, boolean confirm) {
        return ProductionSettlementRequest.builder()
                .confirm(confirm).manualOverride(true).manualOverrideReason("文员补录").idempotencyKey("idem-r3")
                .actualFinishedQuantity(new BigDecimal("90")).actualSemiFinishedQuantity(BigDecimal.ZERO)
                .rawMaterialConsumptions(new ArrayList<>())
                .semiFinishedConsumptions(new ArrayList<>(List.of(ProductionSettlementRequest.ConsumptionLine.builder()
                        .semiFinishedInventoryId(SEMI_ID).quantity(new BigDecimal(qty)).unit("kg").build())))
                .laborDeferredReason("工时稍后补录").laborSegments(new ArrayList<>())
                .build();
    }

    private void assertNothingDeducted() {
        assertThat(semi.getConsumedQuantity()).as("来源一点没动").isEqualByComparingTo("30");
        verify(semis, never()).save(any(SemiFinishedInventory.class));
        verify(settlements, never()).save(any(ProductionSettlement.class));
    }

    @Test
    void manualEqualToWhatTheAppAlreadyPostedIsRefusedInsteadOfDeductedTwice() {
        appReported("30");

        assertThatThrownBy(() -> service.settleProduction(F, PLAN, manual("30", true), 10L))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("SETTLEMENT_MANUAL_SEMI_ALREADY_POSTED");
                    assertThat(e.getMessage()).contains("App 报工 30");
                });
        assertNothingDeducted();
    }

    @Test
    void manualThatDisagreesWithTheAppLegIsAMismatchNamingBothLegs() {
        appReported("30");

        assertThatThrownBy(() -> service.settleProduction(F, PLAN, manual("20", true), 10L))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("SETTLEMENT_MANUAL_SEMI_MISMATCH");
                    assertThat(e.getMessage()).contains("已报投料 30").contains("逐道录入 0").contains("App 报工 30");
                });
        assertNothingDeducted();
    }

    @Test
    void manualEqualToRowFeedsAlreadyConsumedAtSubmitIsRefused() throws Exception {
        rowFeed("10", true);

        assertThatThrownBy(() -> service.settleProduction(F, PLAN, manual("10", true), 10L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("SETTLEMENT_MANUAL_SEMI_ALREADY_POSTED"));
        assertNothingDeducted();
    }

    @Test
    void previewJudgesTheSameWay() {
        appReported("30");

        assertThatThrownBy(() -> service.settleProduction(F, PLAN, manual("30", false), 10L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("SETTLEMENT_MANUAL_SEMI_ALREADY_POSTED"));
        assertNothingDeducted();
    }

    @Test
    void manualReplacingRowFeedsThatAreStillPendingDeductsExactlyOnce() throws Exception {
        rowFeed("30", false);

        service.settleProduction(F, PLAN, manual("30", true), 10L);

        assertThat(semi.getConsumedQuantity()).as("只按手工行扣一次").isEqualByComparingTo("60");
        verify(wip, never()).consumeClerkSemiStrict(any(), any(), eq(SEMI_NO), any());
    }

    @Test
    void manualDrawOfABatchNobodyReportedIsAnExternalDraw() {
        service.settleProduction(F, PLAN, manual("15", true), 10L);

        assertThat(semi.getConsumedQuantity()).isEqualByComparingTo("45");
    }

    @Test
    void manualReplacementCostsThePostedOutExactlyOnce() throws Exception {
        ProcessSheetRow first = rowFeed("12", false);
        ProcessSheetRow second = rowFeed("18", false);
        second.setId(42L);
        List<ProcessSheetRow> planRows = List.of(first, second);
        Costs costs = wireCosts(planRows);
        semi.setUnitCost(new BigDecimal("4"));

        service.settleProduction(F, PLAN, manual("30", true), 10L);

        verify(rows).save(first);
        verify(rows).save(second);
        ArgumentCaptor<SemiFinishedInventoryTransaction> posted =
                ArgumentCaptor.forClass(SemiFinishedInventoryTransaction.class);
        verify(ledger).save(posted.capture());
        SemiFinishedInventoryTransaction out = posted.getValue();
        when(ledger.findByFactoryIdAndSourceRefAndTxnType(F, out.getSourceRef(), "OUT"))
                .thenReturn(Optional.of(out));
        assertThat(out.getQuantity()).isEqualByComparingTo("-30");
        assertThat(JSON.readTree(first.getRowPayload()).path("upstreamSources").get(0)
                .path("manualSemiFeedLedgerRefs").path(0).asText()).isEqualTo(out.getSourceRef());
        assertThat(JSON.readTree(second.getRowPayload()).path("upstreamSources").get(0)
                .path("manualSemiFeedLedgerRefs").size()).isZero();
        semi.setUnitCost(new BigDecimal("9"));
        assertFeedCosts(costs, "30", "120");
    }

    /** B662 L10: 第一条被替换的行没有生产批次 (订单成本按批次读行, 读不到它), 手工成本不能挂在它身上。 */
    @Test
    void manualReplacementIsChargedOnARowTheOrderCostReads() throws Exception {
        ProcessSheetRow withoutBatch = rowFeed("12", false);
        withoutBatch.setBatchId(null);
        ProcessSheetRow withBatch = rowFeed("18", false);
        withBatch.setId(42L);
        Costs costs = wireCosts(List.of(withoutBatch, withBatch));
        when(rows.findByFactoryIdAndBatchId(F, 31L)).thenReturn(List.of(withBatch));
        semi.setUnitCost(new BigDecimal("4"));

        service.settleProduction(F, PLAN, manual("30", true), 10L);

        ArgumentCaptor<SemiFinishedInventoryTransaction> posted =
                ArgumentCaptor.forClass(SemiFinishedInventoryTransaction.class);
        verify(ledger).save(posted.capture());
        SemiFinishedInventoryTransaction out = posted.getValue();
        when(ledger.findByFactoryIdAndSourceRefAndTxnType(F, out.getSourceRef(), "OUT"))
                .thenReturn(Optional.of(out));
        assertThat(JSON.readTree(withBatch.getRowPayload()).path("upstreamSources").get(0)
                .path("manualSemiFeedLedgerRefs").path(0).asText()).isEqualTo(out.getSourceRef());
        assertThat(JSON.readTree(withoutBatch.getRowPayload()).path("upstreamSources").get(0)
                .path("manualSemiFeedLedgerRefs").size()).as("整份流水只挂一处").isZero();
        assertFeedCosts(costs, "30", "120");
    }

    @Test
    void settlementRejectsManualReplacementWithoutACostBatch() throws Exception {
        ProcessSheetRow row = rowFeed("30", false);
        row.setRowStatus(ProcessSheetRow.STATUS_SAVED_SFI);
        row.setBatchId(null);
        assertMissingCostBatch(() -> service.settleProduction(F, PLAN, manual("30", true), 10L));
        verify(rows, never()).save(row);
    }

    @Test
    void historicalManualOutOutsideFormalBatchesBlocksPlanAndOrderCost() throws Exception {
        ProcessSheetRow row = rowFeed("30", false);
        Costs costs = wireCosts(List.of(row));
        service.settleProduction(F, PLAN, manual("30", true), 10L);
        assertThat(JSON.readTree(row.getRowPayload()).path("upstreamSources").get(0)
                .path("manualSemiFeedLedgerRefs").size()).isEqualTo(1);
        row.setBatchId(null);
        when(rows.findByFactoryIdAndBatchId(F, 31L)).thenReturn(List.of());
        assertMissingCostBatch(() -> costs.order().computeByPlan(F, PLAN, false));

        row.setBatchId(99L); // e.g. CLERK_WIP, excluded even though the ID is present
        var plan = plans.findByIdAndFactoryId(PLAN, F).orElseThrow();
        when(plans.findByFactoryIdAndSourceOrderId(F, "ORDER")).thenReturn(List.of(plan));
        var formal = batches.findByFactoryIdAndProductionPlanId(F, PLAN);
        when(batches.findByFactoryIdAndProductionPlanIdIn(F, List.of(PLAN))).thenReturn(formal);
        assertMissingCostBatch(() -> costs.order().compute(F, "ORDER", false));
    }

    private static void assertMissingCostBatch(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.getCode()).isEqualTo(409);
            assertThat(e.getErrorCode()).isEqualTo("SETTLEMENT_MANUAL_SEMI_COST_BATCH_MISSING");
            assertThat(e.getMessage()).contains(SEMI_NO, "订单成本");
            assertThat(e.getActionHint()).contains("正式生产批次", "重新结单");
        });
    }

    @Test
    void historicalZeroManualOutGivesActionable409InBothCosts() throws Exception {
        ProcessSheetRow row = rowFeed("30", false);
        Costs costs = wireCosts(List.of(row));
        service.settleProduction(F, PLAN, manual("30", true), 10L);
        var posted = ArgumentCaptor.forClass(SemiFinishedInventoryTransaction.class);
        verify(ledger).save(posted.capture());
        var out = posted.getValue();
        assertThat(out.getQuantity()).isEqualByComparingTo("-30");
        out.setQuantity(BigDecimal.ZERO);
        when(ledger.findByFactoryIdAndSourceRefAndTxnType(F, out.getSourceRef(), "OUT"))
                .thenReturn(Optional.of(out));
        assertInvalidManualOut(() -> costs.order().computeByPlan(F, PLAN, false));
        assertInvalidManualOut(() -> costs.variance().computeForPlan(F, PLAN, false));
    }

    private static void assertInvalidManualOut(org.assertj.core.api.ThrowableAssert.ThrowingCallable read) {
        assertThatThrownBy(read).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.getCode()).isEqualTo(409);
            assertThat(e.getMessage()).contains("手工领用", "出库流水");
            assertThat(e.getActionHint()).contains("核对", "出库数量大于 0");
        });
    }

    /** B662 L11: 结单入口本就拒收数量 0 的手工半成品领用, 所以不会留下没有负数 OUT 的手工引用。 */
    @Test
    void zeroQuantityManualSemiDrawIsRefusedAtSettlementBeforeAnythingIsPosted() throws Exception {
        assertThatThrownBy(() -> service.settleProduction(F, PLAN, manual("0", true), 10L))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(400);
                    assertThat(e.getMessage()).contains(SEMI_NO).contains("领用数量必须大于 0");
                });
        assertNothingDeducted();
        verify(ledger, never()).save(any(SemiFinishedInventoryTransaction.class));

        // 替换逐道投料的情形同样被拒 (先撞上手工与已报投料不一致), 行上不会留下手工引用
        ProcessSheetRow row = rowFeed("30", false);
        assertThatThrownBy(() -> service.settleProduction(F, PLAN, manual("0", true), 10L))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getErrorCode()).isEqualTo("SETTLEMENT_MANUAL_SEMI_MISMATCH");
                    assertThat(e.getMessage()).contains(SEMI_NO, "手工领用 0", "已报投料 30");
                    assertThat(e.getActionHint()).contains("删掉这行手工领用");
                });
        assertNothingDeducted();
        verify(ledger, never()).save(any(SemiFinishedInventoryTransaction.class));
        assertThat(JSON.readTree(row.getRowPayload()).path("upstreamSources").get(0)
                .path("manualSemiFeedLedgerRefs").isArray()).isFalse();
    }

    @Test
    void settlementStampsDraftButBothCostsUseOnlyTheSubmittedSnapshot() throws Exception {
        ProcessSheetRow submitted = rowFeed("3", false);
        ProcessSheetRow draft = rowFeed("99", false);
        draft.setId(42L);
        draft.setSubmissionStatus(ProcessSheetRow.SUBMISSION_DRAFT);
        Costs costs = wireCosts(List.of(submitted, draft));
        when(wip.consumeClerkSemiStrict(eq(F), any(), eq(SEMI_NO), eq(new BigDecimal("3"))))
                .thenReturn(new BigDecimal("6"));
        when(wip.getSemiUnitCost(F, SEMI_NO)).thenReturn(new BigDecimal("4"));
        var request = manual("1", true);
        request.setSemiFinishedConsumptions(List.of());
        request.setMaterialVarianceReason("按逐道报工过账");

        service.settleProduction(F, PLAN, request, 10L);

        assertThat(draft.getInterimSettledAt()).isNotNull();
        verify(rows).save(draft);
        var draftPayload = JSON.readTree(draft.getRowPayload());
        assertThat(draftPayload.path("semiFeedSettlementExclusion").asText()).isEqualTo("DRAFT");
        assertThat(draftPayload.path("upstreamSources").path(0).hasNonNull("semiFeedDeduction")).isFalse();
        verify(wip, never()).consumeClerkSemiStrict(eq(F), any(), eq(SEMI_NO), eq(new BigDecimal("99")));
        when(wip.getSemiUnitCost(F, SEMI_NO)).thenReturn(new BigDecimal("9"));
        assertThatCode(() -> assertFeedCosts(costs, "6", "24")).doesNotThrowAnyException();
    }

    @Test
    void historicalSettledFeedWithoutSnapshotStillReturnsActionable409InBothCosts() throws Exception {
        ProcessSheetRow row = rowFeed("3", false);
        row.setInterimSettledAt(java.time.LocalDateTime.of(2026, 12, 9, 8, 0));
        Costs costs = wireCosts(List.of(row));

        assertMissingSnapshot(() -> costs.order().computeByPlan(F, PLAN, false));
        assertMissingSnapshot(() -> costs.variance().computeForPlan(F, PLAN, false));
    }

    private static void assertMissingSnapshot(org.assertj.core.api.ThrowableAssert.ThrowingCallable read) {
        assertThatThrownBy(read).isInstanceOfSatisfying(BusinessException.class, ex -> {
            assertThat(ex.getCode()).isEqualTo(409);
            assertThat(ex.getErrorCode()).isEqualTo("SFI_REVERSE_SNAPSHOT_REQUIRED");
            assertThat(ex.getActionHint()).isNotBlank();
        });
    }

    private Costs wireCosts(List<ProcessSheetRow> planRows) {
        when(rows.findByFactoryIdAndPlanId(F, PLAN)).thenReturn(planRows);
        when(rows.findByFactoryIdAndBatchId(F, 31L)).thenReturn(planRows);
        when(rows.stampInterimSettledForPlan(eq(F), eq(PLAN), any())).thenAnswer(inv -> {
            planRows.forEach(row -> row.setInterimSettledAt(inv.getArgument(2)));
            return planRows.size();
        });
        ProductionBatch batch = batches.findByFactoryIdAndProductionPlanId(F, PLAN).getFirst();
        batch.setStatus(ProductionBatchStatus.COMPLETED);
        batch.setQuantity(new BigDecimal("90"));
        semi.setIsRework(true);
        when(semis.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(F, SEMI_NO))
                .thenReturn(Optional.of(semi));
        ProcessSheetRow producer = new ProcessSheetRow();
        producer.setPlanId("OTHER-PLAN");
        when(rows.findByFactoryIdAndBatchNumberAndRowStatus(F, SEMI_NO, ProcessSheetRow.STATUS_SAVED_SFI))
                .thenReturn(List.of(producer));
        YieldReportService yield = mock(YieldReportService.class);
        when(yield.getYield(F, 31L)).thenReturn(BatchYieldDTO.builder().totalLaborCost(BigDecimal.ZERO)
                .steps(List.of(StepYieldDTO.builder().processOrder(1).materialCost(BigDecimal.ZERO).build()))
                .build());
        MaterialConsumptionRepository usage = mock(MaterialConsumptionRepository.class);
        MaterialBatchRepository material = mock(MaterialBatchRepository.class);
        OrderCostBreakdownService order = new OrderCostBreakdownService(plans, batches, usage, material,
                reports, yield, rows, wip, mock(FinishedGoodsFeedService.class), JSON, mock(BomVersionRepository.class));
        ReflectionTestUtils.setField(order, "semiFeedLedger", ledger);
        PlanCostVarianceService variance = new PlanCostVarianceService(mock(PlanStandardCostLineRepository.class),
                plans, batches, usage, material, mock(RawMaterialTypeRepository.class), order,
                mock(UnitConversionService.class));
        ReflectionTestUtils.setField(variance, "processSheetRowRepository", rows);
        ReflectionTestUtils.setField(variance, "sfiRepository", semis);
        ReflectionTestUtils.setField(variance, "wipInventoryService", wip);
        ReflectionTestUtils.setField(variance, "semiFeedLedger", ledger);
        return new Costs(order, variance);
    }

    private static void assertFeedCosts(Costs costs, String quantity, String amount) {
        assertThat(costs.order().computeByPlan(F, PLAN, false).getSemiFeedCost()).isEqualByComparingTo(amount);
        PlanCostVarianceDTO.Line rework = costs.variance().computeForPlan(F, PLAN, false).getLines().stream()
                .filter(line -> "REWORK".equals(line.getLineType())).findFirst().orElseThrow();
        assertThat(rework.getActualQuantity()).isEqualByComparingTo(quantity);
        assertThat(rework.getActualAmount()).isEqualByComparingTo(amount);
    }

    private record Costs(OrderCostBreakdownService order, PlanCostVarianceService variance) {
    }
}

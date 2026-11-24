package com.cretas.aims.service.reversal;

import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionReport;
import com.cretas.aims.entity.ReportReversalLog;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.entity.SemiFinishedInventoryTransaction;
import com.cretas.aims.entity.workprocess.WorkProcessTask;
import com.cretas.aims.entity.processentry.ProcessSheetRow;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.ProductionSettlementConsumptionRepository;
import com.cretas.aims.repository.ProductionSettlementRepository;
import com.cretas.aims.repository.ProcessSheetRowRepository;
import com.cretas.aims.repository.ReportReversalLogRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;
import com.cretas.aims.repository.SemiFinishedInventoryTransactionRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.reversal.impl.ReportReversalServiceImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SP2 ReportReversalService 单元测试。
 *
 * <p>测试覆盖:
 * <ul>
 *   <li>G1: 下游领用检查 → 409 DOWNSTREAM_CONSUMED</li>
 *   <li>G2: 成品出货检查 → 409 FG_SHIPPED</li>
 *   <li>G3: 幂等 — DONE 直接返回; PENDING → 409 ALREADY_PENDING</li>
 *   <li>有报工数据 → PENDING + 不调用 executeReversal (审批路径)</li>
 *   <li>无报工数据 → 直通 DONE (快速路径)</li>
 *   <li>approve: PENDING → executeReversal 被调用</li>
 *   <li>reject: PENDING → status=REJECTED</li>
 *   <li>listReversals: null status / 有效 status / 非法 status</li>
 * </ul>
 *
 * @since SP2 (2026-06-10, feat/liushanmen-sp2-reversal)
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("SP2: ReportReversalService — 整单撤回守卫 + 幂等 + 审批")
class ReportReversalServiceTest {

    private static final String FACTORY_ID = "F006";
    private static final Long BATCH_ID = 1924L;
    private static final Long SUBMITTED_BY = 7L;
    private static final Long LOG_ID = 42L;

    @InjectMocks
    private ReportReversalServiceImpl service;

    @Mock
    private ReportReversalLogRepository reversalLogRepo;
    @Mock
    private ProductionBatchRepository batchRepo;
    @Mock
    private ProductionReportRepository reportRepo;
    @Mock
    private SemiFinishedInventoryRepository wipRepo;
    @Mock
    private SemiFinishedInventoryTransactionRepository txnRepo;
    @Mock
    private FinishedGoodsBatchRepository fgbRepo;
    @Mock
    private com.cretas.aims.repository.UserRepository userRepository;
    @Mock
    private com.cretas.aims.repository.workprocess.WorkProcessTaskRepository workProcessTaskRepository;
    @Mock
    private com.cretas.aims.service.NotificationService notificationService;
    @Mock
    private ProcessSheetRowRepository processSheetRowRepository;
    @Mock
    private MaterialBatchRepository materialBatchRepository;
    @Mock
    private ProductionSettlementRepository productionSettlementRepository;
    @Mock
    private ProductionSettlementConsumptionRepository productionSettlementConsumptionRepository;
    @Mock
    private ProductionPlanRepository productionPlanRepository;

    @BeforeEach
    void injectOptionalRepositories() {
        ReflectionTestUtils.setField(service, "processSheetRowRepository", processSheetRowRepository);
        ReflectionTestUtils.setField(service, "materialBatchRepository", materialBatchRepository);
        ReflectionTestUtils.setField(service, "productionSettlementRepository", productionSettlementRepository);
        ReflectionTestUtils.setField(service, "productionSettlementConsumptionRepository",
                productionSettlementConsumptionRepository);
        ReflectionTestUtils.setField(service, "productionPlanRepository", productionPlanRepository);
        lenient().when(reversalLogRepo.findByIdAndFactoryIdForUpdate(anyLong(), anyString()))
                .thenAnswer(invocation -> reversalLogRepo.findById(invocation.getArgument(0)));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"en-US", "it-IT"})
    void downstreamConflictIsLocalizedInHttpResponse(String language) throws Exception {
        when(txnRepo.existsDownstreamConsumed(FACTORY_ID, String.valueOf(BATCH_ID))).thenReturn(true);
        var controller = new com.cretas.aims.controller.ReportReversalController();
        ReflectionTestUtils.setField(controller, "reversalService", service);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new com.cretas.aims.exception.GlobalExceptionHandler()).build();
        try (var ignored = com.cretas.aims.i18n.RequestLocaleContext.bind(language)) {
            mvc.perform(post("/api/mobile/{factoryId}/processing/batches/{batchId}/reversal", FACTORY_ID, BATCH_ID)
                            .requestAttr("userId", SUBMITTED_BY).contentType("application/json").content("{}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("DOWNSTREAM_CONSUMED"))
                    .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(BATCH_ID.toString())))
                    .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.not(
                            org.hamcrest.Matchers.matchesPattern("(?s).*\\p{IsHan}.*"))))
                    .andExpect(jsonPath("$.actionHint").isNotEmpty())
                    .andExpect(jsonPath("$.actionHint").value(org.hamcrest.Matchers.not(
                            org.hamcrest.Matchers.matchesPattern("(?s).*\\p{IsHan}.*"))));
        }
        verify(reversalLogRepo, never()).save(any());
    }

    // ==================== submitReversal ====================

    @Nested
    @DisplayName("submitReversal — 三层守卫")
    class SubmitReversalGuards {

        @Test
        @DisplayName("G1: 下游领用存在 → 409 DOWNSTREAM_CONSUMED")
        void g1_downstreamConsumed_throws409() {
            when(txnRepo.existsDownstreamConsumed(FACTORY_ID, String.valueOf(BATCH_ID)))
                    .thenReturn(true);

            assertThatThrownBy(() -> service.submitReversal(FACTORY_ID, BATCH_ID, SUBMITTED_BY, "test"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("已被下道工序领用");

            verify(reversalLogRepo, never()).save(any());
        }

        @Test
        @DisplayName("G1: TASK-* OUT 指向其他批次 → 409 DOWNSTREAM_CONSUMED")
        void g1_taskScopedOutFromAnotherBatch_throws409() {
            when(txnRepo.existsDownstreamConsumed(FACTORY_ID, String.valueOf(BATCH_ID)))
                    .thenReturn(false);
            SemiFinishedInventory wip = SemiFinishedInventory.builder().id(88L)
                    .factoryId(FACTORY_ID).batchId(BATCH_ID).build();
            when(wipRepo.findByFactoryIdAndBatchIdAndDeletedAtIsNull(FACTORY_ID, BATCH_ID))
                    .thenReturn(List.of(wip));
            SemiFinishedInventoryTransaction out = SemiFinishedInventoryTransaction.builder()
                    .semiFinishedId(88L).txnType(SemiFinishedInventoryTransaction.TxnType.OUT)
                    .sourceType(SemiFinishedInventoryTransaction.SourceType.SECONDARY_CONSUME)
                    .sourceRef("TASK-99").quantity(new BigDecimal("-1")).build();
            when(txnRepo.findBySemiFinishedIdOrderByCreatedAtAsc(88L)).thenReturn(List.of(out));
            WorkProcessTask consumer = WorkProcessTask.builder().id(99L)
                    .factoryId(FACTORY_ID).productionBatchId(BATCH_ID + 1).build();
            when(workProcessTaskRepository.findByFactoryIdAndId(FACTORY_ID, 99L))
                    .thenReturn(Optional.of(consumer));

            assertThatThrownBy(() -> service.submitReversal(FACTORY_ID, BATCH_ID, SUBMITTED_BY, "test"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("已被下道工序领用");
            verify(reversalLogRepo, never()).save(any());
        }

        @Test
        @DisplayName("G1: 正向 REVERSE 只恢复一部分 OUT → 仍阻断")
        void g1_partialPositiveReverse_doesNotNeutralizeOut() {
            SemiFinishedInventory wip = SemiFinishedInventory.builder().id(88L)
                    .factoryId(FACTORY_ID).batchId(BATCH_ID).build();
            when(wipRepo.findByFactoryIdAndBatchIdAndDeletedAtIsNull(FACTORY_ID, BATCH_ID))
                    .thenReturn(List.of(wip));
            SemiFinishedInventoryTransaction out = SemiFinishedInventoryTransaction.builder()
                    .semiFinishedId(88L).txnType(SemiFinishedInventoryTransaction.TxnType.OUT)
                    .sourceType(SemiFinishedInventoryTransaction.SourceType.SECONDARY_CONSUME)
                    .sourceRef("TASK-99").reportId(10L).quantity(new BigDecimal("-2")).build();
            SemiFinishedInventoryTransaction partialRestore = SemiFinishedInventoryTransaction.builder()
                    .semiFinishedId(88L).txnType(SemiFinishedInventoryTransaction.TxnType.REVERSE)
                    .sourceType(SemiFinishedInventoryTransaction.SourceType.REVERSAL)
                    .reportId(10L).quantity(new BigDecimal("1")).build();
            when(txnRepo.findBySemiFinishedIdOrderByCreatedAtAsc(88L))
                    .thenReturn(List.of(out, partialRestore));
            when(workProcessTaskRepository.findByFactoryIdAndId(FACTORY_ID, 99L))
                    .thenReturn(Optional.of(WorkProcessTask.builder().id(99L)
                            .factoryId(FACTORY_ID).productionBatchId(BATCH_ID + 1).build()));

            Boolean blocked = ReflectionTestUtils.invokeMethod(service,
                    "hasExternalDownstreamConsumption", FACTORY_ID, BATCH_ID, Set.of(10L));
            assertThat(blocked).isTrue();
        }

        @Test
        @DisplayName("G1: TASK-* OUT 属于同一批次 → 允许整单撤回")
        void g1_taskScopedOutFromSameBatch_allowsWholeOrderReversal() {
            SemiFinishedInventory wip = SemiFinishedInventory.builder().id(88L)
                    .factoryId(FACTORY_ID).batchId(BATCH_ID).build();
            when(wipRepo.findByFactoryIdAndBatchIdAndDeletedAtIsNull(FACTORY_ID, BATCH_ID))
                    .thenReturn(List.of(wip));
            SemiFinishedInventoryTransaction out = SemiFinishedInventoryTransaction.builder()
                    .semiFinishedId(88L).txnType(SemiFinishedInventoryTransaction.TxnType.OUT)
                    .sourceType(SemiFinishedInventoryTransaction.SourceType.SECONDARY_CONSUME)
                    .sourceRef("TASK-99").reportId(10L).quantity(new BigDecimal("-2")).build();
            when(txnRepo.findBySemiFinishedIdOrderByCreatedAtAsc(88L)).thenReturn(List.of(out));
            when(workProcessTaskRepository.findByFactoryIdAndId(FACTORY_ID, 99L))
                    .thenReturn(Optional.of(WorkProcessTask.builder().id(99L)
                            .factoryId(FACTORY_ID).productionBatchId(BATCH_ID).build()));

            Boolean blocked = ReflectionTestUtils.invokeMethod(service,
                    "hasExternalDownstreamConsumption", FACTORY_ID, BATCH_ID, Set.of(10L));

            assertThat(blocked).isFalse();
        }

        @Test
        @DisplayName("G1: OUT 已被同报工等量正向 REVERSE 恢复 → 不再阻断")
        void g1_fullyRestoredOut_doesNotBlock() {
            SemiFinishedInventory wip = SemiFinishedInventory.builder().id(88L)
                    .factoryId(FACTORY_ID).batchId(BATCH_ID).build();
            when(wipRepo.findByFactoryIdAndBatchIdAndDeletedAtIsNull(FACTORY_ID, BATCH_ID))
                    .thenReturn(List.of(wip));
            SemiFinishedInventoryTransaction out = SemiFinishedInventoryTransaction.builder()
                    .semiFinishedId(88L).txnType(SemiFinishedInventoryTransaction.TxnType.OUT)
                    .sourceType(SemiFinishedInventoryTransaction.SourceType.SECONDARY_CONSUME)
                    .sourceRef("TASK-99").reportId(10L).quantity(new BigDecimal("-2")).build();
            SemiFinishedInventoryTransaction restored = SemiFinishedInventoryTransaction.builder()
                    .semiFinishedId(88L).txnType(SemiFinishedInventoryTransaction.TxnType.REVERSE)
                    .sourceType(SemiFinishedInventoryTransaction.SourceType.REVERSAL)
                    .reportId(10L).quantity(new BigDecimal("2")).build();
            when(txnRepo.findBySemiFinishedIdOrderByCreatedAtAsc(88L))
                    .thenReturn(List.of(out, restored));

            Boolean blocked = ReflectionTestUtils.invokeMethod(service,
                    "hasExternalDownstreamConsumption", FACTORY_ID, BATCH_ID, Set.of());

            assertThat(blocked).isFalse();
            verify(workProcessTaskRepository, never()).findByFactoryIdAndId(anyString(), anyLong());
        }

        @Test
        @DisplayName("G1: 非法来源/引用（unknown、TRANSFER_OUT、裸 batch、null/wrong report）全部阻断")
        void g1_malformedOutReferences_areBlocked() {
            String[][] cases = {
                    {SemiFinishedInventoryTransaction.SourceType.REVERSAL, "TASK-99", "10"},
                    {SemiFinishedInventoryTransaction.SourceType.TRANSFER_OUT, "TASK-99", "10"},
                    {SemiFinishedInventoryTransaction.SourceType.SECONDARY_CONSUME,
                            String.valueOf(BATCH_ID), "10"},
                    {SemiFinishedInventoryTransaction.SourceType.SECONDARY_CONSUME, "TASK-99", null},
                    {SemiFinishedInventoryTransaction.SourceType.SECONDARY_CONSUME, "TASK-99", "11"}
            };
            for (String[] testCase : cases) {
                reset(wipRepo, txnRepo, workProcessTaskRepository);
                SemiFinishedInventory wip = SemiFinishedInventory.builder().id(88L)
                        .factoryId(FACTORY_ID).batchId(BATCH_ID).build();
                when(wipRepo.findByFactoryIdAndBatchIdAndDeletedAtIsNull(FACTORY_ID, BATCH_ID))
                        .thenReturn(List.of(wip));
                Long reportId = testCase[2] == null ? null : Long.valueOf(testCase[2]);
                SemiFinishedInventoryTransaction txn = SemiFinishedInventoryTransaction.builder()
                        .semiFinishedId(88L).txnType(SemiFinishedInventoryTransaction.TxnType.OUT)
                        .sourceType(testCase[0]).sourceRef(testCase[1]).reportId(reportId)
                        .quantity(new BigDecimal("-1")).build();
                when(txnRepo.findBySemiFinishedIdOrderByCreatedAtAsc(88L))
                        .thenReturn(List.of(txn));

                Boolean blocked = ReflectionTestUtils.invokeMethod(service,
                        "hasExternalDownstreamConsumption", FACTORY_ID, BATCH_ID, Set.of(10L));
                assertThat(blocked).as("source=%s ref=%s report=%s", testCase[0], testCase[1], testCase[2])
                        .isTrue();
            }
        }

        @Test
        @DisplayName("G1: 部分补偿（OUT -2/+1、IN +2/-1）fail-closed；成本不参与幂等键")
        void partialCompensation_isRejected() {
            SemiFinishedInventoryTransaction out = SemiFinishedInventoryTransaction.builder()
                    .id(101L).semiFinishedId(88L).txnType(SemiFinishedInventoryTransaction.TxnType.OUT)
                    .reportId(10L).quantity(new BigDecimal("-2")).unitCostAtTxn(new BigDecimal("10"))
                    .build();
            SemiFinishedInventoryTransaction positivePartial = SemiFinishedInventoryTransaction.builder()
                    .semiFinishedId(88L).txnType(SemiFinishedInventoryTransaction.TxnType.REVERSE)
                    .sourceType(SemiFinishedInventoryTransaction.SourceType.REVERSAL)
                    .reportId(10L).quantity(new BigDecimal("1")).unitCostAtTxn(new BigDecimal("10"))
                    .build();
            assertPartialCompensation(out, positivePartial);

            SemiFinishedInventoryTransaction in = SemiFinishedInventoryTransaction.builder()
                    .id(102L).semiFinishedId(88L).txnType(SemiFinishedInventoryTransaction.TxnType.IN)
                    .reportId(10L).quantity(new BigDecimal("2")).unitCostAtTxn(new BigDecimal("10"))
                    .build();
            SemiFinishedInventoryTransaction negativePartial = SemiFinishedInventoryTransaction.builder()
                    .semiFinishedId(88L).txnType(SemiFinishedInventoryTransaction.TxnType.REVERSE)
                    .sourceType(SemiFinishedInventoryTransaction.SourceType.REVERSAL)
                    .reportId(10L).quantity(new BigDecimal("-1")).unitCostAtTxn(new BigDecimal("10"))
                    .build();
            assertPartialCompensation(in, negativePartial);

            SemiFinishedInventoryTransaction differentCost = SemiFinishedInventoryTransaction.builder()
                    .semiFinishedId(88L).txnType(SemiFinishedInventoryTransaction.TxnType.REVERSE)
                    .sourceType(SemiFinishedInventoryTransaction.SourceType.REVERSAL)
                    .reportId(10L).quantity(new BigDecimal("2")).unitCostAtTxn(new BigDecimal("11"))
                    .build();
            assertThat((Set<Long>) ReflectionTestUtils.invokeMethod(service,
                    "matchExistingCompensations", List.of(out), List.of(differentCost)))
                    .containsExactly(101L);
        }

        private void assertPartialCompensation(SemiFinishedInventoryTransaction original,
                                                SemiFinishedInventoryTransaction candidate) {
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(service,
                    "matchExistingCompensations", List.of(original), List.of(candidate)))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(error -> assertThat(((BusinessException) error).getErrorCode())
                            .isEqualTo("PARTIAL_COMPENSATION"));
        }

        @Test
        @DisplayName("G2: 成品已出货 → 409 FG_SHIPPED")
        void g2_fgShipped_throws409() {
            when(txnRepo.existsDownstreamConsumed(anyString(), anyString())).thenReturn(false);
            ProductionBatch batch = new ProductionBatch();
            batch.setProductionPlanId("plan-001");
            when(batchRepo.findByIdAndFactoryId(BATCH_ID, FACTORY_ID)).thenReturn(Optional.of(batch));
            when(fgbRepo.existsShippedByFactoryIdAndProductionPlanId(FACTORY_ID, "plan-001"))
                    .thenReturn(true);

            assertThatThrownBy(() -> service.submitReversal(FACTORY_ID, BATCH_ID, SUBMITTED_BY, "test"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("已出货");

            verify(reversalLogRepo, never()).save(any());
        }

        @Test
        @DisplayName("G3: 已有 DONE 记录【且没有活报工】→ 真幂等, 返回已有记录")
        void g3_existingDone_returnsExisting() {
            when(txnRepo.existsDownstreamConsumed(anyString(), anyString())).thenReturn(false);
            ProductionBatch batch = new ProductionBatch();
            batch.setProductionPlanId("plan-001");
            when(batchRepo.findByIdAndFactoryId(BATCH_ID, FACTORY_ID)).thenReturn(Optional.of(batch));
            when(fgbRepo.existsShippedByFactoryIdAndProductionPlanId(anyString(), anyString()))
                    .thenReturn(false);

            ReportReversalLog existing = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID).planId("plan-001")
                    .status(ReportReversalLog.ReversalStatus.DONE)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.findByBatchIdAndReversalScopeAndDeletedAtIsNull(
                    BATCH_ID, ReportReversalLog.ReversalScope.WHOLE_ORDER))
                    .thenReturn(Optional.of(existing));
            when(reversalLogRepo.findByIdAndFactoryIdForUpdate(LOG_ID, FACTORY_ID)).thenReturn(Optional.of(existing));
            // ⚠️ 这个前提以前是**隐式**的 (mock 默认返回空 list), 于是这条断言看起来在守
            //    "已有 DONE 就返回旧记录", 实际只在"没有活报工"这一半上成立。显式钉住:
            //    撤回成功会软删当时的报工 ⇒ 真正的幂等重发必然看不到活报工。
            when(reportRepo.findYieldReportsByBatch(FACTORY_ID, BATCH_ID)).thenReturn(List.of());

            ReportReversalLog result = service.submitReversal(FACTORY_ID, BATCH_ID, SUBMITTED_BY, "retry");
            assertThat(result.getId()).isEqualTo(LOG_ID);
            verify(reversalLogRepo, never()).save(any());
        }

        @Test
        @DisplayName("G3: 已有 DONE 但批次又有活报工 → 409 REVERSAL_SUPERSEDED, ⛔ 不许静默说成功")
        void g3_existingDone_withLiveReports_mustNotSilentlySucceed() {
            when(txnRepo.existsDownstreamConsumed(anyString(), anyString())).thenReturn(false);
            ProductionBatch batch = new ProductionBatch();
            batch.setProductionPlanId("plan-001");
            when(batchRepo.findByIdAndFactoryId(BATCH_ID, FACTORY_ID)).thenReturn(Optional.of(batch));
            when(fgbRepo.existsShippedByFactoryIdAndProductionPlanId(anyString(), anyString()))
                    .thenReturn(false);

            ReportReversalLog existing = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .status(ReportReversalLog.ReversalStatus.DONE)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            // updatedAt 在 BaseEntity 上, @Builder 不暴露它 —— 建完再设
            existing.setUpdatedAt(LocalDateTime.of(2026, 8, 18, 7, 19, 24));
            when(reversalLogRepo.findByBatchIdAndReversalScopeAndDeletedAtIsNull(
                    BATCH_ID, ReportReversalLog.ReversalScope.WHOLE_ORDER))
                    .thenReturn(Optional.of(existing));

            // 上次撤回之后又新报的两条 (镜像 prod F006 batch 10761 的 23836/23837)
            ProductionReport r1 = new ProductionReport();
            r1.setId(23836L);
            ProductionReport r2 = new ProductionReport();
            r2.setId(23837L);
            when(reportRepo.findYieldReportsByBatch(FACTORY_ID, BATCH_ID)).thenReturn(List.of(r1, r2));

            assertThatThrownBy(() -> service.submitReversal(FACTORY_ID, BATCH_ID, SUBMITTED_BY, "again"))
                    .isInstanceOf(BusinessException.class)
                    // 说出「我量到的那个数」: 活报工条数
                    .hasMessageContaining("2 条报工")
                    .hasMessageContaining("不会把它们撤掉")
                    // ⚠️ getCode() 是 HTTP 状态 (Integer), 字符串码在 getErrorCode()
                    .satisfies(e -> {
                        assertThat(((BusinessException) e).getCode()).isEqualTo(409);
                        assertThat(((BusinessException) e).getErrorCode()).isEqualTo("REVERSAL_SUPERSEDED");
                    });

            // 阴性对照: 既不静默返回成功, 也不偷偷开第二张单 (uq_reversal_batch 会拒)
            verify(reversalLogRepo, never()).save(any());
            // 阴性对照: 拒绝路径不许有任何副作用 —— 不软删报工, 不动流水
            verify(reportRepo, never()).save(any());
            verify(txnRepo, never()).save(any());
            verify(processSheetRowRepository, never()).saveAll(any());
        }

        @Test
        @DisplayName("G3: 旧版 DONE 仍有工序报工行 → 幂等重试只软删残留行，不重复冲销")
        void g3_existingDone_repairsLegacyProcessSheetRows() {
            when(txnRepo.existsDownstreamConsumed(anyString(), anyString())).thenReturn(false);
            ProductionBatch batch = new ProductionBatch();
            batch.setProductionPlanId("plan-001");
            when(batchRepo.findByIdAndFactoryId(BATCH_ID, FACTORY_ID)).thenReturn(Optional.of(batch));
            when(fgbRepo.existsShippedByFactoryIdAndProductionPlanId(anyString(), anyString())).thenReturn(false);

            // 旧版撤回是审批后真执行过的 (prod log 22/23/24: approved_by=1552)
            ReportReversalLog existing = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .status(ReportReversalLog.ReversalStatus.DONE)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .planId("plan-001")
                    .approvedBy(1552L).approvedAt(LocalDateTime.of(2026, 10, 28, 10, 0))
                    .build();
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(existing));
            when(reversalLogRepo.findByBatchIdAndReversalScopeAndDeletedAtIsNull(
                    BATCH_ID, ReportReversalLog.ReversalScope.WHOLE_ORDER))
                    .thenReturn(Optional.of(existing));
            ProcessSheetRow row = new ProcessSheetRow();
            row.setId(88L);
            row.setFactoryId(FACTORY_ID);
            row.setBatchId(BATCH_ID);
            row.setCreatedAt(existing.getApprovedAt().minusHours(1));
            when(processSheetRowRepository.findByFactoryIdAndPlanId(FACTORY_ID, "plan-001"))
                    .thenReturn(List.of(row));
            // 显式前提: 这条走的是"残留 process_sheet_rows 但报工已被软删"的老数据修复路径。
            // 有活报工是另一回事 (→ 409 REVERSAL_SUPERSEDED), 不要靠 mock 默认值混过去。
            when(reportRepo.findYieldReportsByBatch(FACTORY_ID, BATCH_ID)).thenReturn(List.of());

            service.submitReversal(FACTORY_ID, BATCH_ID, SUBMITTED_BY, "repair legacy row");

            assertThat(row.getDeletedAt()).isNotNull();
            verify(processSheetRowRepository).saveAll(List.of(row));
            verify(reportRepo, never()).save(any());
            verify(txnRepo, never()).save(any());
        }

        @Test
        @DisplayName("G3: 无报工 no-op 记成的 DONE, 批次却有已入账录入行 → 重新打开等审批, ⛔ 不只软删行")
        void g3_noOpDoneWithLiveProcessRows_isReopenedNotRepaired() {
            // prod F006 log 29 (batch 11041): 逐道报工批次 0 条 production_reports, 1 行已入账录入行,
            // 旧逻辑直接 DONE —— 领用没冲, 上游在制品批永远被「已被下道工序领用」拦住。
            when(txnRepo.existsDownstreamConsumed(anyString(), anyString())).thenReturn(false);
            ProductionBatch batch = new ProductionBatch();
            batch.setProductionPlanId("plan-001");
            when(batchRepo.findByIdAndFactoryId(BATCH_ID, FACTORY_ID)).thenReturn(Optional.of(batch));
            when(fgbRepo.existsShippedByFactoryIdAndProductionPlanId(anyString(), anyString())).thenReturn(false);

            ReportReversalLog bogus = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .planId("plan-001")
                    .status(ReportReversalLog.ReversalStatus.DONE)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .reason("QA")
                    .build();
            bogus.setCreatedAt(LocalDateTime.of(2026, 10, 28, 10, 0));
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(bogus));
            when(reversalLogRepo.findByBatchIdAndReversalScopeAndDeletedAtIsNull(
                    BATCH_ID, ReportReversalLog.ReversalScope.WHOLE_ORDER))
                    .thenReturn(Optional.of(bogus));
            when(reversalLogRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            ProcessSheetRow row = new ProcessSheetRow();
            row.setId(89L);
            row.setFactoryId(FACTORY_ID);
            row.setBatchId(BATCH_ID);
            row.setCreatedAt(bogus.getCreatedAt().minusHours(1));
            when(processSheetRowRepository.findByFactoryIdAndPlanId(FACTORY_ID, "plan-001"))
                    .thenReturn(List.of(row));
            when(reportRepo.findYieldReportsByBatch(FACTORY_ID, BATCH_ID)).thenReturn(List.of());

            ReportReversalLog result = service.submitReversal(FACTORY_ID, BATCH_ID, SUBMITTED_BY, "retry");

            assertThat(result.getId()).isEqualTo(LOG_ID);
            assertThat(result.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.PENDING);
            assertThat(result.getReason()).startsWith("QA | ").contains("重新提交审批");
            // 阴性对照: 不把行藏起来 (那正是「库存一笔没冲却看不到行」的旧修复路径)
            assertThat(row.getDeletedAt()).isNull();
            verify(processSheetRowRepository, never()).saveAll(any());
        }

        @Test
        @DisplayName("G3: 已有 PENDING 记录 → 409 ALREADY_PENDING")
        void g3_existingPending_throws409() {
            when(txnRepo.existsDownstreamConsumed(anyString(), anyString())).thenReturn(false);
            ProductionBatch batch = new ProductionBatch();
            when(batchRepo.findByIdAndFactoryId(BATCH_ID, FACTORY_ID)).thenReturn(Optional.of(batch));
            when(fgbRepo.existsShippedByFactoryIdAndProductionPlanId(anyString(), anyString()))
                    .thenReturn(false);

            ReportReversalLog pending = ReportReversalLog.builder()
                    .id(LOG_ID).status(ReportReversalLog.ReversalStatus.PENDING)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.findByBatchIdAndReversalScopeAndDeletedAtIsNull(
                    BATCH_ID, ReportReversalLog.ReversalScope.WHOLE_ORDER))
                    .thenReturn(Optional.of(pending));

            assertThatThrownBy(() -> service.submitReversal(FACTORY_ID, BATCH_ID, SUBMITTED_BY, "again"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("待审批");
        }
    }

    @Nested
    @DisplayName("submitReversal — 快速 / 审批路径")
    class SubmitReversalPaths {

        private void setupPassingGuards(ProductionBatch batch) {
            when(txnRepo.existsDownstreamConsumed(anyString(), anyString())).thenReturn(false);
            when(batchRepo.findByIdAndFactoryId(BATCH_ID, FACTORY_ID)).thenReturn(Optional.of(batch));
            when(fgbRepo.existsShippedByFactoryIdAndProductionPlanId(anyString(), anyString()))
                    .thenReturn(false);
            when(reversalLogRepo.findByBatchIdAndReversalScopeAndDeletedAtIsNull(any(), any()))
                    .thenReturn(Optional.empty());
        }

        @Test
        @DisplayName("无报工数据 → 创建 DONE 记录并执行 executeReversal")
        void noReports_directDone_executesReversal() {
            ProductionBatch batch = new ProductionBatch();
            setupPassingGuards(batch);
            when(reportRepo.findYieldReportsByBatch(FACTORY_ID, BATCH_ID)).thenReturn(Collections.emptyList());

            ReportReversalLog saved = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .status(ReportReversalLog.ReversalStatus.DONE)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.save(any())).thenReturn(saved);
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(saved));

            // For executeReversal — findById succeeds, reports empty → nothing else needed
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(saved));

            ReportReversalLog result = service.submitReversal(FACTORY_ID, BATCH_ID, SUBMITTED_BY, "no data");
            assertThat(result.getId()).isEqualTo(LOG_ID);

            // executeReversal should have been called (save will be called for setting DONE)
            ArgumentCaptor<ReportReversalLog> captor = ArgumentCaptor.forClass(ReportReversalLog.class);
            verify(reversalLogRepo, atLeastOnce()).save(captor.capture());
        }

        @Test
        @DisplayName("逐道报工批次: 0 条报工但有已入账录入行 → PENDING 等审批, ⛔ 不是 no-op DONE")
        void processRowsOnly_createsPending_notNoOpDone() {
            ProductionBatch batch = new ProductionBatch();
            batch.setProductionPlanId("plan-001");
            setupPassingGuards(batch);
            when(reportRepo.findYieldReportsByBatch(FACTORY_ID, BATCH_ID)).thenReturn(Collections.emptyList());
            ProcessSheetRow row = new ProcessSheetRow();
            row.setId(90L);
            row.setFactoryId(FACTORY_ID);
            row.setBatchId(BATCH_ID);
            when(processSheetRowRepository.findByFactoryIdAndPlanId(FACTORY_ID, "plan-001"))
                    .thenReturn(List.of(row));
            when(reversalLogRepo.save(any())).thenAnswer(inv -> {
                ReportReversalLog l = inv.getArgument(0);
                l.setId(LOG_ID);
                return l;
            });
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.empty());

            ReportReversalLog result = service.submitReversal(FACTORY_ID, BATCH_ID, SUBMITTED_BY, "clerk");

            assertThat(result.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.PENDING);
            assertThat(result.getFastPath()).isFalse();
            // 审批前不动任何东西
            assertThat(row.getDeletedAt()).isNull();
            verify(processSheetRowRepository, never()).saveAll(any());
        }

        @Test
        @DisplayName("阳性对照: 0 条报工且没有录入行 → 仍是 no-op DONE")
        void noReportsNoRows_stillNoOpDone() {
            ProductionBatch batch = new ProductionBatch();
            batch.setProductionPlanId("plan-001");
            setupPassingGuards(batch);
            when(reportRepo.findYieldReportsByBatch(FACTORY_ID, BATCH_ID)).thenReturn(Collections.emptyList());
            when(processSheetRowRepository.findByFactoryIdAndPlanId(FACTORY_ID, "plan-001")).thenReturn(List.of());
            when(reversalLogRepo.save(any())).thenAnswer(inv -> {
                ReportReversalLog l = inv.getArgument(0);
                l.setId(LOG_ID);
                return l;
            });
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.empty());

            ReportReversalLog result = service.submitReversal(FACTORY_ID, BATCH_ID, SUBMITTED_BY, "empty");

            assertThat(result.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.DONE);
        }

        @Test
        @DisplayName("有报工数据 → 创建 PENDING 记录，不直接执行")
        void hasReports_createsPending_doesNotExecute() {
            ProductionBatch batch = new ProductionBatch();
            setupPassingGuards(batch);

            ProductionReport report = new ProductionReport();
            when(reportRepo.findYieldReportsByBatch(FACTORY_ID, BATCH_ID))
                    .thenReturn(List.of(report));

            ReportReversalLog saved = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .status(ReportReversalLog.ReversalStatus.PENDING)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.save(any())).thenReturn(saved);
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(saved));

            ReportReversalLog result = service.submitReversal(FACTORY_ID, BATCH_ID, SUBMITTED_BY, "with data");
            assertThat(result.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.PENDING);
        }

        @Test
        @DisplayName("BUG-GOLD-RERUN-FASTPATH: 快速撤回(本人+时间窗内有报工) → 真正执行撤回(软删报工), 不只置 DONE")
        void fastPathWithReports_actuallyExecutesReversal() {
            // 回归: 旧实现 fastPath 预置 status=DONE → executeReversal 幂等跳过 → 报工没软删/成本没清。
            // 此前测试只覆盖 noReports→DONE 和 hasReports→PENDING, 从未覆盖 fastPath-with-reports → bug 漏网。
            ProductionBatch batch = new ProductionBatch();
            setupPassingGuards(batch);

            // fast-path 资格: 本人提交 (workerId==submitter) + createdAt 在时间窗内 (now)
            ProductionReport report = ProductionReport.builder()
                    .id(900L)
                    .workerId(SUBMITTED_BY)
                    .createdAt(LocalDateTime.now())
                    .build();
            when(reportRepo.findYieldReportsByBatch(FACTORY_ID, BATCH_ID)).thenReturn(List.of(report));

            // saved log 携带 APPROVED (自动批准) + id → executeReversal findById 命中且 status!=DONE → 真正执行
            ReportReversalLog saved = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .status(ReportReversalLog.ReversalStatus.APPROVED)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .submittedBy(SUBMITTED_BY)
                    .build();
            when(reversalLogRepo.save(any())).thenReturn(saved);
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(saved));
            when(workProcessTaskRepository
                    .findByFactoryIdAndProductionBatchIdOrderByProcessOrderAsc(FACTORY_ID, BATCH_ID))
                    .thenReturn(Collections.emptyList());
            when(txnRepo.findByFactoryIdAndReportId(FACTORY_ID, 900L)).thenReturn(Collections.emptyList());

            service.submitReversal(FACTORY_ID, BATCH_ID, SUBMITTED_BY, "fast withdraw");

            // BUG 修复证明: executeReversal 真的跑了 → 报工被软删 (setDeletedAt + save)。
            // 旧 bug 下 reportRepo.save 永不被调用 (executeReversal 见 DONE 直接 return)。
            ArgumentCaptor<ProductionReport> repCaptor = ArgumentCaptor.forClass(ProductionReport.class);
            verify(reportRepo, atLeastOnce()).save(repCaptor.capture());
            assertThat(repCaptor.getValue().getDeletedAt()).isNotNull();
        }
    }

    // ==================== approveReversal / rejectReversal ====================

    @Nested
    @DisplayName("approveReversal / rejectReversal")
    class ApproveRejectReversal {

        @Test
        @DisplayName("submit/approve 外层入口必须有事务，内部 executeReversal self-invocation 才能原子执行")
        void reversalEntryPoints_areTransactional() throws NoSuchMethodException {
            assertThat(ReportReversalServiceImpl.class
                    .getMethod("submitReversal", String.class, Long.class, Long.class, String.class)
                    .getAnnotation(Transactional.class)).isNotNull();
            assertThat(ReportReversalServiceImpl.class
                    .getMethod("approveReversal", String.class, Long.class, Long.class)
                    .getAnnotation(Transactional.class)).isNotNull();
        }

        @Test
        @DisplayName("approve PENDING → 调用 executeReversal 并保存")
        void approve_pending_executesAndSaves() {
            ReportReversalLog pending = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .status(ReportReversalLog.ReversalStatus.PENDING)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(pending));

            // executeReversal internals
            when(reportRepo.findYieldReportsByBatch(FACTORY_ID, BATCH_ID))
                    .thenReturn(Collections.emptyList());
            when(reversalLogRepo.save(any())).thenReturn(pending);

            service.approveReversal(FACTORY_ID, LOG_ID, 99L);

            ArgumentCaptor<ReportReversalLog> captor = ArgumentCaptor.forClass(ReportReversalLog.class);
            verify(reversalLogRepo, atLeastOnce()).save(captor.capture());
            // At minimum the save from executeReversal marking DONE
        }

        @Test
        @DisplayName("approve APPROVED 半执行记录 → 保留原审批信息并恢复执行至 DONE")
        void approve_previouslyApproved_resumesExecution() {
            LocalDateTime originalApprovedAt = LocalDateTime.now().minusMinutes(2);
            ReportReversalLog approved = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .submittedBy(SUBMITTED_BY).approvedBy(88L).approvedAt(originalApprovedAt)
                    .status(ReportReversalLog.ReversalStatus.APPROVED)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(approved));
            when(reportRepo.findYieldReportsByBatch(FACTORY_ID, BATCH_ID))
                    .thenReturn(Collections.emptyList());
            when(reversalLogRepo.save(any())).thenReturn(approved);

            service.approveReversal(FACTORY_ID, LOG_ID, 99L);

            assertThat(approved.getApprovedBy()).isEqualTo(88L);
            assertThat(approved.getApprovedAt()).isEqualTo(originalApprovedAt);
            assertThat(approved.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.DONE);
            verify(reportRepo, times(2)).findYieldReportsByBatch(FACTORY_ID, BATCH_ID);
        }

        @Test
        @DisplayName("executeReversal → COMPLETED 任务复位 PENDING + 清 completedBy/completedAt + actualQuantity=null (撤回后可重报)")
        void executeReversal_resetsCompletedTasks() {
            ReportReversalLog pending = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .status(ReportReversalLog.ReversalStatus.PENDING)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(pending));
            when(reportRepo.findYieldReportsByBatch(FACTORY_ID, BATCH_ID))
                    .thenReturn(Collections.emptyList());
            when(reversalLogRepo.save(any())).thenReturn(pending);

            com.cretas.aims.entity.workprocess.WorkProcessTask completedTask =
                    new com.cretas.aims.entity.workprocess.WorkProcessTask();
            completedTask.setId(335L);
            completedTask.setFactoryId(FACTORY_ID);
            completedTask.setProductionBatchId(BATCH_ID);
            completedTask.setStatus(com.cretas.aims.entity.workprocess.WorkProcessTask.Status.COMPLETED);
            completedTask.setCompletedBy(7L);
            completedTask.setCompletedAt(java.time.LocalDateTime.now());
            completedTask.setActualQuantity(new BigDecimal("540"));

            com.cretas.aims.entity.workprocess.WorkProcessTask skippedTask =
                    new com.cretas.aims.entity.workprocess.WorkProcessTask();
            skippedTask.setId(336L);
            skippedTask.setFactoryId(FACTORY_ID);
            skippedTask.setProductionBatchId(BATCH_ID);
            skippedTask.setStatus(com.cretas.aims.entity.workprocess.WorkProcessTask.Status.SKIPPED);
            skippedTask.setActualQuantity(new BigDecimal("10"));
            when(workProcessTaskRepository
                    .findByFactoryIdAndProductionBatchIdOrderByProcessOrderAsc(FACTORY_ID, BATCH_ID))
                    .thenReturn(List.of(completedTask, skippedTask));

            service.executeReversal(LOG_ID, FACTORY_ID);

            // COMPLETED → PENDING, completedBy/completedAt 清空, actualQuantity 复位
            assertThat(completedTask.getStatus())
                    .isEqualTo(com.cretas.aims.entity.workprocess.WorkProcessTask.Status.PENDING);
            assertThat(completedTask.getCompletedBy()).isNull();
            assertThat(completedTask.getCompletedAt()).isNull();
            assertThat(completedTask.getActualQuantity()).isNull();
            // SKIPPED 独立决策不动状态, 但 actualQuantity 仍复位 (派生源已删)
            assertThat(skippedTask.getStatus())
                    .isEqualTo(com.cretas.aims.entity.workprocess.WorkProcessTask.Status.SKIPPED);
            assertThat(skippedTask.getActualQuantity()).isNull();
            verify(workProcessTaskRepository).saveAll(List.of(completedTask, skippedTask));
        }

        @Test
        @DisplayName("executeReversal → 本批逐道录入行软删, 同计划别的工序行不动 (Steve 2026-10-28「只撤这一道」)")
        void executeReversal_softDeletesProcessSheetRows() {
            ReportReversalLog pending = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .planId("plan-001")
                    .status(ReportReversalLog.ReversalStatus.APPROVED)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(pending));
            when(reportRepo.findYieldReportsByBatch(FACTORY_ID, BATCH_ID)).thenReturn(Collections.emptyList());
            when(reversalLogRepo.save(any())).thenReturn(pending);

            ProcessSheetRow row = new ProcessSheetRow();
            row.setId(89L);
            row.setFactoryId(FACTORY_ID);
            row.setBatchId(BATCH_ID);
            ProcessSheetRow upstreamRow = new ProcessSheetRow();
            upstreamRow.setId(90L);
            upstreamRow.setFactoryId(FACTORY_ID);
            upstreamRow.setBatchId(BATCH_ID - 1);
            when(processSheetRowRepository.findByFactoryIdAndPlanId(FACTORY_ID, "plan-001"))
                    .thenReturn(List.of(upstreamRow, row));

            service.executeReversal(LOG_ID, FACTORY_ID);

            assertThat(row.getDeletedAt()).isNotNull();
            // 🔴 原来上一道 (别的批次) 的行也一起删, 而它的报工和在制品还在 —— F006 撤回 #22 实测把
            //    第 1 道「修油」删成待报工。阴性对照: 别的批次的行一行不动。
            assertThat(upstreamRow.getDeletedAt()).as("上一道的行不属于被撤的批次").isNull();
            verify(processSheetRowRepository).saveAll(List.of(row));
            assertThat(pending.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.DONE);
        }

        @Test
        @DisplayName("approve non-PENDING → 409")
        void approve_nonPending_throws409() {
            ReportReversalLog done = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .status(ReportReversalLog.ReversalStatus.DONE)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(done));

            assertThatThrownBy(() -> service.approveReversal(FACTORY_ID, LOG_ID, 99L))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("只有待审批");
        }

        @Test
        @DisplayName("跨租户: 别厂调用方审批本厂撤回 → 403, 不写库 (R2 跨租户校验)")
        void approve_crossTenant_throws403_andDoesNotSave() {
            // 撤回日志属于 FACTORY_ID(F006), 调用方为 OTHER_FACTORY → 跨租户拒绝。
            ReportReversalLog pending = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .status(ReportReversalLog.ReversalStatus.PENDING)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(pending));

            assertThatThrownBy(() -> service.approveReversal("OTHER_FACTORY", LOG_ID, 99L))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo(403);
            verify(reversalLogRepo, never()).save(any());
        }

        @Test
        @DisplayName("跨租户: 别厂调用方驳回本厂撤回 → 403, 不写库 (R2 跨租户校验)")
        void reject_crossTenant_throws403_andDoesNotSave() {
            ReportReversalLog pending = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .status(ReportReversalLog.ReversalStatus.PENDING)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(pending));

            assertThatThrownBy(() -> service.rejectReversal("OTHER_FACTORY", LOG_ID, 99L, "越权驳回"))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo(403);
            verify(reversalLogRepo, never()).save(any());
        }

        @Test
        @DisplayName("reject PENDING → status=REJECTED 被保存")
        void reject_pending_savesRejected() {
            ReportReversalLog pending = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .status(ReportReversalLog.ReversalStatus.PENDING)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(pending));
            when(reversalLogRepo.save(any())).thenReturn(pending);

            service.rejectReversal(FACTORY_ID, LOG_ID, 99L, "不符合要求");

            ArgumentCaptor<ReportReversalLog> captor = ArgumentCaptor.forClass(ReportReversalLog.class);
            verify(reversalLogRepo).save(captor.capture());
            assertThat(captor.getValue().getStatus())
                    .isEqualTo(ReportReversalLog.ReversalStatus.REJECTED);
        }

        // ==================== W6 #27: 4 眼原则 (防自批) + 驳回通知 ====================

        @Test
        @DisplayName("W6 #27: 提交人自批 → 403 SELF_APPROVAL_FORBIDDEN (4 眼原则)")
        void approve_selfApproval_throws403() {
            ReportReversalLog pending = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .submittedBy(SUBMITTED_BY)
                    .status(ReportReversalLog.ReversalStatus.PENDING)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(pending));

            // 提交人 == 审批人 → 拒绝
            assertThatThrownBy(() -> service.approveReversal(FACTORY_ID, LOG_ID, SUBMITTED_BY))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("审批人不能与提交人相同");

            // 自批被拦 → 不应改状态/不执行撤回
            verify(reversalLogRepo, never()).save(any());
            verify(reportRepo, never()).findYieldReportsByBatch(anyString(), anyLong());
        }

        @Test
        @DisplayName("W6 #27: 他人审批 (审批人 ≠ 提交人) → 放行执行撤回")
        void approve_byOtherUser_succeeds() {
            ReportReversalLog pending = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .submittedBy(SUBMITTED_BY)
                    .status(ReportReversalLog.ReversalStatus.PENDING)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(pending));
            when(reportRepo.findYieldReportsByBatch(FACTORY_ID, BATCH_ID))
                    .thenReturn(Collections.emptyList());
            when(reversalLogRepo.save(any())).thenReturn(pending);

            // 主管 (id=99) ≠ 提交人 (id=7) → 放行
            service.approveReversal(FACTORY_ID, LOG_ID, 99L);

            verify(reversalLogRepo, atLeastOnce()).save(any());
            // executeReversal 被触发 (查询报工)
            verify(reportRepo, times(2)).findYieldReportsByBatch(FACTORY_ID, BATCH_ID);
        }

        @Test
        @DisplayName("W6 #27: 驳回 (审批人 ≠ 申请人) → 通知申请人")
        void reject_byOtherUser_notifiesApplicant() {
            ReportReversalLog pending = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .submittedBy(SUBMITTED_BY)
                    .status(ReportReversalLog.ReversalStatus.PENDING)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(pending));
            when(reversalLogRepo.save(any())).thenReturn(pending);

            service.rejectReversal(FACTORY_ID, LOG_ID, 99L, "成品已部分出库, 无法撤回");

            // 申请人 (SUBMITTED_BY=7) 收到通知, 内容含驳回原因
            verify(notificationService).sendNotification(
                    eq(FACTORY_ID),
                    eq(SUBMITTED_BY),
                    contains("驳回"),
                    contains("成品已部分出库"),
                    eq(com.cretas.aims.entity.enums.NotificationType.WARNING),
                    eq("REVERSAL"),
                    eq(String.valueOf(LOG_ID)));
        }

        @Test
        @DisplayName("W6 #27: 驳回 (审批人 == 申请人, 自撤) → 不发通知 (避免自噪声)")
        void reject_selfReject_skipsNotification() {
            ReportReversalLog pending = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .submittedBy(SUBMITTED_BY)
                    .status(ReportReversalLog.ReversalStatus.PENDING)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(pending));
            when(reversalLogRepo.save(any())).thenReturn(pending);

            // 申请人自己驳回 (approvedBy == submittedBy)
            service.rejectReversal(FACTORY_ID, LOG_ID, SUBMITTED_BY, "自行撤销申请");

            verify(notificationService, never()).sendNotification(
                    anyString(), anyLong(), anyString(), anyString(), any(), anyString(), anyString());
        }

        @Test
        @DisplayName("W6 #27: 驳回通知发送失败 → fail-soft, 不影响驳回结果")
        void reject_notificationFails_stillRejects() {
            ReportReversalLog pending = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .submittedBy(SUBMITTED_BY)
                    .status(ReportReversalLog.ReversalStatus.PENDING)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(pending));
            when(reversalLogRepo.save(any())).thenReturn(pending);
            when(notificationService.sendNotification(
                    anyString(), anyLong(), anyString(), anyString(), any(), anyString(), anyString()))
                    .thenThrow(new RuntimeException("通知渠道不可用"));

            // 通知抛异常不应冒泡 → 驳回成功
            service.rejectReversal(FACTORY_ID, LOG_ID, 99L, "测试");

            ArgumentCaptor<ReportReversalLog> captor = ArgumentCaptor.forClass(ReportReversalLog.class);
            verify(reversalLogRepo).save(captor.capture());
            assertThat(captor.getValue().getStatus())
                    .isEqualTo(ReportReversalLog.ReversalStatus.REJECTED);
        }
    }

    // ==================== listReversals ====================

    @Nested
    @DisplayName("listReversals")
    class ListReversals {

        @Test
        @DisplayName("status=null → 调用无状态查询方法返回全部")
        void nullStatus_returnsAll() {
            List<ReportReversalLog> all = List.of(new ReportReversalLog());
            when(reversalLogRepo.findByFactoryIdAndDeletedAtIsNullOrderByCreatedAtDesc(FACTORY_ID))
                    .thenReturn(all);

            List<ReportReversalLog> result = service.listReversals(FACTORY_ID, null);
            assertThat(result).hasSize(1);
            verify(reversalLogRepo).findByFactoryIdAndDeletedAtIsNullOrderByCreatedAtDesc(FACTORY_ID);
            verify(reversalLogRepo, never())
                    .findByFactoryIdAndStatusAndDeletedAtIsNullOrderByCreatedAtDesc(anyString(), any());
        }

        @Test
        @DisplayName("status=PENDING → 调用状态过滤查询方法")
        void pendingStatus_callsStatusFilter() {
            List<ReportReversalLog> pending = List.of(new ReportReversalLog());
            when(reversalLogRepo.findByFactoryIdAndStatusAndDeletedAtIsNullOrderByCreatedAtDesc(
                    eq(FACTORY_ID), eq(ReportReversalLog.ReversalStatus.PENDING)))
                    .thenReturn(pending);

            List<ReportReversalLog> result = service.listReversals(FACTORY_ID, "PENDING");
            assertThat(result).hasSize(1);
        }

        @Test
        @DisplayName("status=pending (小写) → 大写转换后正常工作")
        void lowercaseStatus_normalized() {
            when(reversalLogRepo.findByFactoryIdAndStatusAndDeletedAtIsNullOrderByCreatedAtDesc(
                    eq(FACTORY_ID), eq(ReportReversalLog.ReversalStatus.PENDING)))
                    .thenReturn(List.of());

            List<ReportReversalLog> result = service.listReversals(FACTORY_ID, "pending");
            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("status=INVALID_STATUS → 400 异常")
        void invalidStatus_throws400() {
            assertThatThrownBy(() -> service.listReversals(FACTORY_ID, "INVALID_STATUS"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("无效的状态值");
        }
    }

    // ==================== SP12 快速撤回通道 (resolveFastPathDeniedReason) ====================

    /**
     * SP12 快速撤回辅助方法单元测试。
     * 直接测试 package-visible 的 resolveFastPathDeniedReason, 覆盖所有边界条件。
     *
     * <p>核心安全原则验证:
     * <ul>
     *   <li>G1/G2 守卫 (下游消费/成品出货) 不在此方法内 — 调用前已通过守卫</li>
     *   <li>快速通道仅免"审批人"环节, 不免安全守卫</li>
     *   <li>三条件全满足才 null (放行): 本人 + workerId一致 + 5min 窗口内</li>
     * </ul>
     *
     * @since SP12 (fix/w7-reversal-fastpath)
     */
    @Nested
    @DisplayName("SP12: resolveFastPathDeniedReason — 快速撤回资格判断")
    class ResolveFastPathDeniedReason {

        /** 构建一个刚刚提交 (n 分钟前) 的报工记录，workerId = submitter */
        private ProductionReport reportBySubmitter(int minutesAgo) {
            ProductionReport r = new ProductionReport();
            r.setWorkerId(SUBMITTED_BY);
            r.setCreatedAt(LocalDateTime.now().minusMinutes(minutesAgo));
            return r;
        }

        /** 构建一个由其他操作员提交的报工记录 */
        private ProductionReport reportByOther(int minutesAgo) {
            ProductionReport r = new ProductionReport();
            r.setWorkerId(999L); // 不是 SUBMITTED_BY
            r.setCreatedAt(LocalDateTime.now().minusMinutes(minutesAgo));
            return r;
        }

        @Test
        @DisplayName("本人 + 窗口内 (1 min) + workerId 一致 → null (快速撤回放行)")
        void selfSubmitter_withinWindow_sameWorker_returnsNull() {
            ProductionReport r = reportBySubmitter(1);
            String result = service.resolveFastPathDeniedReason(SUBMITTED_BY, List.of(r));
            assertThat(result).isNull(); // 快速撤回放行
        }

        @Test
        @DisplayName("本人 + 窗口边界 (5 min) → null (放行, 窗口内含边界)")
        void selfSubmitter_atWindowBoundary_returnsNull() {
            // 4 min 59s ago ≈ 4 minutes by Duration.toMinutes()，仍在窗口内
            ProductionReport r = reportBySubmitter(4);
            r.setCreatedAt(LocalDateTime.now().minusSeconds(270)); // 4.5min < 5min
            String result = service.resolveFastPathDeniedReason(SUBMITTED_BY, List.of(r));
            assertThat(result).isNull();
        }

        @Test
        @DisplayName("本人 + 超时 (6 min) → 非 null (退回审批, 含超时原因)")
        void selfSubmitter_overtime_returnsReason() {
            ProductionReport r = reportBySubmitter(6);
            String result = service.resolveFastPathDeniedReason(SUBMITTED_BY, List.of(r));
            assertThat(result).isNotNull();
            assertThat(result).contains("超出快速撤回时限");
            assertThat(result).contains("需要主管审批");
        }

        @Test
        @DisplayName("其他操作员的报工 + 窗口内 → 非 null (退回审批, 含他人操作员原因)")
        void otherWorker_withinWindow_returnsReason() {
            ProductionReport r = reportByOther(1);
            String result = service.resolveFastPathDeniedReason(SUBMITTED_BY, List.of(r));
            assertThat(result).isNotNull();
            assertThat(result).contains("其他操作员");
        }

        @Test
        @DisplayName("混合报工 (部分本人部分他人) + 窗口内 → 非 null (退回审批)")
        void mixedWorkers_withinWindow_returnsReason() {
            ProductionReport myReport = reportBySubmitter(1);
            ProductionReport otherReport = reportByOther(2);
            String result = service.resolveFastPathDeniedReason(
                    SUBMITTED_BY, List.of(myReport, otherReport));
            assertThat(result).isNotNull();
            assertThat(result).contains("其他操作员");
        }

        @Test
        @DisplayName("本人 + 窗口内 + 多笔报工 (最新在窗口内) → null (放行)")
        void multipleReports_latestInWindow_returnsNull() {
            // 最新报工 1 min 前, 旧报工 30 min 前 (都是本人)
            ProductionReport older = reportBySubmitter(30);
            ProductionReport newer = reportBySubmitter(1);
            String result = service.resolveFastPathDeniedReason(
                    SUBMITTED_BY, List.of(older, newer));
            // 最新报工时间 = 1min 前，在窗口内 → 放行
            assertThat(result).isNull();
        }

        @Test
        @DisplayName("本人 + 多笔报工 (最新超时) → 非 null (退回审批)")
        void multipleReports_latestOvertime_returnsReason() {
            // 最新报工 10 min 前 (都是本人)
            ProductionReport older = reportBySubmitter(30);
            ProductionReport newer = reportBySubmitter(10);
            String result = service.resolveFastPathDeniedReason(
                    SUBMITTED_BY, List.of(older, newer));
            assertThat(result).isNotNull();
            assertThat(result).contains("超出快速撤回时限");
        }

        @Test
        @DisplayName("submittedBy=null → 非 null (退回审批, 提交人未知)")
        void nullSubmitter_returnsReason() {
            ProductionReport r = reportBySubmitter(1);
            String result = service.resolveFastPathDeniedReason(null, List.of(r));
            assertThat(result).isNotNull();
            assertThat(result).contains("提交人未知");
        }

        @Test
        @DisplayName("报工 createdAt=null → 非 null (保守退回审批)")
        void nullCreatedAt_returnsReason() {
            ProductionReport r = new ProductionReport();
            r.setWorkerId(SUBMITTED_BY);
            r.setCreatedAt(null); // 无时间信息
            String result = service.resolveFastPathDeniedReason(SUBMITTED_BY, List.of(r));
            assertThat(result).isNotNull();
            assertThat(result).contains("报工时间信息缺失");
        }
    }

    // ==================== SP12: submitReversal 快速撤回集成路径 ====================

    @Nested
    @DisplayName("SP12: submitReversal — 快速撤回集成路径")
    class SubmitReversalFastPathIntegration {

        private void setupPassingGuards(ProductionBatch batch) {
            when(txnRepo.existsDownstreamConsumed(anyString(), anyString())).thenReturn(false);
            when(batchRepo.findByIdAndFactoryId(BATCH_ID, FACTORY_ID)).thenReturn(Optional.of(batch));
            when(fgbRepo.existsShippedByFactoryIdAndProductionPlanId(anyString(), anyString()))
                    .thenReturn(false);
            when(reversalLogRepo.findByBatchIdAndReversalScopeAndDeletedAtIsNull(any(), any()))
                    .thenReturn(Optional.empty());
        }

        @Test
        @DisplayName("SP12: 本人+无消费+窗口内 → fastPath=true 自动批准(首存 APPROVED) + 真正执行撤回(软删报工)")
        void fastPath_selfWithinWindow_createsDone() {
            ProductionBatch batch = new ProductionBatch();
            setupPassingGuards(batch);

            // 报工: 本人提交, 1 min 前
            ProductionReport report = new ProductionReport();
            report.setId(7001L);
            report.setFactoryId(FACTORY_ID);
            report.setBatchId(BATCH_ID);
            report.setWorkerId(SUBMITTED_BY);
            report.setCreatedAt(LocalDateTime.now().minusMinutes(1));
            when(reportRepo.findYieldReportsByBatch(FACTORY_ID, BATCH_ID))
                    .thenReturn(List.of(report));

            // BUG-GOLD-RERUN-FASTPATH 修复: 首存 APPROVED (非 DONE), 让 executeReversal 真正执行后再置 DONE。
            ReportReversalLog saved = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .status(ReportReversalLog.ReversalStatus.APPROVED)
                    .fastPath(true)
                    .submittedBy(SUBMITTED_BY)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.save(any())).thenReturn(saved);
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(saved));

            service.submitReversal(FACTORY_ID, BATCH_ID, SUBMITTED_BY, "误填");

            // 首存: fastPath=true + status=APPROVED (自动批准, 待 executeReversal 执行)
            ArgumentCaptor<ReportReversalLog> captor = ArgumentCaptor.forClass(ReportReversalLog.class);
            verify(reversalLogRepo, atLeastOnce()).save(captor.capture());
            ReportReversalLog firstSave = captor.getAllValues().get(0);
            assertThat(firstSave.getFastPath()).isTrue();
            assertThat(firstSave.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.APPROVED);
            // 执行证明: executeReversal 真跑了 → 报工被软删 (旧 bug 预置 DONE → executeReversal 跳过, 报工不会 save)
            verify(reportRepo, atLeastOnce()).save(any(ProductionReport.class));
        }

        @Test
        @DisplayName("SP12: 超时报工 → status=PENDING + fastPath=false (退回审批，附诚实提示)")
        void fastPath_overtime_createsPending_withHint() {
            ProductionBatch batch = new ProductionBatch();
            setupPassingGuards(batch);

            // 报工: 本人提交, 10 min 前 (超窗口)
            ProductionReport report = new ProductionReport();
            report.setWorkerId(SUBMITTED_BY);
            report.setCreatedAt(LocalDateTime.now().minusMinutes(10));
            when(reportRepo.findYieldReportsByBatch(FACTORY_ID, BATCH_ID))
                    .thenReturn(List.of(report));

            ReportReversalLog saved = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .status(ReportReversalLog.ReversalStatus.PENDING)
                    .fastPath(false)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.save(any())).thenReturn(saved);
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(saved));

            service.submitReversal(FACTORY_ID, BATCH_ID, SUBMITTED_BY, "填错了");

            // 验证: fastPath=false, status=PENDING
            ArgumentCaptor<ReportReversalLog> captor = ArgumentCaptor.forClass(ReportReversalLog.class);
            verify(reversalLogRepo, atLeastOnce()).save(captor.capture());
            ReportReversalLog capturedLog = captor.getAllValues().get(0);
            assertThat(capturedLog.getFastPath()).isFalse();
            assertThat(capturedLog.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.PENDING);
            // reason 字段包含诚实提示 (需审批原因)
            assertThat(capturedLog.getReason()).contains("需审批原因");
            assertThat(capturedLog.getReason()).contains("超出快速撤回时限");
        }

        @Test
        @DisplayName("SP12: 他人报工 + 窗口内 → status=PENDING + fastPath=false (退回审批)")
        void fastPath_otherWorker_createsPending() {
            ProductionBatch batch = new ProductionBatch();
            setupPassingGuards(batch);

            // 报工: 他人操作员, 1 min 前
            ProductionReport report = new ProductionReport();
            report.setWorkerId(999L); // 不是 SUBMITTED_BY
            report.setCreatedAt(LocalDateTime.now().minusMinutes(1));
            when(reportRepo.findYieldReportsByBatch(FACTORY_ID, BATCH_ID))
                    .thenReturn(List.of(report));

            ReportReversalLog saved = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .status(ReportReversalLog.ReversalStatus.PENDING)
                    .fastPath(false)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.save(any())).thenReturn(saved);
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(saved));

            service.submitReversal(FACTORY_ID, BATCH_ID, SUBMITTED_BY, "测试");

            ArgumentCaptor<ReportReversalLog> captor = ArgumentCaptor.forClass(ReportReversalLog.class);
            verify(reversalLogRepo, atLeastOnce()).save(captor.capture());
            ReportReversalLog capturedLog = captor.getAllValues().get(0);
            assertThat(capturedLog.getFastPath()).isFalse();
            assertThat(capturedLog.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.PENDING);
        }

        @Test
        @DisplayName("SP12: G1 下游消费存在 → 409 (快速撤回绝不绕过 G1 安全守卫)")
        void fastPath_doesNotBypassG1Guard() {
            // G1 拦截: 有下游消费
            when(txnRepo.existsDownstreamConsumed(FACTORY_ID, String.valueOf(BATCH_ID)))
                    .thenReturn(true);

            // 即使是本人+窗口内的报工，G1 也必须拦截
            assertThatThrownBy(() -> service.submitReversal(FACTORY_ID, BATCH_ID, SUBMITTED_BY, "误填"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("已被下道工序领用");

            // 不应创建任何 log
            verify(reversalLogRepo, never()).save(any());
        }

        @Test
        @DisplayName("SP12: G2 成品已出货 → 409 (快速撤回绝不绕过 G2 安全守卫)")
        void fastPath_doesNotBypassG2Guard() {
            when(txnRepo.existsDownstreamConsumed(anyString(), anyString())).thenReturn(false);
            ProductionBatch batch = new ProductionBatch();
            batch.setProductionPlanId("plan-001");
            when(batchRepo.findByIdAndFactoryId(BATCH_ID, FACTORY_ID)).thenReturn(Optional.of(batch));
            when(fgbRepo.existsShippedByFactoryIdAndProductionPlanId(FACTORY_ID, "plan-001"))
                    .thenReturn(true);

            assertThatThrownBy(() -> service.submitReversal(FACTORY_ID, BATCH_ID, SUBMITTED_BY, "误填"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("已出货");

            verify(reversalLogRepo, never()).save(any());
        }
    }
    // ==================== 纪律排查 B1: 工厂级「允许本人审批」开关 ====================

    @Nested
    @DisplayName("B1 允许本人审批开关 — 报工撤回")
    class SelfApprovalSwitch {

        private final com.cretas.aims.repository.FactorySettingsRepository settingsRepo =
                mock(com.cretas.aims.repository.FactorySettingsRepository.class);

        private ReportReversalLog pendingBySubmitter() {
            ReportReversalLog pending = ReportReversalLog.builder()
                    .id(LOG_ID).factoryId(FACTORY_ID).batchId(BATCH_ID)
                    .submittedBy(SUBMITTED_BY)
                    .status(ReportReversalLog.ReversalStatus.PENDING)
                    .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                    .build();
            when(reversalLogRepo.findById(LOG_ID)).thenReturn(Optional.of(pending));
            when(reportRepo.findYieldReportsByBatch(FACTORY_ID, BATCH_ID)).thenReturn(Collections.emptyList());
            when(reversalLogRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            return pending;
        }

        private void switchIs(Boolean value) {
            when(settingsRepo.findAllowSelfApprovalByFactoryId(FACTORY_ID)).thenReturn(value);
            ReflectionTestUtils.setField(service, "selfApprovalGate",
                    new com.cretas.aims.service.workflow.FactorySelfApprovalGate(settingsRepo));
        }

        @Test
        @DisplayName("开关关 + 本人审批 (带原因也不行) → 403 SELF_APPROVAL_FORBIDDEN, 一行不写")
        void switchOff_selfApproval_stillForbidden() {
            pendingBySubmitter();
            switchIs(false);

            assertThatThrownBy(() -> service.approveReversal(FACTORY_ID, LOG_ID, SUBMITTED_BY, "只有我一个人"))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(e -> {
                        assertThat(((BusinessException) e).getCode()).isEqualTo(403);
                        assertThat(((BusinessException) e).getErrorCode()).isEqualTo("SELF_APPROVAL_FORBIDDEN");
                    });
            verify(reversalLogRepo, never()).save(any());
            verify(reportRepo, never()).findYieldReportsByBatch(anyString(), anyLong());
        }

        @Test
        @DisplayName("没有 settings 行 (读到 null) → 按关处理, 本人审批照样被拦")
        void switchMissing_treatedAsOff() {
            pendingBySubmitter();
            switchIs(null);

            assertThatThrownBy(() -> service.approveReversal(FACTORY_ID, LOG_ID, SUBMITTED_BY, "只有我一个人"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("审批人不能与提交人相同");
            verify(reversalLogRepo, never()).save(any());
        }

        @Test
        @DisplayName("开关开 + 填了原因 → 放行执行, 撤回记录标本人审批并保存原因")
        void switchOn_withReason_selfApprovedAndTraced() {
            ReportReversalLog pending = pendingBySubmitter();
            switchIs(true);

            service.approveReversal(FACTORY_ID, LOG_ID, SUBMITTED_BY, "  本厂只有我一个主管  ");

            assertThat(pending.isSelfApproved()).isTrue();
            assertThat(pending.getSelfApprovalReason()).isEqualTo("本厂只有我一个主管");
            assertThat(pending.getApprovedBy()).isEqualTo(SUBMITTED_BY);
            verify(reversalLogRepo, atLeastOnce()).save(pending);
            verify(reportRepo, times(2)).findYieldReportsByBatch(FACTORY_ID, BATCH_ID);
        }

        @Test
        @DisplayName("开关开 + 没填原因 → 422 SELF_APPROVAL_REASON_REQUIRED, 一行不写")
        void switchOn_withoutReason_rejected() {
            pendingBySubmitter();
            switchIs(true);

            assertThatThrownBy(() -> service.approveReversal(FACTORY_ID, LOG_ID, SUBMITTED_BY, "   "))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(e -> {
                        assertThat(((BusinessException) e).getCode()).isEqualTo(422);
                        assertThat(((BusinessException) e).getErrorCode())
                                .isEqualTo(com.cretas.aims.service.workflow.FactorySelfApprovalGate.REASON_REQUIRED);
                    });
            verify(reversalLogRepo, never()).save(any());
        }

        @Test
        @DisplayName("阴性对照: 开关开 + 他人审批 → 不标本人审批, 不要求原因")
        void switchOn_otherApprover_notMarked() {
            ReportReversalLog pending = pendingBySubmitter();
            switchIs(true);

            service.approveReversal(FACTORY_ID, LOG_ID, 99L, null);

            assertThat(pending.isSelfApproved()).isFalse();
            assertThat(pending.getSelfApprovalReason()).isNull();
        }
    }
}

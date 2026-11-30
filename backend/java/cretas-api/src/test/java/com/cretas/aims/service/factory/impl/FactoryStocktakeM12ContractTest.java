package com.cretas.aims.service.factory.impl;

import com.cretas.aims.dto.factory.CreateStocktakeRequest;
import com.cretas.aims.dto.factory.StocktakeDTO;
import com.cretas.aims.dto.factory.StocktakeItemUpdateDTO;
import com.cretas.aims.dto.factory.StocktakeRecountRequest;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.factory.FactoryStocktake;
import com.cretas.aims.entity.factory.FactoryStocktakeItem;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.MaterialBatchAdjustmentRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.factory.FactoryStocktakeItemRepository;
import com.cretas.aims.repository.factory.FactoryStocktakeRepository;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.voucher.VoucherService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("M12 stocktake cutoff, evidence and two-step apply contract")
class FactoryStocktakeM12ContractTest {

    @Mock private FactoryStocktakeRepository stocktakeRepo;
    @Mock private FactoryStocktakeItemRepository stocktakeItemRepo;
    @Mock private MaterialBatchRepository materialBatchRepo;
    @Mock private MaterialBatchAdjustmentRepository adjustmentRepo;
    @Mock private ProductTypeRepository productTypeRepo;
    @Mock private RawMaterialTypeRepository rawMaterialTypeRepo;
    @Mock private MaterialConsumptionRepository materialConsumptionRepo;
    @Mock private InventoryLowStockEventPublisher lowStockPublisher;
    @Mock private VoucherService voucherService;
    @InjectMocks private FactoryStocktakeServiceImpl service;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "monthEndThreshold", 1);
        ReflectionTestUtils.setField(service, "inventoryLowStockEventPublisher", lowStockPublisher);
        ReflectionTestUtils.setField(service, "voucherService", voucherService);
    }

    @Test
    @DisplayName("server authors cutoff/end/period and ignores a forged client period")
    void initiateAuthorsImmutableCutoffAndPeriod() {
        CreateStocktakeRequest request = new CreateStocktakeRequest();
        request.setWarehouseId("WH-LOG");
        request.setPeriodMonth("1999-01");
        request.setReconciliationPreset("LAST_7_DAYS");
        when(stocktakeRepo.findActiveStocktakesForWarehouseAndMonth(anyString(), anyString(), anyString())).thenReturn(List.of());
        when(materialBatchRepo.findByFactoryIdAndWarehouseId("F006", "WH-LOG")).thenReturn(List.of());
        when(stocktakeRepo.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        LocalDateTime before = LocalDateTime.now().minusSeconds(1);
        service.initiate("F006", request, 1309L);
        LocalDateTime after = LocalDateTime.now().plusSeconds(1);

        ArgumentCaptor<FactoryStocktake> captor = ArgumentCaptor.forClass(FactoryStocktake.class);
        verify(stocktakeRepo).save(captor.capture());
        FactoryStocktake saved = captor.getValue();
        assertThat(saved.getInventoryCutoffAt()).isBetween(before, after);
        assertThat(saved.getReconciliationEndAt()).isEqualTo(saved.getInventoryCutoffAt());
        assertThat(saved.getReconciliationStartAt()).isEqualTo(saved.getInventoryCutoffAt().minusDays(7));
        assertThat(saved.getPeriodMonth()).isEqualTo(YearMonth.from(saved.getInventoryCutoffAt()).toString());
        assertThat(saved.getPeriodMonth()).isNotEqualTo("1999-01");
    }

    @Test
    @DisplayName("zero difference self confirmation stays APPROVED until a separate APPLIED action")
    void zeroDifferenceKeepsApprovalAndApplySeparateWithoutInventoryWrite() {
        FactoryStocktake stocktake = stocktake(FactoryStocktake.Status.PENDING_APPROVAL, BigDecimal.TEN, BigDecimal.TEN);
        stocktake.setInitiatedBy(1309L);
        stocktake.setCountedBy(1309L);
        stocktake.setVersion(4L);
        when(stocktakeRepo.findByIdAndFactoryIdForUpdate(stocktake.getId(), "F006")).thenReturn(Optional.of(stocktake));
        when(stocktakeRepo.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        service.approve(stocktake.getId(), "F006", 1309L, "factory_super_admin", 4L);

        assertThat(stocktake.getStatus()).isEqualTo(FactoryStocktake.Status.APPROVED);
        assertThat(stocktake.isSelfConfirmedZeroDifference()).isTrue();
        assertThat(stocktake.getAppliedAt()).isNull();

        MaterialBatch batch = identityBatch(stocktake.getItems().get(0));
        when(materialBatchRepo.findByIdAndFactoryId(batch.getId(), "F006")).thenReturn(Optional.of(batch));
        service.apply(stocktake.getId(), "F006", 1309L, 4L);

        assertThat(stocktake.getStatus()).isEqualTo(FactoryStocktake.Status.APPLIED);
        assertThat(stocktake.getAppliedBy()).isEqualTo(1309L);
        verify(adjustmentRepo, never()).save(any());
        verify(materialBatchRepo, never()).save(any());
        verify(voucherService, never()).createManual(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("non-zero maker approval is rejected under lock and writes no approval state")
    void nonZeroDifferenceRejectsSelfApproval() {
        FactoryStocktake stocktake = stocktake(FactoryStocktake.Status.PENDING_APPROVAL, BigDecimal.TEN, new BigDecimal("9"));
        stocktake.setInitiatedBy(1200L);
        stocktake.setCountedBy(1201L);
        stocktake.setSubmittedBy(1309L);
        stocktake.setVersion(2L);
        when(stocktakeRepo.findByIdAndFactoryIdForUpdate(stocktake.getId(), "F006")).thenReturn(Optional.of(stocktake));

        assertThatThrownBy(() -> service.approve(stocktake.getId(), "F006", 1309L, "factory_super_admin", 2L))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getErrorCode())
                        .isEqualTo("STOCKTAKE_SELF_APPROVAL_FORBIDDEN"));
        assertThat(stocktake.getStatus()).isEqualTo(FactoryStocktake.Status.PENDING_APPROVAL);
        verify(stocktakeRepo, never()).save(any());
    }

    @Test
    @DisplayName("stale approval version fails before state mutation")
    void staleVersionFailsClosed() {
        FactoryStocktake stocktake = stocktake(FactoryStocktake.Status.PENDING_APPROVAL, BigDecimal.TEN, BigDecimal.TEN);
        stocktake.setVersion(7L);
        when(stocktakeRepo.findByIdAndFactoryIdForUpdate(stocktake.getId(), "F006")).thenReturn(Optional.of(stocktake));

        assertThatThrownBy(() -> service.approve(stocktake.getId(), "F006", 2000L, "finance_manager", 6L))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getErrorCode())
                        .isEqualTo("STALE_STOCKTAKE_VERSION"));
        verify(stocktakeRepo, never()).save(any());
    }

    @Test
    @DisplayName("pending approval evidence is immutable and cannot bypass re-approval")
    void pendingApprovalCountEvidenceIsLocked() {
        FactoryStocktake stocktake = stocktake(
                FactoryStocktake.Status.PENDING_APPROVAL, BigDecimal.TEN, BigDecimal.TEN);
        when(stocktakeRepo.findByIdAndFactoryIdForUpdate(stocktake.getId(), "F006"))
                .thenReturn(Optional.of(stocktake));
        StocktakeItemUpdateDTO update = new StocktakeItemUpdateDTO();
        update.setItemId(stocktake.getItems().get(0).getId());
        update.setActualQty(new BigDecimal("9"));

        assertThatThrownBy(() -> service.updateItems(
                stocktake.getId(), "F006", List.of(update), 1309L))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getErrorCode())
                        .isEqualTo("STOCKTAKE_COUNT_EVIDENCE_LOCKED"));
        assertThat(stocktake.getItems().get(0).getActualQty()).isEqualByComparingTo("10");
        verify(stocktakeRepo, never()).save(any());
    }

    @Test
    @DisplayName("editing a rejected task explicitly begins a new counting and approval cycle")
    void rejectedTaskReturnsToCountingBeforeEvidenceChanges() {
        FactoryStocktake stocktake = stocktake(
                FactoryStocktake.Status.REJECTED, BigDecimal.TEN, BigDecimal.TEN);
        stocktake.setSubmittedBy(1309L);
        stocktake.setSubmittedAt(LocalDateTime.now().minusMinutes(5));
        stocktake.setApprovedBy(2000L);
        stocktake.setApprovedAt(LocalDateTime.now().minusMinutes(1));
        stocktake.setRejectReason("recount");
        when(stocktakeRepo.findByIdAndFactoryIdForUpdate(stocktake.getId(), "F006"))
                .thenReturn(Optional.of(stocktake));
        when(stocktakeRepo.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        StocktakeItemUpdateDTO update = new StocktakeItemUpdateDTO();
        update.setItemId(stocktake.getItems().get(0).getId());
        update.setActualQty(new BigDecimal("9"));

        service.updateItems(stocktake.getId(), "F006", List.of(update), 1309L);

        assertThat(stocktake.getStatus()).isEqualTo(FactoryStocktake.Status.COUNTING);
        assertThat(stocktake.getItems().get(0).getDifferenceQty()).isEqualByComparingTo("-1");
        assertThat(stocktake.getSubmittedAt()).isNull();
        assertThat(stocktake.getApprovedAt()).isNull();
        assertThat(stocktake.getRejectReason()).isNull();
    }

    @Test
    @DisplayName("drift recovery preserves approved evidence and creates a fresh snapshot task")
    void approvedDriftRecoveryPreservesEvidenceAndCreatesFreshTask() {
        FactoryStocktake source = stocktake(
                FactoryStocktake.Status.APPROVED, BigDecimal.TEN, new BigDecimal("11"));
        source.setVersion(4L);
        source.setInitiatedBy(1200L);
        source.setSubmittedBy(1201L);
        source.setSubmittedAt(LocalDateTime.now().minusMinutes(3));
        source.setApprovedBy(1309L);
        source.setApprovedAt(LocalDateTime.now().minusMinutes(2));
        source.setWorkflowInstanceId("oa-1");
        source.setNotes("approved evidence");
        MaterialBatch batch = identityBatch(source.getItems().get(0));
        batch.setReceiptQuantity(new BigDecimal("12"));
        batch.setUsedQuantity(BigDecimal.ZERO);

        StocktakeRecountRequest request = new StocktakeRecountRequest();
        request.setExpectedVersion(4L);
        request.setReason("transfer moved stock after count");
        when(stocktakeRepo.findByIdAndFactoryIdForUpdate(source.getId(), "F006"))
                .thenReturn(Optional.of(source));
        when(materialBatchRepo.findByIdAndFactoryIdForUpdate("BATCH-001", "F006"))
                .thenReturn(Optional.of(batch));
        when(materialBatchRepo.findByFactoryIdAndWarehouseId("F006", "WH-LOG"))
                .thenReturn(List.of(batch));
        when(materialConsumptionRepo.sumUnsettledConsumptionGroupedByBatch(anyString(), anyList()))
                .thenReturn(List.of());
        when(stocktakeRepo.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        StocktakeDTO result = service.recountAfterDrift(
                source.getId(), "F006", request, 1400L, "warehouse_manager");

        assertThat(source.getStatus()).isEqualTo(FactoryStocktake.Status.RECOUNT_REQUIRED);
        assertThat(source.getSubmittedBy()).isEqualTo(1201L);
        assertThat(source.getApprovedBy()).isEqualTo(1309L);
        assertThat(source.getWorkflowInstanceId()).isEqualTo("oa-1");
        assertThat(source.getNotes()).isEqualTo("approved evidence");
        assertThat(source.getRecountRequestedBy()).isEqualTo(1400L);
        assertThat(source.getRecountReason()).isEqualTo("transfer moved stock after count");
        assertThat(source.getRecountSourceVersion()).isEqualTo(4L);
        assertThat(source.getRecountStocktakeId()).isEqualTo(result.getId());
        assertThat(result.getStatus()).isEqualTo(FactoryStocktake.Status.INITIATED.name());
        assertThat(result.getRecountSourceStocktakeId()).isEqualTo(source.getId());
        assertThat(result.getItems()).hasSize(1);
        assertThat(result.getItems().get(0).getSystemQty()).isEqualByComparingTo("12");
        assertThat(result.getItems().get(0).getActualQty()).isNull();
        verify(adjustmentRepo, never()).save(any());
        verify(materialBatchRepo, never()).save(any());
    }

    // ==================== 纪律排查 B2: 工厂级「允许本人审批」开关 (OA 审批路径 = 现网唯一入口) ====================

    private static final String INSTANCE_ID = "WF-STK-1";

    private com.cretas.aims.service.workflow.WorkflowEngineService engineFor(FactoryStocktake stocktake) {
        com.cretas.aims.service.workflow.WorkflowEngineService engine =
                mock(com.cretas.aims.service.workflow.WorkflowEngineService.class);
        com.cretas.aims.entity.workflow.ApprovalWorkflowInstance instance =
                new com.cretas.aims.entity.workflow.ApprovalWorkflowInstance();
        instance.setModuleCode("INVENTORY_ADJUSTMENT");
        instance.setBusinessEntityId(stocktake.getId());
        instance.setStatus(com.cretas.aims.entity.workflow.ApprovalWorkflowInstance.InstanceStatus.RUNNING);
        when(engine.getInstance("F006", INSTANCE_ID)).thenReturn(Optional.of(instance));
        stocktake.setWorkflowInstanceId(INSTANCE_ID);
        ReflectionTestUtils.setField(service, "workflowEngine", engine);
        return engine;
    }

    private void selfApprovalSwitchIs(boolean on) {
        com.cretas.aims.repository.FactorySettingsRepository settings =
                mock(com.cretas.aims.repository.FactorySettingsRepository.class);
        when(settings.findAllowSelfApprovalByFactoryId("F006")).thenReturn(on);
        ReflectionTestUtils.setField(service, "selfApprovalGate",
                new com.cretas.aims.service.workflow.FactorySelfApprovalGate(settings));
    }

    private FactoryStocktake differenceTaskSubmittedBy(Long submitter) {
        FactoryStocktake stocktake = stocktake(FactoryStocktake.Status.PENDING_APPROVAL, BigDecimal.TEN, new BigDecimal("9"));
        stocktake.setInitiatedBy(submitter);
        stocktake.setCountedBy(submitter);
        stocktake.setSubmittedBy(submitter);
        when(stocktakeRepo.findByIdAndFactoryIdForUpdate(stocktake.getId(), "F006")).thenReturn(Optional.of(stocktake));
        return stocktake;
    }

    @Test
    @DisplayName("B2 开关关: 有盘盈亏的本人 OA 审批 (带意见也不行) → 409, 不推进审批流, 不写")
    void selfApprovalSwitchOff_oaApprovalStillForbidden() {
        FactoryStocktake stocktake = differenceTaskSubmittedBy(1309L);
        com.cretas.aims.service.workflow.WorkflowEngineService engine = engineFor(stocktake);
        selfApprovalSwitchIs(false);

        assertThatThrownBy(() -> service.applyWorkflowAction("F006", stocktake.getId(), INSTANCE_ID, 1309L,
                "factory_super_admin", com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction.APPROVE,
                "只有我一个人"))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getErrorCode())
                        .isEqualTo("STOCKTAKE_SELF_APPROVAL_FORBIDDEN"));
        verify(engine, never()).transitionNode(anyString(), any(), any(), any(), any());
        verify(stocktakeRepo, never()).save(any());
        assertThat(stocktake.isSelfApproved()).isFalse();
    }

    @Test
    @DisplayName("B2 开关开 + 审批意见非空: 本人 OA 审批放行, 盘点任务标本人审批并存原因")
    void selfApprovalSwitchOn_oaApprovalWithReasonIsTraced() {
        FactoryStocktake stocktake = differenceTaskSubmittedBy(1309L);
        com.cretas.aims.service.workflow.WorkflowEngineService engine = engineFor(stocktake);
        selfApprovalSwitchIs(true);
        com.cretas.aims.entity.workflow.ApprovalWorkflowInstance approved =
                new com.cretas.aims.entity.workflow.ApprovalWorkflowInstance();
        approved.setStatus(com.cretas.aims.entity.workflow.ApprovalWorkflowInstance.InstanceStatus.APPROVED);
        when(engine.transitionNode(INSTANCE_ID, 1309L, "factory_super_admin",
                com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction.APPROVE, "本厂只有我盘点"))
                .thenReturn(approved);
        when(stocktakeRepo.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        FactoryStocktake result = service.applyWorkflowAction("F006", stocktake.getId(), INSTANCE_ID, 1309L,
                "factory_super_admin", com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction.APPROVE,
                "本厂只有我盘点");

        assertThat(result.getStatus()).isEqualTo(FactoryStocktake.Status.APPROVED);
        assertThat(result.isSelfApproved()).isTrue();
        assertThat(result.getSelfApprovalReason()).isEqualTo("本厂只有我盘点");
        assertThat(result.getApprovedBy()).isEqualTo(1309L);
    }

    @Test
    @DisplayName("B2 开关开 + 没写审批意见: 本人 OA 审批 → 422, 不推进审批流, 不写")
    void selfApprovalSwitchOn_oaApprovalWithoutReasonRejected() {
        FactoryStocktake stocktake = differenceTaskSubmittedBy(1309L);
        com.cretas.aims.service.workflow.WorkflowEngineService engine = engineFor(stocktake);
        selfApprovalSwitchIs(true);

        assertThatThrownBy(() -> service.applyWorkflowAction("F006", stocktake.getId(), INSTANCE_ID, 1309L,
                "factory_super_admin", com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction.APPROVE, " "))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> {
                    assertThat(((BusinessException) error).getCode()).isEqualTo(422);
                    assertThat(((BusinessException) error).getErrorCode())
                            .isEqualTo(com.cretas.aims.service.workflow.FactorySelfApprovalGate.REASON_REQUIRED);
                });
        verify(engine, never()).transitionNode(anyString(), any(), any(), any(), any());
        verify(stocktakeRepo, never()).save(any());
    }

    @Test
    @DisplayName("B2 开关开 + 直接审批入口带原因: 同样放行并留痕")
    void selfApprovalSwitchOn_directApprovalWithReasonIsTraced() {
        FactoryStocktake stocktake = differenceTaskSubmittedBy(1309L);
        stocktake.setVersion(2L);
        selfApprovalSwitchIs(true);
        when(stocktakeRepo.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        service.approve(stocktake.getId(), "F006", 1309L, "factory_super_admin", 2L, "只有我一个财务");

        assertThat(stocktake.getStatus()).isEqualTo(FactoryStocktake.Status.APPROVED);
        assertThat(stocktake.isSelfApproved()).isTrue();
        assertThat(stocktake.getSelfApprovalReason()).isEqualTo("只有我一个财务");
    }

    // ==================== #1580 权限审查 1: 盘点差异审批权限码在现网 OA 入口生效 ====================

    private final Map<String, Map<String, Map<String, String>>> approvalL2 = new java.util.HashMap<>();

    /** 真 ApprovalAuthority + 真 PermissionServiceImpl (假 L2 表), 账号 id → 岗位。 */
    private void realApprovalAuthority(Map<Long, String> roleById) {
        com.cretas.aims.repository.config.FactoryModuleConfigRepository factoryRepo =
                mock(com.cretas.aims.repository.config.FactoryModuleConfigRepository.class);
        lenient().when(factoryRepo.findByFactoryIdAndConfigVersion(anyString(), org.mockito.ArgumentMatchers.eq(1)))
                .thenAnswer(inv -> {
                    Map<String, Map<String, String>> override = approvalL2.get(inv.<String>getArgument(0));
                    if (override == null) return List.of();
                    com.cretas.aims.entity.config.FactoryModuleConfig cfg = new com.cretas.aims.entity.config.FactoryModuleConfig();
                    cfg.setFactoryId(inv.getArgument(0));
                    cfg.setRoleModuleOverride(override);
                    return List.of(cfg);
                });
        com.cretas.aims.repository.permission.PlatformRolePermissionRepository platformRepo =
                mock(com.cretas.aims.repository.permission.PlatformRolePermissionRepository.class);
        lenient().when(platformRepo.findByRoleCodeAndModuleCodeAndDeletedAtIsNull(anyString(), anyString()))
                .thenReturn(Optional.empty());
        com.cretas.aims.service.impl.PermissionServiceImpl permissions = new com.cretas.aims.service.impl.PermissionServiceImpl();
        ReflectionTestUtils.setField(permissions, "platformRepo", platformRepo);
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", factoryRepo);
        com.cretas.aims.repository.UserRepository users = mock(com.cretas.aims.repository.UserRepository.class);
        // SEC-APPROVAL-NODE-1201 R3: 审批权按「本厂账号」查 (findByIdAndFactoryId), 只有 F006 的账号
        lenient().when(users.findByIdAndFactoryId(org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyString())).thenAnswer(inv -> {
            String role = roleById.get(inv.<Long>getArgument(0));
            if (role == null || !"F006".equals(inv.getArgument(1))) return Optional.empty();
            com.cretas.aims.entity.User u = new com.cretas.aims.entity.User();
            u.setId(inv.getArgument(0));
            u.setRoleCode(role);
            u.setFactoryId("F006");
            return Optional.of(u);
        });
        ReflectionTestUtils.setField(service, "approvalAuthority",
                new com.cretas.aims.service.workflow.ApprovalAuthority(permissions, users));
    }

    private FactoryStocktake differenceTaskByOtherMaker() {
        FactoryStocktake stocktake = stocktake(FactoryStocktake.Status.PENDING_APPROVAL, BigDecimal.TEN, new BigDecimal("9"));
        stocktake.setInitiatedBy(1200L);
        stocktake.setCountedBy(1200L);
        stocktake.setSubmittedBy(1200L);
        when(stocktakeRepo.findByIdAndFactoryIdForUpdate(stocktake.getId(), "F006")).thenReturn(Optional.of(stocktake));
        return stocktake;
    }

    // ===== SEC-APPROVAL-NODE-1201 R1 补: 审批中心带节点的盘点动作, 节点在盘点单行锁内由引擎核对 =====

    @Test
    @DisplayName("R1: 带节点 —— 先锁盘点单, 再按 expectedNodeId 推进 (不走不带节点的 transitionNode)")
    void atNodeLocksStocktakeThenTransitionsPinnedToTheSeenNode() {
        FactoryStocktake stocktake = differenceTaskByOtherMaker();
        com.cretas.aims.service.workflow.WorkflowEngineService engine = engineFor(stocktake);
        com.cretas.aims.entity.workflow.ApprovalWorkflowInstance running =
                new com.cretas.aims.entity.workflow.ApprovalWorkflowInstance();
        running.setStatus(com.cretas.aims.entity.workflow.ApprovalWorkflowInstance.InstanceStatus.RUNNING);
        when(engine.transitionNode(INSTANCE_ID, 1500L, "finance_manager",
                com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction.APPROVE, "核对无误", "a1"))
                .thenReturn(running);
        when(stocktakeRepo.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        service.applyWorkflowActionAtNode("F006", stocktake.getId(), INSTANCE_ID, 1500L, "finance_manager", "a1",
                com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction.APPROVE, "核对无误");

        org.mockito.InOrder order = inOrder(stocktakeRepo, engine);
        order.verify(stocktakeRepo).findByIdAndFactoryIdForUpdate(stocktake.getId(), "F006");
        order.verify(engine).transitionNode(INSTANCE_ID, 1500L, "finance_manager",
                com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction.APPROVE, "核对无误", "a1");
        verify(engine, never()).transitionNode(anyString(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("R1: 带节点 —— 拿到锁时实例已结束 → 409 OA_TASK_ALREADY_ENDED, 不推进不写 (不当成功返回)")
    void atNodeOnEndedInstanceIs409NotASilentSuccess() {
        FactoryStocktake stocktake = differenceTaskByOtherMaker();
        com.cretas.aims.service.workflow.WorkflowEngineService engine = engineFor(stocktake);
        engine.getInstance("F006", INSTANCE_ID).orElseThrow()
                .setStatus(com.cretas.aims.entity.workflow.ApprovalWorkflowInstance.InstanceStatus.APPROVED);

        assertThatThrownBy(() -> service.applyWorkflowActionAtNode("F006", stocktake.getId(), INSTANCE_ID, 1500L,
                "finance_manager", "a1", com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction.APPROVE, "核对无误"))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> {
                    assertThat(((BusinessException) e).getCode()).isEqualTo(409);
                    assertThat(((BusinessException) e).getErrorCode()).isEqualTo("OA_TASK_ALREADY_ENDED");
                });
        verify(engine, never()).transitionNode(anyString(), any(), any(), any(), any(), any());
        verify(engine, never()).transitionNode(anyString(), any(), any(), any(), any());
        verify(stocktakeRepo, never()).save(any());
    }

    @Test
    @DisplayName("R1: 带节点入口不给节点 → 409 OA_TASK_NODE_CHANGED, 不按当前节点猜, 连盘点单都不锁")
    void atNodeWithoutNodeIsRejectedBeforeLocking() {
        assertThatThrownBy(() -> service.applyWorkflowActionAtNode("F006", "stk-x", INSTANCE_ID, 1500L,
                "finance_manager", " ", com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction.APPROVE, "核对无误"))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode()).isEqualTo("OA_TASK_NODE_CHANGED"));
        verify(stocktakeRepo, never()).findByIdAndFactoryIdForUpdate(any(), any());
    }

    @Test
    @DisplayName("权限审查 1: OA 入口 —— 财务经理默认能批; 本厂取消授权后被拒 (不推进审批流, 不写)")
    void oaStocktakeApprovalHonoursRevokedPermission() {
        realApprovalAuthority(Map.of(1500L, "finance_manager"));
        approvalL2.put("F006", Map.of("finance_manager", Map.of("approval_stocktake", "-")));
        FactoryStocktake stocktake = differenceTaskByOtherMaker();
        com.cretas.aims.service.workflow.WorkflowEngineService engine = engineFor(stocktake);

        assertThatThrownBy(() -> service.applyWorkflowAction("F006", stocktake.getId(), INSTANCE_ID, 1500L,
                "finance_manager", com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction.APPROVE, "核对无误"))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> {
                    assertThat(((BusinessException) e).getCode()).isEqualTo(403);
                    assertThat(((BusinessException) e).getErrorCode()).isEqualTo("STOCKTAKE_APPROVAL_PERMISSION_REQUIRED");
                });
        // 驳回同一个权限
        assertThatThrownBy(() -> service.applyWorkflowAction("F006", stocktake.getId(), INSTANCE_ID, 1500L,
                "finance_manager", com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction.REJECT, "数不对"))
                .isInstanceOf(BusinessException.class);
        verify(engine, never()).transitionNode(anyString(), any(), any(), any(), any());
        verify(stocktakeRepo, never()).save(any());
    }

    @Test
    @DisplayName("权限审查 1: OA 入口 —— 默认没有权限的仓库主管被拒; 本厂授给仓库主管后能批")
    void oaStocktakeApprovalHonoursNewGrant() {
        realApprovalAuthority(Map.of(1600L, "warehouse_manager"));
        FactoryStocktake stocktake = differenceTaskByOtherMaker();
        com.cretas.aims.service.workflow.WorkflowEngineService engine = engineFor(stocktake);

        assertThatThrownBy(() -> service.applyWorkflowAction("F006", stocktake.getId(), INSTANCE_ID, 1600L,
                "warehouse_manager", com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction.APPROVE, "核对无误"))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getCode()).isEqualTo(403));
        verify(engine, never()).transitionNode(anyString(), any(), any(), any(), any());

        approvalL2.put("F006", Map.of("warehouse_manager", Map.of("approval_stocktake", "rw")));
        realApprovalAuthority(Map.of(1601L, "warehouse_manager"));   // 新账号 id, 避开权限缓存
        com.cretas.aims.entity.workflow.ApprovalWorkflowInstance approved =
                new com.cretas.aims.entity.workflow.ApprovalWorkflowInstance();
        approved.setStatus(com.cretas.aims.entity.workflow.ApprovalWorkflowInstance.InstanceStatus.APPROVED);
        when(engine.transitionNode(INSTANCE_ID, 1601L, "warehouse_manager",
                com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction.APPROVE, "核对无误")).thenReturn(approved);
        when(stocktakeRepo.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        FactoryStocktake result = service.applyWorkflowAction("F006", stocktake.getId(), INSTANCE_ID, 1601L,
                "warehouse_manager", com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction.APPROVE, "核对无误");
        assertThat(result.getStatus()).isEqualTo(FactoryStocktake.Status.APPROVED);
        assertThat(result.isSelfApproved()).isFalse();
    }

    private FactoryStocktake stocktake(FactoryStocktake.Status status, BigDecimal system, BigDecimal actual) {
        FactoryStocktake stocktake = new FactoryStocktake();
        stocktake.setId(UUID.randomUUID().toString());
        stocktake.setFactoryId("F006");
        stocktake.setWarehouseId("WH-LOG");
        stocktake.setStatus(status);
        FactoryStocktakeItem item = new FactoryStocktakeItem();
        item.setId(UUID.randomUUID().toString());
        item.setStocktake(stocktake);
        item.setMaterialBatchId("BATCH-001");
        item.setRawMaterialTypeId("MAT-001");
        item.setSystemQty(system);
        item.setActualQty(actual);
        item.setDifferenceQty(actual.subtract(system));
        stocktake.setItems(List.of(item));
        return stocktake;
    }

    private MaterialBatch identityBatch(FactoryStocktakeItem item) {
        MaterialBatch batch = new MaterialBatch();
        batch.setId(item.getMaterialBatchId());
        batch.setFactoryId("F006");
        batch.setWarehouseId("WH-LOG");
        batch.setMaterialTypeId(item.getRawMaterialTypeId());
        return batch;
    }
}

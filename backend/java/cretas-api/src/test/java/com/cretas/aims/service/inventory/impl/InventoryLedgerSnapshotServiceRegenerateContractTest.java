package com.cretas.aims.service.inventory.impl;

import com.cretas.aims.dto.inventory.InventoryLedgerLineDTO;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.datacenter.OperationLog;
import com.cretas.aims.entity.enums.SnapshotType;
import com.cretas.aims.entity.finance.AccountingPeriod;
import com.cretas.aims.entity.inventory.InventoryLedgerSnapshot;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.datacenter.OperationLogRepository;
import com.cretas.aims.repository.finance.AccountingPeriodRepository;
import com.cretas.aims.repository.inventory.InventoryLedgerSnapshotRepository;
import com.cretas.aims.service.inventory.InventoryLedgerService;
import com.cretas.aims.service.inventory.InventoryLedgerSnapshotService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Regenerate of an already CLOSED period, with mocked collaborators: which ledger read is
 * used, in which order the rows are retired and written, what is refused before any write,
 * and what the audit row says. Real SQL behaviour is in
 * {@code InventoryLedgerSnapshotRegeneratePostgresContractTest}.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class InventoryLedgerSnapshotServiceRegenerateContractTest {

    private static final String FACTORY = "F006";
    private static final String PERIOD_ID = "period-2026-03";
    private static final String PREVIOUS_PERIOD_ID = "period-2026-02";
    private static final Long OPERATOR = 1309L;
    /** The statement AccountingPeriodServiceImpl.confirmClose issues through ProductionCostConsistency.lockFactory. */
    private static final String FACTORY_LOCK_SQL = "SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))";
    private static final LocalDate START = LocalDate.of(2026, 3, 1);
    private static final LocalDate END = LocalDate.of(2026, 3, 31);

    @Mock InventoryLedgerSnapshotRepository snapshotRepo;
    @Mock AccountingPeriodRepository periodRepo;
    @Mock RawMaterialTypeRepository materialTypeRepo;
    @Mock InventoryLedgerService ledgerService;
    @Mock EntityManager entityManager;
    @Mock OperationLogRepository operationLogs;
    @Mock jakarta.persistence.Query factoryLockQuery;

    private InventoryLedgerSnapshotServiceImpl service;
    private AccountingPeriod period;
    private AccountingPeriod previous;

    @BeforeEach
    void setUp() {
        service = new InventoryLedgerSnapshotServiceImpl(
                snapshotRepo, periodRepo, materialTypeRepo, ledgerService, entityManager);
        ReflectionTestUtils.setField(service, "operationLogRepository", operationLogs);
        period = period(PERIOD_ID, FACTORY, 3, AccountingPeriod.Status.CLOSED);
        previous = period(PREVIOUS_PERIOD_ID, FACTORY, 2, AccountingPeriod.Status.CLOSED);
        when(entityManager.createNativeQuery(FACTORY_LOCK_SQL)).thenReturn(factoryLockQuery);
        when(factoryLockQuery.setParameter(anyString(), any())).thenReturn(factoryLockQuery);
        when(periodRepo.findById(PERIOD_ID)).thenReturn(Optional.of(period));
        when(entityManager.find(AccountingPeriod.class, PERIOD_ID, LockModeType.PESSIMISTIC_WRITE))
                .thenReturn(period);
        when(periodRepo.findByFactoryIdAndYearAndMonthAndDeletedAtIsNull(FACTORY, 2026, 2))
                .thenReturn(Optional.of(previous));
        when(materialTypeRepo.findByFactoryId(FACTORY))
                .thenReturn(List.of(material("MAT-1"), material("MAT-2"), material("MAT-3")));
        when(snapshotRepo.save(any(InventoryLedgerSnapshot.class))).thenAnswer(call -> call.getArgument(0));
    }

    @Test
    void staleRowsAreRetiredThenReplacedFromTheStrictLedgerUnderThePeriodLock() {
        liveTargetRows(snapshot("MAT-1", PERIOD_ID, "-5"), snapshot("MAT-2", PERIOD_ID, "50"),
                snapshot("MAT-3", PERIOD_ID, "7"));
        livePreviousRows(snapshot("MAT-1", PREVIOUS_PERIOD_ID, "100"), snapshot("MAT-2", PREVIOUS_PERIOD_ID, "50"),
                snapshot("MAT-3", PREVIOUS_PERIOD_ID, "0"));
        when(ledgerService.getLedger(FACTORY, START, END, null, InventoryLedgerService.LedgerReadMode.STRICT_REPAIR))
                .thenReturn(List.of(line("MAT-1", "100", "140"), line("MAT-2", "50", "50"), line("MAT-3", "0", "0")));
        when(snapshotRepo.softDeleteLiveByFactoryAndPeriod(eq(FACTORY), eq(PERIOD_ID),
                eq(SnapshotType.PERIOD_CLOSE), any(LocalDateTime.class))).thenReturn(3);

        var result = service.regenerateInventorySnapshots(FACTORY, PERIOD_ID, OPERATOR);

        assertThat(result).isEqualTo(new InventoryLedgerSnapshotService.RegenerateResult(
                PERIOD_ID, "2026-03", 3, 3, 2, InventoryLedgerSnapshotService.OPENING_PREVIOUS_PERIOD_SNAPSHOT));

        // The only ledger read is the strict one; the presentation read with fallbacks is never used.
        verify(ledgerService).getLedger(FACTORY, START, END, null, InventoryLedgerService.LedgerReadMode.STRICT_REPAIR);
        verify(ledgerService, never()).getLedger(anyString(), any(), any(), any());
        verify(ledgerService, never()).getLedger(anyString(), any(), any(), any(),
                eq(InventoryLedgerService.LedgerReadMode.NORMAL));

        ArgumentCaptor<InventoryLedgerSnapshot> saved = ArgumentCaptor.forClass(InventoryLedgerSnapshot.class);
        InOrder order = inOrder(entityManager, snapshotRepo, operationLogs);
        order.verify(entityManager).find(AccountingPeriod.class, PERIOD_ID, LockModeType.PESSIMISTIC_WRITE);
        order.verify(snapshotRepo).softDeleteLiveByFactoryAndPeriod(eq(FACTORY), eq(PERIOD_ID),
                eq(SnapshotType.PERIOD_CLOSE), any(LocalDateTime.class));
        order.verify(snapshotRepo, org.mockito.Mockito.times(3)).save(saved.capture());
        order.verify(snapshotRepo).flush();
        order.verify(operationLogs).save(any(OperationLog.class));

        assertThat(saved.getAllValues()).allSatisfy(row -> {
            assertThat(row.getFactoryId()).isEqualTo(FACTORY);
            assertThat(row.getAccountingPeriodId()).isEqualTo(PERIOD_ID);
            assertThat(row.getSnapshotType()).isEqualTo(SnapshotType.PERIOD_CLOSE);
            assertThat(row.getDeletedAt()).isNull();
            assertThat(row.getId()).isNotBlank();
        });
        assertThat(saved.getAllValues()).extracting(InventoryLedgerSnapshot::getMaterialTypeId)
                .containsExactly("MAT-1", "MAT-2", "MAT-3");
        assertThat(saved.getAllValues()).extracting(row -> row.getClosingQty().toPlainString())
                .containsExactly("140", "50", "0");
        // The period row itself is only locked and read.
        assertThat(period.getStatus()).isEqualTo(AccountingPeriod.Status.CLOSED);
        verify(periodRepo, never()).save(any());
        verify(entityManager, never()).merge(any());
    }

    @Test
    void theAuditRowSaysWhoWhichPeriodAndTheThreeCounts() {
        liveTargetRows(snapshot("MAT-1", PERIOD_ID, "-5"), snapshot("MAT-2", PERIOD_ID, "50"),
                snapshot("MAT-3", PERIOD_ID, "7"));
        livePreviousRows(snapshot("MAT-1", PREVIOUS_PERIOD_ID, "100"), snapshot("MAT-2", PREVIOUS_PERIOD_ID, "50"),
                snapshot("MAT-3", PREVIOUS_PERIOD_ID, "0"));
        when(ledgerService.getLedger(FACTORY, START, END, null, InventoryLedgerService.LedgerReadMode.STRICT_REPAIR))
                .thenReturn(List.of(line("MAT-1", "100", "140"), line("MAT-2", "50", "50"), line("MAT-3", "0", "0")));
        when(snapshotRepo.softDeleteLiveByFactoryAndPeriod(eq(FACTORY), eq(PERIOD_ID),
                eq(SnapshotType.PERIOD_CLOSE), any(LocalDateTime.class))).thenReturn(3);

        service.regenerateInventorySnapshots(FACTORY, PERIOD_ID, OPERATOR);

        ArgumentCaptor<OperationLog> audit = ArgumentCaptor.forClass(OperationLog.class);
        verify(operationLogs).save(audit.capture());
        OperationLog row = audit.getValue();
        assertThat(row.getFactoryId()).isEqualTo(FACTORY);
        assertThat(row.getUserId()).isEqualTo(OPERATOR);
        assertThat(row.getModule()).isEqualTo("FINANCE");
        assertThat(row.getAction()).isEqualTo("REGENERATE_INVENTORY_SNAPSHOTS");
        assertThat(row.getEntityType()).isEqualTo("AccountingPeriod");
        assertThat(row.getEntityId()).isEqualTo(PERIOD_ID);
        assertThat(row.getOldValue()).containsEntry("liveSnapshotRows", 3);
        assertThat(row.getNewValue()).containsEntry("liveSnapshotRows", 3)
                .containsEntry("changedClosingQtyRows", 2)
                .containsEntry("month", "2026-03")
                .containsEntry("openingSource", InventoryLedgerSnapshotService.OPENING_PREVIOUS_PERIOD_SNAPSHOT);
        assertThat(row.getSuccess()).isTrue();
    }

    @Test
    void aSecondCallOverUnchangedDataReportsZeroChangedRows() {
        liveTargetRows(snapshot("MAT-1", PERIOD_ID, "140.000000"), snapshot("MAT-2", PERIOD_ID, "50.000000"),
                snapshot("MAT-3", PERIOD_ID, "0.000000"));
        livePreviousRows(snapshot("MAT-1", PREVIOUS_PERIOD_ID, "100"), snapshot("MAT-2", PREVIOUS_PERIOD_ID, "50"),
                snapshot("MAT-3", PREVIOUS_PERIOD_ID, "0"));
        when(ledgerService.getLedger(FACTORY, START, END, null, InventoryLedgerService.LedgerReadMode.STRICT_REPAIR))
                .thenReturn(List.of(line("MAT-1", "100", "140"), line("MAT-2", "50", "50"), line("MAT-3", "0", "0")));
        when(snapshotRepo.softDeleteLiveByFactoryAndPeriod(eq(FACTORY), eq(PERIOD_ID),
                eq(SnapshotType.PERIOD_CLOSE), any(LocalDateTime.class))).thenReturn(3);

        var result = service.regenerateInventorySnapshots(FACTORY, PERIOD_ID, OPERATOR);

        assertThat(result.changedRows()).isZero();
        assertThat(result.softDeleted()).isEqualTo(3);
        assertThat(result.inserted()).isEqualTo(3);
    }

    @Test
    void withoutPreviousSnapshotsTheStrictNoSnapshotOpeningReadIsUsedAndReported() {
        liveTargetRows(snapshot("MAT-1", PERIOD_ID, "-5"));
        livePreviousRows();
        when(snapshotRepo.findLatestBeforePeriod(eq(FACTORY), anyString(), eq(SnapshotType.PERIOD_CLOSE), eq(202603)))
                .thenReturn(List.of());
        when(ledgerService.getLedger(FACTORY, START, END, null,
                InventoryLedgerService.LedgerReadMode.STRICT_NO_SNAPSHOT_OPENING))
                .thenReturn(List.of(line("MAT-1", "100", "140"), line("MAT-2", "50", "50"), line("MAT-3", "0", "0")));
        when(snapshotRepo.softDeleteLiveByFactoryAndPeriod(eq(FACTORY), eq(PERIOD_ID),
                eq(SnapshotType.PERIOD_CLOSE), any(LocalDateTime.class))).thenReturn(1);

        var result = service.regenerateInventorySnapshots(FACTORY, PERIOD_ID, OPERATOR);

        assertThat(result.openingSource()).isEqualTo(InventoryLedgerSnapshotService.OPENING_LEDGER_NO_SNAPSHOT);
        assertThat(result.softDeleted()).isEqualTo(1);
        assertThat(result.inserted()).isEqualTo(3);
        // MAT-1 changed (-5 -> 140); MAT-2 and MAT-3 had no row before and count as changed.
        assertThat(result.changedRows()).isEqualTo(3);
        verify(ledgerService).getLedger(FACTORY, START, END, null,
                InventoryLedgerService.LedgerReadMode.STRICT_NO_SNAPSHOT_OPENING);
        verify(ledgerService, never()).getLedger(anyString(), any(), any(), any());
        verify(ledgerService, never()).getLedger(anyString(), any(), any(), any(),
                eq(InventoryLedgerService.LedgerReadMode.NORMAL));
    }

    @Test
    void anOlderLiveSnapshotBehindAnEmptyPreviousPeriodIsRefusedBeforeAnyWrite() {
        liveTargetRows(snapshot("MAT-1", PERIOD_ID, "-5"));
        livePreviousRows();
        when(snapshotRepo.findLatestBeforePeriod(eq(FACTORY), anyString(), eq(SnapshotType.PERIOD_CLOSE), eq(202603)))
                .thenReturn(List.of());
        when(snapshotRepo.findLatestBeforePeriod(FACTORY, "MAT-2", SnapshotType.PERIOD_CLOSE, 202603))
                .thenReturn(List.of(snapshot("MAT-2", "period-2026-01", "9")));

        assertThatThrownBy(() -> service.regenerateInventorySnapshots(FACTORY, PERIOD_ID, OPERATOR))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ascending order");
        assertNothingWritten();
        verifyNoInteractions(ledgerService);
    }

    @Test
    void theFactoryCloseLockIsTakenFirstThenThePeriodRowAsConfirmCloseDoes() {
        liveTargetRows(snapshot("MAT-1", PERIOD_ID, "140"), snapshot("MAT-2", PERIOD_ID, "50"),
                snapshot("MAT-3", PERIOD_ID, "0"));
        livePreviousRows(snapshot("MAT-1", PREVIOUS_PERIOD_ID, "100"), snapshot("MAT-2", PREVIOUS_PERIOD_ID, "50"),
                snapshot("MAT-3", PREVIOUS_PERIOD_ID, "0"));
        when(ledgerService.getLedger(FACTORY, START, END, null, InventoryLedgerService.LedgerReadMode.STRICT_REPAIR))
                .thenReturn(List.of(line("MAT-1", "100", "140"), line("MAT-2", "50", "50"), line("MAT-3", "0", "0")));
        when(snapshotRepo.softDeleteLiveByFactoryAndPeriod(eq(FACTORY), eq(PERIOD_ID),
                eq(SnapshotType.PERIOD_CLOSE), any(LocalDateTime.class))).thenReturn(3);

        service.regenerateInventorySnapshots(FACTORY, PERIOD_ID, OPERATOR);

        // confirmClose order: factory lock, then the period. Nothing is read, locked or written before it.
        InOrder order = inOrder(entityManager, factoryLockQuery, periodRepo, snapshotRepo, ledgerService);
        order.verify(entityManager).createNativeQuery(FACTORY_LOCK_SQL);
        order.verify(factoryLockQuery).setParameter("key", "production-cost-finance:" + FACTORY);
        order.verify(factoryLockQuery).getSingleResult();
        order.verify(periodRepo).findById(PERIOD_ID);
        order.verify(entityManager).find(AccountingPeriod.class, PERIOD_ID, LockModeType.PESSIMISTIC_WRITE);
        order.verify(snapshotRepo).findByFactoryIdAndAccountingPeriodIdAndSnapshotTypeAndDeletedAtIsNull(
                FACTORY, PERIOD_ID, SnapshotType.PERIOD_CLOSE);
        order.verify(ledgerService).getLedger(FACTORY, START, END, null,
                InventoryLedgerService.LedgerReadMode.STRICT_REPAIR);
        order.verify(snapshotRepo).softDeleteLiveByFactoryAndPeriod(eq(FACTORY), eq(PERIOD_ID),
                eq(SnapshotType.PERIOD_CLOSE), any(LocalDateTime.class));
        verify(entityManager, org.mockito.Mockito.times(1)).createNativeQuery(anyString());
        verify(factoryLockQuery, org.mockito.Mockito.times(1)).getSingleResult();
    }

    @Test
    void aFactoryLockThatCannotBeTakenStopsTheCallBeforeThePeriodIsLoaded() {
        when(factoryLockQuery.getSingleResult()).thenThrow(new IllegalStateException("lock not available"));

        assertThatThrownBy(() -> service.regenerateInventorySnapshots(FACTORY, PERIOD_ID, OPERATOR))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("lock not available");
        verifyNoInteractions(periodRepo, ledgerService);
        verify(entityManager, never()).find(eq(AccountingPeriod.class), anyString(), any(LockModeType.class));
        assertNothingWritten();
    }

    @Test
    void aPeriodOfAnotherFactoryIsRefusedBeforeLockReadOrWrite() {
        when(periodRepo.findById("period-F007")).thenReturn(Optional.of(
                period("period-F007", "F007", 3, AccountingPeriod.Status.CLOSED)));

        assertThatThrownBy(() -> service.regenerateInventorySnapshots(FACTORY, "period-F007", OPERATOR))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("period-F007");
        verify(entityManager, never()).find(eq(AccountingPeriod.class), anyString(), any(LockModeType.class));
        verifyNoInteractions(ledgerService);
        assertNothingWritten();
    }

    @Test
    void aPeriodThatIsNotClosedIsRefusedBeforeAnyWrite() {
        for (AccountingPeriod.Status status : AccountingPeriod.Status.values()) {
            if (status == AccountingPeriod.Status.CLOSED) continue;
            period.setStatus(status);
            assertThatThrownBy(() -> service.regenerateInventorySnapshots(FACTORY, PERIOD_ID, OPERATOR))
                    .as(status.name())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Inventory snapshot regeneration requires a CLOSED accounting period");
        }
        verifyNoInteractions(ledgerService);
        assertNothingWritten();
    }

    @Test
    void aRetiredCountThatDisagreesWithTheRowsReadAbortsBeforeInsertAndAudit() {
        liveTargetRows(snapshot("MAT-1", PERIOD_ID, "-5"), snapshot("MAT-2", PERIOD_ID, "50"),
                snapshot("MAT-3", PERIOD_ID, "7"));
        livePreviousRows(snapshot("MAT-1", PREVIOUS_PERIOD_ID, "100"), snapshot("MAT-2", PREVIOUS_PERIOD_ID, "50"),
                snapshot("MAT-3", PREVIOUS_PERIOD_ID, "0"));
        when(ledgerService.getLedger(FACTORY, START, END, null, InventoryLedgerService.LedgerReadMode.STRICT_REPAIR))
                .thenReturn(List.of(line("MAT-1", "100", "140"), line("MAT-2", "50", "50"), line("MAT-3", "0", "0")));
        when(snapshotRepo.softDeleteLiveByFactoryAndPeriod(eq(FACTORY), eq(PERIOD_ID),
                eq(SnapshotType.PERIOD_CLOSE), any(LocalDateTime.class))).thenReturn(4);

        assertThatThrownBy(() -> service.regenerateInventorySnapshots(FACTORY, PERIOD_ID, OPERATOR))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("retired 4 rows but read 3");
        verify(snapshotRepo, never()).save(any());
        verifyNoInteractions(operationLogs);
    }

    @Test
    void anOpeningThatDisagreesWithThePreviousSnapshotIsRefusedBeforeAnyWrite() {
        liveTargetRows(snapshot("MAT-1", PERIOD_ID, "-5"), snapshot("MAT-2", PERIOD_ID, "50"),
                snapshot("MAT-3", PERIOD_ID, "7"));
        livePreviousRows(snapshot("MAT-1", PREVIOUS_PERIOD_ID, "100"), snapshot("MAT-2", PREVIOUS_PERIOD_ID, "50"),
                snapshot("MAT-3", PREVIOUS_PERIOD_ID, "0"));
        when(ledgerService.getLedger(FACTORY, START, END, null, InventoryLedgerService.LedgerReadMode.STRICT_REPAIR))
                .thenReturn(List.of(line("MAT-1", "99", "139"), line("MAT-2", "50", "50"), line("MAT-3", "0", "0")));

        assertThatThrownBy(() -> service.regenerateInventorySnapshots(FACTORY, PERIOD_ID, OPERATOR))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Inventory ledger opening quantity does not match the previous snapshot");
        assertNothingWritten();
    }

    @Test
    void aMissingOperatorOrAuditLogIsRefusedBeforeThePeriodIsEvenLoaded() {
        assertThatThrownBy(() -> service.regenerateInventorySnapshots(FACTORY, PERIOD_ID, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.regenerateInventorySnapshots(FACTORY, PERIOD_ID, 0L))
                .isInstanceOf(IllegalArgumentException.class);
        ReflectionTestUtils.setField(service, "operationLogRepository", null);
        assertThatThrownBy(() -> service.regenerateInventorySnapshots(FACTORY, PERIOD_ID, OPERATOR))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("audit log");
        verifyNoInteractions(periodRepo, entityManager, ledgerService);
        assertNothingWritten();
    }

    @Test
    void regenerateDeclaresTheSameRepeatableReadTransactionAsRepair() throws Exception {
        Transactional transactional = InventoryLedgerSnapshotServiceImpl.class
                .getMethod("regenerateInventorySnapshots", String.class, String.class, Long.class)
                .getAnnotation(Transactional.class);
        assertThat(transactional).isNotNull();
        assertThat(transactional.isolation()).isEqualTo(Isolation.REPEATABLE_READ);
    }

    private void assertNothingWritten() {
        verify(snapshotRepo, never()).softDeleteLiveByFactoryAndPeriod(anyString(), anyString(), any(), any());
        verify(snapshotRepo, never()).save(any());
        verify(operationLogs, never()).save(any());
    }

    private void liveTargetRows(InventoryLedgerSnapshot... rows) {
        when(snapshotRepo.findByFactoryIdAndAccountingPeriodIdAndSnapshotTypeAndDeletedAtIsNull(
                FACTORY, PERIOD_ID, SnapshotType.PERIOD_CLOSE)).thenReturn(List.of(rows));
    }

    private void livePreviousRows(InventoryLedgerSnapshot... rows) {
        when(snapshotRepo.findByFactoryIdAndAccountingPeriodIdAndSnapshotTypeAndDeletedAtIsNull(
                FACTORY, PREVIOUS_PERIOD_ID, SnapshotType.PERIOD_CLOSE)).thenReturn(List.of(rows));
    }

    private static AccountingPeriod period(String id, String factoryId, int month, AccountingPeriod.Status status) {
        AccountingPeriod period = new AccountingPeriod();
        period.setId(id);
        period.setFactoryId(factoryId);
        period.setYear(2026);
        period.setMonth(month);
        period.setStatus(status);
        return period;
    }

    private static InventoryLedgerLineDTO line(String materialTypeId, String opening, String closing) {
        InventoryLedgerLineDTO line = new InventoryLedgerLineDTO();
        line.setMaterialTypeId(materialTypeId);
        line.setMaterialCode("CODE-" + materialTypeId);
        line.setMaterialName("测试物料");
        line.setUnit("kg");
        line.setOpeningQty(new BigDecimal(opening));
        line.setClosingQty(new BigDecimal(closing));
        line.setCustomerOpeningQty(BigDecimal.ZERO);
        line.setCustomerClosingQty(BigDecimal.ZERO);
        return line;
    }

    private static RawMaterialType material(String materialTypeId) {
        RawMaterialType material = new RawMaterialType();
        material.setId(materialTypeId);
        material.setFactoryId(FACTORY);
        material.setUnit("kg");
        return material;
    }

    private static InventoryLedgerSnapshot snapshot(String materialTypeId, String periodId, String closingQty) {
        InventoryLedgerSnapshot snapshot = new InventoryLedgerSnapshot();
        snapshot.setAccountingPeriodId(periodId);
        snapshot.setFactoryId(FACTORY);
        snapshot.setMaterialTypeId(materialTypeId);
        snapshot.setUnit("kg");
        snapshot.setClosingQty(new BigDecimal(closingQty));
        snapshot.setCustomerClosingQty(BigDecimal.ZERO);
        snapshot.setSnapshotType(SnapshotType.PERIOD_CLOSE);
        return snapshot;
    }
}

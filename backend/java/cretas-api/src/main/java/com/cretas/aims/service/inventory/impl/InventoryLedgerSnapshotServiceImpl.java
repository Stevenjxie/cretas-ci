package com.cretas.aims.service.inventory.impl;

import com.cretas.aims.audit.inventory.InventoryAuditIdentity;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.datacenter.OperationLog;
import com.cretas.aims.entity.enums.SnapshotType;
import com.cretas.aims.entity.finance.AccountingPeriod;
import com.cretas.aims.entity.inventory.InventoryLedgerSnapshot;
import com.cretas.aims.repository.finance.AccountingPeriodRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.datacenter.OperationLogRepository;
import com.cretas.aims.repository.inventory.InventoryLedgerSnapshotRepository;
import com.cretas.aims.service.finance.ProductionCostConsistency;
import com.cretas.aims.service.inventory.InventoryLedgerService;
import com.cretas.aims.service.inventory.InventoryLedgerSnapshotService;
import com.cretas.aims.dto.inventory.InventoryLedgerLineDTO;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * SP11: 进销存期末快照服务实现.
 *
 * <p>在 {@link com.cretas.aims.service.impl.AccountingPeriodServiceImpl#confirmClose}
 * 完成结账后调用, 将当期期末结存写入 {@code inventory_ledger_snapshots}.
 *
 * <p>幂等: 同 factoryId + accountingPeriodId + materialTypeId 唯一键, ON CONFLICT 时覆盖.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class InventoryLedgerSnapshotServiceImpl implements InventoryLedgerSnapshotService {

    private final InventoryLedgerSnapshotRepository snapshotRepo;
    private final AccountingPeriodRepository accountingPeriodRepo;
    private final RawMaterialTypeRepository materialTypeRepo;
    private final InventoryLedgerService ledgerService;
    private final EntityManager entityManager;

    static final String REGENERATE_AUDIT_MODULE = "FINANCE";
    static final String REGENERATE_AUDIT_ACTION = "REGENERATE_INVENTORY_SNAPSHOTS";
    private static final String INVALID_SETTLEMENT_REVERSAL = "INVALID_SETTLEMENT_REVERSAL";

    /** 字段注入: 保持既有 5 参构造器不变 (手工构造的契约测试在用)。重算没有它就拒绝执行, 不会无痕写入。 */
    @Autowired
    private OperationLogRepository operationLogRepository;

    @Override
    @Transactional
    public void createForPeriod(String factoryId, String accountingPeriodId) {
        // 1. 取会计期
        AccountingPeriod period = accountingPeriodRepo.findById(accountingPeriodId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "AccountingPeriod not found: " + accountingPeriodId));

        if (!period.getFactoryId().equals(factoryId)) {
            throw new IllegalArgumentException(
                    "AccountingPeriod " + accountingPeriodId + " 不属于工厂 " + factoryId);
        }

        // 2. 计算期间范围
        createSnapshotsForPeriod(factoryId, accountingPeriodId, period, false);
    }

    @Override
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public RepairResult repairMissingInventorySnapshots(String factoryId, String accountingPeriodId) {
        AccountingPeriod lockedPeriod = lockClosedPeriod(factoryId, accountingPeriodId,
                "Inventory snapshot repair requires a CLOSED accounting period");

        List<InventoryLedgerSnapshot> existing = snapshotRepo
                .findByFactoryIdAndAccountingPeriodIdAndSnapshotTypeAndDeletedAtIsNull(
                        factoryId, accountingPeriodId, SnapshotType.PERIOD_CLOSE);

        PreviousSnapshotState previous = validatePreviousPeriodAndSnapshotState(factoryId, lockedPeriod);
        List<InventoryLedgerLineDTO> ledgerLines = validateLedgerOpeningBalances(
                factoryId, lockedPeriod, previous);
        ledgerLines = knownLines(factoryId, accountingPeriodId, ledgerLines);

        if (!existing.isEmpty()) {
            validateExistingTargetSnapshots(factoryId, lockedPeriod, existing, ledgerLines);
            return new RepairResult(factoryId, accountingPeriodId, 0, existing.size(),
                    existing.stream().map(InventoryLedgerSnapshot::getMaterialTypeId).toList());
        }

        if (ledgerLines.isEmpty()) return new RepairResult(factoryId, accountingPeriodId, 0, 0, List.of());
        CreationResult created = createSnapshotsForPeriod(
                factoryId, accountingPeriodId, lockedPeriod, ledgerLines, true);
        if (created.createdCount() != ledgerLines.size()
                || !new java.util.HashSet<>(created.materialTypeIds()).equals(
                        ledgerLines.stream().map(InventoryLedgerLineDTO::getMaterialTypeId)
                                .collect(java.util.stream.Collectors.toSet()))) {
            throw new IllegalStateException("Inventory snapshot repair did not preserve the complete validated material set");
        }
        return new RepairResult(factoryId, accountingPeriodId, created.createdCount(), 0,
                created.materialTypeIds());
    }

    @Override
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public RegenerateResult regenerateInventorySnapshots(String factoryId, String accountingPeriodId,
                                                         Long operatorUserId) {
        if (operatorUserId == null || operatorUserId <= 0) {
            throw new IllegalArgumentException("Inventory snapshot regeneration requires an authenticated operator");
        }
        if (operationLogRepository == null) {
            throw new IllegalStateException("Inventory snapshot regeneration requires the operation audit log");
        }
        // Same factory-level lock, taken in the same order (before any period row), as
        // AccountingPeriodServiceImpl.confirmClose / reopenPeriod: a close of another period of this
        // factory, whose snapshot hook reads this period's rows one material at a time, runs either
        // wholly before or wholly after this rewrite, never across it. Transaction-scoped, so it is
        // released with the commit or rollback of this transaction.
        ProductionCostConsistency.lockFactory(entityManager, factoryId);
        AccountingPeriod lockedPeriod = lockClosedPeriod(factoryId, accountingPeriodId,
                "Inventory snapshot regeneration requires a CLOSED accounting period");
        String month =String.format("%04d-%02d", lockedPeriod.getYear(), lockedPeriod.getMonth());

        List<InventoryLedgerSnapshot> existing = snapshotRepo
                .findByFactoryIdAndAccountingPeriodIdAndSnapshotTypeAndDeletedAtIsNull(
                        factoryId, accountingPeriodId, SnapshotType.PERIOD_CLOSE);
        Map<String, ClosingQuantities> oldClosingByMaterial = new LinkedHashMap<>();
        for (InventoryLedgerSnapshot snapshot : existing) {
            if (!factoryId.equals(snapshot.getFactoryId())
                    || !accountingPeriodId.equals(snapshot.getAccountingPeriodId())
                    || snapshot.getSnapshotType() != SnapshotType.PERIOD_CLOSE
                    || snapshot.getMaterialTypeId() == null || snapshot.getMaterialTypeId().isBlank()
                    || snapshot.getClosingQty() == null) {
                throw new IllegalStateException(
                        "Existing inventory snapshots contain an incomplete or cross-scope row");
            }
            if (oldClosingByMaterial.putIfAbsent(snapshot.getMaterialTypeId(), closingQuantities(snapshot)) != null) {
                throw new IllegalStateException("Existing inventory snapshots contain duplicate material rows");
            }
        }

        // Opening: the previous month's live snapshots when they exist (validated exactly as
        // repair does); otherwise the ledger's own no-snapshot opening. No third formula.
        AccountingPeriod previousPeriod = requirePreviousClosedPeriod(factoryId, lockedPeriod);
        List<InventoryLedgerSnapshot> previousSnapshots = snapshotRepo
                .findByFactoryIdAndAccountingPeriodIdAndSnapshotTypeAndDeletedAtIsNull(
                        factoryId, previousPeriod.getId(), SnapshotType.PERIOD_CLOSE);
        String openingSource;
        List<InventoryLedgerLineDTO> ledgerLines;
        if (!previousSnapshots.isEmpty()) {
            PreviousSnapshotState previous = validatePreviousSnapshotState(factoryId, previousSnapshots);
            ledgerLines = validateLedgerOpeningBalances(factoryId, lockedPeriod, previous);
            openingSource = OPENING_PREVIOUS_PERIOD_SNAPSHOT;
        } else {
            ledgerLines = readLedgerWithNoSnapshotOpening(factoryId, lockedPeriod);
            openingSource = OPENING_LEDGER_NO_SNAPSHOT;
        }

        Map<String, String> skipped = new LinkedHashMap<>();
        for (var line : ledgerLines) {
            if (line.isQuantityUnknown()) skipped.put(line.getMaterialTypeId(), line.getUnknownReason());
        }
        ledgerLines = knownLines(factoryId, accountingPeriodId, ledgerLines);
        Map<String, ClosingQuantities> newClosingByMaterial = new LinkedHashMap<>();
        for (InventoryLedgerLineDTO line : ledgerLines) {
            var closing = new ClosingQuantities(line.getClosingQty(), line.getCustomerClosingQty());
            if (newClosingByMaterial.putIfAbsent(line.getMaterialTypeId(), closing) != null) {
                throw new IllegalStateException("Validated inventory ledger contains duplicate material rows");
            }
        }
        java.util.Set<String> allMaterials = new java.util.LinkedHashSet<>(oldClosingByMaterial.keySet());
        allMaterials.addAll(newClosingByMaterial.keySet());
        int changedRows = 0;
        for (String materialTypeId : allMaterials) {
            ClosingQuantities before = oldClosingByMaterial.get(materialTypeId);
            ClosingQuantities after = newClosingByMaterial.get(materialTypeId);
            if (before == null || after == null || before.total().compareTo(after.total()) != 0
                    || before.customer() == null || before.customer().compareTo(after.customer()) != 0) {
                changedRows++;
            }
        }

        // Write: retire this factory's live rows of the period, then insert the fresh set.
        // The modifying query clears the persistence context, so nothing read above is reused below
        // except plain values.
        int softDeleted = snapshotRepo.softDeleteLiveByFactoryAndPeriod(
                factoryId, accountingPeriodId, SnapshotType.PERIOD_CLOSE, LocalDateTime.now());
        if (softDeleted != existing.size()) {
            throw new IllegalStateException("Inventory snapshot regeneration retired " + softDeleted
                    + " rows but read " + existing.size() + " live rows");
        }
        int inserted = 0;
        for (InventoryLedgerLineDTO line : ledgerLines) {
            InventoryLedgerSnapshot snap = new InventoryLedgerSnapshot();
            snap.setId(UUID.randomUUID().toString());
            snap.setFactoryId(factoryId);
            snap.setAccountingPeriodId(accountingPeriodId);
            snap.setMaterialTypeId(line.getMaterialTypeId());
            snap.setSnapshotType(SnapshotType.PERIOD_CLOSE);
            copyClosing(snap, line);
            snapshotRepo.save(snap);
            inserted++;
        }
        // Surface a live-key collision here, inside the transaction that also holds the audit row.
        snapshotRepo.flush();

        Map<String, Object> auditBefore = new LinkedHashMap<>();
        auditBefore.put("liveSnapshotRows", softDeleted);
        Map<String, Object> auditAfter = new LinkedHashMap<>();
        auditAfter.put("liveSnapshotRows", inserted);
        auditAfter.put("changedClosingQtyRows", changedRows);
        auditAfter.put("openingSource", openingSource);
        auditAfter.put("month", month);
        if (!skipped.isEmpty()) auditAfter.put("skippedMaterials", skipped);
        Map<String, Object> rowsDiff = new LinkedHashMap<>();
        rowsDiff.put("field", "liveSnapshotRows");
        rowsDiff.put("from", softDeleted);
        rowsDiff.put("to", inserted);
        Map<String, Object> changedDiff = new LinkedHashMap<>();
        changedDiff.put("field", "changedClosingQtyRows");
        changedDiff.put("from", 0);
        changedDiff.put("to", changedRows);
        // Same transaction: if the audit row cannot be written, the snapshot rewrite rolls back with it.
        operationLogRepository.save(OperationLog.builder()
                .factoryId(factoryId)
                .userId(operatorUserId)
                .module(REGENERATE_AUDIT_MODULE)
                .action(REGENERATE_AUDIT_ACTION)
                .entityType("AccountingPeriod")
                .entityId(InventoryAuditIdentity.indexId(accountingPeriodId))
                .oldValue(auditBefore)
                .newValue(auditAfter)
                .diff(List.of(rowsDiff, changedDiff))
                .summary("重算会计期 " + month + " 库存期末快照: 软删 " + softDeleted + " 行, 写入 " + inserted
                        + " 行, 期末数量变化 " + changedRows + " 行, 期初来源 " + openingSource)
                .success(Boolean.TRUE)
                .build());

        log.info("[SP11] regenerateInventorySnapshots: factoryId={} accountingPeriodId={} month={} softDeleted={} "
                        + "inserted={} changedRows={} openingSource={} operator={}",
                factoryId, accountingPeriodId, month, softDeleted, inserted, changedRows, openingSource,
                operatorUserId);
        return new RegenerateResult(accountingPeriodId, month, softDeleted, inserted, changedRows, openingSource);
    }

    /**
     * Ledger read for a target period whose previous period has no live snapshots.
     * Refuses a mixed state (an older period still has live snapshots) so the result is
     * the no-snapshot opening for every material, never a roll-forward across the gap.
     */
    private List<InventoryLedgerLineDTO> readLedgerWithNoSnapshotOpening(
            String factoryId, AccountingPeriod targetPeriod) {
        Map<MaterialKey, RawMaterialType> catalog = catalogByKey(factoryId);
        int targetYearMonth = targetPeriod.getYear() * 100 + targetPeriod.getMonth();
        for (MaterialKey key : catalog.keySet()) {
            if (!snapshotRepo.findLatestBeforePeriod(factoryId, key.materialTypeId(),
                    SnapshotType.PERIOD_CLOSE, targetYearMonth).isEmpty()) {
                throw new IllegalStateException("An earlier period still has live inventory snapshots while the "
                        + "previous period has none; regenerate the periods in ascending order");
            }
        }
        LedgerRead read = readAndIndexLedger(factoryId, targetPeriod,
                InventoryLedgerService.LedgerReadMode.STRICT_NO_SNAPSHOT_OPENING);
        if (!read.byMaterial().keySet().equals(catalog.keySet())) {
            throw new IllegalStateException(
                    "Inventory ledger material rows do not match the factory material catalog");
        }
        return read.lines();
    }

    /**
     * Request validation plus the accounting-period row lock shared by repair and regenerate.
     * The period must belong to {@code factoryId} and be CLOSED; it is never modified.
     */
    private AccountingPeriod lockClosedPeriod(String factoryId, String accountingPeriodId,
                                              String notClosedMessage) {
        AccountingPeriod period = accountingPeriodRepo.findById(accountingPeriodId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "AccountingPeriod not found: " + accountingPeriodId));
        assertFactory(period, factoryId, accountingPeriodId);

        // The repository lookup above only validates the request. Clear it
        // before the pessimistic refresh so the lock is acquired against a
        // fresh row inside the coherent REPEATABLE_READ repair snapshot.
        entityManager.clear();
        AccountingPeriod lockedPeriod = entityManager.find(
                AccountingPeriod.class, accountingPeriodId, LockModeType.PESSIMISTIC_WRITE);
        if (lockedPeriod == null) {
            throw new IllegalArgumentException("AccountingPeriod not found: " + accountingPeriodId);
        }
        assertFactory(lockedPeriod, factoryId, accountingPeriodId);
        if (lockedPeriod.getStatus() != AccountingPeriod.Status.CLOSED) {
            throw new IllegalStateException(notClosedMessage);
        }
        return lockedPeriod;
    }

    private void validateExistingTargetSnapshots(
            String factoryId, AccountingPeriod targetPeriod,
            List<InventoryLedgerSnapshot> existing,
            List<InventoryLedgerLineDTO> ledgerLines) {
        Map<MaterialKey, InventoryLedgerSnapshot> actual = new LinkedHashMap<>();
        for (InventoryLedgerSnapshot snapshot : existing) {
            if (!factoryId.equals(snapshot.getFactoryId())
                    || !targetPeriod.getId().equals(snapshot.getAccountingPeriodId())
                    || snapshot.getSnapshotType() != SnapshotType.PERIOD_CLOSE
                    || snapshot.getMaterialTypeId() == null || snapshot.getMaterialTypeId().isBlank()
                    || snapshot.getUnit() == null || snapshot.getUnit().isBlank()
                    || snapshot.getClosingQty() == null) {
                throw new IllegalStateException(
                        "Existing inventory snapshots contain an incomplete or cross-scope row");
            }
            MaterialKey key = new MaterialKey(snapshot.getMaterialTypeId(), snapshot.getUnit());
            if (actual.putIfAbsent(key, snapshot) != null) {
                throw new IllegalStateException("Existing inventory snapshots contain duplicate material rows");
            }
        }

        Map<MaterialKey, InventoryLedgerLineDTO> expected = new LinkedHashMap<>();
        for (InventoryLedgerLineDTO line : ledgerLines) {
            if (line.getMaterialTypeId() == null || line.getMaterialTypeId().isBlank()
                    || line.getUnit() == null || line.getUnit().isBlank()
                    || line.getClosingQty() == null) {
                throw new IllegalStateException("Validated inventory ledger contains an incomplete closing row");
            }
            MaterialKey key = new MaterialKey(line.getMaterialTypeId(), line.getUnit());
            if (expected.putIfAbsent(key, line) != null) {
                throw new IllegalStateException("Validated inventory ledger contains duplicate material rows");
            }
        }
        if (!actual.keySet().equals(expected.keySet())) {
            throw new IllegalStateException(
                    "Existing inventory snapshots do not match the complete validated material set");
        }
        LocalDate periodEnd = YearMonth.of(targetPeriod.getYear(), targetPeriod.getMonth()).atEndOfMonth();
        for (Map.Entry<MaterialKey, InventoryLedgerLineDTO> entry : expected.entrySet()) {
            ClosingQuantities closing = closingQuantities(actual.get(entry.getKey()));
            if (closing.total().compareTo(entry.getValue().getClosingQty()) != 0) {
                throw new IllegalStateException(
                        "Existing inventory snapshot closing quantity does not match the validated ledger");
            }
            BigDecimal customerClosing = closing.customer();
            if (customerClosing == null) {
                if (ledgerService.hasCustomerOwnedHistory(factoryId, entry.getKey().materialTypeId(), periodEnd)) {
                    throw new IllegalStateException(
                            "Existing inventory snapshot ownership is unknown; regenerate the period");
                }
                customerClosing = BigDecimal.ZERO;
            }
            if (customerClosing.compareTo(entry.getValue().getCustomerClosingQty()) != 0) {
                throw new IllegalStateException(
                        "Existing inventory snapshot customer closing quantity does not match the validated ledger");
            }
        }
    }

    private void assertFactory(AccountingPeriod period, String factoryId, String accountingPeriodId) {
        if (!factoryId.equals(period.getFactoryId())) {
            throw new IllegalArgumentException(
                    "AccountingPeriod " + accountingPeriodId + " 不属于工厂 " + factoryId);
        }
    }

    private PreviousSnapshotState validatePreviousPeriodAndSnapshotState(
            String factoryId, AccountingPeriod targetPeriod) {
        AccountingPeriod previousPeriod = requirePreviousClosedPeriod(factoryId, targetPeriod);
        List<InventoryLedgerSnapshot> snapshots = snapshotRepo
                .findByFactoryIdAndAccountingPeriodIdAndSnapshotTypeAndDeletedAtIsNull(
                        factoryId, previousPeriod.getId(), SnapshotType.PERIOD_CLOSE);
        return validatePreviousSnapshotState(factoryId, snapshots);
    }

    private AccountingPeriod requirePreviousClosedPeriod(String factoryId, AccountingPeriod targetPeriod) {
        YearMonth target = YearMonth.of(targetPeriod.getYear(), targetPeriod.getMonth());
        YearMonth previousMonth = target.minusMonths(1);
        AccountingPeriod previousPeriod = accountingPeriodRepo
                .findByFactoryIdAndYearAndMonthAndDeletedAtIsNull(
                        factoryId, previousMonth.getYear(), previousMonth.getMonthValue())
                .orElseThrow(() -> new IllegalStateException(
                        "Previous CLOSED accounting period is required before inventory snapshot repair"));
        assertFactory(previousPeriod, factoryId, previousPeriod.getId());
        if (previousPeriod.getStatus() != AccountingPeriod.Status.CLOSED) {
            throw new IllegalStateException(
                    "Previous accounting period must be CLOSED before inventory snapshot repair");
        }
        return previousPeriod;
    }

    private PreviousSnapshotState validatePreviousSnapshotState(
            String factoryId, List<InventoryLedgerSnapshot> snapshots) {
        Map<MaterialKey, ClosingQuantities> closingByMaterial = new LinkedHashMap<>();
        for (InventoryLedgerSnapshot snapshot : snapshots) {
            String materialTypeId = snapshot.getMaterialTypeId();
            String unit = snapshot.getUnit();
            if (materialTypeId == null || materialTypeId.isBlank()
                    || unit == null || unit.isBlank() || snapshot.getClosingQty() == null) {
                throw new IllegalStateException(
                        "Previous inventory snapshot contains an incomplete material row");
            }
            MaterialKey key = new MaterialKey(materialTypeId, unit);
            if (closingByMaterial.putIfAbsent(key, closingQuantities(snapshot)) != null) {
                throw new IllegalStateException(
                        "Previous inventory snapshots contain duplicate material rows");
            }
        }

        Map<MaterialKey, RawMaterialType> materialTypesByKey = catalogByKey(factoryId);
        if (!materialTypesByKey.keySet().containsAll(closingByMaterial.keySet())
                || materialTypesByKey.keySet().stream().anyMatch(key -> !closingByMaterial.containsKey(key)
                    && !ledgerService.hasInvalidReversalLinks(factoryId, key.materialTypeId(), null))) {
            throw new IllegalStateException(
                    "Previous inventory snapshots do not match the factory material catalog");
        }
        return new PreviousSnapshotState(closingByMaterial, materialTypesByKey.keySet());
    }

    private Map<MaterialKey, RawMaterialType> catalogByKey(String factoryId) {
        Map<MaterialKey, RawMaterialType> materialTypesByKey = new LinkedHashMap<>();
        for (RawMaterialType materialType : materialTypeRepo.findByFactoryId(factoryId)) {
            String materialTypeId = materialType.getId();
            String unit = materialType.getUnit();
            if (materialTypeId == null || materialTypeId.isBlank()
                    || unit == null || unit.isBlank()) {
                throw new IllegalStateException("Factory material catalog contains an incomplete material row");
            }
            MaterialKey key = new MaterialKey(materialTypeId, unit);
            if (materialTypesByKey.putIfAbsent(key, materialType) != null) {
                throw new IllegalStateException("Factory material catalog contains duplicate material rows");
            }
        }
        return materialTypesByKey;
    }

    private List<InventoryLedgerLineDTO> validateLedgerOpeningBalances(
            String factoryId, AccountingPeriod targetPeriod, PreviousSnapshotState previous) {
        LedgerRead read = readAndIndexLedger(factoryId, targetPeriod,
                InventoryLedgerService.LedgerReadMode.STRICT_REPAIR);
        Map<MaterialKey, InventoryLedgerLineDTO> ledgerByMaterial = read.byMaterial();
        if (!ledgerByMaterial.keySet().equals(previous.catalog())) {
            throw new IllegalStateException(
                    "Inventory ledger material rows do not match the previous inventory snapshot");
        }
        for (var entry : ledgerByMaterial.entrySet()) {
            if (entry.getValue().isQuantityUnknown()) continue;
            ClosingQuantities closing = previous.closingByMaterial().get(entry.getKey());
            if (closing == null || entry.getValue().getOpeningQty().compareTo(closing.total()) != 0) {
                throw new IllegalStateException(
                        "Inventory ledger opening quantity does not match the previous snapshot");
            }
            // A strict ledger read only resolves a legacy opening when there is proof it is all-owned.
            BigDecimal customerClosing = closing.customer() == null ? BigDecimal.ZERO : closing.customer();
            if (entry.getValue().getCustomerOpeningQty().compareTo(customerClosing) != 0) {
                throw new IllegalStateException(
                        "Inventory ledger customer opening quantity does not match the previous snapshot");
            }
        }
        return read.lines();
    }

    /** One strict ledger read of the whole target month, with every row complete and unique per material. */
    private LedgerRead readAndIndexLedger(String factoryId, AccountingPeriod targetPeriod,
                                          InventoryLedgerService.LedgerReadMode mode) {
        YearMonth target = YearMonth.of(targetPeriod.getYear(), targetPeriod.getMonth());
        List<InventoryLedgerLineDTO> ledgerLines = ledgerService.getLedger(
                factoryId, target.atDay(1), target.atEndOfMonth(), null, mode);
        if (ledgerLines == null || ledgerLines.isEmpty()) {
            throw new IllegalStateException("Inventory ledger returned no rows for accounting period: "
                    + targetPeriod.getId());
        }
        Map<MaterialKey, InventoryLedgerLineDTO> ledgerByMaterial = new LinkedHashMap<>();
        for (InventoryLedgerLineDTO line : ledgerLines) {
            String materialTypeId = line.getMaterialTypeId();
            String unit = line.getUnit();
            if (materialTypeId == null || materialTypeId.isBlank()
                    || unit == null || unit.isBlank()
                    || (!line.isQuantityUnknown() && (line.getOpeningQty() == null || line.getClosingQty() == null
                        || line.getCustomerOpeningQty() == null || line.getCustomerClosingQty() == null))) {
                throw new IllegalStateException(
                        "Inventory ledger contains an incomplete opening balance row");
            }
            if (line.isQuantityUnknown() && !INVALID_SETTLEMENT_REVERSAL.equals(line.getUnknownReason())) {
                throw new IllegalStateException("Inventory ledger ownership or quantity is unknown for material "
                        + materialTypeId + ": " + line.getUnknownReason());
            }
            MaterialKey key = new MaterialKey(materialTypeId, unit);
            if (ledgerByMaterial.putIfAbsent(key, line) != null) {
                throw new IllegalStateException("Inventory ledger contains duplicate material rows");
            }
        }
        return new LedgerRead(ledgerLines, ledgerByMaterial);
    }

    private CreationResult createSnapshotsForPeriod(
            String factoryId, String accountingPeriodId, AccountingPeriod period,
            boolean requireNonEmptyLedger) {
        // 调用台账服务获取期末数据
        List<InventoryLedgerLineDTO> lines = ledgerService.getLedger(
                factoryId,
                YearMonth.of(period.getYear(), period.getMonth()).atDay(1),
                YearMonth.of(period.getYear(), period.getMonth()).atEndOfMonth(),
                null);
        Map<String, String> skipped = new LinkedHashMap<>();
        for (var line : lines) {
            if (line.isQuantityUnknown()) skipped.put(line.getMaterialTypeId(), line.getUnknownReason());
        }
        CreationResult result = createSnapshotsForPeriod(
                factoryId, accountingPeriodId, period, lines, requireNonEmptyLedger);
        if (!skipped.isEmpty()) {
            operationLogRepository.save(OperationLog.builder()
                    .factoryId(factoryId).userId(period.getClosedBy())
                    .module(REGENERATE_AUDIT_MODULE).action("CREATE_INVENTORY_SNAPSHOTS")
                    .entityType("AccountingPeriod").entityId(InventoryAuditIdentity.indexId(accountingPeriodId))
                    .newValue(Map.of("skippedMaterials", skipped, "accountingPeriodId", accountingPeriodId))
                    .summary("库存期末快照跳过 " + skipped.size() + " 个物料")
                    .success(Boolean.TRUE).build());
        }
        return result;
    }

    private CreationResult createSnapshotsForPeriod(
            String factoryId, String accountingPeriodId, AccountingPeriod period,
            List<InventoryLedgerLineDTO> lines, boolean requireNonEmptyLedger) {
        if (requireNonEmptyLedger && (lines == null || lines.isEmpty())) {
            throw new IllegalStateException("Inventory ledger returned no rows for accounting period: "
                    + accountingPeriodId);
        }

        int upsertCount = 0;
        List<String> createdMaterialTypeIds = new java.util.ArrayList<>();
        for (InventoryLedgerLineDTO line : knownLines(factoryId, accountingPeriodId, lines)) {
            if (line.getClosingQty() == null) {
                if (requireNonEmptyLedger) {
                    throw new IllegalStateException(
                            "Inventory ledger contains a null closing quantity during strict repair");
                }
                continue; // 普通结账保留历史行为: 跳过未提供期末数量的行
            }

            // 幂等 upsert: 查 existing
            List<InventoryLedgerSnapshot> existing = snapshotRepo.findLatestBeforePeriod(
                    factoryId, line.getMaterialTypeId(), SnapshotType.PERIOD_CLOSE,
                    period.getYear() * 100 + period.getMonth() + 1); // 查本期 = 下一月前的最近快照
            // 找到本期快照 (同 accountingPeriodId)
            boolean newSnapshot = existing.stream()
                    .noneMatch(s -> accountingPeriodId.equals(s.getAccountingPeriodId()));
            // Closing can be retried. Only the audited regeneration path may replace a frozen row.
            if (!newSnapshot && period.getStatus() == AccountingPeriod.Status.CLOSED) {
                continue;
            }
            InventoryLedgerSnapshot snap = existing.stream()
                    .filter(s -> accountingPeriodId.equals(s.getAccountingPeriodId()))
                    .findFirst()
                    .orElseGet(() -> {
                        InventoryLedgerSnapshot s = new InventoryLedgerSnapshot();
                        s.setId(UUID.randomUUID().toString());
                        s.setFactoryId(factoryId);
                        s.setAccountingPeriodId(accountingPeriodId);
                        s.setMaterialTypeId(line.getMaterialTypeId());
                        s.setSnapshotType(SnapshotType.PERIOD_CLOSE);
                        return s;
                    });

            copyClosing(snap, line);

            snapshotRepo.save(snap);
            upsertCount++;
            if (newSnapshot) {
                createdMaterialTypeIds.add(line.getMaterialTypeId());
            }
        }

        log.info("[SP11] createForPeriod: factoryId={} accountingPeriodId={} period={}/{} upserted={}",
                factoryId, accountingPeriodId, period.getYear(), period.getMonth(), upsertCount);
        return new CreationResult(createdMaterialTypeIds.size(), List.copyOf(createdMaterialTypeIds));
    }

    private static List<InventoryLedgerLineDTO> knownLines(String factoryId, String periodId,
                                                           List<InventoryLedgerLineDTO> lines) {
        for (var line : lines) {
            if (line.isQuantityUnknown()) {
                boolean unresolved = "OWNERSHIP_UNRESOLVED".equals(line.getUnknownReason())
                        || "LEGACY_OWNERSHIP_UNKNOWN".equals(line.getUnknownReason());
                // Strict repair/regeneration validate ownership before reaching this filter.
                if (!unresolved && !INVALID_SETTLEMENT_REVERSAL.equals(line.getUnknownReason())) {
                    throw new IllegalStateException("Cannot carry inventory balance for material "
                            + line.getMaterialTypeId() + ": " + line.getUnknownReason());
                }
                log.warn("Skipping inventory snapshot factory={} period={} material={} reason={}",
                        factoryId, periodId, line.getMaterialTypeId(), line.getUnknownReason());
            }
        }
        return lines.stream().filter(line -> !line.isQuantityUnknown()).toList();
    }

    /** The closing figures a snapshot row freezes from one ledger line (close, repair and regenerate share it). */
    private static void copyClosing(InventoryLedgerSnapshot snap, InventoryLedgerLineDTO line) {
        snap.setMaterialCode(line.getMaterialCode());
        snap.setMaterialName(line.getMaterialName());
        snap.setUnit(line.getUnit());
        snap.setClosingQty(java.util.Objects.requireNonNull(line.getClosingQty(), "closingQty"));
        snap.setCustomerClosingQty(java.util.Objects.requireNonNull(line.getCustomerClosingQty(), "customerClosingQty"));
        // The issue rate excludes adjustments. The frozen balance price includes
        // them and keeps the existing rule that sampling does not change money.
        BigDecimal pricedQty = line.getClosingQty().subtract(line.getCustomerClosingQty())
                .add(line.getSampleConsumptionQty() == null ? BigDecimal.ZERO : line.getSampleConsumptionQty())
                .subtract(line.getCustomerSampleConsumptionQty() == null ? BigDecimal.ZERO : line.getCustomerSampleConsumptionQty());
        snap.setClosingUnitPrice(line.getClosingAmount() == null || pricedQty.signum() <= 0 ? null
                : line.getClosingAmount().divide(pricedQty, 4, java.math.RoundingMode.HALF_UP));
        snap.setClosingAmount(line.getClosingAmount());         // null if price-sensitive
    }

    private record CreationResult(int createdCount, List<String> materialTypeIds) {
    }

    private record LedgerRead(List<InventoryLedgerLineDTO> lines,
                              Map<MaterialKey, InventoryLedgerLineDTO> byMaterial) {
    }

    private record MaterialKey(String materialTypeId, String unit) {
    }

    private static ClosingQuantities closingQuantities(InventoryLedgerSnapshot snapshot) {
        return new ClosingQuantities(snapshot.getClosingQty(), snapshot.getCustomerClosingQty());
    }

    private record ClosingQuantities(BigDecimal total, BigDecimal customer) {
    }

    private record PreviousSnapshotState(Map<MaterialKey, ClosingQuantities> closingByMaterial,
                                         java.util.Set<MaterialKey> catalog) {
    }
}

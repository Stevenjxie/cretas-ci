package com.cretas.aims.service.impl;

import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.entity.QualityInspection;
import com.cretas.aims.entity.QualityReturnOrder;
import com.cretas.aims.entity.enums.QualityReturnStatus;
import com.cretas.aims.entity.enums.QualityReturnTargetType;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.ResourceNotFoundException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.QualityInspectionRepository;
import com.cretas.aims.repository.QualityReturnOrderRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.SupplierRepository;
import com.cretas.aims.repository.WorkProcessRepository;
import com.cretas.aims.repository.workprocess.WorkProcessTaskRepository;
import com.cretas.aims.service.outsource.OutsourceService;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.security.DataScopeContext;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.annotation.DataScope;
import com.cretas.aims.service.QualityReturnOrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.ArrayList;
import java.util.List;

/**
 * Sprint4-H Q-RETURN-1: 质检退回单业务实现.
 *
 * <p>状态机:
 * <pre>
 *   createDraft()  → DRAFT
 *   confirm()      DRAFT      → CONFIRMED
 *   ship()         CONFIRMED  → SHIPPED
 *   cancelDraft()  DRAFT      → 软删
 * </pre>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QualityReturnOrderServiceImpl implements QualityReturnOrderService {

    private static final DateTimeFormatter DATE_KEY = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final QualityReturnOrderRepository returnOrderRepository;
    private final QualityInspectionRepository inspectionRepository;
    private final SupplierRepository supplierRepository;
    private final MaterialBatchRepository materialBatchRepository;
    private final ProductionBatchRepository productionBatchRepository;
    private final WorkProcessTaskRepository taskRepository;
    private final WorkProcessRepository workProcessRepository;
    private final OutsourceService outsourceService;
    private final UnitContractService unitContractService;

    /** Sprint 6 W2-B: 数据权限解析器 (optional). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DataScopeResolver dataScopeResolver;

    @Override
    @Transactional
    public QualityReturnOrder createDraft(String factoryId, String qualityInspectionId,
                                           QualityReturnTargetType targetType, String targetId,
                                           String targetName, String materialId,
                                           BigDecimal quantity, String unit, String reason, Long createdBy) {
        return createDraft(factoryId, qualityInspectionId, targetType, targetId, targetName,
                materialId, quantity, unit, reason, new SourceLink(null, null), createdBy);
    }

    @Override
    @Transactional
    public QualityReturnOrder createDraft(String factoryId, String qualityInspectionId,
                                           QualityReturnTargetType targetType, String targetId,
                                           String targetName, String materialId,
                                           BigDecimal quantity, String unit, String reason,
                                           SourceLink source, Long createdBy) {
        validateQuantity(quantity);
        QualityInspection inspection = requireInspection(factoryId, qualityInspectionId);
        String returnNumber = generateReturnNumber(factoryId);

        QualityReturnOrder order = QualityReturnOrder.builder()
                .factoryId(factoryId)
                .returnNumber(returnNumber)
                .qualityInspectionId(qualityInspectionId)
                .targetType(targetType)
                .targetId(targetId)
                .targetName(targetName)
                .materialId(materialId)
                .quantity(quantity)
                .unit(unit)
                .reason(reason)
                .status(QualityReturnStatus.DRAFT)
                .createdBy(createdBy)
                .build();
        validateTarget(order, inspection, source, true);
        QualityReturnOrder saved = returnOrderRepository.save(order);
        log.info("创建质检退回单草稿: returnNumber={}, target={}/{}, qty={}",
                returnNumber, targetType, targetId, quantity);
        return saved;
    }

    @Override
    @Transactional
    public QualityReturnOrder updateDraft(String factoryId, String id,
                                           QualityReturnTargetType targetType, String targetId,
                                           String targetName, String materialId,
                                           BigDecimal quantity, String unit, String reason, SourceLink source) {
        QualityReturnOrder order = lock(factoryId, id);
        requireStatus(order, QualityReturnStatus.DRAFT);
        boolean targetChanged = (targetType != null && targetType != order.getTargetType())
                || (targetId != null && !targetId.equals(order.getTargetId()));
        if (targetType != null) order.setTargetType(targetType);
        if (targetId != null) order.setTargetId(targetId);
        if (targetName != null) order.setTargetName(targetName);
        if (materialId != null) order.setMaterialId(materialId);
        if (quantity != null) {
            validateQuantity(quantity);
            order.setQuantity(quantity);
        }
        if (unit != null) order.setUnit(unit);
        if (reason != null) order.setReason(reason);
        if (source != null || targetChanged || order.getSourceBatchId() != null || materialId != null || unit != null
                || order.getTargetType() == QualityReturnTargetType.WORK_PROCESS) {
            SourceLink effectiveSource = source != null ? source : targetChanged
                    ? new SourceLink(null, null)
                    : new SourceLink(order.getOutsourceLineId(), order.getSourceBatchId());
            validateTarget(order, requireInspection(factoryId, order.getQualityInspectionId()), effectiveSource,
                    unit != null || targetChanged);
        }
        return returnOrderRepository.save(order);
    }

    @Override
    @Transactional
    public QualityReturnOrder confirm(String factoryId, String id, Long operatorId) {
        QualityReturnOrder order = lock(factoryId, id);
        requireStatus(order, QualityReturnStatus.DRAFT);
        order.setStatus(QualityReturnStatus.CONFIRMED);
        order.setConfirmedAt(LocalDateTime.now());
        order.setConfirmedBy(operatorId);
        QualityReturnOrder saved = returnOrderRepository.save(order);
        log.info("确认退回单: returnNumber={}, confirmedBy={}", saved.getReturnNumber(), operatorId);
        return saved;
    }

    @Override
    @Transactional
    public QualityReturnOrder ship(String factoryId, String id,
                                    String shippingTrackingNo, Long operatorId) {
        return ship(factoryId, id, shippingTrackingNo, operatorId, false);
    }

    @Override
    @Transactional
    public QualityReturnOrder shipForRework(String factoryId, String id, String shippingTrackingNo, Long operatorId) {
        return ship(factoryId, id, shippingTrackingNo, operatorId, true);
    }

    private QualityReturnOrder ship(String factoryId, String id, String shippingTrackingNo,
                                    Long operatorId, boolean rework) {
        QualityReturnOrder order = lock(factoryId, id);
        requireStatus(order, QualityReturnStatus.CONFIRMED);
        boolean linked = order.getTargetType() == QualityReturnTargetType.SUBCONTRACT
                && trimmed(order.getOutsourceLineId()) != null;
        if (order.getTargetType() == QualityReturnTargetType.WORK_PROCESS || linked != rework) {
            throw new BusinessException(409, ErrorMessages.text("qualityReturn.shipAction"))
                    .withHint(ErrorMessages.text("qualityReturn.shipActionHint"));
        }
        if (trimmed(shippingTrackingNo) == null || shippingTrackingNo.trim().length() > 128) {
            throw new BusinessException(400, ErrorMessages.text("qualityReturn.tracking"))
                    .withHint(ErrorMessages.text("qualityReturn.trackingHint"));
        }
        if (rework) {
            outsourceService.returnGoodsForQualityReturn(factoryId, order, operatorId);
        }
        order.setStatus(QualityReturnStatus.SHIPPED);
        order.setShippedAt(LocalDateTime.now());
        order.setShippedBy(operatorId);
        order.setShippingTrackingNo(shippingTrackingNo.trim());
        QualityReturnOrder saved = returnOrderRepository.save(order);
        log.info("发出退回单: returnNumber={}, tracking={}, shippedBy={}",
                saved.getReturnNumber(), shippingTrackingNo, operatorId);
        return saved;
    }

    @Override
    @Transactional
    public QualityReturnOrder close(String factoryId, String id, String conclusion, Long operatorId) {
        QualityReturnOrder order = lock(factoryId, id);
        if (order.getStatus() != QualityReturnStatus.SHIPPED) {
            requireStatus(order, QualityReturnStatus.CONFIRMED);
        }
        return resolve(order, QualityReturnStatus.CLOSED, conclusion, operatorId);
    }

    @Override
    @Transactional
    public QualityReturnOrder voidConfirmed(String factoryId, String id, String reason, Long operatorId) {
        QualityReturnOrder order = lock(factoryId, id);
        requireStatus(order, QualityReturnStatus.CONFIRMED);
        return resolve(order, QualityReturnStatus.VOIDED, reason, operatorId);
    }

    private QualityReturnOrder resolve(QualityReturnOrder order, QualityReturnStatus status,
                                      String detail, Long operatorId) {
        String resolution = trimmed(detail);
        if (resolution == null || resolution.length() > 500) {
            throw new BusinessException(400, ErrorMessages.text("qualityReturn.resolution"))
                    .withHint(ErrorMessages.text("qualityReturn.resolutionHint"));
        }
        order.setResolution(resolution);
        order.setResolvedAt(LocalDateTime.now());
        order.setResolvedBy(operatorId);
        order.setStatus(status);
        return returnOrderRepository.save(order);
    }

    @Override
    @Transactional
    public void cancelDraft(String factoryId, String id) {
        QualityReturnOrder order = lock(factoryId, id);
        requireStatus(order, QualityReturnStatus.DRAFT);
        order.softDelete();
        returnOrderRepository.save(order);
        log.info("撤销退回单草稿: returnNumber={}", order.getReturnNumber());
    }

    @Override
    @Transactional(readOnly = true)
    public QualityReturnOrder get(String factoryId, String id) {
        QualityReturnOrder order = returnOrderRepository.findByIdAndFactoryId(id, factoryId)
                .orElseThrow(() -> new ResourceNotFoundException("退回单不存在或不属于当前工厂"));
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, order.getCreatedBy(), "quality_return_orders");
        return order;
    }

    private QualityReturnOrder lock(String factoryId, String id) {
        QualityReturnOrder order = returnOrderRepository.findByIdAndFactoryIdForUpdate(id, factoryId)
                .orElseThrow(() -> new ResourceNotFoundException("退回单不存在或不属于当前工厂"));
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, order.getCreatedBy(), "quality_return_orders");
        return order;
    }

    private QualityInspection requireInspection(String factoryId, String inspectionId) {
        if (trimmed(inspectionId) == null) {
            throw new BusinessException(400, ErrorMessages.text("qualityReturn.inspection"))
                    .withHint(ErrorMessages.text("qualityReturn.inspectionHint"));
        }
        return inspectionRepository.findByIdAndFactoryId(inspectionId.trim(), factoryId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorMessages.text("qualityReturn.inspection")));
    }

    @Override
    @Transactional(readOnly = true)
    public List<TargetOption> targets(String factoryId, String inspectionId) {
        QualityInspection inspection = requireInspection(factoryId, inspectionId);
        requireReturnableInspection(inspection);
        List<TargetOption> options = new ArrayList<>();
        if (inspection.getMaterialBatchId() != null) {
            materialBatchRepository.findByIdAndFactoryId(inspection.getMaterialBatchId(), factoryId)
                    .filter(batch -> batch.getSupplierId() != null && batch.getMaterialTypeId() != null)
                    .ifPresent(batch -> supplierRepository.findByIdAndFactoryId(batch.getSupplierId(), factoryId)
                            .ifPresent(supplier -> options.add(new TargetOption(QualityReturnTargetType.SUPPLIER,
                                    supplier.getId(), supplier.getName(), null, batch.getId(),
                                    batch.getQuantityUnit(), null))));
        } else if (inspection.getProductionBatchId() != null
                && productionBatchRepository.findByIdAndFactoryId(inspection.getProductionBatchId(), factoryId).isPresent()) {
            taskRepository.findByFactoryIdAndProductionBatchIdOrderByProcessOrderAsc(
                            factoryId, inspection.getProductionBatchId()).stream()
                    .filter(task -> !Boolean.TRUE.equals(task.getIsOutsourced()))
                    .forEach(task -> workProcessRepository.findByFactoryIdAndId(factoryId, task.getWorkProcessId())
                            .ifPresent(process -> options.add(new TargetOption(QualityReturnTargetType.WORK_PROCESS,
                                    task.getId().toString(), process.getProcessName(), null, null,
                                    task.getPlannedUnit(), null))));
        }
        options.addAll(outsourceService.qualityReturnTargets(factoryId, inspection));
        return options;
    }

    private void validateTarget(QualityReturnOrder order, QualityInspection inspection, SourceLink source,
                                boolean validateProcessUnit) {
        String targetId = trimmed(order.getTargetId());
        String orderNo = source == null ? null : trimmed(source.sourceOrderNo());
        boolean subcontract = order.getTargetType() == QualityReturnTargetType.SUBCONTRACT;
        if (order.getTargetType() == null || (!subcontract && targetId == null)) {
            throw new BusinessException(400, ErrorMessages.text("qualityReturn.target"))
                    .withHint(ErrorMessages.text("qualityReturn.targetHint"));
        }
        if (!subcontract && orderNo != null) {
            throw sourceMismatch();
        }
        requireReturnableInspection(inspection);
        order.setQualityInspectionId(inspection.getId());
        order.setTargetId(targetId);
        order.setOutsourceLineId(null);
        order.setSourceBatchId(null);
        String factoryId = order.getFactoryId();
        String lineId = source == null ? null : trimmed(source.outsourceLineId());
        String batchId = source == null ? null : trimmed(source.sourceBatchId());
        String requestedUnit = trimmed(order.getUnit());
        switch (order.getTargetType()) {
            case SUPPLIER -> {
                var supplier = supplierRepository.findByIdAndFactoryId(targetId, factoryId)
                        .orElseThrow(QualityReturnOrderServiceImpl::sourceMismatch);
                String inspectionBatch = inspection.getMaterialBatchId();
                if (inspectionBatch == null || (batchId != null && !batchId.equals(inspectionBatch)) || lineId != null) {
                    throw sourceMismatch();
                }
                var batch = materialBatchRepository.findByIdAndFactoryId(inspectionBatch, factoryId)
                        .filter(value -> targetId.equals(value.getSupplierId()) && value.getMaterialTypeId() != null)
                        .orElseThrow(QualityReturnOrderServiceImpl::sourceMismatch);
                if (order.getMaterialId() != null && !Objects.equals(order.getMaterialId(), batch.getMaterialTypeId())) {
                    throw sourceMismatch();
                }
                validateUnit(factoryId, requestedUnit, batch.getQuantityUnit());
                order.setMaterialId(batch.getMaterialTypeId());
                order.setSourceBatchId(batch.getId());
                order.setTargetName(supplier.getName());
                order.setUnit(batch.getQuantityUnit());
            }
            case SUBCONTRACT -> {
                if (order.getMaterialId() != null) {
                    throw sourceMismatch();
                }
                if (orderNo != null) {
                    var option = outsourceService.resolveQualityReturnSource(factoryId, inspection, orderNo,
                            targetId, lineId, batchId);
                    order.setTargetId(option.id());
                    lineId = option.outsourceLineId();
                    batchId = option.sourceBatchId();
                }
                outsourceService.linkQualityReturn(factoryId, order, inspection, lineId, batchId);
                validateUnit(factoryId, requestedUnit, order.getUnit());
            }
            case WORK_PROCESS -> {
                if (lineId != null || batchId != null || inspection.getMaterialBatchId() != null
                        || inspection.getProductionBatchId() == null) {
                    throw sourceMismatch();
                }
                productionBatchRepository.findByIdAndFactoryId(inspection.getProductionBatchId(), factoryId)
                        .orElseThrow(QualityReturnOrderServiceImpl::sourceMismatch);
                var task = taskRepository.findByFactoryIdAndProductionBatchIdOrderByProcessOrderAsc(
                                factoryId, inspection.getProductionBatchId()).stream()
                        .filter(value -> targetId.equals(value.getId().toString()) && !Boolean.TRUE.equals(value.getIsOutsourced()))
                        .findFirst().orElseThrow(QualityReturnOrderServiceImpl::sourceMismatch);
                order.setMaterialId(null);
                order.setTargetName(workProcessRepository.findByFactoryIdAndId(factoryId, task.getWorkProcessId())
                        .orElseThrow(QualityReturnOrderServiceImpl::sourceMismatch).getProcessName());
                if (validateProcessUnit) {
                    validateUnit(factoryId, requestedUnit, task.getPlannedUnit());
                    order.setUnit(task.getPlannedUnit());
                }
            }
        }
    }

    private static void requireReturnableInspection(QualityInspection inspection) {
        if (!"FAIL".equals(inspection.getResult()) && !"FAILED".equals(inspection.getResult())
                && !"CONDITIONAL".equals(inspection.getResult())) {
            throw new BusinessException(409, ErrorMessages.text("qualityReturn.passed"))
                    .withHint(ErrorMessages.text("qualityReturn.inspectionHint"));
        }
    }

    private static BusinessException sourceMismatch() {
        return new BusinessException(409, ErrorMessages.text("qualityReturn.sourceMismatch"))
                .withHint(ErrorMessages.text("qualityReturn.sourceMismatchHint"));
    }

    private void validateUnit(String factoryId, String requestedUnit, String sourceUnit) {
        if (requestedUnit == null) {
            return;
        }
        if (trimmed(sourceUnit) == null) {
            throw new BusinessException(400, ErrorMessages.text("qualityReturn.unit"))
                    .withHint(ErrorMessages.text("qualityReturn.sourceUnitMissingHint"));
        }
        if (!unitContractService.areEquivalent(factoryId, requestedUnit, sourceUnit)) {
            throw new BusinessException(400, ErrorMessages.text("qualityReturn.unit"))
                    .withHint(ErrorMessages.text("qualityReturn.unitHint", "unit", sourceUnit));
        }
    }

    private static void requireStatus(QualityReturnOrder order, QualityReturnStatus expected) {
        if (order.getStatus() != expected) {
            throw new BusinessException(409, ErrorMessages.text("qualityReturn.state"))
                    .withHint(ErrorMessages.text("qualityReturn.stateHint"));
        }
    }

    private static void validateQuantity(BigDecimal quantity) {
        if (quantity == null || quantity.signum() <= 0 || quantity.stripTrailingZeros().scale() > 4
                || quantity.compareTo(new BigDecimal("100000000000")) >= 0) {
            throw new BusinessException(400, ErrorMessages.text("qualityReturn.quantity"))
                    .withHint(ErrorMessages.text("qualityReturn.quantityHint"));
        }
    }

    private static String trimmed(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    @Override
    @Transactional(readOnly = true)
    @DataScope("created_by")  // Sprint 6 W2-B — RBAC 第 2 维 (数据权限) sweep
    public PageResponse<QualityReturnOrder> list(String factoryId,
                                                  QualityReturnStatus status,
                                                  QualityReturnTargetType targetType,
                                                  String qualityInspectionId,
                                                  String targetId,
                                                  LocalDateTime fromDate,
                                                  LocalDateTime toDate,
                                                  int page, int size) {
        Pageable pageable = PageRequest.of(
                Math.max(0, page - 1),
                Math.max(1, Math.min(size, 200)),
                Sort.by(Sort.Direction.DESC, "createdAt"));

        // Sprint 6 W2-B: 应用 DataScope.
        DataScopeContext dsCtx = DataScopeContext.current();
        Page<QualityReturnOrder> result;
        if (dsCtx != null && dsCtx.isFiltered() && dsCtx.getUserId() != null) {
            com.cretas.aims.entity.enums.DataScope scope = dsCtx.getScope();
            java.util.List<Long> chain;
            if (scope == com.cretas.aims.entity.enums.DataScope.SELF) {
                chain = java.util.List.of(dsCtx.getUserId());
            } else if (scope == com.cretas.aims.entity.enums.DataScope.SELF_AND_BELOW
                    || scope == com.cretas.aims.entity.enums.DataScope.DEPT_AND_BELOW) {
                chain = dataScopeResolver != null
                        ? dataScopeResolver.resolveCreatedByChain(dsCtx)
                        : java.util.List.of(dsCtx.getUserId());
                if (chain == null || chain.isEmpty()) chain = java.util.List.of(dsCtx.getUserId());
            } else {
                chain = null;  // CUSTOM defer
            }
            if (chain != null) {
                log.debug("DataScope {} for quality returns: chain size={}", scope, chain.size());
                result = returnOrderRepository.findByFiltersAndCreatedByIn(
                        factoryId, status, targetType, qualityInspectionId, targetId,
                        fromDate, toDate, chain, pageable);
                return PageResponse.of(result.getContent(), result.getNumber() + 1,
                        result.getSize(), result.getTotalElements());
            }
        }

        result = returnOrderRepository.findByFilters(
                factoryId, status, targetType, qualityInspectionId, targetId,
                fromDate, toDate, pageable);
        return PageResponse.of(result.getContent(), result.getNumber() + 1,
                result.getSize(), result.getTotalElements());
    }

    /**
     * 生成 returnNumber: QR-YYYYMMDD-NNN.
     * 当日序号通过 repository.countByFactoryAndDay +1 得到.
     */
    private String generateReturnNumber(String factoryId) {
        LocalDate today = LocalDate.now();
        LocalDateTime dayStart = today.atStartOfDay();
        LocalDateTime nextDay = today.plusDays(1).atStartOfDay();
        long count = returnOrderRepository.countByFactoryAndDay(factoryId, dayStart, nextDay);
        return String.format("QR-%s-%03d", today.format(DATE_KEY), count + 1);
    }
}

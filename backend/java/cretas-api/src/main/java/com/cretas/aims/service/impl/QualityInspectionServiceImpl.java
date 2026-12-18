package com.cretas.aims.service.impl;

import com.cretas.aims.dto.common.PageRequest;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.entity.ProductionAlert;
import com.cretas.aims.entity.QualityInspection;
import com.cretas.aims.event.ProductionAlertEvent;
import com.cretas.aims.exception.EntityNotFoundException;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.enums.QualityStatus;
import com.cretas.aims.repository.ProductionAlertRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.QualityInspectionRepository;
import com.cretas.aims.service.QualityInspectionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 质量检验服务实现
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2025-01-19
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QualityInspectionServiceImpl implements QualityInspectionService {

    private final QualityInspectionRepository qualityInspectionRepository;
    private final ProductionAlertRepository productionAlertRepository;
    private final ApplicationEventPublisher eventPublisher;

    @org.springframework.beans.factory.annotation.Autowired
    private ProductionBatchRepository productionBatchRepository;

    /**
     * 🔒🔒 QC 生产门 (食品安全): 质检判 FAILED 时用于隔离该生产计划已入库的可售成品批次。
     * Required: a missing isolation repository must not silently leave failed goods sellable.
     */
    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository finishedGoodsBatchRepository;

    /** Canvas V2: DB-driven validation rules */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.engine.ValidationRuleEvaluator validationRuleEvaluator;

    /**
     * Round 10 Task 4 — Canvas Integration Template 5th service to receive this hook.
     * Writes factory-configured dynamic fields into the cf_* columns on
     * quality_inspections so downstream readers (reports, trigger chains, exports)
     * can read them without cracking open the legacy JSONB custom_fields column.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.engine.DynamicFieldService dynamicFieldService;

    private void runConfiguredValidation(String factoryId, String operation, java.util.Map<String, Object> context) {
        if (validationRuleEvaluator == null) return;
        try {
            validationRuleEvaluator.validate(factoryId, "quality_inspection", operation, context);
        } catch (com.cretas.aims.exception.BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Canvas validation non-blocking error: {}", e.getMessage());
        }
    }

    @Override
    public PageResponse<QualityInspection> getInspections(String factoryId, String productionBatchId, PageRequest pageRequest) {
        log.info("分页查询质量检验记录: factoryId={}, productionBatchId={}, page={}, size={}",
                factoryId, productionBatchId, pageRequest.getPage(), pageRequest.getSize());

        org.springframework.data.domain.PageRequest springPageRequest =
                org.springframework.data.domain.PageRequest.of(
                    pageRequest.getPage() - 1,
                    pageRequest.getSize()
                );

        Page<QualityInspection> page;
        if (productionBatchId != null && !productionBatchId.trim().isEmpty()) {
            page = qualityInspectionRepository.findByFactoryIdAndProductionBatchId(
                    factoryId, Long.parseLong(productionBatchId), springPageRequest);
        } else {
            page = qualityInspectionRepository.findByFactoryId(factoryId, springPageRequest);
        }

        PageResponse<QualityInspection> response = new PageResponse<>();
        response.setContent(page.getContent());
        response.setPage(pageRequest.getPage());
        response.setSize(pageRequest.getSize());
        response.setTotalElements(page.getTotalElements());
        response.setTotalPages(page.getTotalPages());
        response.setFirst(page.isFirst());
        response.setLast(page.isLast());

        log.info("查询成功: 共{}条记录", page.getTotalElements());
        return response;
    }

    @Override
    public PageResponse<QualityInspection> getInspectionsFiltered(String factoryId, String productionBatchId,
                                                                  String result, java.time.LocalDate inspectionDateFrom,
                                                                  java.time.LocalDate inspectionDateTo,
                                                                  String checkTypePattern, PageRequest pageRequest) {
        if (inspectionDateFrom != null && inspectionDateTo != null && inspectionDateFrom.isAfter(inspectionDateTo)) {
            throw new com.cretas.aims.exception.BusinessException(400,
                    "检验日期范围不成立: 开始 " + inspectionDateFrom + " 晚于结束 " + inspectionDateTo)
                    .withHint("请把开始日期改成不晚于结束日期");
        }
        Long batchId = null;
        if (productionBatchId != null && !productionBatchId.trim().isEmpty()) {
            try {
                batchId = Long.parseLong(productionBatchId.trim());
            } catch (NumberFormatException e) {
                throw new com.cretas.aims.exception.BusinessException(400, "批次ID不是数字: " + productionBatchId)
                        .withHint("请提供生产批次的数字ID");
            }
        }
        Page<QualityInspection> page = qualityInspectionRepository.searchFiltered(factoryId, batchId,
                result == null || result.isBlank() ? null : result,
                inspectionDateFrom, inspectionDateTo,
                checkTypePattern == null || checkTypePattern.isBlank() ? null : checkTypePattern,
                org.springframework.data.domain.PageRequest.of(pageRequest.getPage() - 1, pageRequest.getSize()));
        PageResponse<QualityInspection> response = new PageResponse<>();
        response.setContent(page.getContent());
        response.setPage(pageRequest.getPage());
        response.setSize(pageRequest.getSize());
        response.setTotalElements(page.getTotalElements());
        response.setTotalPages(page.getTotalPages());
        response.setFirst(page.isFirst());
        response.setLast(page.isLast());
        return response;
    }

    @Override
    public QualityInspection getInspectionById(String factoryId, String inspectionId) {
        log.info("获取质量检验记录详情: factoryId={}, inspectionId={}", factoryId, inspectionId);

        return qualityInspectionRepository.findById(inspectionId)
                .filter(inspection -> inspection.getFactoryId().equals(factoryId))
                .orElseThrow(() -> new EntityNotFoundException("QualityInspection", inspectionId));
    }

    @Override
    @Transactional
    public QualityInspection createInspection(String factoryId, QualityInspection inspection) {
        runConfiguredValidation(factoryId, "CREATE", java.util.Map.of(
            "result", inspection.getResult() != null ? inspection.getResult() : ""));
        log.info("创建质量检验记录: factoryId={}, productionBatchId={}",
                factoryId, inspection.getProductionBatchId());

        /*
         * 自动建任务先落一条 PENDING，之后质检员提交的是同一项任务的判定。
         * 只复用未决行；PASS/FAIL/CONDITIONAL 之间仍然保留为独立观测，避免
         * 把真实复检历史压成一条。复用后继续走本方法原有的 propagation、FAIL
         * 告警和成品隔离路径，不能退回到只 updateInspection 的旁路。
         */
        QualityInspection target = inspection;
        if (inspection.getProductionBatchId() != null
                && inspection.getResult() != null
                && !isPendingResult(inspection.getResult())) {
            java.util.List<QualityInspection> existing = qualityInspectionRepository
                    .findByFactoryIdAndProductionBatchIdForUpdate(factoryId, inspection.getProductionBatchId());
            java.util.List<QualityInspection> pendingRows = existing == null ? java.util.List.of() : existing.stream()
                    .filter(row -> row != null && isPendingResult(row.getResult()))
                    .toList();
            if (pendingRows.size() > 1) {
                throw new com.cretas.aims.exception.BusinessException(409,
                        "同一生产批次存在多个待检质检任务，已停止提交，请先由质量管理员核对任务")
                        .withCode("QUALITY_PENDING_AMBIGUOUS");
            }
            boolean hasCompletedObservation = existing != null && existing.stream()
                    .anyMatch(row -> row != null && isTerminalInspectionResult(row.getResult()));
            QualityInspection pending = !hasCompletedObservation && !pendingRows.isEmpty()
                    ? pendingRows.get(0) : null;
            if (pending != null) {
                target = pending;
                target.setFactoryId(factoryId);
                target.setInspectorId(inspection.getInspectorId());
                target.setInspectionDate(inspection.getInspectionDate());
                target.setSampleSize(inspection.getSampleSize());
                target.setSampleUnit(inspection.getSampleUnit());
                target.setPassCount(inspection.getPassCount());
                target.setFailCount(inspection.getFailCount());
                target.setPassRate(inspection.getPassRate());
                target.setResult(inspection.getResult());
                target.setNotes(inspection.getNotes());
                target.setInspectionMode(inspection.getInspectionMode());
                if (inspection.getInspectionStage() != null) {
                    target.setInspectionStage(inspection.getInspectionStage());
                    target.setInspectionObjectType(inspection.getInspectionObjectType());
                    target.setInspectionObjectId(inspection.getInspectionObjectId());
                    target.setInspectionObjectNumber(inspection.getInspectionObjectNumber());
                }
                if (inspection.getStandardSnapshot() != null) {
                    target.setStandardSnapshot(inspection.getStandardSnapshot());
                }
                if (inspection.getCustomFields() != null && !inspection.getCustomFields().isEmpty()) {
                    target.setCustomFields(inspection.getCustomFields());
                }
            }
        }

        // 生成UUID作为ID
        if (target.getId() == null || target.getId().trim().isEmpty()) {
            target.setId(java.util.UUID.randomUUID().toString());
        }

        target.setFactoryId(factoryId);
        QualityInspection saved = qualityInspectionRepository.save(target);

        log.info("质量检验记录创建成功: inspectionId={}", saved.getId());

        // Round 10 Fix Task 4 (R8-α Gap #3 per-module template): persist Canvas V3
        // dynamic fields into cf_* columns on quality_inspections. Customer-configured
        // fields (二次复检结果, 异常照片链接, 设备状态标记, etc.) now land in dedicated
        // columns — previously they only lived in the legacy JSONB custom_fields column
        // which downstream readers don't consult. Silent failure here must not break
        // QI creation or downstream alert publishing.
        if (dynamicFieldService != null && saved.getCustomFields() != null && !saved.getCustomFields().isEmpty()) {
            try {
                dynamicFieldService.setDynamicFields(factoryId, "quality_inspection", saved.getId(), saved.getCustomFields());
            } catch (Exception e) {
                log.warn("Canvas dynamic fields save failed for quality inspection {}: {}", saved.getId(), e.getMessage());
            }
        }

        propagateToProductionBatch(saved);

        // QI FAIL → 自动创建告警 + 发送通知
        publishProductionFailureAlert(saved);

        return saved;
    }

    private void propagateToProductionBatch(QualityInspection inspection) {
        // Writes back ONLY qualityStatus (PASS/FAIL/CONDITIONAL) from the latest
        // inspection. batch.yieldRate has a different meaning — it is the batch's
        // production yield (goodQuantity / actualQuantity) computed in
        // ProductionBatch.recalculate() on production events. Inspection.passRate
        // is an audit sampling ratio (passCount / sampleSize) and must not
        // overwrite the production yield.
        Long batchId = inspection.getProductionBatchId();
        if (batchId == null) return;
        // #1548 第二轮审查 3: 先拿这批的行锁再改状态、再隔离成品 —— 计划级放行在读兄弟批次状态之前锁住计划所有批次,
        // 两边因此串行: 放行先拿到锁 ⇒ 这里等它提交后再隔离 (读得到它放出去的成品); 这里先拿到 ⇒ 放行读到 FAILED, 整计划不放。
        productionBatchRepository.findByIdAndFactoryIdForUpdate(batchId, inspection.getFactoryId());
        ProductionBatch batch = productionBatchRepository.findById(batchId)
                .filter(candidate -> inspection.getFactoryId().equals(candidate.getFactoryId()))
                .orElseThrow(() -> new EntityNotFoundException("ProductionBatch", batchId.toString()));
        QualityStatus newStatus = mapInspectionResultToBatchQuality(inspection.getResult());
        if (newStatus == null) return;
        // D-S302-01 (Owner 2026-11-04): 不合格批次只能走处置和复核改状态。后补的合格 / 条件合格 / 待检
        // 记录照常留档 (真实复检历史), 但不碰批次状态 —— 否则批 PASSED、成品还 DEFECTIVE, 两边分叉。
        // 再判一次 FAIL 可以把返工中的批次打回 FAILED; 已报废是终态, 不再动。
        QualityStatus current = batch.getQualityStatus();
        if (current != null && current.isDispositionLocked()
                && (newStatus != QualityStatus.FAILED || current == QualityStatus.SCRAPPED)) {
            log.warn("批次质量状态未改变: batchId={}, 当前={}, 本次检验={} (不合格批次须走处置复核)",
                    batchId, current, inspection.getResult());
            return;
        }
        batch.setQualityStatus(newStatus);
        productionBatchRepository.save(batch);
        // 🔒🔒 QC 生产门 (食品安全, 2026-07-04): 质检判 FAILED → 该生产计划已入库的可售成品批次
        // 立即隔离为 DEFECTIVE (不可售)。覆盖"先小结产出可售成品, 后质检失败"的时序。成品可售/FEFO
        // 查询过滤 status='AVAILABLE' 自动排除 DEFECTIVE。质检经理复核后可放行(→AVAILABLE)。
        if (newStatus == QualityStatus.FAILED) {
            quarantineFinishedGoodsForFailedBatch(batch);
        }
    }

    /**
     * 🔒🔒 QC 生产门 (食品安全): 生产批次质检 FAILED → 隔离该生产计划下所有可售成品批次。
     *
     * <p>追溯链: {@code QualityInspection.productionBatchId → ProductionBatch.productionPlanId →
     * FinishedGoodsBatch.productionPlanId}。一个生产计划可跨多次「小结」产出多个成品批次 (1:N),
     * 故按 productionPlanId 批量隔离。只把 AVAILABLE 的可售批次改 DEFECTIVE (不动 DEPLETED/EXPIRED/
     * REVERSED/FROZEN 等非可售终态)。已发货部分不回退, 但剩余可售库存立即冻结, 阻止不合格品继续售出。
     *
     * <p>Inspection, batch verdict and quarantine share the caller's transaction.
     * A failed isolation must fail the submission, allowing the inspector to retry.
     */
    private void quarantineFinishedGoodsForFailedBatch(ProductionBatch batch) {
        String planId = batch.getProductionPlanId();
        int quarantined = com.cretas.aims.service.quality.FinishedGoodsQuarantine.quarantinePlan(
                finishedGoodsBatchRepository, batch.getFactoryId(), planId);
        if (quarantined > 0) {
            log.warn("QC 失败隔离成品: productionBatchId={}, planId={}, 隔离 {} 个可售成品批次 → DEFECTIVE (不可售, 待质检复核)",
                    batch.getId(), planId, quarantined);
        }
    }

    private QualityStatus mapInspectionResultToBatchQuality(String result) {
        if (result == null) return null;
        switch (result.toUpperCase()) {
            case "PASS":
            case "PASSED":
            case "QUALIFIED":
                return QualityStatus.PASSED;
            case "FAIL":
            case "FAILED":
                return QualityStatus.FAILED;
            case "CONDITIONAL":
            case "PARTIAL_PASS":
                return QualityStatus.PARTIAL_PASS;
            case "PENDING":
                return QualityStatus.PENDING_INSPECTION;
            default:
                return null;
        }
    }

    @Override
    @Transactional
    public QualityInspection updateInspection(String factoryId, String inspectionId, QualityInspection inspection) {
        runConfiguredValidation(factoryId, "UPDATE", java.util.Map.of(
            "inspectionId", inspectionId,
            "result", inspection.getResult() != null ? inspection.getResult() : ""));
        log.info("更新质量检验记录: factoryId={}, inspectionId={}", factoryId, inspectionId);

        QualityInspection existing = qualityInspectionRepository
                .findByIdAndFactoryIdForUpdate(factoryId, inspectionId)
                .orElseThrow(() -> new EntityNotFoundException("QualityInspection", inspectionId));
        String previousResult = existing.getResult();
        String incomingUnit = com.cretas.aims.service.quality.QualitySampleRules.normalizeUnit(inspection.getSampleUnit());
        String effectiveUnit = incomingUnit != null ? incomingUnit : existing.getSampleUnit();
        if (inspection.getSampleSize() != null) {
            com.cretas.aims.service.quality.QualitySampleRules.validateAmount(inspection.getSampleSize(), "sampleSize", effectiveUnit);
        }
        if (inspection.getPassCount() != null) {
            com.cretas.aims.service.quality.QualitySampleRules.validateAmount(inspection.getPassCount(), "passCount", effectiveUnit);
        }
        if (inspection.getFailCount() != null) {
            com.cretas.aims.service.quality.QualitySampleRules.validateAmount(inspection.getFailCount(), "failCount", effectiveUnit);
        }

        boolean dynamicSnapshot = existing.getCustomFields() != null
                && "DYNAMIC_PRODUCT_BINDING".equals(existing.getCustomFields().get("standardBasis"));
        if (dynamicSnapshot && !isPendingResult(previousResult)
                && (inspection.getResult() != null || inspection.getSampleSize() != null
                || inspection.getPassCount() != null || inspection.getFailCount() != null
                || inspection.getPassRate() != null || inspection.getSampleUnit() != null)) {
            throw new com.cretas.aims.exception.BusinessException(409,
                    "动态标准质检记录的判定字段不可修改，请通过重新质检产生新记录")
                    .withCode("QUALITY_INSPECTION_DECISION_IMMUTABLE")
                    .withHint("仅可补充备注或非判定扩展字段").withHintTarget("质检记录");
        }
        // D-S302-01: 原检验记录保持不可改。REST 上没有改写入口, 这里挡的是 AI 工具走到 updateInspection
        // 的那条路 —— 改掉一条 FAIL 记录等于绕过处置。待检任务 (PENDING) 不算完成记录, 照常填结论。
        if (isTerminalInspectionResult(previousResult) && rewritesCompletedRecord(existing, inspection)) {
            throw new com.cretas.aims.exception.BusinessException(409,
                    "已完成的质检记录不可修改，请通过重新质检产生新记录")
                    .withCode("QUALITY_INSPECTION_DECISION_IMMUTABLE")
                    .withHint("只能在原备注后追加说明；结论有误请重新质检，不合格批次走处置复核").withHintTarget("质检记录");
        }

        // 更新允许修改的字段
        if (inspection.getInspectorId() != null) {
            existing.setInspectorId(inspection.getInspectorId());
        }
        if (inspection.getResult() != null) {
            existing.setResult(inspection.getResult());
        }
        if (inspection.getSampleSize() != null) {
            existing.setSampleSize(inspection.getSampleSize());
        }
        if (inspection.getSampleUnit() != null) {
            existing.setSampleUnit(incomingUnit);
        }
        if (inspection.getPassCount() != null) {
            existing.setPassCount(inspection.getPassCount());
        }
        if (inspection.getFailCount() != null) {
            existing.setFailCount(inspection.getFailCount());
        }
        if (inspection.getPassRate() != null) {
            existing.setPassRate(inspection.getPassRate());
        }
        if (inspection.getNotes() != null) {
            existing.setNotes(inspection.getNotes());
        }

        // R13: merge incoming customFields into existing before save
        if (inspection.getCustomFields() != null && !inspection.getCustomFields().isEmpty()) {
            java.util.Map<String, Object> merged = new java.util.HashMap<>(
                    existing.getCustomFields() != null ? existing.getCustomFields() : java.util.Map.of());
            if (!"DYNAMIC_PRODUCT_BINDING".equals(merged.get("standardBasis"))) {
                merged.putAll(inspection.getCustomFields());
            } else {
                inspection.getCustomFields().forEach((key, value) -> {
                    if (!"standardBasis".equals(key) && !"standardRevision".equals(key) && !"items".equals(key)) {
                        merged.put(key, value);
                    }
                });
            }
            existing.setCustomFields(merged);
        }

        QualityInspection updated = qualityInspectionRepository.save(existing);

        // R13: persist dynamic fields on update path (R10 T4 only did create)
        if (dynamicFieldService != null && updated.getCustomFields() != null && !updated.getCustomFields().isEmpty()) {
            try {
                dynamicFieldService.setDynamicFields(factoryId, "quality_inspection", updated.getId(), updated.getCustomFields());
            } catch (Exception e) {
                log.warn("Canvas dynamic fields save failed for QI update {}: {}", updated.getId(), e.getMessage());
            }
        }

        log.info("质量检验记录更新成功: inspectionId={}", updated.getId());

        // An AI/legacy caller may complete the exact PENDING task through the
        // update path.  It must have the same batch-status propagation as the
        // normal create/complete path; otherwise the row says PASS/FAIL while
        // the production batch and FAIL isolation remain stale.
        if (isPendingResult(previousResult) && isTerminalInspectionResult(updated.getResult())) {
            propagateToProductionBatch(updated);
        }

        publishProductionFailureAlert(updated);

        return updated;
    }

    /** 这次更新有没有改到已完成记录的判定、检验人, 或删掉了原备注 (追加不算改)。 */
    private boolean rewritesCompletedRecord(QualityInspection existing, QualityInspection incoming) {
        boolean decisionChanged = (incoming.getResult() != null
                        && !incoming.getResult().equalsIgnoreCase(existing.getResult()))
                || (incoming.getInspectorId() != null
                        && !incoming.getInspectorId().equals(existing.getInspectorId()))
                || numberChanged(incoming.getSampleSize(), existing.getSampleSize())
                || numberChanged(incoming.getPassCount(), existing.getPassCount())
                || numberChanged(incoming.getFailCount(), existing.getFailCount())
                || numberChanged(incoming.getPassRate(), existing.getPassRate())
                || (incoming.getSampleUnit() != null && !java.util.Objects.equals(
                    com.cretas.aims.service.quality.QualitySampleRules.normalizeUnit(incoming.getSampleUnit()),
                    com.cretas.aims.service.quality.QualitySampleRules.normalizeUnit(existing.getSampleUnit())));
        boolean notesRewritten = incoming.getNotes() != null && existing.getNotes() != null
                && !incoming.getNotes().startsWith(existing.getNotes());
        return decisionChanged || notesRewritten;
    }

    private boolean numberChanged(java.math.BigDecimal incoming, java.math.BigDecimal stored) {
        return incoming != null && (stored == null || incoming.compareTo(stored) != 0);
    }

    private boolean isPendingResult(String result) {
        return result != null && "PENDING".equalsIgnoreCase(result.trim());
    }

    private boolean isTerminalInspectionResult(String result) {
        if (result == null) return false;
        return switch (result.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "PASS", "PASSED", "QUALIFIED", "FAIL", "FAILED", "CONDITIONAL", "PARTIAL_PASS" -> true;
            default -> false;
        };
    }

    /**
     * 质检不合格时创建 QUALITY_FAIL 告警并发布事件通知相关人员
     */
    private void publishProductionFailureAlert(QualityInspection inspection) {
        if (!"FAIL".equalsIgnoreCase(inspection.getResult())
                || (inspection.getProductionBatchId() == null && inspection.getInspectionStage() != null)) {
            return;
        }
        try {
            String level = "CRITICAL";
            double passRate = inspection.getPassRate() != null ? inspection.getPassRate().doubleValue() : 0;
            if (passRate >= 70) {
                level = "WARNING";
            }

            String description = String.format("质检不合格 — 批次ID: %d, 合格率: %.1f%%, 不合格数: %s",
                    inspection.getProductionBatchId(),
                    passRate,
                    inspection.getFailCount() != null ? inspection.getFailCount().toPlainString() : "N/A");

            ProductionAlert alert = ProductionAlert.builder()
                    .factoryId(inspection.getFactoryId())
                    .alertType("QUALITY_FAIL")
                    .level(level)
                    .status("ACTIVE")
                    .metricName("quality_pass_rate")
                    .currentValue(passRate)
                    .baselineValue(95.0)
                    .thresholdValue(70.0)
                    .batchId(inspection.getProductionBatchId())
                    .description(description)
                    .build();

            ProductionAlert saved = productionAlertRepository.save(alert);

            // 发布事件 → AlertNotificationListener 异步通知相关人员
            eventPublisher.publishEvent(new ProductionAlertEvent(
                    this, saved.getId(), saved.getFactoryId(),
                    saved.getAlertType(), saved.getLevel(), saved.getDescription()));

            log.info("质检不合格告警已创建: alertId={}, level={}, batchId={}",
                    saved.getId(), level, inspection.getProductionBatchId());
        } catch (Exception e) {
            log.error("创建质检告警失败: inspectionId={}", inspection.getId(), e);
        }
    }
}

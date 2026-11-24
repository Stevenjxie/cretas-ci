package com.cretas.aims.service.scheduling;

import com.cretas.aims.entity.DecisionAuditLog;
import com.cretas.aims.entity.DecisionAuditLog.DecisionType;
import com.cretas.aims.entity.InsertSlot;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.repository.DecisionAuditLogRepository;
import com.cretas.aims.repository.InsertSlotRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Releases the slot of a force insert ending before approval. */
@Service
@Slf4j
@RequiredArgsConstructor
public class PendingForceInsertSlotRelease {
    private final SchedulingResourceWriteLock resourceWriteLock;
    private final ProductionPlanRepository plans;
    private final InsertSlotRepository slots;
    private final DecisionAuditLogRepository audits;
    private final ObjectMapper objectMapper;

    /** Match the factory -> plan lock order used by approval and insertion. */
    public void lockBeforeCancelling(String factoryId, String planId) {
        if (plans.existsByIdAndFactoryIdAndIsForceInsertedTrue(planId, factoryId)) {
            resourceWriteLock.lockFactory(factoryId);
        }
    }

    /** The caller holds the factory lock and has already set the plan to CANCELLED. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void release(ProductionPlan plan) {
        String factoryId = plan.getFactoryId();
        Optional<InsertSlot> selected = findSelectedClaim(plan);
        if (selected.isEmpty()) {
            return;
        }
        InsertSlot slot = selected.get();
        if (plans.existsActivePlanAtInsertSlotStart(
                factoryId, slot.getProductionLineId(), slot.getStartTime(), ProductionPlanStatus.CANCELLED)) {
            return;
        }
        slot.setStatus(slot.getEndTime().isBefore(LocalDateTime.now()) ? "expired" : "available");
        slots.save(slot);
    }

    private Optional<InsertSlot> findSelectedClaim(ProductionPlan plan) {
        String lineId = plan.getSuggestedProductionLineId();
        LocalDateTime start = plan.getStartTime();
        // Submission already records the exact ID. For older records without it, require a unique date/line match.
        List<String> claimIds = audits.findByFactoryIdAndEntityTypeAndEntityId(
                        plan.getFactoryId(), "ProductionPlan", plan.getId()).stream()
                .filter(logEntry -> logEntry.getDecisionType() == DecisionType.FORCE_INSERT)
                .map(this::readSlotId)
                .filter(id -> id != null && !id.isBlank())
                .distinct().limit(2).toList();
        if (claimIds.size() == 1) {
            return slots.findByIdAndFactoryId(claimIds.get(0), plan.getFactoryId())
                    .filter(slot -> "selected".equals(slot.getStatus()))
                    .filter(slot -> start == null || start.equals(slot.getStartTime()))
                    .filter(slot -> lineId == null || lineId.equals(slot.getProductionLineId()));
        }
        if (!claimIds.isEmpty() || lineId == null || lineId.isBlank() || start == null) {
            return Optional.empty();
        }
        List<InsertSlot> candidates = slots.findByFactoryIdAndProductionLineIdAndStatus(
                        plan.getFactoryId(), lineId, "selected").stream()
                .filter(slot -> start.equals(slot.getStartTime()))
                .filter(slot -> plan.getEndTime() == null || Objects.equals(plan.getEndTime(), slot.getEndTime()))
                .limit(2).toList();
        return candidates.size() == 1 ? Optional.of(candidates.get(0)) : Optional.empty();
    }

    private String readSlotId(DecisionAuditLog audit) {
        if (audit.getInputContext() == null) {
            return null;
        }
        try {
            return objectMapper.readTree(audit.getInputContext()).path("slotId").textValue();
        } catch (JsonProcessingException e) {
            log.warn("无法读取强制插单审计中的时段：auditId={}", audit.getId());
            return null;
        }
    }
}

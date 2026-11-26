package com.cretas.aims.service.quality;

import com.cretas.aims.dto.yield.YieldReportRequest.DefectItemQuantity;
import com.cretas.aims.entity.ProductionReport;
import com.cretas.aims.entity.ProductionReportDefectItem;
import com.cretas.aims.entity.QualityDefectItem;
import com.cretas.aims.entity.QualityDefectItem.StatusReason;
import com.cretas.aims.entity.WorkProcess;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.ProductionReportDefectItemRepository;
import com.cretas.aims.repository.QualityDefectItemRepository;
import com.cretas.aims.repository.WorkProcessRepository;
import lombok.RequiredArgsConstructor;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class QualityDefectItemService {
    private final QualityDefectItemRepository items;
    private final ProductionReportDefectItemRepository details;
    private final WorkProcessRepository processes;

    public record Definition(String code, String name, String category, List<String> workProcessIds) {}
    public record StatusChange(Boolean enabled, String reason, String note) {}
    public record ProcessOption(String id, String name) {}
    public record Allocation(QualityDefectItem item, BigDecimal quantity) {}

    @Transactional(readOnly = true)
    public List<QualityDefectItem> list(String factoryId, String processId, boolean enabledOnly) {
        return items.findByFactoryIdOrderByCode(factoryId).stream()
                .filter(item -> !enabledOnly || item.isEnabled())
                .filter(item -> processId == null || item.appliesTo(processId))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<ProcessOption> listProcesses(String factoryId) {
        return processes.findByFactoryId(factoryId).stream()
                .sorted(Comparator.comparing(WorkProcess::getProcessName).thenComparing(WorkProcess::getId))
                .map(process -> new ProcessOption(process.getId(), process.getProcessName()))
                .toList();
    }

    @Transactional
    public QualityDefectItem create(String factoryId, Long actor, Definition definition) {
        QualityDefectItem item = new QualityDefectItem();
        item.setFactoryId(factoryId);
        item.setStatusChangedBy(actor);
        item.setStatusChangedAt(LocalDateTime.now());
        return saveDefinition(item, definition);
    }

    @Transactional
    public QualityDefectItem update(String factoryId, UUID id, Definition definition) {
        return saveDefinition(requireItem(factoryId, id), definition);
    }

    private QualityDefectItem saveDefinition(QualityDefectItem item, Definition definition) {
        String code = clean(definition.code());
        String name = clean(definition.name());
        String category = clean(definition.category());
        if (code == null || code.length() > 30 || name == null || name.length() > 80
                || (category != null && category.length() > 60)) {
            throw error(400, "DEFECT_ITEM_DEFINITION_INVALID", "definition", "code");
        }
        List<String> selected = definition.workProcessIds() == null ? List.of()
                : definition.workProcessIds().stream().distinct().toList();
        if (selected.stream().anyMatch(id -> id == null || id.isBlank() || id.length() > 50)
                || (!selected.isEmpty() && processes.findByFactoryIdAndIdIn(item.getFactoryId(), selected).size()
                        != selected.size())) {
            throw error(400, "DEFECT_ITEM_PROCESS_INVALID", "process", "workProcessIds");
        }
        item.setCode(code);
        item.setName(name);
        item.setCategory(category);
        item.setWorkProcessIds(selected);
        try {
            return items.saveAndFlush(item);
        } catch (DataIntegrityViolationException ex) {
            if (ex.getCause() instanceof ConstraintViolationException violation
                    && "uq_quality_defect_item_factory_code".equals(violation.getConstraintName())) {
                throw error(409, "DEFECT_ITEM_CODE_EXISTS", "duplicateCode", "code")
                        .withHint(ErrorMessages.text("qualityDefectItem.duplicateCodeHint"));
            }
            throw ex;
        }
    }

    @Transactional
    public QualityDefectItem changeStatus(String factoryId, UUID id, Long actor, StatusChange change) {
        String reason = clean(change.reason());
        String note = clean(change.note());
        StatusReason selected = null;
        if (reason != null) {
            try {
                selected = StatusReason.valueOf(reason);
            } catch (IllegalArgumentException ex) {
                throw error(400, "DEFECT_ITEM_REASON_INVALID", "reason", "reason");
            }
        }
        if (change.enabled() == null || (!change.enabled() && selected == null)
                || (selected == StatusReason.OTHER && note == null) || (note != null && note.length() > 500)) {
            throw error(400, "DEFECT_ITEM_REASON_INVALID", "reason", "reason");
        }
        QualityDefectItem item = requireItem(factoryId, id);
        if (item.isEnabled() != change.enabled()) {
            item.setEnabled(change.enabled());
            item.setStatusReason(selected);
            item.setStatusNote(note);
            item.setStatusChangedBy(actor);
            item.setStatusChangedAt(LocalDateTime.now());
        }
        return item;
    }

    private QualityDefectItem requireItem(String factoryId, UUID id) {
        return items.findByFactoryIdAndId(factoryId, id)
                .orElseThrow(() -> error(400, "DEFECT_ITEM_UNAVAILABLE", "unavailable", "defectItemId"));
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public List<Allocation> validateAllocations(String factoryId, String processId, BigDecimal total,
            boolean outputStage, List<DefectItemQuantity> requested) {
        if (!outputStage) {
            throw error(400, "DEFECT_ITEM_STAGE_INVALID", "stage", "defectItems");
        }
        Map<UUID, BigDecimal> quantities = new LinkedHashMap<>();
        BigDecimal assigned = BigDecimal.ZERO;
        for (DefectItemQuantity row : requested) {
            if (row == null || row.defectItemId() == null || row.quantity() == null || row.quantity().signum() <= 0
                    || row.quantity().stripTrailingZeros().scale() > 2
                    || quantities.putIfAbsent(row.defectItemId(), row.quantity()) != null) {
                throw error(400, "DEFECT_ITEM_QUANTITY_INVALID", "quantity", "defectItems");
            }
            assigned = assigned.add(row.quantity());
        }
        if (total == null || assigned.compareTo(total.setScale(2, RoundingMode.HALF_UP)) > 0) {
            throw error(400, "DEFECT_ITEM_TOTAL_EXCEEDED", "total", "defectItems");
        }
        Map<UUID, QualityDefectItem> byId = items.findByFactoryIdAndIdInOrderById(factoryId, quantities.keySet())
                .stream().collect(Collectors.toMap(QualityDefectItem::getId, Function.identity()));
        List<Allocation> allocations = new ArrayList<>();
        quantities.forEach((id, quantity) -> {
            QualityDefectItem item = byId.get(id);
            if (item == null) {
                throw error(400, "DEFECT_ITEM_UNAVAILABLE", "unavailable", "defectItems");
            }
            if (!item.isEnabled()) {
                throw error(400, "DEFECT_ITEM_DISABLED", "disabled", "defectItems");
            }
            if (!item.appliesTo(processId)) {
                throw error(400, "DEFECT_ITEM_NOT_APPLICABLE", "notApplicable", "defectItems");
            }
            allocations.add(new Allocation(item, quantity));
        });
        return allocations;
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void saveAllocations(ProductionReport report, List<Allocation> allocations) {
        details.saveAll(allocations.stream()
                .map(row -> new ProductionReportDefectItem(report, row.item(), row.quantity())).toList());
    }

    @Transactional(readOnly = true)
    public List<ProductionReportDefectItem> reportDetails(String factoryId, Long batchId, Long reportId) {
        return details.findForReport(factoryId, batchId, reportId);
    }

    @Transactional(readOnly = true)
    public List<ProductionReportDefectItemRepository.DistributionRow> distribution(
            String factoryId, String processId, LocalDate from, LocalDate to) {
        if (from.isAfter(to)) {
            throw error(400, "DEFECT_ITEM_DATE_RANGE_INVALID", "dateRange", "from");
        }
        return details.distribution(factoryId, processId, from, to);
    }

    private static BusinessException error(int status, String code, String key, String field) {
        return new BusinessException(status, ErrorMessages.text("qualityDefectItem." + key))
                .withCode(code).withHint(ErrorMessages.text("qualityDefectItem." + key + "Hint")).withHintTarget(field);
    }

    private static String clean(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}

package com.cretas.aims.dto.factory;

import com.cretas.aims.entity.factory.FactoryStocktake;
import com.cretas.aims.entity.factory.FactoryStocktakeItem;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 盘点任务响应 DTO (SP7 T1).
 */
@Data
public class StocktakeDTO {

    private String id;
    private String factoryId;
    private String stocktakeNo;
    private String warehouseId;
    /** 仓库名; 查不到仓库时为 null, 不拿 ID 冒充。 */
    private String warehouseName;
    private String inventoryScope;
    private String periodMonth;
    private LocalDateTime inventoryCutoffAt;
    private LocalDateTime countingStartedAt;
    private LocalDateTime reconciliationStartAt;
    private LocalDateTime reconciliationEndAt;
    private String reconciliationPreset;
    private Long version;
    private String status;
    private String statusLabel;
    private Long initiatedBy;
    private String initiatedByDisplay;
    private LocalDateTime initiatedAt;
    private Long submittedBy;
    private String submittedByDisplay;
    private LocalDateTime submittedAt;
    private Long approvedBy;
    private String approvedByDisplay;
    private LocalDateTime approvedAt;
    private String rejectReason;
    private LocalDateTime appliedAt;
    private Long countedBy;
    private String countedByDisplay;
    private Long appliedBy;
    private String appliedByDisplay;
    private boolean selfConfirmedZeroDifference;
    private boolean historicalTimingFallback;
    private ApprovalEvidence approvalEvidence;
    private String notes;
    private Long cancelledBy;
    private String cancelledByDisplay;
    private LocalDateTime cancelledAt;
    private String cancelReason;
    private LocalDateTime createdAt;
    private String workflowInstanceId;
    /** 批量导入模式: NORMAL / OPENING(期初建账) / null(逐项UI盘点)。用于列表区分「期初建账」与常规盘点。*/
    private String importMode;
    private Long recountRequestedBy;
    private LocalDateTime recountRequestedAt;
    private String recountReason;
    private Long recountSourceVersion;
    private String recountStocktakeId;
    private String recountSourceStocktakeId;
    private List<StocktakeItemDTO> items;
    private String reportCorrectionWarningMessage;
    private List<com.cretas.aims.dto.production.ProductionReportCorrectionDTO> reportCorrectionWarnings;

    @Data
    public static class ApprovalEvidence {
        private int totalCount;
        private int countedCount;
        private int uncountedCount;
        private int matchCount;
        private int surplusCount;
        private int shortageCount;
        private Map<String, BigDecimal> surplusQuantityByUnit;
        private Map<String, BigDecimal> shortageQuantityByUnit;
        private boolean inventoryImpact;
        private String inventoryImpactMessage;
    }

    @Data
    public static class StocktakeItemDTO {
        private String id;
        private String stocktakeId;
        private String materialBatchId;
        private String finishedGoodsBatchId;
        private String rawMaterialTypeId;
        /** Product/SKU identity for WIP and finished-product inventory batches. */
        private String productTypeId;
        /** Business-facing batch identity. materialBatchId remains the internal UUID. */
        private String batchNumber;
        private String materialCode;
        private String materialName;
        /** Canonical inventory unit, e.g. kg/box/case/slice. */
        private String quantityUnit;
        private BigDecimal systemQty;
        private BigDecimal actualQty;
        private BigDecimal differenceQty;
        private String differenceType;
        private String photoUrls;
        private String notes;

        public static StocktakeItemDTO from(FactoryStocktakeItem item) {
            StocktakeItemDTO dto = new StocktakeItemDTO();
            dto.setId(item.getId());
            dto.setStocktakeId(item.getStocktake() != null ? item.getStocktake().getId() : null);
            dto.setMaterialBatchId(item.getMaterialBatchId());
            dto.setFinishedGoodsBatchId(item.getFinishedGoodsBatchId());
            dto.setRawMaterialTypeId(item.getRawMaterialTypeId());
            dto.setProductTypeId(item.getProductTypeId());
            dto.setQuantityUnit(item.getQuantityUnit());
            dto.setSystemQty(item.getSystemQty());
            dto.setActualQty(item.getActualQty());
            dto.setDifferenceQty(item.getDifferenceQty());
            dto.setDifferenceType(item.getDifferenceType() != null ? item.getDifferenceType().name() : null);
            dto.setPhotoUrls(item.getPhotoUrls());
            dto.setNotes(item.getNotes());
            return dto;
        }
    }

    public static StocktakeDTO from(FactoryStocktake stocktake) {
        StocktakeDTO dto = new StocktakeDTO();
        dto.setId(stocktake.getId());
        dto.setFactoryId(stocktake.getFactoryId());
        dto.setStocktakeNo(stocktake.getStocktakeNo());
        dto.setWarehouseId(stocktake.getWarehouseId());
        dto.setInventoryScope(stocktake.getInventoryScope() != null
                ? stocktake.getInventoryScope().name() : FactoryStocktake.InventoryScope.RAW_MATERIAL.name());
        dto.setPeriodMonth(stocktake.getPeriodMonth());
        dto.setInventoryCutoffAt(stocktake.getInventoryCutoffAt());
        dto.setCountingStartedAt(stocktake.getCountingStartedAt());
        dto.setReconciliationStartAt(stocktake.getReconciliationStartAt());
        dto.setReconciliationEndAt(stocktake.getReconciliationEndAt());
        dto.setReconciliationPreset(stocktake.getReconciliationPreset());
        dto.setVersion(stocktake.getVersion());
        dto.setStatus(stocktake.getStatus() != null ? stocktake.getStatus().name() : null);
        dto.setStatusLabel(stocktake.getStatus() != null ? stocktake.getStatus().getDisplayLabel() : null);
        dto.setInitiatedBy(stocktake.getInitiatedBy());
        dto.setInitiatedAt(stocktake.getInitiatedAt());
        dto.setSubmittedBy(stocktake.getSubmittedBy());
        dto.setSubmittedAt(stocktake.getSubmittedAt());
        dto.setApprovedBy(stocktake.getApprovedBy());
        dto.setApprovedAt(stocktake.getApprovedAt());
        dto.setRejectReason(stocktake.getRejectReason());
        dto.setAppliedAt(stocktake.getAppliedAt());
        dto.setCountedBy(stocktake.getCountedBy());
        dto.setAppliedBy(stocktake.getAppliedBy());
        dto.setSelfConfirmedZeroDifference(stocktake.isSelfConfirmedZeroDifference());
        dto.setHistoricalTimingFallback(stocktake.getInventoryCutoffAt() == null);
        dto.setNotes(stocktake.getNotes());
        dto.setCancelledBy(stocktake.getCancelledBy());
        dto.setCancelledAt(stocktake.getCancelledAt());
        dto.setCancelReason(stocktake.getCancelReason());
        dto.setCreatedAt(stocktake.getCreatedAt());
        dto.setWorkflowInstanceId(stocktake.getWorkflowInstanceId());
        dto.setImportMode(stocktake.getImportMode() != null ? stocktake.getImportMode().name() : null);
        dto.setRecountRequestedBy(stocktake.getRecountRequestedBy());
        dto.setRecountRequestedAt(stocktake.getRecountRequestedAt());
        dto.setRecountReason(stocktake.getRecountReason());
        dto.setRecountSourceVersion(stocktake.getRecountSourceVersion());
        dto.setRecountStocktakeId(stocktake.getRecountStocktakeId());
        dto.setRecountSourceStocktakeId(stocktake.getRecountSourceStocktakeId());
        if (stocktake.getItems() != null) {
            dto.setItems(stocktake.getItems().stream()
                    .map(StocktakeItemDTO::from)
                    .collect(Collectors.toList()));
        }
        return dto;
    }
}

package com.cretas.aims.dto.quality;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/** A factory recall anchored to one production batch with one or more finished-goods batches. */
public final class FactoryRecallDTO {

    private FactoryRecallDTO() {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CreateRequest {
        @NotNull
        private Long batchId;
        @NotBlank
        private String reason;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CustomerAckRequest {
        @NotBlank
        private String shipmentId;
        @NotBlank
        private String note;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ReturnRequest {
        @NotBlank
        private String shipmentId;
        @NotNull
        @DecimalMin(value = "0.0001")
        @Digits(integer = 15, fraction = 4)
        private BigDecimal quantity;
        @NotBlank
        private String reason;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CloseRequest {
        private String note;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RecallSummary {
        private Long id;
        private String eventCode;
        private Long batchId;
        private String batchNumber;
        private String productName;
        private String status;
        private String reason;
        private LocalDateTime completedAt;
        private TraceMatch trace;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RecallView {
        private Long id;
        private String eventCode;
        private Long batchId;
        private String batchNumber;
        private String productName;
        private String unit;
        private BigDecimal remainingInventory;
        private String status;
        private String reason;
        private LocalDateTime completedAt;
        private Boolean canClose;
        private List<Blocker> blockers;
        private List<ShipmentView> shipments;
        private TraceMatch trace;
        private String operationBlockedReason;
        private String operationBlockedReasonCode;
        private String traceWarning;
        private String traceWarningCode;
        private Boolean scopeIncomplete;
        private List<ScopedBatch> scopedBatches;
        /** B325: 召回范围内成品批被调出的去向 (调拨单据事实; 调入厂已按召回货隔离, 见 FinishedGoodsRecallGuard)。 */
        private List<TransferredBatch> transferredBatches;
    }

    public record ScopedBatch(String id, String batchNumber, String unit) { }

    /** targetBatchId 为空表示仍在途, 调入确认后才建批。只取调拨单据上的事实, 不读调入厂的库存行。 */
    public record TransferredBatch(String transferNumber, String sourceBatchId, String targetFactoryId,
                                   String targetBatchId, BigDecimal quantity, String unit, String transferStatus) { }

    public enum MatchStatus { MATCHED, PARTIAL, AMBIGUOUS, UNMATCHED }

    public enum MatchBasis { LINEAGE, BATCH_NUMBER, UNIQUE_PLAN, SHARED_LINEAGE, CANDIDATE, TRANSFER_CHILD, HISTORICAL_BATCH }

    public enum ShipmentCoverage { COMPLETE, INCOMPLETE, NOT_CHECKED }

    /** Read-side evidence, including candidates outside the operational scope. */
    public record TraceMatch(MatchStatus status, String reason, List<FinishedBatchTrace> finishedBatches,
                             BigDecimal remainingInventory, String unit, TransferTrace transfer, String reasonCode) {
        public TraceMatch(MatchStatus status, String reason, List<FinishedBatchTrace> finishedBatches,
                          BigDecimal remainingInventory, String unit, TransferTrace transfer) {
            this(status, reason, finishedBatches, remainingInventory, unit, transfer, null);
        }
        public TraceMatch(MatchStatus status, String reason, List<FinishedBatchTrace> finishedBatches,
                          BigDecimal remainingInventory, String unit) {
            this(status, reason, finishedBatches, remainingInventory, unit, null);
        }
    }

    public record TransferTrace(int linkedDocuments, int possibleDocuments, int shippedWithoutChild,
                                int receivedWithoutChild, int unresolvedDocuments, int cancelledDocuments,
                                int rejectedDocuments, int reversedDocuments, boolean traversalLimited) {
        public boolean affectsCoverage() {
            return possibleDocuments > 0 || shippedWithoutChild > 0 || receivedWithoutChild > 0
                    || unresolvedDocuments > 0 || reversedDocuments > 0 || traversalLimited;
        }
    }

    public record FinishedBatchTrace(String id, String batchNumber, String productName, MatchBasis basis,
                                     String reason, BigDecimal remainingInventory, String unit,
                                     List<TraceShipment> shipments, ShipmentCoverage shipmentCoverage,
                                     String shipmentReason, String transferNumber, String shipmentReasonCode) {
        public FinishedBatchTrace(String id, String batchNumber, String productName, MatchBasis basis,
                                  String reason, BigDecimal remainingInventory, String unit,
                                  List<TraceShipment> shipments, ShipmentCoverage shipmentCoverage,
                                  String shipmentReason, String transferNumber) {
            this(id, batchNumber, productName, basis, reason, remainingInventory, unit, shipments,
                    shipmentCoverage, shipmentReason, transferNumber, null);
        }
        public FinishedBatchTrace(String id, String batchNumber, String productName, MatchBasis basis,
                                  String reason, BigDecimal remainingInventory, String unit,
                                  List<TraceShipment> shipments, ShipmentCoverage shipmentCoverage,
                                  String shipmentReason) {
            this(id, batchNumber, productName, basis, reason, remainingInventory, unit, shipments,
                    shipmentCoverage, shipmentReason, null);
        }
    }

    public record TraceShipment(String shipmentId, String shipmentNumber, String customerName,
                                BigDecimal quantity, String unit, String status,
                                @com.fasterxml.jackson.annotation.JsonIgnore boolean packagingConverted) { }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ShipmentView {
        private String shipmentId;
        private String returnShipmentId;
        private String finishedBatchNumber;
        private String shipmentNumber;
        private String customerName;
        private BigDecimal quantity;
        private String unit;
        private BigDecimal returnedQuantity;
        private BigDecimal pendingReturnQuantity;
        private BigDecimal remainingReturnQuantity;
        private Boolean acknowledged;
        private List<ReturnOrderSummary> returnOrders;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ReturnOrderSummary {
        private String id;
        private String returnNumber;
        private String status;
        private BigDecimal quantity;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Blocker {
        private String code;
        private String message;
        private String shipmentId;
        private String finishedBatchNumber;
        private BigDecimal quantity;
    }

    /** Read-only post-completion progress; deliberately contains no money or balance fields. */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FollowUpView {
        private Long recallId;
        private Long batchId;
        private String batchNumber;
        private String unit;
        private Boolean recallCompleted;
        private Boolean inventoryResolved;
        private Boolean receivableResolved;
        private Boolean completed;
        private List<FollowUpIssue> issues;
        private List<FollowUpStock> stock;
        private List<FollowUpReturn> returns;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FollowUpIssue {
        private String code;
        private String message;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FollowUpStock {
        private String finishedGoodsBatchId;
        private String batchNumber;
        private String origin;
        private String unit;
        private BigDecimal remainingQuantity;
        private BigDecimal disposalQuantity;
        private Boolean evidenceComplete;
        private List<DisposalSummary> disposals;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DisposalSummary {
        private Long id;
        private String status;
        private BigDecimal quantity;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FollowUpReturn {
        private String returnOrderId;
        private String returnNumber;
        private String status;
        private BigDecimal quantity;
        private String unit;
        private String receivableStatus;
        private List<AdjustmentSummary> adjustments;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AdjustmentSummary {
        private String id;
        private String transactionNumber;
        private String approvalStatus;
    }
}

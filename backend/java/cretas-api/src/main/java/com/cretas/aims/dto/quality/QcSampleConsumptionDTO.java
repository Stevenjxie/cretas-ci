package com.cretas.aims.dto.quality;

import com.cretas.aims.entity.quality.QcSampleConsumption;
import com.cretas.aims.entity.quality.QcSampleConsumption.Disposition;
import com.cretas.aims.entity.quality.QcSampleConsumption.SampleType;
import com.cretas.aims.entity.quality.QcSampleConsumption.Status;
import com.cretas.aims.entity.quality.QcSampleConsumption.StockPortion;
import com.cretas.aims.entity.quality.QcSampleConsumption.StockType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

/** 抽样消耗接口的入参与出参 (不含任何价格)。 */
public final class QcSampleConsumptionDTO {

    private QcSampleConsumptionDTO() {}

    public record RegisterRequest(
            @NotBlank @Size(max = 64) String requestId,
            @NotNull SampleType sampleType,
            @NotBlank @Size(max = 191) String sourceRecordId,
            @NotNull StockType stockType,
            @NotBlank @Size(max = 191) String stockId,
            /** 半成品必填: 从已放行 / 待检分笔 / 无分笔的待检部分取。 */
            StockPortion stockPortion,
            Long holdLotId,
            @NotNull @Positive BigDecimal quantity,
            @NotBlank @Size(max = 20) String unit,
            /** 给了就在同一事务里确认扣减。 */
            Disposition disposition) {}

    public record ConfirmRequest(@NotNull Disposition disposition) {}

    public record CloseRequest(@NotBlank @Size(max = 500) String reason) {}

    public record Policy(Set<SampleType> consumingTypes) {}

    /** 可选来源批次。available 是现在还能取的量 (已减预留、未结报工消耗、已抽样)。 */
    public record Candidate(StockType stockType, String stockId, String batchNumber, String itemName, String form,
                            String status, BigDecimal available, String unit, int scale, List<Portion> portions) {}

    public record Portion(StockPortion stockPortion, Long holdLotId, BigDecimal available) {}

    public record Candidates(SampleType sampleType, String sourceRecordId, boolean consuming, String batchNumber,
                             String productName, List<Candidate> candidates, List<View> existing) {}

    public record View(Long id, SampleType sampleType, String sourceRecordId, Long productionBatchId,
                       StockType stockType, String stockId, String stockBatchNumber, String itemName,
                       StockPortion stockPortion, Long holdLotId, BigDecimal quantity, String unit,
                       BigDecimal stockQuantity, String stockUnit, Status status, Disposition disposition,
                       Long registeredBy, LocalDateTime registeredAt, Long confirmedBy, LocalDateTime confirmedAt,
                       Long closedBy, LocalDateTime closedAt, String closeReason, String stockActionHint) {

        public static View of(QcSampleConsumption c) {
            return of(c, null);
        }

        public static View of(QcSampleConsumption c, String stockActionHint) {
            return new View(c.getId(), c.getSampleType(), c.getSourceRecordId(), c.getProductionBatchId(),
                    c.getStockType(), c.getStockId(), c.getStockBatchNumber(), c.getItemName(),
                    c.getStockPortion(), c.getHoldLotId(), plain(c.getQuantity()), c.getUnit(),
                    plain(c.getStockQuantity()), c.getStockUnit(), c.getStatus(), c.getDisposition(),
                    c.getRegisteredBy(), c.getRegisteredAt(), c.getConfirmedBy(), c.getConfirmedAt(),
                    c.getClosedBy(), c.getClosedAt(), c.getCloseReason(), stockActionHint);
        }

        private static BigDecimal plain(BigDecimal value) {
            return value == null ? null : new BigDecimal(value.stripTrailingZeros().toPlainString());
        }
    }
}

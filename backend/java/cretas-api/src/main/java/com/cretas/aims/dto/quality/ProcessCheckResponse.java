package com.cretas.aims.dto.quality;

import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.entity.enums.ProcessingStageType;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

public record ProcessCheckResponse(PageResponse<Row> records, List<TypeCount> typeCounts) {
    public record Row(Long id, LocalDateTime checkedAt, String batchNumber, String productTypeId,
                      String productName, String stageName, ProcessingStageType type, String operatorName,
                      BigDecimal inputWeight, BigDecimal outputWeight, Integer passCount, Integer failCount,
                      BigDecimal productTemperature, String notes) {
        @JsonProperty("typeName")
        public String typeName() {
            return type.getName();
        }
    }

    public record TypeCount(ProcessingStageType type, String typeName, long count) {}
}

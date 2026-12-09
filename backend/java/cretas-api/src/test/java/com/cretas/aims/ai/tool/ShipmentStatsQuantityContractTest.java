package com.cretas.aims.ai.tool;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.impl.shipment.ShipmentStatsQueryTool;
import com.cretas.aims.entity.ShipmentRecord;
import com.cretas.aims.service.ShipmentRecordService;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.test.util.ReflectionTestUtils;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ShipmentStatsQuantityContractTest {
    @Test
    void actualToolCountsDeliveredAndSeparatesUnitsExcludingDeleted() throws Exception {
        ShipmentRecordService service = mock(ShipmentRecordService.class);
        ShipmentRecord a = record("DELIVERED", "袋", "12");
        ShipmentRecord b = record("delivered", "盒", "3");
        ShipmentRecord deleted = record("DELIVERED", "袋", "100");
        deleted.setDeletedAt(LocalDateTime.now());
        ShipmentRecord pending = record("PENDING", "袋", "5");
        when(service.countByFactoryId("F006")).thenReturn(3L);
        when(service.searchFiltered(eq("F006"), isNull(), isNull(), isNull(), isNull(), eq(0), anyInt()))
                .thenReturn(new PageImpl<>(List.of(a, b, deleted, pending)));
        ShipmentStatsQueryTool tool = new ShipmentStatsQueryTool();
        ReflectionTestUtils.setField(tool, "shipmentRecordService", service);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        JsonNode result = new ObjectMapper().readTree(tool.execute(
                ToolCall.of("1", tool.getToolName(), "{}"), Map.of("factoryId", "F006", "userId", 1L))).path("data");
        assertThat(result.path("stats").path("delivered").asInt()).isEqualTo(2);
        assertThat(result.path("stats").path("total").asInt()).isEqualTo(3);
        assertThat(result.path("quantitiesByUnit").path("袋").decimalValue()).isEqualByComparingTo("12");
        assertThat(result.path("quantitiesByUnit").path("盒").decimalValue()).isEqualByComparingTo("3");
        assertThat(result.path("summary").asText()).contains("已送达2", "12袋", "3盒");
        ResultFormatterServiceImpl formatter = new ResultFormatterServiceImpl();
        PriceFieldResponseAdvice priceView = mock(PriceFieldResponseAdvice.class);
        when(priceView.maskedViewFor(any(), eq(1L))).thenAnswer(call -> call.getArgument(0));
        ReflectionTestUtils.setField(formatter, "priceView", priceView);
        Map<?, ?> data = new ObjectMapper().convertValue(result, Map.class);
        IntentExecuteResponse response = IntentExecuteResponse.builder().intentCode("SHIPMENT_STATS")
                .intentCategory("SHIPMENT").status("SUCCESS").resultData(data).build();
        assertThat(formatter.formatAndSet(response, 1L).getFormattedText())
                .contains("已送达2", "12袋", "3盒").doesNotContain("暂无出货记录");
    }

    private static ShipmentRecord record(String status, String unit, String quantity) {
        ShipmentRecord r = new ShipmentRecord();
        r.setFactoryId("F006"); r.setStatus(status); r.setUnit(unit);
        r.setQuantity(new BigDecimal(quantity)); r.setShipmentDate(LocalDate.now());
        return r;
    }
}

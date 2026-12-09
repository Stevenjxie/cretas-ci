package com.cretas.aims.ai.tool.impl.report;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.dto.finance.report.ShippedGrossProfitDTO;
import com.cretas.aims.service.finance.ShippedGrossProfitChatQuery;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.LocalDate;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ReportShippedGrossProfitToolContractTest {
    @Test void filteredGrossProfitNeverReturnsFactoryWideAmount() throws Exception {
        var query = mock(ShippedGrossProfitChatQuery.class);
        var report = ShippedGrossProfitDTO.builder().status(ShippedGrossProfitDTO.OK).build();
        when(query.load(anyString(), any(), any())).thenReturn(report);
        when(query.answer(report)).thenReturn("全厂毛利 12345.67");
        var tool = new ReportShippedGrossProfitTool();
        ReflectionTestUtils.setField(tool, "query", query);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        for (String filter : java.util.List.of("\"channel\":\"线上\"", "\"customerName\":\"某客户\"", "\"productName\":\"某产品\"", "\"customerId\":\"C1\"", "\"productId\":\"P1\"", "\"sku\":\"S1\"", "\"skuId\":\"S1\"", "\"otherFilter\":\"华东地区\"")) {
            String result = tool.execute(ToolCall.of("1", tool.getToolName(), "{\"startDate\":\"2026-11-01\",\"endDate\":\"2026-11-30\"," + filter + "}"),
                    Map.of("factoryId", "F1", "userId", 1L));
            assertThat(result).contains("只支持全厂口径").doesNotContain("12345.67");
        }
        verifyNoInteractions(query);
    }
    @Test void uploadedProfitDenialUsesItsOwnMessage() throws Exception {
        var tool = new ReportUploadedGrossProfitTool();
        var prices = mock(com.cretas.aims.security.InsightPriceAccess.class);
        when(prices.current("F1")).thenReturn(false);
        ReflectionTestUtils.setField(tool, "prices", prices);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        String result;
        try (var scope = com.cretas.aims.service.execution.UploadedToolScope.open()) {
            result = tool.execute(ToolCall.of("1", tool.getToolName(), "{}"),
                    Map.of("factoryId", "F1", "userId", 1L));
        }
        assertThat(result).contains(com.cretas.aims.i18n.ChatReadMessages.text("uploadedProfit.hidden"))
                .doesNotContain(com.cretas.aims.i18n.ChatReadMessages.text("shippedProfit.hidden"));
    }
    @Test void uploadedToolWithoutVerifiedContextRefuses() throws Exception {
        var tool = new ReportUploadedGrossProfitTool();
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        String result = tool.execute(ToolCall.of("1", tool.getToolName(), "{}"), Map.of("factoryId", "F1", "userId", 1L));
        assertThat(result).contains(com.cretas.aims.i18n.ChatReadMessages.text("uploadedProfit.contextRequired"));
    }
    @Test void passesDatesAndUsesTheAccessCheckedQueryResult() throws Exception {
        var query = mock(ShippedGrossProfitChatQuery.class);
        var report = ShippedGrossProfitDTO.builder().status(ShippedGrossProfitDTO.OK).build();
        var start = LocalDate.of(2026, 10, 1);
        var end = LocalDate.of(2026, 10, 31);
        when(query.load("F1", start, end)).thenReturn(report);
        when(query.answer(report)).thenReturn("发货毛利 42");
        var tool = new ReportShippedGrossProfitTool();
        ReflectionTestUtils.setField(tool, "query", query);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        String result = tool.execute(ToolCall.of("1", tool.getToolName(), "{\"startDate\":\"2026-10-01\",\"endDate\":\"2026-10-31\"}"), Map.of("factoryId", "F1", "userId", 1L));
        assertThat(result).contains("发货毛利 42");
        verify(query).load("F1", start, end);
        verify(query).answer(report);
    }

    @Test void deniedQueryReturnsOnlyTheDeniedAnswer() throws Exception {
        var query = mock(ShippedGrossProfitChatQuery.class);
        when(query.answer(null)).thenReturn("无权查看金额");
        var tool = new ReportShippedGrossProfitTool();
        ReflectionTestUtils.setField(tool, "query", query);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        String result = tool.execute(ToolCall.of("1", tool.getToolName(), "{}"), Map.of("factoryId", "F1", "userId", 1L));
        assertThat(result).contains("无权查看金额").doesNotContain("42");
        verify(query).answer(null);
    }
}

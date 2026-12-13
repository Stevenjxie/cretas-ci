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
    @Test void blankFiltersStillAnswerFactoryWide() throws Exception {
        var query = mock(ShippedGrossProfitChatQuery.class);
        var report = ShippedGrossProfitDTO.builder().status(ShippedGrossProfitDTO.OK).build();
        when(query.load(anyString(), any(), any())).thenReturn(report);
        when(query.answer(report)).thenReturn("全厂毛利 12345.67");
        var tool = new ReportShippedGrossProfitTool();
        ReflectionTestUtils.setField(tool, "query", query);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        String result = tool.execute(ToolCall.of("1", tool.getToolName(),
                        "{\"startDate\":\"2026-11-01\",\"endDate\":\"2026-11-30\",\"channel\":\"\",\"otherFilter\":\"  \"}"),
                Map.of("factoryId", "F1", "userId", 1L));
        assertThat(result).contains("12345.67").doesNotContain("只支持全厂口径");
    }
    @Test void noFilterPlaceholdersFromTheModelAreNotARefusal() throws Exception {
        var query = mock(ShippedGrossProfitChatQuery.class);
        var report = ShippedGrossProfitDTO.builder().status(ShippedGrossProfitDTO.OK).build();
        when(query.load(anyString(), any(), any())).thenReturn(report);
        when(query.answer(report)).thenReturn("全厂毛利 12345.67");
        var tool = new ReportShippedGrossProfitTool();
        ReflectionTestUtils.setField(tool, "query", query);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        for (String filter : java.util.List.of("\"otherFilter\":\"无\"", "\"otherFilter\":\"全厂\"", "\"channel\":\"全部\"",
                "\"productName\":\"none\"", "\"otherFilter\":\" N/A \"")) {
            String result = tool.execute(ToolCall.of("1", tool.getToolName(), "{\"startDate\":\"2026-11-01\",\"endDate\":\"2026-11-30\"," + filter + "}"),
                    Map.of("factoryId", "F1", "userId", 1L));
            assertThat(result).as(filter).contains("12345.67").doesNotContain("只支持全厂口径");
        }
    }
    @Test void otherFilterDescriptionExcludesBasisAndPeriodWords() {
        for (var tool : java.util.List.of(new ReportShippedGrossProfitTool(), new ReportUploadedGrossProfitTool(),
                new ReportSalesMarginSummaryTool())) {
            @SuppressWarnings("unchecked") Map<String, Map<String, Object>> properties =
                    (Map<String, Map<String, Object>>) tool.getParametersSchema().get("properties");
            assertThat(properties).as(tool.getToolName()).containsKey("otherFilter");
            assertThat((String) properties.get("otherFilter").get("description")).as(tool.getToolName())
                    .contains("不是筛选条件", "按上传的财务表", "已发货", "发货口径", "按订单明细", "本月", "上月",
                            "按上传的财务表算本月毛利", "本月已发货的毛利");
        }
    }
    @Test void everyRefusedFilterIsDeclaredSoExtractionCanSurfaceIt() {
        for (var tool : java.util.List.of(new ReportShippedGrossProfitTool(), new ReportUploadedGrossProfitTool())) {
            @SuppressWarnings("unchecked") Map<String, Object> properties =
                    (Map<String, Object>) tool.getParametersSchema().get("properties");
            assertThat(properties).containsKeys("startDate", "endDate", "period", "channel", "customerId", "customerName",
                    "productId", "productName", "sku", "skuId", "otherFilter");
            assertThat(tool.getDescription()).contains("不能按渠道、客户、产品");
        }
        // Declared is not enough: the dispatcher only asks the model for optional parameters when this flag is set.
        for (var tool : java.util.List.of(new ReportShippedGrossProfitTool(), new ReportUploadedGrossProfitTool(),
                new ReportSalesMarginSummaryTool())) {
            assertThat(tool.getParametersSchema()).as(tool.getToolName())
                    .containsEntry(com.cretas.aims.service.execution.ToolDispatchService.EXTRACT_OPTIONAL_FLAG, true);
        }
        assertThat(new ReportShippedGrossProfitTool().getDescription()).contains("只有全厂合计");
    }
    @Test void refusalMessagesExistInThreeLanguagesWithoutInternalNames() {
        for (String key : java.util.List.of("shippedProfit.unsupportedDimensions", "uploadedProfit.unsupportedDimensions",
                "salesMargin.unsupportedDimensions", "toolSelection.fallback")) {
            java.util.Set<String> texts = new java.util.HashSet<>();
            for (String locale : java.util.List.of("zh-CN", "en-US", "it-IT")) {
                try (var scope = com.cretas.aims.i18n.RequestLocaleContext.bind(locale)) {
                    String text = com.cretas.aims.i18n.ChatReadMessages.text(key);
                    assertThat(text).isNotBlank().isNotEqualTo(key).doesNotContain("report_", "REPORT_", "_query", "INCOME_STATEMENT", "SKU_GROSS");
                    texts.add(text);
                }
            }
            assertThat(texts).as(key).hasSize(3);
        }
    }
    @Test void filteredUploadedProfitNeverReturnsWholeTableAmount() throws Exception {
        var tool = new ReportUploadedGrossProfitTool();
        var analysis = mock(com.cretas.aims.service.smartbi.FinanceAnalysisService.class);
        var prices = mock(com.cretas.aims.security.InsightPriceAccess.class);
        ReflectionTestUtils.setField(tool, "analysis", analysis);
        ReflectionTestUtils.setField(tool, "prices", prices);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        for (String filter : java.util.List.of("\"channel\":\"线上\"", "\"customerName\":\"某客户\"", "\"productName\":\"某产品\"", "\"otherFilter\":\"华东地区\"")) {
            String result;
            try (var scope = com.cretas.aims.service.execution.UploadedToolScope.open()) {
                result = tool.execute(ToolCall.of("1", tool.getToolName(), "{\"startDate\":\"2026-11-01\",\"endDate\":\"2026-11-30\"," + filter + "}"),
                        Map.of("factoryId", "F1", "userId", 1L));
            }
            assertThat(result).contains("只支持整张表的期间合计");
        }
        verifyNoInteractions(analysis, prices);
    }
    @Test void uploadedProfitDenialUsesItsOwnMessage() throws Exception {
        var tool = new ReportUploadedGrossProfitTool();
        var prices = mock(com.cretas.aims.security.InsightPriceAccess.class);
        when(prices.current("F1")).thenReturn(true);
        when(prices.currentUpload("F1")).thenReturn(false);
        ReflectionTestUtils.setField(tool, "prices", prices);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        String result;
        try (var scope = com.cretas.aims.service.execution.UploadedToolScope.open()) {
            result = tool.execute(ToolCall.of("1", tool.getToolName(), "{}"),
                    Map.of("factoryId", "F1", "userId", 1L));
        }
        verify(prices).currentUpload("F1");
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

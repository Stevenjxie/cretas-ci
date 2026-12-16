package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.impl.report.ReportSalesMarginSummaryTool;
import com.cretas.aims.ai.tool.impl.report.ReportShippedGrossProfitTool;
import com.cretas.aims.ai.tool.impl.report.ReportUploadedGrossProfitTool;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.finance.ShippedGrossProfitChatQuery;
import com.cretas.aims.service.reports.OperatingReportGrossMarginQuery;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The whole-scope profit tools refuse a channel / customer / product / other filter. That refusal only
 * uses structured decision parameters. Generic extraction must never supply them. Here the real
 * {@link ToolDispatchService#extractParametersWithLLM} runs against the real tool schemas; the only stub
 * is the model's raw reply. The extracted parameters are then handed to the real tool.
 */
class ProfitFilterExtractionContractTest {

    private static final Map<String, Object> NOVEMBER = Map.of("startDate", "2026-11-01", "endDate", "2026-11-30");
    private static final List<String> REFUSED_KEYS = List.of("channel", "customerId", "customerName", "productId",
            "productName", "sku", "skuId", "otherFilter");

    private final DashScopeClient llm = mock(DashScopeClient.class);
    private final ToolDispatchService dispatch = new ToolDispatchService(mock(ToolRegistry.class), new ObjectMapper(), llm,
            mock(ToolCallRedundancyService.class), mock(SelfCorrectionService.class),
            mock(CorrectionAgentService.class), mock(ExternalVerifierService.class),
            mock(ToolResultValidatorService.class), mock(ParameterExtractionLearningService.class));

    private void modelReplies(String arguments) {
        ChatCompletionResponse response = mock(ChatCompletionResponse.class);
        when(llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(response);
        when(llm.hasToolCalls(response)).thenReturn(true);
        when(llm.getFirstToolCall(response)).thenReturn(ToolCall.of("1", "extract_parameters", arguments));
    }

    private static List<AbstractBusinessTool> profitTools() {
        return List.of(new ReportShippedGrossProfitTool(), new ReportUploadedGrossProfitTool(),
                new ReportSalesMarginSummaryTool());
    }

    /** Runs the real tool with the caller's dates plus whatever extraction produced. */
    private static String execute(AbstractBusinessTool tool, Map<String, Object> extracted) throws Exception {
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        Map<String, Object> params = new HashMap<>(NOVEMBER);
        params.putAll(extracted);
        String arguments = new ObjectMapper().writeValueAsString(params);
        try (var scope = UploadedToolScope.open()) {
            return tool.execute(ToolCall.of("1", tool.getToolName(), arguments), Map.of("factoryId", "F1", "userId", 1L));
        }
    }

    @Test
    void genericExtractionNeitherRequestsNorAcceptsScope() {
        Map<String, String[]> spoken = Map.of(
                "channel", new String[]{"11月线上渠道毛利", "{\"channel\":\"线上\"}", "线上"},
                "customerName", new String[]{"11月永辉超市的毛利", "{\"customerName\":\"永辉超市\"}", "永辉超市"},
                "productName", new String[]{"11月卤牛肉毛利", "{\"productName\":\"卤牛肉\"}", "卤牛肉"},
                "otherFilter", new String[]{"11月华东地区毛利", "{\"otherFilter\":\"华东地区\"}", "华东地区"});
        for (AbstractBusinessTool tool : profitTools()) {
            for (Map.Entry<String, String[]> c : spoken.entrySet()) {
                clearInvocations(llm);
                modelReplies(c.getValue()[1]);
                Map<String, Object> extracted = dispatch.extractParametersWithLLM("F1", c.getValue()[0], tool, Map.of());
                assertThat(extracted).as(tool.getToolName() + " " + c.getValue()[0]).doesNotContainKey(c.getKey());
                var schema = org.mockito.ArgumentCaptor.forClass(List.class);
                verify(llm).chatWithTools(anyString(), anyString(), schema.capture());
                var fn = ((com.cretas.aims.ai.dto.Tool) schema.getValue().get(0)).getFunction();
                assertThat(fn.getParameters().get("properties").toString()).doesNotContain(c.getKey());
            }
        }
    }

    @Test
    void extractedFilterEndsInARefusalWithoutReadingAnyFigure() throws Exception {
        var shippedQuery = mock(ShippedGrossProfitChatQuery.class);
        var shipped = new ReportShippedGrossProfitTool();
        ReflectionTestUtils.setField(shipped, "query", shippedQuery);
        var sheetAnalysis = mock(com.cretas.aims.service.smartbi.FinanceAnalysisService.class);
        var sheet = new ReportUploadedGrossProfitTool();
        ReflectionTestUtils.setField(sheet, "analysis", sheetAnalysis);
        var salesQuery = mock(OperatingReportGrossMarginQuery.class);
        var sales = new ReportSalesMarginSummaryTool();
        ReflectionTestUtils.setField(sales, "marginQuery", salesQuery);
        Map<AbstractBusinessTool, String> refusal = Map.of(
                shipped, "只支持全厂口径",
                sheet, "只支持整张表的期间合计",
                sales, "不能按客户、产品或其他条件筛选");
        for (Map.Entry<AbstractBusinessTool, String> c : refusal.entrySet()) {
            for (String[] spoken : List.of(
                    new String[]{"11月华东地区毛利", "{\"otherFilter\":\"华东地区\"}"},
                    new String[]{"张三业务员11月的毛利", "{\"otherFilter\":\"张三业务员\"}"},
                    new String[]{"11月永辉超市的毛利", "{\"customerName\":\"永辉超市\"}"})) {
                modelReplies(spoken[1]);
                Map<String, Object> extracted = dispatch.extractParametersWithLLM("F1", spoken[0], c.getKey(), NOVEMBER);
                assertThat(extracted).doesNotContainKeys(REFUSED_KEYS.toArray(String[]::new));
                Map<String,Object> decision = new ObjectMapper().readValue(spoken[1], Map.class);
                assertThat(execute(c.getKey(), decision)).as(c.getKey().getToolName() + " " + spoken[0]).contains(c.getValue());
            }
        }
        verifyNoInteractions(shippedQuery, sheetAnalysis, salesQuery);
    }

    /**
     * Replies a model gives when it follows the otherFilter description: the tool's own basis, data source
     * and period words are not filters. Nothing the dispatcher adds on its own may turn them into one.
     */
    @Test
    void plainWholeScopeQuestionsCarryNoFilter() throws Exception {
        for (AbstractBusinessTool tool : profitTools()) {
            for (String[] spoken : List.of(
                    new String[]{"按上传的财务表算本月毛利", "{\"period\":\"this_month\"}"},
                    new String[]{"本月已发货的毛利", "{\"period\":\"this_month\"}"},
                    new String[]{"按订单明细算11月毛利率", "{}"},
                    new String[]{"11月毛利", "{\"startDate\":\"2026-11-01\",\"endDate\":\"2026-11-30\"}"})) {
                modelReplies(spoken[1]);
                Map<String, Object> extracted = dispatch.extractParametersWithLLM("F1", spoken[0], tool, NOVEMBER);
                assertThat(extracted).as(tool.getToolName() + " " + spoken[0]).doesNotContainKeys(REFUSED_KEYS.toArray(String[]::new));
            }
        }
        var shippedQuery = mock(ShippedGrossProfitChatQuery.class);
        when(shippedQuery.answer(org.mockito.ArgumentMatchers.any())).thenReturn("全厂毛利 12345.67");
        var shipped = new ReportShippedGrossProfitTool();
        ReflectionTestUtils.setField(shipped, "query", shippedQuery);
        // A model that writes a placeholder instead of omitting the parameter must not cause a refusal either.
        modelReplies("{\"period\":\"this_month\",\"otherFilter\":\"无\"}");
        Map<String, Object> extracted = dispatch.extractParametersWithLLM("F1", "本月已发货的毛利", shipped, NOVEMBER);
        assertThat(execute(shipped, extracted)).contains("12345.67").doesNotContain("只支持全厂口径");
    }
}

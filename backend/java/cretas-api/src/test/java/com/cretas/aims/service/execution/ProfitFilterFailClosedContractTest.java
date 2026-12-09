package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.report.ReportSalesMarginSummaryTool;
import com.cretas.aims.ai.tool.impl.report.ReportShippedGrossProfitTool;
import com.cretas.aims.ai.tool.impl.report.ReportUploadedGrossProfitTool;
import com.cretas.aims.ai.tool.impl.report.SkuGrossMarginTool;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.finance.report.ShippedGrossProfitDTO;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.consent.LlmEgressGuard;
import com.cretas.aims.service.consent.LlmEgressRedactor;
import com.cretas.aims.service.finance.ShippedGrossProfitChatQuery;
import com.cretas.aims.service.reports.OperatingReportGrossMarginQuery;
import com.cretas.aims.service.smartbi.FinanceAnalysisService;
import com.cretas.aims.service.yield.ThreePriceComparisonService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * PROFIT-FILTER-FAILCLOSED-1210. The gross-profit tools only answer for the whole factory (or the whole
 * uploaded table); the SKU margin tool answers by product but for the whole factory. A channel / customer /
 * other filter reaches them only through the model's parameter extraction, so:
 *
 * <ul>
 *   <li>when that extraction fails (model call throws, egress redaction refuses, the model makes no tool
 *       call, the arguments are not JSON or are blank) the tool must not run at all: the user is told the
 *       filter could not be confirmed, and no figure is read;</li>
 *   <li>when it succeeds with no filter, the tool runs as before;</li>
 *   <li>when it succeeds with a filter the tool cannot apply, the tool refuses.</li>
 * </ul>
 *
 * Everything runs through the real {@link ToolDispatchService#executeWithTool} and the real tools; the only
 * stub is the model's raw reply (and the queries behind the tools, which must stay untouched on a refusal).
 */
class ProfitFilterFailClosedContractTest {

    private static final String F = "F1";
    private static final Map<String, Object> FORCED_CHOICE =
            Map.of("type", "function", "function", Map.of("name", "extract_parameters"));
    private static final List<String> TOOL_NAMES = List.of("report_shipped_gross_profit", "report_sheet_gross_profit",
            "report_sales_margin_summary", "report_sku_gross_margin");

    /** One dispatcher, one model client and one set of real tools with stubbed queries. */
    private static final class Fixture {
        final DashScopeClient llm = mock(DashScopeClient.class);
        final ShippedGrossProfitChatQuery shippedQuery = mock(ShippedGrossProfitChatQuery.class);
        final FinanceAnalysisService sheetAnalysis = mock(FinanceAnalysisService.class);
        final OperatingReportGrossMarginQuery salesQuery = mock(OperatingReportGrossMarginQuery.class);
        final OperatingReportGrossMarginQuery skuQuery = mock(OperatingReportGrossMarginQuery.class);
        final ProductTypeRepository productTypes = mock(ProductTypeRepository.class);
        final ThreePriceComparisonService skuCatalog = mock(ThreePriceComparisonService.class);
        final ToolDispatchService dispatch;
        final Map<String, AbstractBusinessTool> tools = new LinkedHashMap<>();

        Fixture() {
            ToolRegistry registry = mock(ToolRegistry.class);
            when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
            ToolCallRedundancyService redundancy = mock(ToolCallRedundancyService.class);
            when(redundancy.computeParametersHash(anyMap())).thenReturn("hash");
            dispatch = new ToolDispatchService(registry, new ObjectMapper(), llm, redundancy,
                    mock(SelfCorrectionService.class), mock(CorrectionAgentService.class),
                    mock(ExternalVerifierService.class), mock(ToolResultValidatorService.class),
                    mock(ParameterExtractionLearningService.class));
            ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", mock(WriteConversationAdmission.class));
            ToolRbacEnforcer rbac = mock(ToolRbacEnforcer.class);
            when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.allow());
            ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", rbac);
            ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());

            when(shippedQuery.load(anyString(), any(), any())).thenReturn(
                    ShippedGrossProfitDTO.builder().status(ShippedGrossProfitDTO.OK).build());
            when(shippedQuery.answer(any())).thenReturn("全厂毛利 12345.67");

            ReportShippedGrossProfitTool shipped = spy(new ReportShippedGrossProfitTool());
            ReflectionTestUtils.setField(shipped, "query", shippedQuery);
            register(shipped);

            ReportUploadedGrossProfitTool sheet = spy(new ReportUploadedGrossProfitTool());
            ReflectionTestUtils.setField(sheet, "analysis", sheetAnalysis);
            ReflectionTestUtils.setField(sheet, "prices", mock(com.cretas.aims.security.InsightPriceAccess.class));
            ReflectionTestUtils.setField(sheet, "rows", mock(com.cretas.aims.security.BusinessRowScope.class));
            ReflectionTestUtils.setField(sheet, "secrets",
                    mock(com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.class));
            register(sheet);

            ReportSalesMarginSummaryTool sales = spy(new ReportSalesMarginSummaryTool());
            ReflectionTestUtils.setField(sales, "marginQuery", salesQuery);
            register(sales);

            SkuGrossMarginTool sku = spy(new SkuGrossMarginTool());
            ReflectionTestUtils.setField(sku, "realizedQuery", skuQuery);
            ReflectionTestUtils.setField(sku, "catalogService", skuCatalog);
            ReflectionTestUtils.setField(sku, "productTypeRepository", productTypes);
            register(sku);
        }

        private void register(AbstractBusinessTool tool) {
            ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
            doReturn(true).when(tool).hasPermission(anyString());
            tools.put(tool.getToolName(), tool);
        }

        /** The model answers the extraction call with these raw arguments. Both overloads, so the result does not depend on which is used. */
        void modelReplies(String arguments) {
            ChatCompletionResponse response = mock(ChatCompletionResponse.class);
            when(llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(response);
            when(llm.chatWithTools(anyString(), anyString(), anyList(), any())).thenReturn(response);
            when(llm.hasToolCalls(response)).thenReturn(true);
            when(llm.getFirstToolCall(response)).thenReturn(ToolCall.of("1", "extract_parameters", arguments));
        }

        void modelThrows() {
            when(llm.chatWithTools(anyString(), anyString(), anyList())).thenThrow(new RuntimeException("timeout"));
            when(llm.chatWithTools(anyString(), anyString(), anyList(), any())).thenThrow(new RuntimeException("timeout"));
        }

        void modelMakesNoToolCall() {
            ChatCompletionResponse response = mock(ChatCompletionResponse.class);
            when(llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(response);
            when(llm.chatWithTools(anyString(), anyString(), anyList(), any())).thenReturn(response);
        }

        /** The egress guard refuses to send the user's words to the model, so the model is never asked. */
        void egressRefuses() {
            LlmEgressRedactor.Result refusal = mock(LlmEgressRedactor.Result.class);
            when(refusal.refused()).thenReturn(true);
            LlmEgressGuard guard = mock(LlmEgressGuard.class, invocation ->
                    invocation.getMethod().getReturnType() == LlmEgressRedactor.Result.class ? refusal : null);
            ReflectionTestUtils.setField(dispatch, "llmEgressGuard", guard);
        }

        IntentExecuteResponse run(String toolName, String input) {
            AbstractBusinessTool tool = tools.get(toolName);
            AIIntentConfig intent = AIIntentConfig.builder().intentCode("REPORT_SALES_MARGIN_SUMMARY")
                    .intentCategory("REPORT").intentName("毛利").sensitivityLevel("LOW").toolName(toolName).build();
            // The uploaded-table tool only answers inside an upload scope; the others ignore it.
            try (var scope = UploadedToolScope.open()) {
                return dispatch.executeWithTool(tool, F,
                        IntentExecuteRequest.builder().userInput(input).context(Map.of()).build(),
                        intent, 1L, "factory_super_admin", null);
            }
        }

        void verifyNoFigureWasRead() {
            verifyNoInteractions(shippedQuery, sheetAnalysis, salesQuery, skuQuery, skuCatalog, productTypes);
        }
    }

    private static String json(IntentExecuteResponse response) throws Exception {
        return new ObjectMapper().findAndRegisterModules().writeValueAsString(response);
    }

    /** {@code failure} breaks the extraction; every tool must then refuse without being executed. */
    private static void assertEveryToolRefuses(String failureName, Consumer<Fixture> failure) throws Exception {
        for (String toolName : TOOL_NAMES) {
            Fixture f = new Fixture();
            failure.accept(f);
            IntentExecuteResponse response = f.run(toolName, "11月线上渠道的毛利");
            String label = toolName + " / " + failureName;
            assertThat(response.getStatus()).as(label).isEqualTo("NEED_MORE_INFO");
            assertThat(response.getMessage()).as(label)
                    .isEqualTo(ToolDispatchService.SCOPE_FILTER_UNCONFIRMED_MESSAGE)
                    .contains("暂时无法确认筛选条件", "请稍后重试");
            assertThat(json(response)).as(label).doesNotContain("12345.67");
            verify(f.tools.get(toolName), never()).execute(any(), anyMap());
            f.verifyNoFigureWasRead();
        }
    }

    @Test
    void modelCallThrowingRefusesWithoutRunningAnyTool() throws Exception {
        assertEveryToolRefuses("model call throws", Fixture::modelThrows);
    }

    @Test
    void modelMakingNoToolCallRefusesWithoutRunningAnyTool() throws Exception {
        assertEveryToolRefuses("no tool call", Fixture::modelMakesNoToolCall);
    }

    @Test
    void argumentsThatAreNotJsonRefuseWithoutRunningAnyTool() throws Exception {
        assertEveryToolRefuses("truncated JSON", f -> f.modelReplies("{\"channel\":"));
        assertEveryToolRefuses("not JSON", f -> f.modelReplies("线上渠道"));
    }

    @Test
    void blankArgumentsRefuseWithoutRunningAnyTool() throws Exception {
        assertEveryToolRefuses("blank arguments", f -> f.modelReplies(""));
    }

    @Test
    void egressRefusalRefusesWithoutRunningAnyTool() throws Exception {
        for (String toolName : TOOL_NAMES) {
            Fixture f = new Fixture();
            f.egressRefuses();
            f.modelReplies("{}");
            IntentExecuteResponse response = f.run(toolName, "11月线上渠道的毛利");
            assertThat(response.getStatus()).as(toolName).isEqualTo("NEED_MORE_INFO");
            assertThat(response.getMessage()).as(toolName).isEqualTo(ToolDispatchService.SCOPE_FILTER_UNCONFIRMED_MESSAGE);
            verify(f.tools.get(toolName), never()).execute(any(), anyMap());
            f.verifyNoFigureWasRead();
            verify(f.llm, never()).chatWithTools(anyString(), anyString(), anyList());
            verify(f.llm, never()).chatWithTools(anyString(), anyString(), anyList(), any());
        }
    }

    /** Without a forced tool_choice, "no tool call" could mean "no parameters"; forced, it can only mean failure. */
    @Test
    void extractionIsForcedForEveryFailClosedTool() {
        for (String toolName : TOOL_NAMES) {
            Fixture f = new Fixture();
            f.modelReplies("{}");
            f.run(toolName, "11月毛利");
            verify(f.llm).chatWithTools(anyString(), anyString(), anyList(), eq(FORCED_CHOICE));
            verify(f.llm, never()).chatWithTools(anyString(), anyString(), anyList());
        }
    }

    /** Control: a successful extraction with no filter (or a "no filter" placeholder) still runs the tool. */
    @Test
    void successfulExtractionWithoutFilterStillRunsTheTool() throws Exception {
        for (String arguments : List.of("{}", "{\"period\":\"this_month\",\"otherFilter\":\"无\"}")) {
            for (String toolName : TOOL_NAMES) {
                Fixture f = new Fixture();
                f.modelReplies(arguments);
                IntentExecuteResponse response = f.run(toolName, "本月毛利");
                String label = toolName + " / " + arguments;
                assertThat(json(response)).as(label).doesNotContain("暂时无法确认筛选条件")
                        .doesNotContain("只支持全厂口径").doesNotContain("只支持整张表").doesNotContain("不能按客户、产品或其他条件筛选");
                verify(f.tools.get(toolName)).execute(any(), anyMap());
            }
            Fixture f = new Fixture();
            f.modelReplies(arguments);
            f.run("report_shipped_gross_profit", "本月毛利");
            verify(f.shippedQuery).load(eq(F), any(), any());
            Fixture sku = new Fixture();
            sku.modelReplies(arguments);
            sku.run("report_sku_gross_margin", "本月各产品毛利率");
            verify(sku.productTypes, atLeastOnce()).findByFactoryIdAndIsActiveTrue(F);
        }
    }

    // ---- report_sku_gross_margin: channel / customer / other filter is refused, never dropped ----

    @Test
    void skuMarginRefusesChannelCustomerAndOtherFiltersThroughTheDispatcher() throws Exception {
        for (String[] spoken : List.of(
                new String[]{"11月线上渠道各产品毛利率", "{\"channel\":\"线上\"}"},
                new String[]{"永辉超市的产品毛利率排行", "{\"customerName\":\"永辉超市\"}"},
                new String[]{"线上渠道卤牛肉的毛利率", "{\"productName\":\"卤牛肉\",\"channel\":\"线上\"}"},
                new String[]{"华东地区哪个产品毛利最低", "{\"sortOrder\":\"lowest\",\"otherFilter\":\"华东地区\"}"})) {
            Fixture f = new Fixture();
            f.modelReplies(spoken[1]);
            IntentExecuteResponse response = f.run("report_sku_gross_margin", spoken[0]);
            assertThat(json(response)).as(spoken[0]).contains("只支持全厂口径").doesNotContain("marginRate");
            verify(f.tools.get("report_sku_gross_margin")).execute(any(), anyMap());
            f.verifyNoFigureWasRead();
        }
    }

    /** Control: the tool's own parameters (product, sort direction) are not a refused filter. */
    @Test
    void skuMarginStillAnswersByProductAndSortDirection() throws Exception {
        Fixture f = new Fixture();
        f.modelReplies("{\"productName\":\"卤牛肉\",\"sortOrder\":\"lowest\"}");
        IntentExecuteResponse response = f.run("report_sku_gross_margin", "卤牛肉毛利率，从最低的开始");
        assertThat(json(response)).doesNotContain("只支持全厂口径").doesNotContain("暂时无法确认筛选条件");
        verify(f.productTypes, atLeastOnce()).findByFactoryIdAndIsActiveTrue(F);
    }

    /** At the tool entry itself (JSON in, JSON out): each declared filter refuses before any read. */
    @Test
    void skuMarginToolRefusesEachDeclaredFilterBeforeReadingAnything() throws Exception {
        for (String key : List.of("channel", "customerId", "customerName", "otherFilter")) {
            Fixture f = new Fixture();
            AbstractBusinessTool tool = f.tools.get("report_sku_gross_margin");
            String out = tool.execute(ToolCall.of("1", tool.getToolName(), "{\"" + key + "\":\"线上零售\"}"),
                    Map.of("factoryId", F, "userId", 1L));
            assertThat(out).as(key).contains("只支持全厂口径").doesNotContain("marginRate");
            f.verifyNoFigureWasRead();
        }
        Fixture f = new Fixture();
        AbstractBusinessTool tool = f.tools.get("report_sku_gross_margin");
        String out = tool.execute(ToolCall.of("1", tool.getToolName(), "{\"channel\":\"无\",\"otherFilter\":\"全厂\"}"),
                Map.of("factoryId", F, "userId", 1L));
        assertThat(out).as("placeholders are not a filter").doesNotContain("只支持全厂口径");
        verify(f.productTypes, atLeastOnce()).findByFactoryIdAndIsActiveTrue(F);
    }

    @Test
    @SuppressWarnings("unchecked")
    void failClosedToolsDeclareTheFlagAndTheFiltersTheyRefuse() {
        Fixture f = new Fixture();
        for (String toolName : TOOL_NAMES) {
            Map<String, Object> schema = f.tools.get(toolName).getParametersSchema();
            assertThat(schema).as(toolName)
                    .containsEntry(ToolDispatchService.EXTRACT_FAIL_CLOSED_FLAG, true)
                    .containsEntry(ToolDispatchService.EXTRACT_OPTIONAL_FLAG, true);
        }
        AbstractBusinessTool sku = f.tools.get("report_sku_gross_margin");
        Map<String, Object> properties = (Map<String, Object>) sku.getParametersSchema().get("properties");
        assertThat(properties).containsKeys("productName", "startDate", "endDate", "sortOrder",
                "channel", "customerId", "customerName", "otherFilter");
        assertThat(String.valueOf(((Map<String, Object>) properties.get("otherFilter")).get("description")))
                .contains("排序", "产品名称");
        assertThat(sku.getDescription()).contains("不能按销售渠道、客户或其他条件");
    }

    @Test
    void skuRefusalMessageExistsInThreeLanguagesWithoutInternalNames() {
        java.util.Set<String> texts = new java.util.HashSet<>();
        for (String locale : List.of("zh-CN", "en-US", "it-IT")) {
            try (var scope = com.cretas.aims.i18n.RequestLocaleContext.bind(locale)) {
                String text = com.cretas.aims.i18n.ChatReadMessages.text("skuMargin.unsupportedDimensions");
                assertThat(text).isNotBlank().isNotEqualTo("skuMargin.unsupportedDimensions")
                        .doesNotContain("report_", "REPORT_", "_query", "SKU_GROSS");
                texts.add(text);
            }
        }
        assertThat(texts).hasSize(3);
    }

    // ---- the shared dispatcher contract ----

    private static ToolExecutor declaredTool(String flag, Map<String, Object> properties) {
        ToolExecutor tool = mock(ToolExecutor.class);
        when(tool.getToolName()).thenReturn("some_report");
        when(tool.getDescription()).thenReturn("报表");
        when(tool.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        when(tool.getParametersSchema()).thenReturn(Map.of("type", "object", flag, true,
                "properties", properties, "required", List.of()));
        return tool;
    }

    /**
     * A value the model reports but that cannot be tied to the user's words is not "no filter": the
     * extraction counts as failed. A dropped date is the exception (relative periods are the tool's job).
     */
    @Test
    void ungroundedNonDateValueCountsAsAFailedExtraction() {
        Fixture f = new Fixture();
        ToolExecutor tool = declaredTool(ToolDispatchService.EXTRACT_FAIL_CLOSED_FLAG, Map.of(
                "days", Map.of("type", "integer"),
                "startDate", Map.of("type", "string", "format", "date")));
        f.modelReplies("{\"days\":7}");
        assertThatThrownBy(() -> f.dispatch.extractParametersWithLLM(F, "看看毛利", tool, Map.of()))
                .isInstanceOf(RuntimeException.class)
                .satisfies(e -> assertThat(e.getClass().getSimpleName()).isEqualTo("ScopeFilterExtractionException"));
        f.modelReplies("{\"startDate\":\"2026-01-01\"}");
        assertThat(f.dispatch.extractParametersWithLLM(F, "看看毛利", tool, Map.of())).isEmpty();
    }

    /** Impact guard: tools that only declare optional extraction keep the lenient contract (empty parameters on failure). */
    @Test
    void optionalOnlyToolsKeepTheLenientContract() {
        Fixture f = new Fixture();
        ToolExecutor tool = declaredTool(ToolDispatchService.EXTRACT_OPTIONAL_FLAG, Map.of(
                "period", Map.of("type", "string")));
        f.modelThrows();
        assertThat(f.dispatch.extractParametersWithLLM(F, "上周的报表", tool, Map.of())).isEmpty();
        verify(f.llm).chatWithTools(anyString(), anyString(), anyList());
        verify(f.llm, never()).chatWithTools(anyString(), anyString(), anyList(), any());

        Fixture g = new Fixture();
        g.modelMakesNoToolCall();
        assertThat(g.dispatch.extractParametersWithLLM(F, "上周的报表", tool, Map.of())).isEmpty();
    }
}

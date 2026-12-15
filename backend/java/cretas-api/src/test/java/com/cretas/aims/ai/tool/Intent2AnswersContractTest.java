package com.cretas.aims.ai.tool;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.impl.material.MaterialExpiringAlertTool;
import com.cretas.aims.ai.tool.impl.material.MaterialLowStockAlertTool;
import com.cretas.aims.ai.tool.impl.report.ReportDashboardOverviewTool;
import com.cretas.aims.ai.tool.impl.shipment.ShipmentStatsQueryTool;
import com.cretas.aims.ai.tool.impl.workdesk.IncomeStatementQueryTool;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.finance.report.IncomeStatementDTO;
import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.ShipmentRecord;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.ReportService;
import com.cretas.aims.service.ShipmentRecordService;
import com.cretas.aims.service.finance.*;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.PageImpl;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

class Intent2AnswersContractTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ShipmentRecordService shipments = mock(ShipmentRecordService.class);
    private final ShipmentStatsQueryTool shipment = new ShipmentStatsQueryTool();
    private final IncomeStatementQueryTool income = new IncomeStatementQueryTool();
    private final IncomeStatementService statements = mock(IncomeStatementService.class);
    private final StatementAmountAccess access = mock(StatementAmountAccess.class);

    private Map<String, Object> call(AbstractBusinessTool tool, Map<String, Object> args, String role) throws Exception {
        setField(tool, "objectMapper", mapper);
        var priceView = mock(com.cretas.aims.security.PriceFieldResponseAdvice.class);
        when(priceView.toolPriceVisibility(1L, tool.getToolName())).thenReturn(key -> role.equals("finance_manager"));
        setField(tool, "priceView", priceView);
        String output = tool.execute(ToolCall.of("1", tool.getToolName(), mapper.writeValueAsString(args)),
                Map.of("factoryId", "F", "userId", 1L, "userRole", role));
        var response = mapper.readTree(output);
        assertThat(response.path("success").asBoolean()).as(output).isTrue();
        if (!role.equals("finance_manager")) {
            assertThat(output).doesNotContain("987654", "¥", "unitPrice", "totalAmount");
        }
        return mapper.convertValue(response.path("data"), Map.class);
    }

    private String reply(String category, String code, Map<String, Object> data) {
        return new ResultFormatterServiceImpl().format(IntentExecuteResponse.builder()
                .intentCode(code).intentCategory(category).status("SUCCESS").resultData(data).build());
    }

    @Test
    void shipmentRangeSurvivesDispatchWithoutPrices() throws Exception {
        setField(shipment, "shipmentRecordService", shipments);
        var item = new ShipmentRecord();
        item.setUnitPrice(new BigDecimal("987654"));
        item.setStatus("DELIVERED");
        item.setUnit("箱");
        item.setQuantity(BigDecimal.TEN);
        LocalDate day = LocalDate.of(2026, 12, 11);
        when(shipments.searchFiltered("F", null, null, null, null, 0, 500)).thenReturn(new PageImpl<>(List.of()));
        when(shipments.searchFiltered("F", null, null, day, day, 0, 500)).thenReturn(new PageImpl<>(List.of(item)));
        var result = call(shipment, Map.of("startDate", day.toString(), "endDate", day.toString(),
                TimeRangeFilter.SAID, day + "~" + day), "warehouse_keeper");
        assertThat(result).containsKey(TimeRangeFilter.APPLIED).doesNotContainKey(TimeRangeFilter.NOT_APPLIED);
        assertThat(reply("SHIPMENT", "SHIPMENT_STATS", result)).contains("2026-12-11", "已送达1", "10箱");
    }

    @Test
    void todayUsesFactoryDay() throws Exception {
        var settings = mock(FactorySettingsRepository.class);
        var factory = new FactorySettings();
        factory.setTimezone("America/Vancouver");
        when(settings.findByFactoryId("F")).thenReturn(Optional.of(factory));
        setField(shipment, "shipmentRecordService", shipments);
        assertThat(TimeRangeFilter.supported(shipment.getParametersSchema())).isTrue();
        setField(shipment, "factorySettingsRepository", settings);
        setField(shipment, "clock", Clock.fixed(Instant.parse("2026-12-11T01:00:00Z"), ZoneOffset.UTC));
        LocalDate day = LocalDate.of(2026, 12, 10);
        when(shipments.searchFiltered("F", null, null, day, day, 0, 500)).thenReturn(new PageImpl<>(List.of()));
        var data = call(shipment, Map.of("period", "today"), "warehouse_keeper");
        assertThat(data.get("summary").toString()).contains("2026-12-10", "总计0").doesNotContain("0.0%");
    }

    @Test
    void unresolvedTimeNeverReadsHistory() throws Exception {
        setField(shipment, "shipmentRecordService", shipments);
        when(shipments.searchFiltered("F", null, null, null, null, 0, 500)).thenReturn(new PageImpl<>(List.of()));
        call(shipment, Map.of("originalUserInput", "今天成品出库了多少箱"), "warehouse_keeper");
        verifyNoInteractions(shipments);
    }

    @Test
    void partialShipmentRangeDoesNotClaimItWasApplied() throws Exception {
        setField(shipment, "shipmentRecordService", shipments);
        var data = call(shipment, Map.of("startDate", "2026-12-11",
                TimeRangeFilter.SAID, "2026-12-11~2026-12-11"), "warehouse_keeper");
        assertThat(data).doesNotContainKey(TimeRangeFilter.APPLIED);
        assertThat(reply("SHIPMENT", "SHIPMENT_STATS", data)).contains("时间段");
        verifyNoInteractions(shipments);
    }

    @Test
    void expiryDoesNotReadStockFromWords() throws Exception {
        var service = mock(MaterialBatchService.class);
        var tool = new MaterialExpiringAlertTool();
        setField(tool, "materialBatchService", service);
        when(service.assessLowStock("F", null)).thenReturn(new MaterialBatchService.LowStockAssessment(1,
                List.of(Map.of("unitPrice", 987654)), List.of()));
        var result = call(tool, Map.of("originalUserInput", "快过期和低库存"), "warehouse_keeper");
        assertThat(result).doesNotContainKey("lowStockWarnings");
        verify(service, never()).assessLowStock("F", null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"warehouse_keeper", "purchaser"})
    void stockSourceSurvivesFormatting(String role) throws Exception {
        var service = mock(MaterialBatchService.class);
        var tool = new MaterialLowStockAlertTool();
        setField(tool, "materialBatchService", service);
        when(service.assessLowStock("F", null)).thenReturn(new MaterialBatchService.LowStockAssessment(1,
                List.of(Map.of("materialName", "豆", "currentStock", 0, "safetyStock", 2, "unitPrice", 987654)), List.of()));
        assertThat(reply("MATERIAL", "MATERIAL_LOW_STOCK_ALERT", call(tool, Map.of(), role)))
                .contains("来源", "快照", "豆", "当前 0").doesNotContain("987654");
    }

    @ParameterizedTest
    @ValueSource(strings = {"warehouse_keeper", "purchaser", "sales_manager"})
    void dashboardDistinguishesMissingAndZero(String role) throws Exception {
        var service = mock(ReportService.class);
        var tool = new ReportDashboardOverviewTool();
        setField(tool, "reportService", service);
        when(service.getDashboardOverview("F", "today")).thenReturn(Map.of("summary",
                Map.of("totalBatches", 0, "totalAmount", 987654)));
        assertThat(reply("REPORT", "REPORT_DASHBOARD_OVERVIEW", call(tool, Map.of(), role)))
                .contains("来源", "快照", "今日新建", "0", "缺失").doesNotContain("987654");
    }

    private Map<String, Object> compare(boolean allowed, Map<String, Object> params) throws Exception {
        setField(income, "incomeStatementService", statements);
        VoucherReportScopeTestSupport.callerSeesWholeFactory(income);
        setField(income, "statementAmountAccess", access);
        when(access.canView("F", 1L)).thenReturn(allowed);
        return call(income, params, allowed ? "finance_manager" : "viewer");
    }

    private final Map<String, Object> months = Map.of("month", "2026-11", "comparisonMonth", "2026-10");

    @Test
    void comparisonDeniedWithoutAmounts() throws Exception {
        assertThat(compare(false, months).toString()).contains("amountsHidden").doesNotContain("netProfit");
        verifyNoInteractions(statements);
    }

    @Test
    void missingComparisonPeriodAsksBeforeReading() throws Exception {
        when(statements.generate("F", 2026, 11, 2026, 11)).thenReturn(IncomeStatementDTO.builder().build());
        var result = compare(true, Map.of("compare", true, "month", "2026-11"));
        assertThat(result.toString()).contains("比较", "月份");
        verifyNoInteractions(statements);
    }

    @Test
    void netProfitComparisonIsRemovedForAnotherViewer() throws Exception {
        for (int m : List.of(10, 11)) {
            when(statements.generate("F", 2026, m, 2026, m)).thenReturn(IncomeStatementDTO.builder()
                    .totalRevenue(BigDecimal.valueOf(200)).costDataAvailable(true)
                    .totalCost(BigDecimal.valueOf(m)).netProfit(BigDecimal.valueOf(200 - m)).build());
        }
        var params = new HashMap<>(months);
        params.put(TimeRangeFilter.SAID, "2026-11-01~2026-11-30");
        var data = compare(true, params);
        assertThat(data).doesNotContainKeys(TimeRangeFilter.APPLIED, TimeRangeFilter.NOT_APPLIED);
        assertThat(reply("REPORT", "INCOME_STATEMENT_QUERY", data)).contains("净利润：¥189、¥190、¥-1");
        var formatter = new ResultFormatterServiceImpl();
        var view = mock(com.cretas.aims.security.PriceFieldResponseAdvice.class);
        when(view.maskedViewFor(data, 2L)).thenReturn(data);
        setField(formatter, "priceView", view);
        setField(formatter, "statementAmountAccess", access);
        var response = formatter.formatAndSet(IntentExecuteResponse.builder().intentCode("INCOME_STATEMENT_QUERY")
                .intentCategory("REPORT").resultData(data).build(), 2L);
        assertThat(response.getFormattedText()).doesNotContain("¥", "189", "190");
        assertThat(response.getResultData().toString()).contains("amountsHidden").doesNotContain("comparisonText");
    }

    @Test
    void compareOnlyPostedFigures() throws Exception {
        for (int m : List.of(10, 11)) {
            when(statements.generate("F", 2026, m, 2026, m)).thenReturn(IncomeStatementDTO.builder()
                    .totalRevenue(BigDecimal.valueOf(m == 10 ? 150 : 125)).costDataAvailable(false)
                    .grossMarginStatus(IncomeStatementDTO.GrossMarginStatus.MISSING_COST_DATA)
                    .netProfit(BigDecimal.valueOf(987654)).build());
        }
        var data = compare(true, months);
        assertThat(data.toString()).doesNotContain("987654");
        assertThat(reply("REPORT", "INCOME_STATEMENT_QUERY", data))
                .contains("2026-11", "2026-10", "营业收入", "-25", "成本", "分录").doesNotContain("原因是");
    }
}

package com.cretas.aims.ai.tool.impl;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.impl.production.ProductionProgressDashboardTool;
import com.cretas.aims.ai.tool.impl.report.ReportProductionTool;
import com.cretas.aims.ai.tool.impl.quality.QualityStatsQueryTool;
import com.cretas.aims.ai.tool.impl.material.MaterialLowStockAlertTool;
import com.cretas.aims.ai.tool.impl.crm.CustomerSearchTool;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.repository.QualityInspectionRepository;
import com.cretas.aims.service.ReportService;
import com.cretas.aims.service.integration.ExternalIntegrationService;
import com.cretas.aims.service.production.ProductionProgressDashboardService;
import com.cretas.aims.service.execution.ToolDispatchService;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.service.calibration.*;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.impl.QueryPreprocessorServiceImpl;
import com.cretas.aims.config.TimeNormalizationRules;
import com.cretas.aims.config.ColloquialMappings;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class FailClosedReadBatchContractTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private String execute(AbstractBusinessTool tool, String args) throws Exception {
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        return tool.execute(ToolCall.of("test", tool.getToolName(), args), Map.of("factoryId", "F006", "userId", 1L));
    }
    @Test void dashboardDatesAndPermission() throws Exception {
        var tool = new ProductionProgressDashboardTool();
        var service = mock(ProductionProgressDashboardService.class);
        ReflectionTestUtils.setField(tool, "dashboardService", service);
        when(service.getDashboard(anyString(), nullable(LocalDate.class))).thenReturn(Map.of("date", "2026-12-01"));
        execute(tool, "{}");
        verify(service).getDashboard("F006", null);
        execute(tool, "{\"date\":\"\"}");
        verify(service, times(2)).getDashboard("F006", null);
        execute(tool, "{\"date\":\"2026-12-01\"}");
        verify(service).getDashboard("F006", LocalDate.of(2026, 12, 1));
        clearInvocations(service);
        assertThat(execute(tool, "{\"date\":\"bad\"}")).contains("NEED_MORE_INFO");
        verifyNoInteractions(service);
        assertThat(tool.getRequiredPermissions()).isEmpty();
    }
    @Test void reportDatesAndUnsupportedLine() throws Exception {
        var tool = new ReportProductionTool();
        var service = mock(ReportService.class);
        ReflectionTestUtils.setField(tool, "reportService", service);
        ReflectionTestUtils.setField(tool, "externalIntegrationService", mock(ExternalIntegrationService.class));
        ReflectionTestUtils.setField(tool, "clock", Clock.fixed(Instant.parse("2026-12-07T00:00:00Z"), ZoneOffset.UTC));
        when(service.getProductionReport(anyString(), any(), any())).thenReturn(Map.of());
        execute(tool, "{}");
        verify(service).getProductionReport("F006", LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 7));
        assertThat(execute(tool, "{\"period\":\"\"}")).contains("week");
        verify(service, times(2)).getProductionReport("F006", LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 7));
        execute(tool, "{\"startDate\":\"2026-11-01\",\"endDate\":\"2026-11-10\"}");
        verify(service).getProductionReport("F006", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 10));
        clearInvocations(service);
        for (String args : List.of("{\"productionLineId\":\"L1\"}", "{\"startDate\":\"2026-11-01\"}", "{\"period\":\"bad\"}"))
            assertThat(execute(tool, args)).contains("NEED_MORE_INFO");
        verifyNoInteractions(service);
    }
    @Test void qualityFiltersDoNotBroaden() throws Exception {
        var tool = new QualityStatsQueryTool();
        var repo = mock(QualityInspectionRepository.class);
        ReflectionTestUtils.setField(tool, "qualityInspectionRepository", repo);
        execute(tool, "{}");
        var start = org.mockito.ArgumentCaptor.forClass(LocalDate.class);
        var end = org.mockito.ArgumentCaptor.forClass(LocalDate.class);
        verify(repo).findByFactoryIdAndDateRange(eq("F006"), start.capture(), end.capture());
        assertThat(start.getValue()).isEqualTo(end.getValue());
        execute(tool, "{\"period\":\"\"}");
        verify(repo, times(2)).findByFactoryIdAndDateRange(eq("F006"), start.capture(), end.capture());
        assertThat(start.getValue()).isEqualTo(end.getValue());
        assertThat(((Map<?, ?>) tool.getParametersSchema().get("properties")).containsKey("productTypeId")).isFalse();
        execute(tool, "{\"startDate\":\"2026-11-01\",\"endDate\":\"2026-11-10\"}");
        verify(repo).findByFactoryIdAndDateRange("F006", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 10));
        clearInvocations(repo);
        for (String args : List.of("{\"productTypeId\":\"P1\"}", "{\"productId\":\"P1\"}", "{\"period\":\"custom\"}", "{\"period\":\"bad\"}", "{\"period\":\"custom\",\"dateFrom\":\"bad\"}"))
            assertThat(execute(tool, args)).contains("NEED_MORE_INFO");
        verifyNoInteractions(repo);
        assertThat(((Map<?, ?>) new ReportProductionTool().getParametersSchema().get("properties")).containsKey("productionLineId")).isFalse();
        for (String key : List.of("dateFrom", "dateTo", "startDate", "endDate")) {
            assertThat(execute(tool, "{\"" + key + "\":\"2026-11-01\"}")).contains("NEED_MORE_INFO");
            verifyNoInteractions(repo);
        }
    }
    @Test void unsupportedStockConditionsNeverReadAndCustomerPermissionIsDeclared() throws Exception {
        var tool = new MaterialLowStockAlertTool();
        var service = mock(MaterialBatchService.class);
        ReflectionTestUtils.setField(tool, "materialBatchService", service);
        when(service.assessLowStock("F006", null)).thenReturn(new MaterialBatchService.LowStockAssessment(0, List.of(), List.of()));
        execute(tool, "{}"); // unspecified: the supported factory-wide query
        verify(service).assessLowStock("F006", null);
        clearInvocations(service);
        // Even a resolved identifier cannot be applied by this tool; it must not broaden the query.
        assertThat(execute(tool, "{\"warehouseId\":\"W1\"}")).contains("NEED_MORE_INFO");
        verifyNoInteractions(service);
        // A stated but unresolved filter is also rejected.
        assertThat(execute(tool, "{\"materialName\":null}")).contains("NEED_MORE_INFO");
        verifyNoInteractions(service);
        for (String key : List.of("materialName", "warehouseId", "supplierId"))
            assertThat(execute(tool, "{\"" + key + "\":\"X\"}")).contains("NEED_MORE_INFO");
        verifyNoInteractions(service);
        assertThat(tool.getDescription()).contains("不支持");
        assertThat(new CustomerSearchTool().getRequiredPermissions())
                .containsExactlyInAnyOrder("sales:read", "sales:read_write", "finance:read", "finance:read_write");
    }
    @Test void reportDateRangeReachesServiceThroughDispatch() throws Exception {
        var registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        var dispatch = new ToolDispatchService(registry, mapper, mock(DashScopeClient.class),
                mock(ToolCallRedundancyService.class), mock(SelfCorrectionService.class),
                mock(CorrectionAgentService.class), mock(ExternalVerifierService.class),
                mock(ToolResultValidatorService.class), mock(ParameterExtractionLearningService.class));
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
        var rbac = mock(ToolRbacEnforcer.class);
        when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.allow());
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", rbac);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
        var preprocessor = new QueryPreprocessorServiceImpl(new TimeNormalizationRules(), new ColloquialMappings(), null, null, mapper, null, null);
        ReflectionTestUtils.setField(dispatch, "queryPreprocessorService", preprocessor);
        var tool = new ReportProductionTool();
        var service = mock(ReportService.class);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "reportService", service);
        ReflectionTestUtils.setField(tool, "externalIntegrationService", mock(ExternalIntegrationService.class));
        ReflectionTestUtils.setField(tool, "clock", Clock.systemUTC());
        when(service.getProductionReport(anyString(), any(), any())).thenReturn(Map.of());
        String input = "查询2026年11月1日至2026年11月10日的生产报表";
        var intent = AIIntentConfig.builder().intentCode("REPORT_PRODUCTION").intentCategory("REPORT")
                .intentName("REPORT_PRODUCTION").toolName(tool.getToolName()).build();
        dispatch.executeWithTool(tool, "F006", IntentExecuteRequest.builder().userInput(input).build(), intent,
                1L, "factory_super_admin", IntentMatchResult.builder().preprocessedQuery(preprocessor.preprocessRulesOnly(input)).build());
        verify(service).getProductionReport("F006", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 10));

        var quality = new QualityStatsQueryTool();
        var repo = mock(QualityInspectionRepository.class);
        ReflectionTestUtils.setField(quality, "objectMapper", mapper);
        ReflectionTestUtils.setField(quality, "qualityInspectionRepository", repo);
        var pq = preprocessor.preprocessRulesOnly("这个产品的质检情况");
        pq.setResolvedReferences(Map.of("这个产品", com.cretas.aims.dto.ai.PreprocessedQuery.ResolvedReference.of("PRODUCT", "P1", "产品", "这个产品")));
        var qualityIntent = AIIntentConfig.builder().intentCode("QUALITY_STATS_QUERY").intentCategory("QUALITY")
                .intentName("QUALITY_STATS_QUERY").toolName(quality.getToolName()).build();
        var response = dispatch.executeWithTool(quality, "F006", IntentExecuteRequest.builder().userInput("这个产品的质检情况").build(), qualityIntent,
                1L, "factory_super_admin", IntentMatchResult.builder().preprocessedQuery(pq).build());
        assertThat(mapper.writeValueAsString(response)).contains("不支持指定的筛选条件");
        verifyNoInteractions(repo);
    }
}

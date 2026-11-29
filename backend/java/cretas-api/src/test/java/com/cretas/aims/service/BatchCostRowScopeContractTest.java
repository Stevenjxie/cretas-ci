package com.cretas.aims.service;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.impl.report.ReportCostTrendAnalysisTool;
import com.cretas.aims.client.PythonSmartBIClient;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.controller.AIController;
import com.cretas.aims.dto.python.PythonGeneralAnalysisRequest;
import com.cretas.aims.dto.python.PythonGeneralAnalysisResponse;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.AIAnalysisResult;
import com.cretas.aims.entity.config.AIQuotaConfig;
import com.cretas.aims.entity.AIQuotaUsage;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.AIAnalysisResultRepository;
import com.cretas.aims.repository.AIAuditLogRepository;
import com.cretas.aims.repository.config.AIQuotaConfigRepository;
import com.cretas.aims.repository.AIQuotaUsageRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.service.reports.OperatingReportCodec;
import com.cretas.aims.service.reports.OperatingReportGenerator;
import com.cretas.aims.service.reports.OperatingReportReadAccess;
import com.cretas.aims.service.impl.ProcessingServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class BatchCostRowScopeContractTest {
    private static final String FACTORY = "COST-SCOPE-FIXTURE";
    private static final String API = "/api/mobile/" + FACTORY + "/ai";
    private static final String RANGE = """
            {"startDate":"2026-09-01","endDate":"2026-09-02","dimension":"overall"}
            """;
    private static final LocalDateTime START = LocalDateTime.of(2026, 9, 1, 0, 0);
    private static final LocalDateTime END = LocalDateTime.of(2026, 9, 2, 23, 59, 59);
    private static final AuthenticatedActor SELF = actor(41L);
    private static final AuthenticatedActor ALL = actor(42L);
    private static final List<Long> OWNERS = List.of(41L);

    private final AIEnterpriseService service = new AIEnterpriseService();
    private final BusinessRowScope scope = mock(BusinessRowScope.class);
    private final ProcessingService processing = mock(ProcessingService.class);
    private final AIAnalysisResultRepository reports = mock(AIAnalysisResultRepository.class);
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private MockMvc mvc;

    @BeforeEach
    void wireRealEntryPoints() {
        when(scope.creatorIdsForSubject(FACTORY, SELF)).thenReturn(OWNERS);
        when(scope.creatorIdsForSubject(FACTORY, ALL)).thenReturn(null);
        when(scope.creatorIds(FACTORY)).thenAnswer(invocation ->
                AuthenticatedActor.fromCurrentRequest().filter(SELF::equals).map(actor -> OWNERS).orElse(null));
        AIQuotaUsageRepository quota = mock(AIQuotaUsageRepository.class);
        when(quota.findByFactoryIdAndWeekStart(eq(FACTORY), any())).thenReturn(Optional.of(
                AIQuotaUsage.builder().factoryId(FACTORY).usedCount(0).quotaLimit(100).build()));
        AIQuotaConfigRepository quotas = mock(AIQuotaConfigRepository.class);
        when(quotas.findByFactoryIdAndQuestionType(eq(FACTORY), anyString())).thenReturn(List.of(
                AIQuotaConfig.builder().quotaCost(1).build()));
        ExecutorService executor = mock(ExecutorService.class);
        doAnswer(invocation -> { invocation.<Runnable>getArgument(0).run(); return null; })
                .when(executor).execute(any(Runnable.class));
        OperatingReportGenerator operating = mock(OperatingReportGenerator.class);
        when(operating.usesLegacyReportContract(FACTORY)).thenReturn(true);
        ReflectionTestUtils.setField(service, "businessRowScope", scope);
        ReflectionTestUtils.setField(service, "processingService", processing);
        ReflectionTestUtils.setField(service, "analysisResultRepository", reports);
        ReflectionTestUtils.setField(service, "quotaUsageRepository", quota);
        ReflectionTestUtils.setField(service, "quotaConfigRepository", quotas);
        ReflectionTestUtils.setField(service, "auditLogRepository", mock(AIAuditLogRepository.class));
        ReflectionTestUtils.setField(service, "sseExecutor", executor);
        ReflectionTestUtils.setField(service, "operatingReports", operating);
        ReflectionTestUtils.setField(service, "operatingCodec", new OperatingReportCodec(mapper));

        MobileService mobile = mock(MobileService.class);
        when(mobile.getUserFromToken("scope-self")).thenReturn(UserDTO.builder().id(SELF.id()).build());
        when(mobile.getUserFromToken("scope-all")).thenReturn(UserDTO.builder().id(ALL.id()).build());
        AIController controller = new AIController();
        ReflectionTestUtils.setField(controller, "mobileService", mobile);
        ReflectionTestUtils.setField(controller, "aiEnterpriseService", service);
        ReflectionTestUtils.setField(controller, "operatingReadAccess", mock(OperatingReportReadAccess.class));
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new org.springframework.web.filter.CharacterEncodingFilter("UTF-8", true))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void batchChecksOwnershipBeforeSharedCacheAndAllScopeCanRead() throws Exception {
        when(processing.getBatchById(FACTORY, "101")).thenReturn(batch(101L, ALL.id()));
        when(reports.findFirstByFactoryIdAndBatchIdAndReportTypeAndOutputLocaleOrderByCreatedAtDesc(
                eq(FACTORY), eq("101"), eq("batch"), anyString()))
                .thenReturn(Optional.of(cached("batch", "101")));
        String input = "{\"batchId\":\"101\"}";

        mvc.perform(request(post(API + "/analysis/cost/batch"), SELF).content(input))
                .andExpect(status().isForbidden());
        verifyNoInteractions(reports);
        mvc.perform(request(post(API + "/analysis/cost/batch"), ALL).content(input))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.cacheHit").value(true))
                .andExpect(jsonPath("$.data.analysis").value("fixture report"));
    }

    @Test
    void scopedOwnerCanAnalyzeVisibleBatchWithoutFactoryContextOrSharedSession() throws Exception {
        when(processing.getBatchById(FACTORY, "101")).thenReturn(batch(101L, SELF.id()));
        when(processing.getBatchCostAnalysis(FACTORY, "101")).thenReturn(Map.of(
                "batch", Map.of("batchNumber", "VISIBLE-BATCH"), "totalCost", new BigDecimal("31.25")));

        AIAnalysisService analysis = new AIAnalysisService();
        PythonSmartBIClient python = mock(PythonSmartBIClient.class);
        AIContextService factoryAggregate = mock(AIContextService.class);
        when(python.analyzeGeneralForScopedRead(eq(FACTORY), any())).thenReturn(
                PythonGeneralAnalysisResponse.builder().success(true).answer("分析完成").build());
        ReflectionTestUtils.setField(analysis, "dashScopeConfig", mock(DashScopeConfig.class));
        ReflectionTestUtils.setField(analysis, "pythonSmartBIClient", python);
        ReflectionTestUtils.setField(analysis, "aiContextService", factoryAggregate);
        ReflectionTestUtils.setField(service, "basicAIService", analysis);

        mvc.perform(request(post(API + "/analysis/cost/batch"), SELF)
                        .content("{\"batchId\":\"101\",\"session_id\":\"other-scope-fixture\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.success").value(true))
                .andExpect(jsonPath("$.data.analysis").value("分析完成"))
                .andExpect(jsonPath("$.data.session_id").doesNotExist());

        var outbound = ArgumentCaptor.forClass(PythonGeneralAnalysisRequest.class);
        verify(python).analyzeGeneralForScopedRead(eq(FACTORY), outbound.capture());
        assertThat(outbound.getValue().getSessionId()).isNull();
        assertThat(outbound.getValue().getAllowTenantDataFallback()).isFalse();
        assertThat(outbound.getValue().getMessage()).contains("VISIBLE-BATCH", "31.25");
        verifyNoInteractions(factoryAggregate, reports);
    }

    @Test
    void comparisonChecksAllRequestedBatchOwnersBeforeSharedCache() throws Exception {
        when(processing.getBatchById(FACTORY, "101")).thenReturn(batch(101L, SELF.id()));
        when(processing.getBatchById(FACTORY, "102")).thenReturn(batch(102L, ALL.id()));
        when(reports.findByFactoryIdAndExpiresAtAfterOrderByCreatedAtDesc(eq(FACTORY), any()))
                .thenReturn(List.of(cached("comparison", "101,102")));
        String input = "{\"batchIds\":[\"101\",\"102\"]}";

        mvc.perform(request(post(API + "/analysis/cost/compare"), SELF).content(input))
                .andExpect(status().isForbidden());
        verifyNoInteractions(reports);
        mvc.perform(request(post(API + "/analysis/cost/compare"), ALL).content(input))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.cacheHit").value(true));
    }

    @Test
    void rangePropagatesSelfScopeAndOnlyAllScopeReusesLegacyAggregate() throws Exception {
        var legacy = cached("time_range", null);
        legacy.setPeriodStart(START);
        legacy.setPeriodEnd(END);
        legacy.setDimension("overall");
        when(reports.findByFactoryIdAndExpiresAtAfterOrderByCreatedAtDesc(eq(FACTORY), any()))
                .thenReturn(List.of(legacy));

        mvc.perform(request(post(API + "/analysis/cost/time-range"), SELF).content(RANGE))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.cacheHit").value(false))
                .andExpect(jsonPath("$.data.analysis").value("当前账号的数据范围内没有可分析的批次成本记录。"));
        verify(processing).getScopedTimeRangeBatchesCostAnalysis(FACTORY, START, END, OWNERS);
        verifyNoInteractions(reports);
        mvc.perform(request(post(API + "/analysis/cost/time-range"), ALL).content(RANGE))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.cacheHit").value(true));
    }

    @Test
    void rangeFiltersBatchOwnershipBeforeTheLimitAndBeforeComputingCosts() throws Exception {
        var batchRepository = mock(ProductionBatchRepository.class);
        List<ProductionBatch> candidates = new ArrayList<>();
        for (long id = 1; id <= 51; id++) candidates.add(batch(id, ALL.id()));
        candidates.add(batch(52L, null));
        candidates.add(batch(53L, SELF.id()));
        when(batchRepository.findByFactoryIdAndCreatedAtBetween(FACTORY, START, END)).thenReturn(candidates);
        var scopedProcessing = mock(ProcessingServiceImpl.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(scopedProcessing, "productionBatchRepository", batchRepository);
        Map<String, Object> visibleCost = new HashMap<>();
        visibleCost.put("batchInfo", Map.of("yieldRate", BigDecimal.ONE));
        visibleCost.put("costSummary", Map.of("totalCost", BigDecimal.ONE, "materialCost", BigDecimal.ONE,
                "laborCost", BigDecimal.ZERO, "equipmentCost", BigDecimal.ZERO,
                "otherCost", BigDecimal.ZERO, "unitCost", BigDecimal.ONE));
        doReturn(visibleCost).when(scopedProcessing).getEnhancedBatchCostAnalysis(FACTORY, "53");
        ReflectionTestUtils.setField(service, "processingService", scopedProcessing);

        AIAnalysisService analysis = mock(AIAnalysisService.class);
        when(analysis.analyzeScopedCost(eq(FACTORY), eq(SELF.id()), isNull(), anyMap(), anyString(), eq(true), eq(50)))
                .thenReturn(Map.of("success", true, "aiAnalysis", "授权范围批次"));
        ReflectionTestUtils.setField(service, "basicAIService", analysis);

        mvc.perform(request(post(API + "/analysis/cost/time-range"), SELF).content(RANGE))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.analysis").value("授权范围批次"));
        verify(scopedProcessing, times(1)).getEnhancedBatchCostAnalysis(anyString(), anyString());
        verify(scopedProcessing).getEnhancedBatchCostAnalysis(FACTORY, "53");
        verifyNoInteractions(reports);
    }

    @Test
    void separateSseEndpointUsesTheBoundCreatorScope() throws Exception {
        var restricted = mvc.perform(request(post(API + "/analysis/cost/time-range/stream"), SELF).content(RANGE))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(restricted)).andExpect(status().isOk());
        assertThat(restricted.getResponse().getContentAsString()).contains("event:content", "event:done");
        verify(processing).getScopedTimeRangeBatchesCostAnalysis(FACTORY, START, END, OWNERS);
        verify(processing, never()).getTimeRangeBatchesCostAnalysis(anyString(), any(), any());

        var full = mvc.perform(request(post(API + "/analysis/cost/time-range/stream"), ALL).content(RANGE))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(full)).andExpect(status().isOk());
        verify(processing).getTimeRangeBatchesCostAnalysis(FACTORY, START, END);
    }

    @Test
    void legacyReportDetailRequiresFullScope() throws Exception {
        when(reports.findById(9L)).thenReturn(Optional.of(cached("time_range", null)));
        mvc.perform(request(get(API + "/reports/9"), SELF)).andExpect(status().isForbidden());
        mvc.perform(request(get(API + "/reports/9"), ALL)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.analysis").value("fixture report"));
    }

    @Test
    void realTrendToolUsesTypedActorAndScopedBatchRead() throws Exception {
        ReportCostTrendAnalysisTool tool = new ReportCostTrendAnalysisTool();
        ToolRbacGuard guard = mock(ToolRbacGuard.class);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "aiEnterpriseService", service);
        ReflectionTestUtils.setField(tool, "rbac", guard);
        Map<String, Object> context = Map.of("factoryId", FACTORY, "userId", SELF.id(), "userRole", SELF.role());
        when(guard.subjectOf(context)).thenReturn(Optional.of(SELF));
        ToolCall call = new ToolCall();
        call.setId("cost-scope-fixture");
        call.setFunction(new ToolCall.FunctionCall(tool.getToolName(),
                "{\"startDate\":\"2026-09-01\",\"endDate\":\"2026-09-02\"}"));

        assertThat(mapper.readTree(tool.execute(call, context)).path("data").path("analysis").asText())
                .contains("当前账号的数据范围内");
        verify(processing).getScopedTimeRangeBatchesCostAnalysis(FACTORY, START, END.plusSeconds(1), OWNERS);
        verifyNoInteractions(reports);
    }

    private static MockHttpServletRequestBuilder request(MockHttpServletRequestBuilder request, AuthenticatedActor actor) {
        return request.requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                .header("Authorization", "Bearer " + (SELF.equals(actor) ? "scope-self" : "scope-all"))
                .contentType(MediaType.APPLICATION_JSON).accept(MediaType.ALL);
    }

    private static AuthenticatedActor actor(long id) {
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, FACTORY, "finance_manager");
    }

    private static ProductionBatch batch(long id, Long creator) {
        return ProductionBatch.builder().id(id).factoryId(FACTORY).createdBy(creator).build();
    }

    private static AIAnalysisResult cached(String type, String batch) {
        return AIAnalysisResult.builder().id(9L).factoryId(FACTORY).reportType(type).batchId(batch)
                .analysisText("fixture report").outputLocale("zh-CN").expiresAt(LocalDateTime.now().plusDays(1)).build();
    }
}

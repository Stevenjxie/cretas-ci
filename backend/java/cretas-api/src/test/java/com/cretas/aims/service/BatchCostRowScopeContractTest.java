package com.cretas.aims.service;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.client.PythonLLMClient;
import com.cretas.aims.ai.tool.impl.report.ReportCostTrendAnalysisTool;
import com.cretas.aims.client.PythonSmartBIClient;
import com.cretas.aims.client.PythonServiceCircuitBreaker;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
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
import com.cretas.aims.security.RealToolRowScopeFixture;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.service.reports.OperatingReportCodec;
import com.cretas.aims.service.reports.OperatingReportGenerator;
import com.cretas.aims.service.reports.OperatingReportReadAccess;
import com.cretas.aims.service.impl.ProcessingServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import java.util.concurrent.TimeUnit;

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
    private static final AuthenticatedActor SELF = new AuthenticatedActor(
            AuthenticatedActorType.FACTORY_USER, 41L, FACTORY, "finance_manager");
    private static final AuthenticatedActor ALL = new AuthenticatedActor(
            AuthenticatedActorType.FACTORY_USER, 42L, FACTORY, "factory_super_admin");
    private static final List<Long> OWNERS = List.of(41L);

    private final AIEnterpriseService service = new AIEnterpriseService();
    private RealToolRowScopeFixture identities;
    private final ProcessingService processing = mock(ProcessingService.class);
    private final AIAnalysisResultRepository reports = mock(AIAnalysisResultRepository.class);
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private MockMvc mvc;

    @BeforeEach
    void wireRealEntryPoints() {
        identities = new RealToolRowScopeFixture();
        identities.factoryActor(FACTORY, SELF.id(), SELF.role(), "SELF");
        identities.factoryActor(FACTORY, ALL.id(), ALL.role(), "ALL");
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
        ReflectionTestUtils.setField(service, "businessRowScope", identities.scope);
        ReflectionTestUtils.setField(service, "processingService", processing);
        ReflectionTestUtils.setField(service, "analysisResultRepository", reports);
        ReflectionTestUtils.setField(service, "quotaUsageRepository", quota);
        ReflectionTestUtils.setField(service, "quotaConfigRepository", quotas);
        ReflectionTestUtils.setField(service, "auditLogRepository", mock(AIAuditLogRepository.class));
        ReflectionTestUtils.setField(service, "sseExecutor", executor);
        ReflectionTestUtils.setField(service, "operatingReports", operating);
        ReflectionTestUtils.setField(service, "costVisibility", mock(PriceMaskResolver.class));
        ReflectionTestUtils.setField(service, "operatingCodec", new OperatingReportCodec(mapper));

        MobileService mobile = mock(MobileService.class);
        when(mobile.getUserFromToken("scope-41")).thenReturn(UserDTO.builder().id(SELF.id()).build());
        when(mobile.getUserFromToken("scope-42")).thenReturn(UserDTO.builder().id(ALL.id()).build());
        when(mobile.getUserFromToken("scope-43")).thenReturn(UserDTO.builder().id(43L).build());
        when(mobile.getUserFromToken("scope-44")).thenReturn(UserDTO.builder().id(44L).build());
        AIController controller = new AIController();
        ReflectionTestUtils.setField(controller, "mobileService", mobile);
        ReflectionTestUtils.setField(controller, "aiEnterpriseService", service);
        var access = mock(OperatingReportReadAccess.class);
        when(access.canView(eq(FACTORY), any())).thenReturn(true);
        ReflectionTestUtils.setField(controller, "operatingReadAccess", access);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new org.springframework.web.filter.CharacterEncodingFilter("UTF-8", true))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @AfterEach
    void closeFixture() {
        if (identities != null) identities.close();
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
    void batchEntryRefusesForeignTenantAndDoesNotTurnPlatformIdIntoFactoryUser() throws Exception {
        var foreign = identities.factoryActor("OTHER-FIXTURE", 43L, "factory_super_admin", "ALL");
        var sameNumberPlatform = new AuthenticatedActor(
                AuthenticatedActorType.PLATFORM_ADMIN, SELF.id(), null, "operation_admin");
        String input = "{\"batchId\":\"101\"}";
        clearInvocations(identities.users);

        mvc.perform(request(post(API + "/analysis/cost/batch"), foreign).content(input))
                .andExpect(status().isForbidden());
        mvc.perform(request(post(API + "/analysis/cost/batch"), sameNumberPlatform).content(input))
                .andExpect(status().isForbidden());
        verifyNoInteractions(processing, reports, identities.users);
    }

    @Test
    void actorClaimingAnotherFactoryCannotUseTheSameNumberedUserScopeInThisFactory() throws Exception {
        // User 44 exists in FACTORY with SELF scope and owns batch 101, but the authenticated actor is bound
        // to another factory. Only the actor/target factory check in BusinessRowScope stops this request.
        identities.factoryActor(FACTORY, 44L, "finance_manager", "SELF");
        var mismatched = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 44L, "OTHER-FIXTURE",
                "finance_manager");
        when(processing.getBatchById(FACTORY, "101")).thenReturn(batch(101L, 44L));
        when(processing.getBatchCostAnalysis(FACTORY, "101")).thenReturn(Map.of("totalCost", new BigDecimal("31.25")));

        mvc.perform(request(post(API + "/analysis/cost/batch"), mismatched).content("{\"batchId\":\"101\"}"))
                .andExpect(status().isForbidden());
        verify(processing, never()).getBatchCostAnalysis(anyString(), anyString());
        verifyNoInteractions(reports);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void customQuestionUsesOnlyVisibleCostsOverAuthenticatedNoCaptureTransport(boolean directEnabled) throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(jsonResponse("{\"success\":true,\"answer\":\"分析完成\"}"));
            AIContextService aggregate = wireHttpAnalysis(server, directEnabled);
            when(processing.getBatchById(FACTORY, "101")).thenReturn(batch(101L, SELF.id()));
            when(processing.getBatchCostAnalysis(FACTORY, "101")).thenReturn(Map.of(
                    "batch", Map.of("batchNumber", "VISIBLE-BATCH"), "totalCost", new BigDecimal("31.25"),
                    "materialCost", new BigDecimal("21.75"), "laborCost", new BigDecimal("9.50")));
            when(processing.getBatchCostAnalysis(FACTORY, "102")).thenReturn(Map.of(
                    "batch", Map.of("batchNumber", "SECOND-FIXTURE"), "materialCost", new BigDecimal("84.63")));

            mvc.perform(request(post(API + "/analysis/cost/batch"), SELF).content("""
                    {"batchId":"101","reportType":"followup","question":"这批原料成本为什么偏高",
                     "session_id":"older-session-fixture","enableThinking":false}
                    """)).andExpect(status().isOk()).andExpect(jsonPath("$.data.success").value(true))
                    .andExpect(jsonPath("$.data.analysis").value("分析完成"))
                    .andExpect(jsonPath("$.data.session_id").doesNotExist());

            var outgoing = server.takeRequest(5, TimeUnit.SECONDS);
            assertThat(outgoing).isNotNull();
            assertThat(outgoing.getPath()).isEqualTo("/api/chat/general-analysis");
            assertThat(outgoing.getHeader("X-No-Training-Capture")).isEqualTo("1");
            assertThat(outgoing.getHeader("X-Internal-Secret")).isEqualTo("loopback-fixture");
            assertThat(outgoing.getHeader("X-Factory-Id")).isEqualTo(FACTORY);
            assertThat(outgoing.getHeader("X-User-Id")).isEqualTo("41");
            assertThat(outgoing.getHeader("X-User-Role")).isEqualTo(SELF.role());
            var payload = mapper.readTree(outgoing.getBody().readUtf8());
            assertThat(payload.path("query").asText())
                    .contains("VISIBLE-BATCH", "31.25", "【用户问题】", "这批原料成本为什么偏高")
                    .doesNotContain("SECOND-FIXTURE", "84.63");
            assertThat(payload.path("session_id").isMissingNode()).isTrue();
            assertThat(payload.path("allow_tenant_data_fallback").asBoolean(true)).isFalse();
            assertThat(server.getRequestCount()).isOne();
            verify(processing, never()).getBatchCostAnalysis(FACTORY, "102");
            verifyNoInteractions(aggregate, reports);
        }
    }

    @Test
    void directRouteRemainsAvailableForWholeFactoryRequests() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(jsonResponse("""
                    {"choices":[{"message":{"role":"assistant","content":"全厂分析完成"},"finish_reason":"stop"}]}
                    """));
            wireHttpAnalysis(server, true);
            when(processing.getBatchCostAnalysis(FACTORY, "101")).thenReturn(Map.of(
                    "batch", Map.of("batchNumber", "VISIBLE-BATCH"), "totalCost", new BigDecimal("31.25")));
            when(reports.save(any())).thenAnswer(call -> call.getArgument(0));

            mvc.perform(request(post(API + "/analysis/cost/batch"), ALL)
                            .content("{\"batchId\":\"101\",\"enableThinking\":false}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.analysis").value("全厂分析完成"));
            var outgoing = server.takeRequest(5, TimeUnit.SECONDS);
            assertThat(outgoing).isNotNull();
            assertThat(outgoing.getPath()).isEqualTo("/api/llm/chat");
            assertThat(server.getRequestCount()).isOne();
        }
    }

    private AIContextService wireHttpAnalysis(MockWebServer server, boolean directEnabled) {
        String url = server.url("/").newBuilder().host("127.0.0.1").build().toString();
        PythonSmartBIConfig config = new PythonSmartBIConfig();
        config.setUrl(url);
        config.setEnabled(true);
        var http = new OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build();
        var python = new PythonSmartBIClient(config, http, mapper, new PythonServiceCircuitBreaker(), "loopback-fixture");
        var direct = new PythonLLMClient(url.replaceAll("/$", ""), http, mapper);
        var dashScope = mock(DashScopeConfig.class, RETURNS_DEEP_STUBS);
        when(dashScope.isAvailable()).thenReturn(directEnabled);
        when(dashScope.getMigration().isCostAnalysis()).thenReturn(directEnabled);
        var aggregate = mock(AIContextService.class);
        var analysis = new AIAnalysisService();
        ReflectionTestUtils.setField(analysis, "dashScopeConfig", dashScope);
        ReflectionTestUtils.setField(analysis, "pythonSmartBIClient", python);
        ReflectionTestUtils.setField(analysis, "pythonLLMClient", direct);
        ReflectionTestUtils.setField(analysis, "aiContextService", aggregate);
        ReflectionTestUtils.setField(service, "basicAIService", analysis);
        return aggregate;
    }

    private static MockResponse jsonResponse(String body) {
        return new MockResponse().setHeader("Content-Type", "application/json").setBody(body);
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
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "aiEnterpriseService", service);
        ReflectionTestUtils.setField(tool, "rbac", identities.guard);
        Map<String, Object> context = Map.of("factoryId", FACTORY, "userId", SELF.id(), "userRole", SELF.role());
        ToolCall call = new ToolCall();
        call.setId("cost-scope-fixture");
        call.setFunction(new ToolCall.FunctionCall(tool.getToolName(),
                "{\"startDate\":\"2026-09-01\",\"endDate\":\"2026-09-02\"}"));

        var advice = bindCostVisibility(tool);
        try (var identity = AuthenticatedActor.trustedAsyncScope(SELF);
             var decision = advice.toolPriceDecision(SELF).bind()) {
            assertThat(mapper.readTree(tool.execute(call, context)).path("data").path("analysis").asText())
                    .contains("当前账号的数据范围内");
        }
        verify(processing).getScopedTimeRangeBatchesCostAnalysis(FACTORY, START, END.plusSeconds(1), OWNERS);
        verifyNoInteractions(reports);
    }

    private PriceFieldResponseAdvice bindCostVisibility(ReportCostTrendAnalysisTool tool) {
        var advice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(advice, "userRepository", identities.users);
        ReflectionTestUtils.setField(advice, "permissionService", identities.permissions);
        ReflectionTestUtils.setField(tool, "prices", new PriceMaskResolver(null, identities.users, identities.permissions));
        ReflectionTestUtils.setField(tool, "priceView", advice);
        return advice;
    }

    @ParameterizedTest
    @ValueSource(strings = {"production_manager", "finance_manager", "viewer"})
    void costTrendExecuteChecksFinanceBeforeReadingAnalysis(String role) throws Exception {
        var actor = identities.factoryActor(FACTORY, 88L, role, "ALL");
        var tool = new ReportCostTrendAnalysisTool();
        var analysis = mock(AIEnterpriseService.class);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "aiEnterpriseService", analysis);
        ReflectionTestUtils.setField(tool, "rbac", identities.guard);
        var advice = bindCostVisibility(tool);
        String amounts = "总成本 7632.15 元，单位成本 38.16 元，人工 1321.54 元";
        when(analysis.analyzeTimeRangeCostForTool(eq(FACTORY), eq(actor), any(), any(), any(), any()))
                .thenReturn(com.cretas.aims.dto.MobileDTO.AICostAnalysisResponse.builder()
                        .success(true).analysis(amounts).build());
        try (var identity = AuthenticatedActor.trustedAsyncScope(actor);
             var decision = advice.toolPriceDecision(actor).bind()) {
            String wire = tool.execute(ToolCall.of("test", tool.getToolName(), "{}"),
                    Map.of("factoryId", FACTORY, "userId", actor.id(), "userRole", role));
            assertThat(mapper.readTree(wire).path("success").asBoolean()).as(wire).isTrue();
            if ("finance_manager".equals(role)) {
                assertThat(wire).contains(amounts);
            } else {
                assertThat(wire).contains("当前权限下不显示成本金额")
                        .doesNotContain("7632.15", "38.16", "1321.54", "analysis");
                verifyNoInteractions(analysis);
            }
        }
    }

    private static MockHttpServletRequestBuilder request(MockHttpServletRequestBuilder request, AuthenticatedActor actor) {
        return request.requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                .header("Authorization", "Bearer scope-" + actor.id())
                .contentType(MediaType.APPLICATION_JSON).accept(MediaType.ALL);
    }

    private static ProductionBatch batch(long id, Long creator) {
        return ProductionBatch.builder().id(id).factoryId(FACTORY).createdBy(creator).build();
    }

    private static AIAnalysisResult cached(String type, String batch) {
        return AIAnalysisResult.builder().id(9L).factoryId(FACTORY).reportType(type).batchId(batch)
                .analysisText("fixture report").outputLocale("zh-CN").expiresAt(LocalDateTime.now().plusDays(1)).build();
    }
}

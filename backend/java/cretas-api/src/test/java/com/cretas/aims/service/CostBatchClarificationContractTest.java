package com.cretas.aims.service;

import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.controller.AIController;
import com.cretas.aims.dto.MobileDTO;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.AIQuotaUsage;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.AIAnalysisResultRepository;
import com.cretas.aims.repository.AIQuotaUsageRepository;
import com.cretas.aims.repository.config.AIIntentConfigRepository;
import com.cretas.aims.repository.config.AIQuotaConfigRepository;
import com.cretas.aims.repository.AIAuditLogRepository;
import com.cretas.aims.security.*;
import com.cretas.aims.service.execution.ClarificationCandidateService;
import com.cretas.aims.service.execution.IntentPermissionGate;
import com.cretas.aims.service.intent.IntentAccessModeFilter;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.*;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class CostBatchClarificationContractTest {
    @Mock BusinessRowScope scope;
    @Mock AIIntentService intents;
    @Mock AIAnalysisService analysis;
    @Mock ProcessingService processing;
    @Mock AIAuditLogRepository audit;
    @Mock IntentPermissionGate gate;
    @Mock AIQuotaUsageRepository quota;
    @Mock AIQuotaConfigRepository prices;
    @Mock AIIntentConfigRepository catalog;
    @Mock AIAnalysisResultRepository results;
    private final IntentConfigManagementService configs = mock(IntentConfigManagementService.class);
    @Spy ClarificationCandidateService candidates = new ClarificationCandidateService(
            configs, mock(IntentPermissionGate.class), mock(IntentAccessModeFilter.class), new WriteGuardService());
    @InjectMocks @Spy AIEnterpriseService enterprise;
    private final AIController controller = new AIController();
    private final MockHttpServletRequest http = new MockHttpServletRequest();
    private AIIntentConfig finance;

    private AutoCloseable mocks;

    @AfterEach
    void closeMocks() throws Exception {
        mocks.close();
    }

    @BeforeEach
    void setup() {
        mocks = MockitoAnnotations.openMocks(this);
        ReflectionTestUtils.setField(controller, "aiEnterpriseService", enterprise);
        MobileService mobile = mock(MobileService.class);
        ReflectionTestUtils.setField(controller, "mobileService", mobile);
        http.addHeader("Authorization", "Bearer test");
        http.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, "F006", "manager"));
        UserDTO user = mock(UserDTO.class);
        when(user.getId()).thenReturn(7L);
        when(mobile.getUserFromToken(any())).thenReturn(user);
        when(scope.creatorIdsForSubject(eq("F006"), any())).thenReturn(List.of(7L));
        var batch = mock(com.cretas.aims.entity.ProductionBatch.class);
        when(batch.getCreatedBy()).thenReturn(7L);
        when(processing.getBatchById("F006", "B")).thenReturn(batch);
        when(configs.resolveBusinessDomain("F006")).thenReturn("FACTORY");
        finance = config("REPORT_FINANCE", "Finance", true);
        finance.setQuotaCost(3);
        var cost = config("COST_QUERY", "Cost", true);
        when(gate.check(same(cost), eq(7L), eq("manager"))).thenReturn(IntentPermissionGate.PermissionCheck.legacy());
        when(intents.hasPermission("F006", "COST_QUERY", "manager")).thenReturn(true);
        when(quota.findByFactoryIdAndWeekStart(eq("F006"), any())).thenReturn(Optional.of(
                AIQuotaUsage.builder().usedCount(0).quotaLimit(10).build()));
        config("PRIVATE_QUERY", "Private", false);
        when(gate.check(same(finance), eq(7L), eq("manager"))).thenReturn(IntentPermissionGate.PermissionCheck.allowed());
        doReturn(null).when(enterprise).getQuotaInfo("F006");
        when(analysis.analyzeScopedCost(eq("F006"), eq(7L), eq("B"), any(), eq("query"), anyBoolean(), anyInt()))
                .thenReturn(Map.of("success", true, "aiAnalysis", "result"));
    }

    private AIIntentConfig config(String code, String name, boolean allowed) {
        var c = AIIntentConfig.builder().intentCode(code).intentName(name).businessType("COMMON").build();
        c.setIsActive(true);
        when(configs.getIntentByCode("F006", code)).thenReturn(Optional.of(c));
        when(configs.hasPermission("F006", code, "manager")).thenReturn(allowed);
        when(intents.getIntentByCode("F006", code)).thenReturn(Optional.of(c));
        return c;
    }

    private IntentMatchResult.CandidateIntent option(String code, double score) {
        return IntentMatchResult.CandidateIntent.builder().intentCode(code).confidence(score).build();
    }

    private void recognize(IntentMatchResult result) {
        when(intents.recognizeIntentWithConfidence(eq("query"), eq("F006"), anyInt(), eq(7L), eq("manager")))
                .thenReturn(result);
    }

    private MobileDTO.AICostAnalysisResponse run(String type) {
        return controller.analyzeBatchCost("F006", MobileDTO.AICostAnalysisRequest.builder()
                .batchId("B").question("query").reportType(type).build(), http).getData();
    }

    private JsonNode assertClarification() {
        var response = run(null);
        verifyNoInteractions(analysis);
        verify(processing, never()).getBatchCostAnalysis(any(), any());
        verify(audit).save(argThat(row -> "NEED_CLARIFICATION".equals(row.getQuestionType())
                && row.getIntentCode() == null && Integer.valueOf(0).equals(row.getQuotaCost())));
        assertThat(response.getAnalysis()).isNull();
        JsonNode json = new ObjectMapper().valueToTree(response);
        assertThat(json.path("status").asText()).isEqualTo("NEED_CLARIFICATION");
        assertThat(json.path("message").asText()).isNotBlank();
        return json;
    }

    @Test
    void closeCandidatesStopBeforeAnalysisAndFilterPermissions() {
        var result = IntentMatchResult.builder().bestMatch(finance).confidence(.4691)
                .topCandidates(List.of(option("REPORT_FINANCE", .4691), option("COST_QUERY", .3627),
                        option("PRIVATE_QUERY", .2))).build();
        assertThat(result.needsCandidateSelection()).isTrue();
        recognize(result);
        var json = assertClarification();
        assertThat(json.at("/suggestedActions/0/parameters/intentCode").asText()).isEqualTo("REPORT_FINANCE");
        assertThat(json.at("/suggestedActions/0/actionName").asText()).isEqualTo("Finance");
        assertThat(json.at("/suggestedActions/1/parameters/intentCode").asText()).isEqualTo("COST_QUERY");
        assertThat(json.at("/suggestedActions/1/actionName").asText()).isEqualTo("Cost");
        assertThat(json.toString()).doesNotContain("PRIVATE_QUERY", "Private");
    }

    @Test
    void clarificationQuestionOverridesEvenStrongMatch() {
        recognize(IntentMatchResult.builder().bestMatch(finance).confidence(.99)
                .clarificationQuestion("Which period?").build());
        assertThat(assertClarification().path("message").asText()).isEqualTo("Which period?");
    }

    @Test
    void clearMatchRunsAnalysis() {
        recognize(IntentMatchResult.builder().bestMatch(finance).confidence(.99).build());
        assertThat(run(null).getAnalysis()).isEqualTo("result");
        assertFinanceFree();
    }

    @Test
    void explicitSelectionDoesNotRecognizeAgain() {
        assertThat(run("COST_QUERY").getAnalysis()).isEqualTo("result");
        verify(intents).hasPermission("F006", "COST_QUERY", "manager");
        verify(intents, never()).recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), anyLong(), anyString());
    }

    private void assertFinanceFree() {
        verify(analysis).analyzeScopedCost(eq("F006"), eq(7L), eq("B"), any(), eq("query"), anyBoolean(), anyInt());
        verifyNoInteractions(quota, prices);
        verify(audit).save(argThat(row -> "REPORT_FINANCE".equals(row.getQuestionType())
                && Integer.valueOf(0).equals(row.getQuotaCost())));
    }

    @Test
    void explicitPermittedIsFree() {
        assertThat(run("REPORT_FINANCE").getAnalysis()).isEqualTo("result");
        verify(gate).check(same(finance), eq(7L), eq("manager"));
        assertFinanceFree();
    }

    private void rejected(String type, int code, String message) {
        assertThatThrownBy(() -> run(type)).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.getCode()).isEqualTo(code);
            assertThat(e.getMessage()).contains(message);
        });
        verifyNoInteractions(analysis, quota, prices, results);
        verify(processing, never()).getBatchCostAnalysis(any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"report_finance", " REPORT_FINANCE", "REPORT_FINANCE "})
    void nonExactCodeIsUnknown(String code) {
        rejected(code, 400, "reportType");
    }

    @Test
    void platformOnlyIntentRefusedEvenWhenGateAllows() {
        var governance = config("GOVERNANCE_SKILL_MANAGE", "Manage", true);
        when(gate.check(same(governance), eq(7L), eq("manager")))
                .thenReturn(IntentPermissionGate.PermissionCheck.allowed());
        rejected("GOVERNANCE_SKILL_MANAGE", 403, "平台管理员");
    }

    private void configureCost(String type, int cost) {
        when(prices.findByFactoryIdAndQuestionType("F006", type)).thenReturn(List.of(
                com.cretas.aims.entity.config.AIQuotaConfig.builder().quotaCost(cost).build()));
    }

    @Test
    void fallbackChecksConfiguredFollowupCostBeforeAnalysis() {
        recognize(IntentMatchResult.builder().confidence(0.0).build());
        configureCost("followup", 4);
        when(quota.findByFactoryIdAndWeekStart(eq("F006"), any())).thenReturn(Optional.of(
                AIQuotaUsage.builder().usedCount(7).quotaLimit(10).build()));
        assertThatThrownBy(() -> run(null)).isInstanceOf(AIEnterpriseService.QuotaExceededException.class);
        verifyNoInteractions(analysis);
        verify(quota, never()).incrementUsedCount(any(), any(), anyInt());
    }

    @Test
    void explicitDenied() {
        when(gate.check(same(finance), eq(7L), eq("manager"))).thenReturn(IntentPermissionGate.PermissionCheck.denied("finance:read"));
        rejected("REPORT_FINANCE", 403, "您没有权限执行此类AI操作");
    }

    @Test
    void explicitLegacyPermissionDenied() {
        when(intents.hasPermission("F006", "COST_QUERY", "manager")).thenReturn(false);
        rejected("COST_QUERY", 403, "您没有权限执行此类AI操作");
    }

    @Test
    void explicitMissingForFactory() {
        when(intents.getIntentByCode("F006", "REPORT_FINANCE")).thenReturn(Optional.empty());
        rejected("REPORT_FINANCE", 403, "当前工厂未开放此类 AI 分析");
    }

    @Test
    void explicitDisabled() {
        finance.setIsActive(false);
        rejected("REPORT_FINANCE", 403, "当前工厂未开放此类 AI 分析");
    }

    @Test
    void explicitDisabledCustomIntent() {
        when(catalog.existsByIntentCodeInFactoryScope("CUSTOM_COST", "F006")).thenReturn(true);
        rejected("CUSTOM_COST", 403, "当前工厂未开放此类 AI 分析");
    }

    @Test
    void unknownType() {
        rejected("REPORT_NOT_IN_CATALOG", 400, "reportType");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"batch", "default", "followup"})
    void legacyBatchModes(String mode) {
        configureCost("followup", 4);
        assertThat(run(mode).getAnalysis()).isEqualTo("result");
        if ("followup".equals(mode)) {
            verify(quota).incrementUsedCount(eq("F006"), any(), eq(4));
        } else {
            verifyNoInteractions(quota);
        }
        verifyNoInteractions(intents, gate);
    }

    @Test
    void legacyHistorical() {
        configureCost("historical", 5);
        when(scope.creatorIdsForSubject(eq("F006"), any())).thenReturn(null);
        when(results.save(any())).thenAnswer(call -> call.getArgument(0));
        assertThat(run("historical").getAnalysis()).isEqualTo("该时间段内暂无生产数据");
        verify(quota).incrementUsedCount(eq("F006"), any(), eq(5));
        verifyNoInteractions(intents);
    }

    @Test
    void confirmationAlone() {
        var result = IntentMatchResult.builder().bestMatch(finance).confidence(.99).requiresConfirmation(true).build();
        assertThat(result.needsCandidateSelection()).isFalse();
        recognize(result);
        assertClarification();
    }

    @Test
    void everyCandidateDenied() {
        when(configs.hasPermission("F006", "REPORT_FINANCE", "manager")).thenReturn(false);
        recognize(IntentMatchResult.builder().bestMatch(finance).confidence(.46)
                .topCandidates(List.of(option("REPORT_FINANCE", .46), option("PRIVATE_QUERY", .43))).build());
        var json = assertClarification();
        assertThat(json.path("suggestedActions").isArray()).isTrue();
        assertThat(json.path("suggestedActions").size()).isZero();
        assertThat(json.toString()).doesNotContain("REPORT_FINANCE", "PRIVATE_QUERY");
    }
}

package com.cretas.aims.service;

import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.controller.AIController;
import com.cretas.aims.dto.MobileDTO;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.config.AIIntentConfig;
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
import static org.mockito.Mockito.*;

class CostBatchClarificationContractTest {
    @Mock BusinessRowScope scope;
    @Mock AIIntentService intents;
    @Mock AIAnalysisService analysis;
    @Mock ProcessingService processing;
    @Mock AIAuditLogRepository audit;
    @Mock IntentPermissionGate gate;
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
        config("COST_QUERY", "Cost", true);
        config("PRIVATE_QUERY", "Private", false);
        when(gate.check(finance, 7L, "manager")).thenReturn(IntentPermissionGate.PermissionCheck.allowed());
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
        verify(audit).save(argThat(row -> "REPORT_FINANCE".equals(row.getQuestionType())));
    }

    @Test
    void explicitSelectionDoesNotRecognizeAgain() {
        assertThat(run("COST_QUERY").getAnalysis()).isEqualTo("result");
        verifyNoInteractions(intents);
    }
}

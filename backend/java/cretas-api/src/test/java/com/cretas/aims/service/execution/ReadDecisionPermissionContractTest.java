package com.cretas.aims.service.execution;

import com.cretas.aims.ai.kbanswer.KbAnswerClient;
import com.cretas.aims.ai.kbanswer.KbAnswerMode;
import com.cretas.aims.ai.kbanswer.KbAnswerPath;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchQueryTool;
import com.cretas.aims.ai.tool.impl.production.ProductionBatchCountTool;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.security.FactoryModuleAccess;
import com.cretas.aims.service.UserModuleAccessService;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.ai.tool.impl.purchase.PurchaseOrderPeriodSummaryTool;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.conversation.ConversationSession;
import com.cretas.aims.service.intent.IntentAccessModeFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ReadDecisionPermissionContractTest {
    private static final String ROLE = "finance_manager";
    private final StreamTurnCollectorEntryParityContractTest.Harness h =
            new StreamTurnCollectorEntryParityContractTest.Harness(StreamTurnCollectorEntryParityContractTest.Entry.EXECUTE);
    private final KbAnswerPath kb = mock(KbAnswerPath.class);
    private final ProductionBatchRepository batches = mock(ProductionBatchRepository.class);
    private final UserModuleAccessService access = mock(UserModuleAccessService.class);
    private AIIntentConfig purchase, production, orders, material;

    @BeforeEach
    void setup() throws Exception {
        h.role = ROLE;
        h.wireAccessModeFilter = true;
        purchase = read("PURCHASE_ORDER_PERIOD_SUMMARY", "采购订单期间金额汇总", "purchase_order_period_summary");
        material = read("MATERIAL_BATCH_QUERY", "原料批次查询", "material_batch_query");
        production = read("PRODUCTION_BATCH_COUNT_QUERY", "统计生产批次数", "production_batch_count");
        orders = read("ORDER_LIST", "订单列表", "order_list");
        when(h.configService.resolveBusinessDomain("F006")).thenReturn("FACTORY");
        when(h.permissionGate.check(any(), eq(1707L), eq(ROLE))).thenReturn(IntentPermissionGate.PermissionCheck.allowed());
        when(h.toolRegistry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        when(h.priceView.maskedViewFor(any(), any())).thenAnswer(i -> i.getArgument(0));
        when(h.toolRegistry.getExecutor(purchase.getToolName())).thenReturn(Optional.of(new PurchaseOrderPeriodSummaryTool(null, null)));
        when(h.toolRegistry.getExecutor(material.getToolName())).thenReturn(Optional.of(new MaterialBatchQueryTool()));
        var user = new User();
        user.setId(1707L);
        user.setFactoryId("F006");
        user.setRoleCode(ROLE);
        var users = mock(UserRepository.class);
        when(users.findById(1707L)).thenReturn(Optional.of(user));
        var modules = mock(FactoryConfigService.class);
        when(modules.isModuleEnabled("F006", "production_plan")).thenReturn(true);
        var count = new ProductionBatchCountTool(batches, new FactoryModuleAccess(modules, access, users),
                java.time.Clock.systemUTC());
        ReflectionTestUtils.setField(count, "objectMapper", new com.fasterxml.jackson.databind.ObjectMapper());
        when(h.toolRegistry.getExecutor(count.getToolName())).thenReturn(Optional.of(count));
        var permissions = mock(PermissionService.class);
        when(permissions.hasAnyPermission(eq(user), any(String[].class))).thenAnswer(i ->
                Arrays.asList(i.getArguments()).contains("finance:read"));
        var rbac = new ToolRbacGuard();
        ReflectionTestUtils.setField(rbac, "userRepository", users);
        ReflectionTestUtils.setField(rbac, "permissionService", permissions);
        var enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", rbac);
        var chain = new ToolPermissionChain(enforcer, mock(FrontlineAiWriteGrantService.class));
        h.useRealDispatch();
        ReflectionTestUtils.setField(h.toolDispatch, "toolRbacEnforcer", enforcer);
        h.build();
        var guard = new WriteGuardService();
        ReflectionTestUtils.setField(h.sse, "clarificationCandidateService",
                new ClarificationCandidateService(h.configService, h.permissionGate,
                        new IntentAccessModeFilter(h.configService, guard, h.toolRegistry), guard, null, h.toolRegistry, chain));
        ReflectionTestUtils.setField(h.sse, "kbAnswerPath", kb);
    }

    private AIIntentConfig read(String code, String label, String tool) {
        return h.intent(code, label, tool, ToolExecutor.AccessMode.READ);
    }

    private IntentExecuteResponse turn(String input, AIIntentConfig best, double score, boolean confirm,
                                       Map<String, Long> timing, AIIntentConfig... ranked) throws Exception {
        h.recognizerAnswers(IntentMatchResult.builder().userInput(input).bestMatch(best).confidence(score)
                .matchMethod(best == null ? IntentMatchResult.MatchMethod.NONE : IntentMatchResult.MatchMethod.LLM)
                .requiresConfirmation(confirm).timingMs(timing)
                .topCandidates(Arrays.stream(ranked).map(c -> IntentMatchResult.CandidateIntent.builder()
                        .intentCode(c.getIntentCode()).confidence(c == ranked[0] ? Math.max(score, .3) : .01).build()).toList())
                .build());
        return h.sendThroughFacade(IntentExecuteRequest.builder().userInput(input).mode("READ").build());
    }

    private void refused(IntentExecuteResponse response, AIIntentConfig target) {
        assertThat(response.getStatus()).isEqualTo("PERMISSION_DENIED");
        assertThat(response.getMessage()).contains(target.getIntentName(), "联系工厂管理员")
                .doesNotContain(target.getToolName(), "订单列表");
        assertThat(response.getSuggestedActions()).extracting(a -> a.getActionCode()).containsExactly("REPHRASE");
        assertThat(h.toolLayerCalls()).isZero();
    }

    private IntentExecuteResponse uploadTurn(Long verifiedId) throws Exception {
        String input = "看看数量";
        h.recognizerAnswers(IntentMatchResult.builder().userInput(input).verifiedUploadSourceId(verifiedId)
                .matchMethod(IntentMatchResult.MatchMethod.NONE).confidence(0.0).requiresConfirmation(true)
                .timingMs(Map.of("purposeConfirmationOnly", 1L))
                .topCandidates(List.of(material.getIntentCode(), UploadAnalysisEntryService.CODE, production.getIntentCode())
                        .stream().map(code -> IntentMatchResult.CandidateIntent.builder()
                                .intentCode(code).confidence(.3).build()).toList()).build());
        return h.sendThroughFacade(IntentExecuteRequest.builder().userInput(input).mode("READ").build());
    }

    @Test void deniedFirstKeepsOnlyVerifiedUpload() throws Exception {
        when(h.sessionRepository.save(any(ConversationSession.class))).thenAnswer(call -> {
            ConversationSession session = call.getArgument(0);
            assertThat(session.getCandidates()).extracting(c -> c.getIntentCode()).containsExactly("UPLOAD_ANALYSIS:42");
            session.setSessionId("verified-upload-choice");
            return session;
        });
        var response = uploadTurn(42L);
        assertThat(response.getStatus()).isEqualTo("NEED_CLARIFICATION");
        assertThat(response.getMessage()).isEqualTo(ClarificationCandidateService.clarificationMessage(response.getSuggestedActions()))
                .doesNotContain(production.getIntentName(), material.getToolName(), material.getIntentName());
        assertThat(response.getSuggestedActions()).singleElement().satisfies(action -> {
            assertThat(action.getActionCode()).isEqualTo("SELECT_INTENT");
            assertThat(action.getParameters()).containsEntry("intentCode", UploadAnalysisEntryService.CHOICE_PREFIX + "42");
        });
        assertThat(response.getSessionId()).isEqualTo("verified-upload-choice");
        assertThat(h.toolLayerCalls()).isZero();
    }

    @Test void deniedFirstWithoutVerifiedUploadOnlyRephrases() throws Exception {
        refused(uploadTurn(null), material);
    }

    @Test void registeredToolStillRefusesMissingIntentPermission() throws Exception {
        production.setRequiredPermission("production:read");
        when(h.permissionGate.check(same(production), eq(1707L), eq(ROLE)))
                .thenReturn(IntentPermissionGate.PermissionCheck.denied("production:read"));
        var response = turn("看看数量", null, 0, true, Map.of("purposeConfirmationOnly", 1L), production, orders);
        refused(response, production);
        assertThat(response.getMessage()).isEqualTo(
                ToolRbacGuard.standardDenyMessage(ROLE, production.getIntentName(), "production:read"));
        verify(h.permissionGate).check(same(production), eq(1707L), eq(ROLE));
        verifyNoInteractions(batches);
    }

    @Test void javaThresholdDoesNotSubstituteUnrelatedReads() throws Exception {
        refused(turn("这个月采购了多少钱", purchase, .68, true, Map.of("decisionClarify", 1L),
                purchase, production, orders), purchase);
    }

    @Test void pythonCandidatesRespectFirstBusinessDenial() throws Exception {
        refused(turn("这个月牛肉还剩多少", null, 0, true, Map.of("purposeConfirmationOnly", 1L),
                material, orders, production), material);
    }

    private void kbMiss() {
        when(kb.mode("F006", "execute")).thenReturn(KbAnswerMode.ON);
        when(kb.ask(eq("F006"), eq(1707L), eq(ROLE), anyString())).thenReturn(Optional.of(
                new KbAnswerClient.Result("", false, false, List.of(), "no_hits", null, null, null, null, null, null, null)));
    }

    private IntentExecuteResponse noneTurn(AIIntentConfig... ranked) throws Exception {
        return turn("看看数量", null, 0, true, Map.of("purposeConfirmationOnly", 1L,
                "kbClarificationNoneWinner", 1L, "decisionMultiChoiceOnly", 1L), ranked);
    }

    private void menu(IntentExecuteResponse response) {
        assertThat(response.getStatus()).isEqualTo("NEED_CLARIFICATION");
        assertThat(response.getSuggestedActions()).filteredOn(a -> "SELECT_INTENT".equals(a.getActionCode()))
                .extracting(a -> a.getParameters().get("intentCode"))
                .containsExactly(orders.getIntentCode(), production.getIntentCode());
        assertThat(h.toolLayerCalls()).isZero();
    }

    @Test void kbMissCannotHideFirstEligibleDenial() throws Exception {
        kbMiss();
        var unavailable = read("UNAVAILABLE", "未注册功能", "disabled_query");
        when(h.toolRegistry.getExecutor("disabled_query")).thenReturn(Optional.empty());
        when(h.permissionGate.check(eq(unavailable), eq(1707L), eq(ROLE)))
                .thenReturn(IntentPermissionGate.PermissionCheck.denied("any:read"));
        refused(noneTurn(unavailable, material, orders, production), material);
        verify(kb).ask(eq("F006"), eq(1707L), eq(ROLE), anyString());
    }

    @Test void kbMissNeverAttributesLowerDenialToAllowedTop() throws Exception {
        kbMiss();
        menu(noneTurn(orders, material, production));
        verify(kb).ask(eq("F006"), eq(1707L), eq(ROLE), anyString());
    }

    @Test void kbDisabledDeniesFirstEligibleBusinessChoice() throws Exception {
        when(kb.mode("F006", "execute")).thenReturn(KbAnswerMode.OFF);
        var restaurant = read("RESTAURANT_ONLY", "餐饮查询", "restaurant_query");
        restaurant.setBusinessType("RESTAURANT");
        refused(noneTurn(restaurant, material, orders, production), material);
        verify(kb).mode("F006", "execute");
        verifyNoMoreInteractions(kb);
    }

    @Test void kbDisabledKeepsPermittedTop() throws Exception {
        when(kb.mode("F006", "execute")).thenReturn(KbAnswerMode.OFF);
        menu(noneTurn(orders, material, production));
        verify(kb).mode("F006", "execute");
        verifyNoMoreInteractions(kb);
    }

    @Test void kbFailureIsNotAMiss() throws Exception {
        when(kb.mode("F006", "execute")).thenReturn(KbAnswerMode.ON);
        when(kb.ask(eq("F006"), eq(1707L), eq(ROLE), anyString())).thenReturn(Optional.empty());
        menu(noneTurn(material, orders, production));
        verify(kb).ask(eq("F006"), eq(1707L), eq(ROLE), anyString());
    }

    @Test void readModeSkipsWriteBeforeDeniedTarget() throws Exception {
        var write = h.intent("CREATE_ORDER", "新建订单", "create_order", ToolExecutor.AccessMode.WRITE);
        refused(turn("看看数量", null, 0, true, Map.of("purposeConfirmationOnly", 1L),
                write, material, orders, production), material);
    }

    @Test void highConfidenceClarificationStillOffersProductionFirst() throws Exception {
        var response = turn("本月生产批次有几个", production, .96, true,
                Map.of("decisionClarify", 1L), production, material, orders);
        assertThat(response.getStatus()).isEqualTo("NEED_CLARIFICATION");
        var first = response.getSuggestedActions().get(0);
        assertThat(first.getActionCode()).isEqualTo("SELECT_INTENT");
        assertThat(first.getParameters().get("intentCode")).isEqualTo(production.getIntentCode());
        assertThat(response.getMessage()).contains("统计生产批次数");
        assertThat(h.toolLayerCalls()).isZero();
        verifyNoInteractions(batches);
    }

    @Test void allowedWinnerReachesTool() throws Exception {
        when(access.canAccessModule(any(), eq("production_plan"))).thenReturn(true);
        when(batches.countVisibleCreatedBatches(eq("F006"), any(), any())).thenReturn(12L);
        var response = turn("查询生产批次总数", production, .99, false,
                Map.of(), production, material);
        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        assertThat(response.getMessage()).contains("12 个生产批次");
        verify(batches).countVisibleCreatedBatches(eq("F006"), any(), any());
    }

    @Test void missingProductionModuleAccessStopsBeforeCounting() throws Exception {
        var response = turn("查询生产批次总数", production, .99, false,
                Map.of(), production, material);
        assertThat(response.getStatus()).isNotEqualTo("SUCCESS");
        verify(access).canAccessModule(any(), eq("production_plan"));
        verifyNoInteractions(batches);
    }

    @Test void permittedAmbiguityKeepsOnlyPermittedChoices() throws Exception {
        var response = turn("帮我看看数量", null, 0, true, Map.of("purposeConfirmationOnly", 1L),
                production, material, orders);
        assertThat(response.getStatus()).isEqualTo("NEED_CLARIFICATION");
        assertThat(response.getMessage()).contains("统计生产批次数", "订单列表").doesNotContain("原料批次查询");
        assertThat(h.toolLayerCalls()).isZero();
    }
}

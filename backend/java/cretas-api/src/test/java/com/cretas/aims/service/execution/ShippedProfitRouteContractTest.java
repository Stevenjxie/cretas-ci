package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.client.F006BossQuestionClient;
import com.cretas.aims.ai.dto.*;
import com.cretas.aims.ai.tool.*;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.finance.report.ShippedGrossProfitDTO;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.conversation.ConversationSession;
import com.cretas.aims.repository.ParameterExtractionRuleRepository;
import com.cretas.aims.security.*;
import com.cretas.aims.service.execution.StreamTurnCollectorEntryParityContractTest.*;
import com.cretas.aims.service.finance.*;
import com.cretas.aims.service.impl.*;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import com.cretas.aims.service.intent.IntentAccessModeFilter;
import com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ShippedProfitRouteContractTest {
    static final String CODE = "REPORT_SALES_MARGIN_SUMMARY", SALES = "report_sales_margin_summary",
            SHIP = "report_shipped_gross_profit", QUESTION = "12月15日发货毛利多少", ROLE = "finance_manager";
    static final LocalDate DAY = LocalDate.of(2026, 12, 15);
    static final Map<String,Object> DATES = Map.of("startDate", DAY.toString(), "endDate", DAY.toString());
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    final ShipmentSkuMarginService shipments = mock(ShipmentSkuMarginService.class);
    final com.cretas.aims.repository.UserRepository users = mock(com.cretas.aims.repository.UserRepository.class);
    final PermissionServiceImpl permissions = spy(new PermissionServiceImpl());
    final InsightPriceAccess access = new InsightPriceAccess(users, new PriceVisibility(permissions));
    final DashScopeClient chooser = mock(DashScopeClient.class);
    final Map<String,ConversationSession> sessions = new HashMap<>();
    final ParameterExtractionRuleRepository rules = mock(ParameterExtractionRuleRepository.class);
    final ParameterExtractionLearningServiceImpl learning = new ParameterExtractionLearningServiceImpl(rules, null);
    final com.cretas.aims.service.reports.OperatingReportGrossMarginQuery sales =
            StreamTurnCollectorEntryParityContractTest.factoryWideMarginQuery();
    Harness h;

    void setup(Entry entry, String question, boolean clarify, String tool, Map<String,Object> args) throws Exception {
        h = new Harness(entry);
        h.role = ROLE;
        h.actorOverride = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1551L, "F006", ROLE);
        var intent = h.intent(CODE, "销售额与毛利汇总", SALES, ToolExecutor.AccessMode.READ);
        h.intent("SHIPMENT_QUERY", "查询出货", "shipment_query", ToolExecutor.AccessMode.READ);
        when(h.permissionGate.check(any(), eq(1551L), eq(ROLE))).thenReturn(IntentPermissionGate.PermissionCheck.allowed());
        when(h.recognizer.hasPermission(anyString(), eq(ROLE))).thenReturn(true);
        when(h.sessionRepository.save(any(ConversationSession.class))).thenAnswer(inv -> {
            ConversationSession s = inv.getArgument(0);
            if (s.getSessionId() == null) s.setSessionId(UUID.randomUUID().toString());
            s.setLastActiveAt(LocalDateTime.now());
            sessions.put(s.getSessionId(), s);
            return s;
        });
        when(h.sessionRepository.findBySessionIdAndFactoryIdAndUserId(anyString(), eq("F006"), eq(1551L)))
                .thenAnswer(i -> Optional.ofNullable(sessions.get((String)i.getArgument(0))));
        h.recognizerAnswers(IntentMatchResult.builder().userInput(question).bestMatch(intent)
                .topCandidates(List.of(IntentMatchResult.CandidateIntent.builder().intentCode(CODE)
                        .intentName(intent.getIntentName()).confidence(.5).build(),
                        IntentMatchResult.CandidateIntent.builder().intentCode("SHIPMENT_QUERY")
                                .intentName("查询出货").confidence(.4).build()))
                .matchMethod(IntentMatchResult.MatchMethod.LLM).confidence(clarify ? .5 : .98)
                .requiresConfirmation(clarify).questionType(QuestionType.OPERATIONAL_COMMAND).build());
        var rows = mock(BusinessRowScope.class);
        when(rows.recordCreatorIds("F006")).thenReturn(null);
        when(rows.recordCreatorIdsForSubject(eq("F006"), any())).thenReturn(null);
        var user = new com.cretas.aims.entity.User();
        user.setId(1551L);
        user.setFactoryId("F006");
        user.setRoleCode(ROLE);
        user.setIsActive(true);
        when(users.findById(1551L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(1551L, "F006")).thenReturn(Optional.of(user));
        setField(permissions, "factoryConfigRepo", mock(com.cretas.aims.repository.config.FactoryModuleConfigRepository.class));
        setField(permissions, "platformRepo", mock(com.cretas.aims.repository.permission.PlatformRolePermissionRepository.class));
        var query = new ShippedGrossProfitChatQuery(shipments, access, rows, ProcessSecretLlmCostScope.standalone());
        when(shipments.summarize("F006", DAY, DAY)).thenReturn(ShippedGrossProfitDTO.builder()
                .status(ShippedGrossProfitDTO.COST_PENDING).pendingProductionCostCount(1)
                .periodStart(DAY).periodEnd(DAY).revenue(new BigDecimal("9173.25")).build());
        var shipped = StreamTurnCollectorEntryParityContractTest.shippedTool(query);
        var sale = StreamTurnCollectorEntryParityContractTest.salesMarginTool(sales);
        for (var executor : List.of(shipped, sale)) {
            when(h.toolRegistry.getExecutor(executor.getToolName())).thenReturn(Optional.of(executor));
            when(h.toolRegistry.hasExecutor(executor.getToolName())).thenReturn(true);
        }
        var definitions = List.of(
                Tool.of(SHIP, shipped.getDescription(), shipped.getParametersSchema()),
                Tool.of(SALES, sale.getDescription(), sale.getParametersSchema()));
        when(h.toolRegistry.getAllToolDefinitions()).thenReturn(definitions);
        h.useRealDispatch();
        var rbac = new ToolRbacEnforcer();
        var guard = new ToolRbacGuard();
        setField(guard, "userRepository", users);
        setField(guard, "permissionService", permissions);
        setField(rbac, "rbacGuard", guard);
        setField(h.toolDispatch, "toolRbacEnforcer", rbac);
        setField(learning, "learningEnabled", true);
        setField(h.toolDispatch, "parameterExtractionLearningService", learning);
        var extraction = mock(ChatCompletionResponse.class);
        when(h.dispatchLlm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(extraction);
        when(h.dispatchLlm.hasToolCalls(extraction)).thenReturn(true);
        when(h.dispatchLlm.getFirstToolCall(extraction)).thenReturn(
                ToolCall.of("x", "extract_parameters", "{\"otherFilter\":\"本月销售额\"}"));
        var router = new ToolRouterServiceImpl();
        setField(router, "toolRegistry", h.toolRegistry);
        setField(router, "objectMapper", json);
        setField(router, "dashScopeClient", chooser);
        if (tool == null) when(chooser.chat(anyString(), anyString())).thenThrow(new IllegalStateException("504 busy"));
        else when(chooser.chat(anyString(), anyString())).thenReturn(json.writeValueAsString(Map.of(
                "selected_tools", List.of(Map.of("tool_name", tool, "arguments", args)))));
        h.build();
        var grants = mock(FrontlineAiWriteGrantService.class);
        var chain = new ToolPermissionChain(rbac, grants);
        setField(h.sse, "writeConversationAdmission", new WriteConversationAdmission(chain, h.toolRegistry, h.recognizer));
        setField(h.sse, "clarificationCandidateService", new ClarificationCandidateService(h.configService,
                h.permissionGate, new IntentAccessModeFilter(h.configService, new WriteGuardService(), h.toolRegistry),
                new WriteGuardService(), grants, h.toolRegistry, chain));
        setField(h.sse, "intentToolGroups", new IntentToolGroups());
        setField(h.sse, "dynamicToolSelectionService", new DynamicToolSelectionService(router, h.toolRegistry, json));
    }

    String send(IntentExecuteRequest request) throws Exception {
        clearInvocations(h.sse);
        try (var ignored = AuthenticatedActor.trustedAsyncScope(h.actor())) {
            if (h.entry == Entry.EXECUTE) {
                JwtUtil jwt = mock(JwtUtil.class);
                when(jwt.getUserIdFromToken("test-token")).thenReturn(1551L);
                when(jwt.getRoleFromToken("test-token")).thenReturn(ROLE);
                var controller = new AIIntentConfigController(h.recognizer, h.facade(), null, null, null, jwt, h.configService);
                return MockMvcBuilders.standaloneSetup(controller).build().perform(post("/api/mobile/F006/ai-intents/execute")
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, h.actor()).header("Authorization", "Bearer test-token")
                        .contentType("application/json").content(json.writeValueAsString(request)))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            }
            h.sse.executeStreamAsync(mock(SseEmitter.class), "F006", request, 1551L, ROLE, new F006BossQuestionClient.Cancellation());
            return json.writeValueAsString(mockingDetails(h.sse).getInvocations().stream()
                    .filter(i -> i.getMethod().getName().equals("sendSseEvent"))
                    .map(i -> (Object)i.getArgument(2)).toList());
        }
    }

    IntentExecuteRequest ask(String q) { return IntentExecuteRequest.builder().mode("READ").userInput(q).build(); }

    IntentExecuteRequest pick(boolean button) throws Exception {
        assertThat(send(ask(QUESTION))).contains("NEED_CLARIFICATION", CODE);
        assertThat(sessions).hasSize(1);
        var req = ask(button ? QUESTION : "1");
        req.setSessionId(sessions.keySet().iterator().next());
        if (button) {
            req.setIntentCode(CODE);
            req.setContext(Map.of("clarificationSelection", true));
        }
        return req;
    }

    @ParameterizedTest @EnumSource(Entry.class)
    void number(Entry entry) throws Exception { checkShipment(entry, false); }
    @ParameterizedTest @EnumSource(Entry.class)
    void button(Entry entry) throws Exception { checkShipment(entry, true); }

    void checkShipment(Entry entry, boolean button) throws Exception {
        setup(entry, QUESTION, true, SHIP, DATES);
        assertThat(send(pick(button))).contains(SHIP, "2026-12-15 至 2026-12-15", "9173.25", "出库成本 未知",
                "毛利 未知", FinanceReportText.pendingShipmentCost(1)).doesNotContain("12345.67");
        verify(chooser).chat(anyString(), eq(QUESTION));
        verify(shipments).summarize("F006", DAY, DAY);
        verifyNoInteractions(sales);
    }

    @ParameterizedTest @EnumSource(Entry.class)
    void direct(Entry entry) throws Exception {
        setup(entry, QUESTION, false, SHIP, DATES);
        when(shipments.summarize("F006", DAY, DAY)).thenReturn(ShippedGrossProfitDTO.builder()
                .periodStart(DAY).periodEnd(DAY).status(ShippedGrossProfitDTO.OK).revenue(new BigDecimal("9173.25"))
                .cost(new BigDecimal("8112.10")).grossProfit(new BigDecimal("1061.15")).marginRate(new BigDecimal("11.57")).build());
        assertThat(send(ask(QUESTION))).contains(SHIP,"9173.25","8112.10","1061.15","11.57%");
    }

    @ParameterizedTest @EnumSource(Entry.class)
    void hidden(Entry entry) throws Exception {
        setup(entry, QUESTION, true, SHIP, DATES);
        doReturn(false).when(permissions).hasConfiguredPermission(any(), eq(PriceSensitive.FINANCE), anySet());
        assertThat(send(pick(false))).contains("当前权限范围内无法查看全厂发货毛利")
                .doesNotContain("9173.25","12345.67","8112.10","1061.15","11.57","\"cost\"","\"grossProfit\"","\"marginRate\"","\"revenue\"");
        verifyNoInteractions(shipments, sales);
        verify(permissions, atLeastOnce()).hasConfiguredPermission(any(), eq(PriceSensitive.FINANCE), anySet());
    }

    @ParameterizedTest @EnumSource(Entry.class)
    void explicitProduct(Entry entry) throws Exception {
        setup(entry, QUESTION, true, SHIP, Map.of("productName","鸡肉"));
        assertThat(send(pick(false))).contains("只支持全厂口径").doesNotContain("9173.25","12345.67");
        verifyNoInteractions(shipments, sales);
    }

    @ParameterizedTest @EnumSource(Entry.class)
    void timeout(Entry entry) throws Exception {
        setup(entry, "本月销售额", false, null, Map.of());
        var extracted = mock(ChatCompletionResponse.class);
        when(h.dispatchLlm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(extracted);
        when(h.dispatchLlm.hasToolCalls(extracted)).thenReturn(true);
        LocalDate month = LocalDate.now();
        when(h.dispatchLlm.getFirstToolCall(extracted)).thenReturn(ToolCall.of("m","extract_parameters",
                json.writeValueAsString(Map.of("otherFilter","本月销售额",
                        "startDate", month.withDayOfMonth(1).toString(),
                        "endDate", month.withDayOfMonth(month.lengthOfMonth()).toString()))));
        assertThat(send(ask("本月销售额"))).contains(SALES,"12345.67").doesNotContain("只支持全厂口径");
        LocalDate today = LocalDate.now();
        verify(sales).fetch("F006", today.withDayOfMonth(1), today.withDayOfMonth(today.lengthOfMonth()));
        verify(h.dispatchLlm).chatWithTools(anyString(), eq("本月销售额"), anyList());
        verifyNoInteractions(rules);
    }

    @ParameterizedTest @EnumSource(Entry.class)
    void invalidSelection(Entry entry) throws Exception {
        setup(entry, QUESTION, true, "foreign", Map.of());
        assertThat(send(pick(true))).contains("NEED_CLARIFICATION","销售订单口径","发货口径");
        verifyNoInteractions(shipments, sales);
    }

    @ParameterizedTest @EnumSource(Entry.class)
    void expired(Entry entry) throws Exception {
        setup(entry, QUESTION, true, SHIP, DATES);
        var req = pick(true);
        sessions.get(req.getSessionId()).setLastActiveAt(LocalDateTime.now().minusDays(1));
        assertThat(send(req)).contains("NEED_CLARIFICATION");
        verifyNoInteractions(shipments, sales, chooser);
    }

    @ParameterizedTest @EnumSource(Entry.class)
    void forged(Entry entry) throws Exception {
        setup(entry, QUESTION, true, SHIP, DATES);
        var req = pick(true);
        req.setUserInput("another question");
        assertThat(send(req)).contains("NEED_CLARIFICATION");
        verifyNoInteractions(shipments, sales, chooser);
    }

    @ParameterizedTest @EnumSource(Entry.class)
    void channel(Entry entry) throws Exception {
        String q = "12月15日线上渠道销售额";
        setup(entry, q, false, SALES, Map.of("channel","线上","startDate",DAY.toString(),"endDate",DAY.toString()));
        var payload = sales.fetch("F006",DAY,DAY);
        when(sales.fetchForChannel("F006",DAY,DAY,"线上")).thenReturn(payload);
        assertThat(send(ask(q))).contains(SALES);
        verify(sales).fetchForChannel("F006",DAY,DAY,"线上");
        verifyNoInteractions(shipments);
    }

    @ParameterizedTest @EnumSource(Entry.class)
    void expiredOrdinal(Entry entry) throws Exception {
        setup(entry, QUESTION, true, SHIP, DATES);
        var req = pick(false);
        sessions.get(req.getSessionId()).setLastActiveAt(LocalDateTime.now().minusDays(1));
        assertThat(send(req)).contains("NEED_CLARIFICATION");
        verifyNoInteractions(shipments, sales, chooser);
    }

    @ParameterizedTest @EnumSource(Entry.class)
    void pickTimeout(Entry entry) throws Exception {
        setup(entry, QUESTION, true, null, Map.of());
        assertThat(send(pick(false))).contains("NEED_CLARIFICATION","销售订单口径","发货口径");
        verifyNoInteractions(shipments, sales);
    }

    @ParameterizedTest @EnumSource(Entry.class)
    void refusedScopeDoesNotTeachDates(Entry entry) throws Exception {
        String q = "2026-12-15 鸡肉发货毛利";
        setup(entry, q, false, SHIP, Map.of("productName","鸡肉"));
        var response = mock(ChatCompletionResponse.class);
        when(h.dispatchLlm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(response);
        when(h.dispatchLlm.hasToolCalls(response)).thenReturn(true);
        when(h.dispatchLlm.getFirstToolCall(response)).thenReturn(ToolCall.of("d", "extract_parameters",
                json.writeValueAsString(DATES)));
        assertThat(send(ask(q))).contains("只支持全厂口径");
        verifyNoInteractions(shipments, sales, rules);
    }

    @ParameterizedTest @EnumSource(Entry.class)
    void unrequestedOtherFilterOnly(Entry entry) throws Exception {
        setup(entry, "本月销售额", false, SALES, Map.of());
        assertThat(send(ask("本月销售额"))).contains(SALES,"12345.67").doesNotContain("只支持全厂口径");
        verifyNoInteractions(rules);
    }

    @Test void scopeIsNeverLearned() {
        setField(learning,"learningEnabled",true);
        var scope = Map.<String, Object>of("otherFilter","本月销售额", "channel","线上", "customerId","C1");
        String input = "本月销售额 线上 C1";
        learning.learnFromLLMExtraction("F006", CODE, input, scope);
        learning.learnFromLLMExtraction("F006", CODE, input, scope, List.of("startDate"));
        learning.learnAndConfirm("F006", CODE, input, scope);
        verifyNoInteractions(rules);
    }
}

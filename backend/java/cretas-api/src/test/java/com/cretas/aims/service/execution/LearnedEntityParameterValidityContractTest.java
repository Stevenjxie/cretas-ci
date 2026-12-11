package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.crm.CustomerPurchaseHistoryTool;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.learning.ParameterExtractionRule;
import com.cretas.aims.mapper.CustomerMapper;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.FactoryEntityDirectoryRepository;
import com.cretas.aims.repository.ParameterExtractionRuleRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.entity.FactoryEntityResolver;
import com.cretas.aims.service.impl.CustomerServiceImpl;
import com.cretas.aims.service.impl.ParameterExtractionLearningServiceImpl;
import com.cretas.aims.service.inventory.CounterpartyLedgerSummaryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B679 (F006 prod, 2026-11-17 学到, 截至 12-12 命中 235 次): 学习规则表 ai_parameter_extraction_rules 里
 * CUSTOMER_PURCHASE_HISTORY 有一条 customerId = REGEX {@code \Q这个客户\E}。规则在抽参前填参数, 填上之后
 * 抽参模型不再被问 customerId, 于是「回归客户食品店这个客户买过什么」查的是「这个客户」(不是任何客户)。
 *
 * <p>闸: 实体参数的学习值必须是本厂一条真实主数据, 才许存、才许用; 判据是主数据, 不看句子里的词。
 *
 * <p>走对话真实入口 {@link ToolDispatchService#executeWithTool} + 真学习服务 {@link ParameterExtractionLearningServiceImpl}
 * + 真解析器 {@link FactoryEntityResolver} + 真工具 {@link CustomerPurchaseHistoryTool} / {@link CustomerServiceImpl}。
 * 桩: 规则表、主数据目录、客户表、抽参模型。
 */
@DisplayName("学习规则的实体参数: 值不是本厂真实对象就不存不用, 走正常抽参/追问; 真实客户的规则照用")
class LearnedEntityParameterValidityContractTest {

    private static final String F = "F006";
    private static final long USER = 1707L;
    private static final String ROLE = "factory_super_admin";
    private static final String HISTORY = "CUSTOMER_PURCHASE_HISTORY";
    private static final String CUSTOMER_ID = "test-customer-42";
    private static final String CUSTOMER_NAME = "回归客户食品店";
    private static final String PRONOUN_RULE_ID = "b9be6c29-dd41-4168-8704-daae19606ec2";
    private static final String REAL_RULE_ID = "rule-real-customer";

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private DashScopeClient llm;
    private ToolDispatchService dispatch;
    private CustomerPurchaseHistoryTool tool;
    private ParameterExtractionRuleRepository rules;
    private CounterpartyLedgerSummaryService ledger;
    private final List<ParameterExtractionRule> stored = new ArrayList<>();

    @BeforeEach
    void setUp() {
        llm = mock(DashScopeClient.class);
        rules = mock(ParameterExtractionRuleRepository.class);
        when(rules.findHighConfidenceRules(eq(F), eq(HISTORY), any(BigDecimal.class))).thenAnswer(i -> new ArrayList<>(stored));
        when(rules.findSimilarRule(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Optional.empty());

        FactoryEntityDirectoryRepository directory = mock(FactoryEntityDirectoryRepository.class);
        List<Customer> local = List.of(customer(CUSTOMER_ID, CUSTOMER_NAME), customer("other-7", "隔壁冷链"));
        when(directory.findCustomerRows(F)).thenReturn(local.stream()
                .map(c -> new Object[]{c.getId(), c.getName(), null, null, null, null, true}).toList());
        FactoryEntityResolver resolver = new FactoryEntityResolver(directory, null);

        ParameterExtractionLearningServiceImpl learning = new ParameterExtractionLearningServiceImpl(rules, resolver);
        ReflectionTestUtils.setField(learning, "learningEnabled", true);
        ReflectionTestUtils.setField(learning, "minConfidenceThreshold", 0.80);

        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        ToolCallRedundancyService redundancy = mock(ToolCallRedundancyService.class);
        when(redundancy.computeParametersHash(anyMap())).thenReturn("hash");
        dispatch = new ToolDispatchService(registry, mapper, llm, redundancy,
                mock(SelfCorrectionService.class), mock(CorrectionAgentService.class),
                mock(ExternalVerifierService.class), mock(ToolResultValidatorService.class), learning);
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", mock(WriteConversationAdmission.class));
        ToolRbacEnforcer rbac = mock(ToolRbacEnforcer.class);
        when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.allow());
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", rbac);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());

        CustomerRepository customerRepository = mock(CustomerRepository.class);
        for (Customer c : local) {
            when(customerRepository.findByIdAndFactoryId(c.getId(), F)).thenReturn(Optional.of(c));
        }
        when(customerRepository.searchByFiltersPaged(eq(F), eq(null), eq(null), eq(null), eq(null), any()))
                .thenReturn(new PageImpl<>(local));
        CustomerServiceImpl customers = new CustomerServiceImpl(customerRepository, new CustomerMapper(), null);
        var scopes = mock(com.cretas.aims.security.DataScopeResolver.class);
        when(scopes.resolve(USER)).thenReturn(com.cretas.aims.security.DataScopeContext.builder()
                .factoryId(F).userId(USER).roleCode(ROLE).scope(com.cretas.aims.entity.enums.DataScope.ALL).build());
        var rowScope = new com.cretas.aims.security.BusinessRowScope(scopes,
                mock(org.springframework.jdbc.core.JdbcTemplate.class));
        ReflectionTestUtils.setField(customers, "dataScopeResolver", scopes);
        ReflectionTestUtils.setField(customers, "businessRowScope", rowScope);
        ledger = mock(CounterpartyLedgerSummaryService.class);
        ReflectionTestUtils.setField(customers, "ledgerSummaryService", ledger);
        when(ledger.customerPurchaseHistory(F, CUSTOMER_ID)).thenReturn(List.of(
                Map.of("orderNumber", "SO-HISTORY-42", "productName", "回归样品", "quantity", 17, "unit", "kg")));

        tool = new CustomerPurchaseHistoryTool();
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "businessRowScope", rowScope);
        ReflectionTestUtils.setField(tool, "customerService", customers);
        ReflectionTestUtils.setField(tool, "entityResolver", resolver);
    }

    private static Customer customer(String id, String name) {
        Customer c = new Customer();
        c.setId(id);
        c.setName(name);
        return c;
    }

    private void storedRule(String id, String value, String example) {
        ParameterExtractionRule rule = ParameterExtractionRule.createRegexRule(F, HISTORY, "customerId",
                java.util.regex.Pattern.quote(value), example, value);
        ReflectionTestUtils.setField(rule, "id", id);
        stored.add(rule);
    }

    private void modelReturns(String argumentsJson) {
        ChatCompletionResponse resp = mock(ChatCompletionResponse.class);
        when(llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(resp);
        when(llm.hasToolCalls(resp)).thenReturn(true);
        when(llm.getFirstToolCall(resp)).thenReturn(ToolCall.of("c1", "extract_parameters", argumentsJson));
    }

    private IntentExecuteResponse ask(String said) {
        AIIntentConfig intent = AIIntentConfig.builder().intentCode(HISTORY).intentCategory("QUERY")
                .intentName("客户购买历史").toolName(tool.getToolName()).build();
        try (AuthenticatedActor.ActorScope ignored = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, F, ROLE))) {
            return dispatch.executeWithTool(tool, F,
                    IntentExecuteRequest.builder().userInput(said).context(new HashMap<>()).build(),
                    intent, USER, ROLE, null);
        }
    }

    private String answer(IntentExecuteResponse r) {
        return r.getStatus() + " | " + r.getMessage() + " | " + r.getResultData();
    }

    @Test
    @DisplayName("prod 那条「这个客户」规则 + 原话带真客户名 → 规则不填, 抽参模型被问到, 查到该客户的购买记录")
    void pronounRuleDoesNotPreemptTheModelOnTheRealEntry() {
        storedRule(PRONOUN_RULE_ID, "这个客户", "这个客户的量给我弄一下");
        modelReturns("{\"customerId\":\"" + CUSTOMER_NAME + "\"}");

        IntentExecuteResponse r = ask(CUSTOMER_NAME + "这个客户买过什么");

        verify(rules).findHighConfidenceRules(eq(F), eq(HISTORY), any(BigDecimal.class)); // 规则确实被取出 (硬约束 9)
        verify(llm).chatWithTools(anyString(), anyString(), anyList());
        verify(rules, never()).incrementSuccessCount(eq(PRONOUN_RULE_ID), any());
        assertThat(r.getStatus()).as(answer(r)).isEqualTo("SUCCESS");
        verify(ledger).customerPurchaseHistory(F, CUSTOMER_ID);
    }

    @Test
    @DisplayName("prod 原句「这个客户的量给我弄一下」, 模型留空 → 不按「这个客户」查, 追问要查哪个客户")
    void pronounRuleIgnoredAndTheToolAsksWhichCustomer() {
        storedRule(PRONOUN_RULE_ID, "这个客户", "这个客户的量给我弄一下");
        modelReturns("{}");

        IntentExecuteResponse r = ask("这个客户的量给我弄一下");

        verify(llm).chatWithTools(anyString(), anyString(), anyList());
        verify(rules, never()).incrementSuccessCount(eq(PRONOUN_RULE_ID), any());
        assertThat(answer(r)).contains("要查哪个客户");
        verify(ledger, never()).customerPurchaseHistory(anyString(), anyString());
    }

    @Test
    @DisplayName("阳性对照: 规则的值是本厂真实客户 → 照用, 不叫抽参模型, 命中计数 +1, 查到记录")
    void ruleWithARealCustomerStillApplies() {
        storedRule(REAL_RULE_ID, CUSTOMER_NAME, CUSTOMER_NAME + "买过什么");

        IntentExecuteResponse r = ask(CUSTOMER_NAME + "最近买了哪些");

        verify(llm, never()).chatWithTools(anyString(), anyString(), anyList());
        verify(rules).incrementSuccessCount(eq(REAL_RULE_ID), any());
        assertThat(r.getStatus()).as(answer(r)).isEqualTo("SUCCESS");
        verify(ledger).customerPurchaseHistory(F, CUSTOMER_ID);
    }

    @Test
    @DisplayName("学习时: 模型把「这个客户」当 customerId 回 → 不存规则; 回真实客户 ID → 存")
    void learningStoresOnlyRealCustomerValues() {
        modelReturns("{\"customerId\":\"这个客户\"}");
        ask("这个客户买过什么");
        verify(llm).chatWithTools(anyString(), anyString(), anyList());
        verify(rules, never()).save(any(ParameterExtractionRule.class));

        modelReturns("{\"customerId\":\"" + CUSTOMER_ID + "\"}");
        IntentExecuteResponse r = ask("客户" + CUSTOMER_ID + "买过什么");
        assertThat(r.getStatus()).as(answer(r)).isEqualTo("SUCCESS");
        verify(rules).save(org.mockito.ArgumentMatchers.<ParameterExtractionRule>argThat(
                rule -> "customerId".equals(rule.getParamName()) && CUSTOMER_ID.equals(rule.getExampleValue())));
    }
}

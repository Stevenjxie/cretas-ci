package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.NamedReadQuery;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.impl.crm.CustomerSearchTool;
import com.cretas.aims.config.NamedReadPhrases;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.customer.CustomerDTO;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.repository.FactoryEntityDirectoryRepository;
import com.cretas.aims.repository.intent.FlywheelMasterDataRepository;
import com.cretas.aims.security.CustomerScopeTestFixture;
import com.cretas.aims.service.CustomerService;
import com.cretas.aims.service.entity.FactoryEntityResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CustomerSearchExtractionContractTest {
    @Test void structuredTargetKeepsVariableTextAndSeparateFilters() {
        var domain = NamedReadPhrases.Domain.CUSTOMER;
        assertThat(NamedReadQuery.structuredTargetInput("查一下海桐的客户档案", domain)).contains("海桐");
        String filtered = "查询客户“甲”和“乙”的档案 W50";
        assertThat(NamedReadQuery.structuredTargetInput(filtered, domain)).contains(filtered);
        assertThat(NamedReadQuery.structuredTargetInput("查询客户新世纪集团的档案", domain)).isEmpty();
    }

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final List<CustomerDTO> rows = List.of(
            CustomerDTO.builder().id("C1").name("海桐").customerCode("C-1").build(),
            CustomerDTO.builder().id("C2").name("远山").customerCode("C-2").build());
    private final FactoryEntityResolver resolver = new FactoryEntityResolver(
            mock(FactoryEntityDirectoryRepository.class), mock(FlywheelMasterDataRepository.class));
    private final AIIntentConfig intent = AIIntentConfig.builder().intentCode("CUSTOMER_SEARCH").intentName("客户查询")
            .intentCategory("CRM").toolName("customer_search").build();

    @Test
    void missingNameHasNoStructuredTargetInExistingParser() {
        String input = "查询新世纪集团客户";
        var catalog = resolver.customerReadCatalog(rows);
        var query = NamedReadQuery.resolve(input, NamedReadPhrases.Domain.CUSTOMER, catalog);
        var explicit = NamedReadPhrases.explicitNames(input, NamedReadPhrases.Domain.CUSTOMER);
        System.out.println("B200_NAMED_READ input=" + input + " archiveTarget="
                + NamedReadPhrases.archiveTarget(input, NamedReadPhrases.Domain.CUSTOMER)
                + " explicitNames=" + explicit + " query=" + query + " targets=" + query.targets()
                + " resolutionQueries=" + query.targets().stream().map(r -> r.query()).toList());
        assertThat(query.archive()).isFalse();
        assertThat(explicit).isEmpty();
        assertThat(query.targets()).isEmpty();
    }

    @Test
    void unavailableExtractionDoesNotListCustomers() {
        var h = new IntentRetest1124EntryContractTest().harness();
        var llm = llm(h);
        when(llm.chatWithTools(anyString(), anyString(), anyList(), any())).thenThrow(new IllegalStateException("unavailable"));
        var service = mock(CustomerService.class);
        var tool = tool(service);
        var result = h.toolDispatch.executeWithTool(tool, "F006", IntentExecuteRequest.builder()
                .userInput("查询新世纪集团客户").build(), intent, 42L, "operator", null);
        assertThat(result.getStatus()).isEqualTo("NEED_MORE_INFO");
        verifyNoInteractions(service);
        verify(llm).chatWithTools(anyString(), anyString(), anyList(), any());
    }

    @Test
    void dispatchExtractsOptionalCustomerNameAndPreservesUnfilteredListing() throws Exception {
        var h = new IntentRetest1124EntryContractTest().harness();
        var llm = llm(h);
        stubToolCalls(llm, "{\"keyword\":\"新世纪集团\"}", "{\"listAll\":true}", "{\"keyword\":\"海桐\"}");
        var service = filteringService();
        var tool = tool(service);

        var missing = run(h.toolDispatch, tool, "查询新世纪集团客户");
        assertThat(missing.path("count").asInt(-1)).isZero();
        assertThat(missing.path("customers").size()).isZero();
        assertThat(missing.path("message").asText()).contains("没有找到匹配");
        assertThat(missing.toString()).doesNotContain("海桐", "远山");

        var all = run(h.toolDispatch, tool, "列出所有客户");
        assertThat(all.path("count").asInt()).isEqualTo(2);
        assertThat(all.toString()).contains("海桐", "远山");
        var found = run(h.toolDispatch, tool, "查询海桐客户");
        assertThat(found.path("count").asInt()).isEqualTo(1);
        assertThat(found.toString()).contains("海桐").doesNotContain("远山");
        verify(service).searchCustomersInActorScope("F006", "新世纪集团");
        verify(service).searchCustomersInActorScope("F006", "海桐");
        verify(llm, times(3)).chatWithTools(anyString(), anyString(), anyList(), any());
    }

    /**
     * 原话里已点名客户 (档案目标且查不到也会如实回没有) 时由工具的按名档案读取负责: 不调大模型抽 keyword,
     * 也不因模型不可用拒答; 阴性对照: 没点名的「查询新世纪集团客户」仍走大模型, 模型不可用时不列客户。
     */
    @Test
    void structuredCustomerNameKeepsArchiveReadAndNeverAsksTheModel() throws Exception {
        var h = new IntentRetest1124EntryContractTest().harness();
        var llm = llm(h);
        when(llm.chatWithTools(anyString(), anyString(), anyList(), any()))
                .thenThrow(new IllegalStateException("unavailable"));
        when(llm.chatWithTools(anyString(), anyString(), anyList()))
                .thenThrow(new IllegalStateException("unavailable"));
        var service = mock(CustomerService.class);
        when(service.searchCustomersInActorScope(eq("F006"), any())).thenReturn(rows);
        var tool = tool(service);

        assertThat(NamedReadQuery.reportsMissingTarget("查一下海桐的客户档案", NamedReadPhrases.Domain.CUSTOMER)).isTrue();
        var named = run(h.toolDispatch, tool, "查一下海桐的客户档案");
        assertThat(named.toString()).contains("海桐", "C-1").doesNotContain("远山");
        verify(service).searchCustomersInActorScope("F006", null);
        verifyNoInteractions(llm);

        var unnamed = h.toolDispatch.executeWithTool(tool, "F006", IntentExecuteRequest.builder()
                .userInput("查询新世纪集团客户").build(), intent, 42L, "operator", null);
        assertThat(unnamed.getStatus()).isEqualTo("NEED_MORE_INFO");
        verify(llm).chatWithTools(anyString(), anyString(), anyList(), any());
        verifyNoMoreInteractions(service);
    }

    /** 审查 M1: 档案句式但 canReportMissing 为假 (查不到时 NamedReadQuery 给空目标) → 必须走严格抽取, 查不到回 0 条。 */
    @Test
    void archivePhraseThatCannotReportMissingUsesStrictExtractionAndNeverListsAll() throws Exception {
        String input = "查询客户新世纪集团的档案";
        var target = NamedReadPhrases.archiveTarget(input, NamedReadPhrases.Domain.CUSTOMER);
        assertThat(target).as("前提: 能匹配档案句式").isPresent();
        assertThat(target.get().canReportMissing()).as("前提: 查不到时不会如实回没有").isFalse();
        assertThat(NamedReadPhrases.explicitNames(input, NamedReadPhrases.Domain.CUSTOMER)).isEmpty();

        var h = new IntentRetest1124EntryContractTest().harness();
        var llm = llm(h);
        stubToolCalls(llm, "{\"keyword\":\"新世纪集团\"}");
        var service = filteringService();
        var missing = run(h.toolDispatch, tool(service), input);

        assertThat(missing.path("count").asInt(-1)).isZero();
        assertThat(missing.path("customers").size()).isZero();
        assertThat(missing.toString()).doesNotContain("海桐", "远山");
        verify(llm).chatWithTools(anyString(), anyString(), anyList(), any());
        verify(service).searchCustomersInActorScope("F006", null);
    }

    /** 审查 M2: 模型编出原话里没有的 keyword → 抽取失败, 一次都不查客户。 */
    @Test
    void fabricatedKeywordIsAnExtractionFailure() {
        var h = new IntentRetest1124EntryContractTest().harness();
        var llm = llm(h);
        stubToolCalls(llm, "{\"keyword\":\"远山\"}");
        var service = filteringService();
        var result = h.toolDispatch.executeWithTool(tool(service), "F006", IntentExecuteRequest.builder()
                .userInput("查询新世纪集团客户").build(), intent, 42L, "operator", null);
        assertThat(result.getStatus()).isEqualTo("NEED_MORE_INFO");
        verifyNoInteractions(service);
    }

    /** 阳性对照: 全量列举, 模型 (强制抽取) 答 listAll=true → 照常列出全部。 */
    @Test
    void listingEveryCustomerStillListsAll() throws Exception {
        var h = new IntentRetest1124EntryContractTest().harness();
        var llm = llm(h);
        stubToolCalls(llm, "{\"listAll\":true}");
        var service = filteringService();
        var all = run(h.toolDispatch, tool(service), "列出本厂所有客户");
        assertThat(all.path("count").asInt()).isEqualTo(2);
        assertThat(all.toString()).contains("海桐", "远山");
        verify(service).searchCustomersInActorScope("F006", null);
        verify(llm).chatWithTools(anyString(), anyString(), anyList(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"{}", "{\"keyword\":\"   \"}", "{\"keyword\":\"\"}"})
    void emptyExtractionNeverCallsCustomerService(String json) {
        var h = new IntentRetest1124EntryContractTest().harness();
        stubToolCalls(llm(h), json);
        var service = filteringService();
        var result = h.toolDispatch.executeWithTool(tool(service), "F006", IntentExecuteRequest.builder()
                .userInput("查询新世纪集团客户").build(), intent, 42L, "operator", null);
        assertThat(result.getStatus()).isEqualTo("NEED_MORE_INFO");
        verifyNoInteractions(service);
    }

    /** 没有权限且模型不可用: 仍是 PERMISSION_DENIED (权限门先于严格抽取), 模型和客户服务都不碰。 */
    @Test
    void permissionDeniedWinsOverUnavailableExtraction() {
        var h = new IntentRetest1124EntryContractTest().harness();
        var llm = llm(h);
        when(llm.chatWithTools(anyString(), anyString(), anyList(), any())).thenThrow(new IllegalStateException("unavailable"));
        var rbac = mock(ToolRbacEnforcer.class);
        when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.deny("没有客户查看权限", Set.of("sales:read")));
        ReflectionTestUtils.setField(h.toolDispatch, "toolRbacEnforcer", rbac);
        var service = filteringService();
        IntentExecuteResponse result = h.toolDispatch.executeWithTool(tool(service), "F006", IntentExecuteRequest.builder()
                .userInput("查询新世纪集团客户").build(), intent, 42L, "operator", null);
        assertThat(result.getStatus()).isEqualTo("PERMISSION_DENIED");
        verifyNoInteractions(llm, service);
    }

    /** 审查 L: 已带 keyword 的请求为抽 limit 调模型时, 模型抽出的 keyword 不得盖掉已有的。 */
    @Test
    void existingKeywordIsNotOverwrittenByTheModel() throws Exception {
        var h = new IntentRetest1124EntryContractTest().harness();
        var llm = llm(h);
        var response = mock(ChatCompletionResponse.class);
        when(llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(response);
        when(llm.hasToolCalls(response)).thenReturn(true);
        when(llm.getFirstToolCall(response)).thenReturn(
                ToolCall.of("call", "extract_parameters", "{\"keyword\":\"远山\",\"limit\":5}"));
        var service = filteringService();
        var context = new HashMap<String, Object>(Map.of("keyword", "海桐"));
        var result = h.toolDispatch.executeWithTool(tool(service), "F006", IntentExecuteRequest.builder()
                .userInput("查询海桐客户，不是远山").context(context).build(), intent, 42L, "operator", null);
        assertThat(result.getStatus()).isEqualTo("SUCCESS");
        var data = mapper.valueToTree(result.getResultData());
        assertThat(data.path("count").asInt()).isEqualTo(1);
        assertThat(data.path("keyword").asText()).isEqualTo("海桐");
        assertThat(data.path("customers").toString()).contains("海桐").doesNotContain("远山");
        verify(service).searchCustomersInActorScope("F006", "海桐");
        verify(service, never()).searchCustomersInActorScope("F006", null);
        verify(service, never()).searchCustomersInActorScope("F006", "远山");
        verify(llm).chatWithTools(anyString(), anyString(), anyList());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"查询客户“甲”和“乙”的档案", "查询客户「甲」和「乙」的档案"})
    void multipleQuotedArchiveNamesRequireClarificationWithoutModel(String input) {
        var h = new IntentRetest1124EntryContractTest().harness();
        var service = filteringService();
        var result = h.toolDispatch.executeWithTool(tool(service), "F006", IntentExecuteRequest.builder()
                .userInput(input).build(), intent, 42L, "operator", null);
        var data = mapper.valueToTree(result.getResultData());
        assertThat(data.path("count").asInt(0)).isNotEqualTo(rows.size());
        assertThat(data.toString()).doesNotContain("海桐", "远山");
        verifyNoInteractions(llm(h));
    }

    @Test
    void singleCharacterNameUsesOnlyActorScopedCustomers() {
        var h = new IntentRetest1124EntryContractTest().harness();
        stubToolCalls(llm(h), "{\"keyword\":\"李\"}");
        var service = mock(CustomerService.class);
        var li = CustomerDTO.builder().id("C3").name("李").customerCode("C-3").build();
        when(service.searchCustomersInActorScope("F006", null)).thenReturn(List.of(li, rows.get(0)));
        when(service.searchCustomersInActorScope("F006", "李")).thenReturn(List.of(li));
        var data = run(h.toolDispatch, tool(service), "查询李客户");
        assertThat(data.path("count").asInt()).isOne();
        assertThat(data.path("customers").toString()).contains("李").doesNotContain("海桐");
        verify(service).searchCustomersInActorScope("F006", null);
        verify(service).searchCustomersInActorScope("F006", "李");
        org.mockito.Mockito.verifyNoMoreInteractions(service);
    }

    @Test
    void singleCharacterNameCannotBypassPermissionCheck() {
        var h = new IntentRetest1124EntryContractTest().harness();
        var model = llm(h);
        stubToolCalls(model, "{\"keyword\":\"李\"}");
        var rbac = mock(ToolRbacEnforcer.class);
        when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.deny("没有客户查看权限", Set.of("sales:read")));
        ReflectionTestUtils.setField(h.toolDispatch, "toolRbacEnforcer", rbac);
        var service = filteringService();
        var result = h.toolDispatch.executeWithTool(tool(service), "F006", IntentExecuteRequest.builder()
                .userInput("查询李客户").build(), intent, 42L, "operator", null);
        assertThat(result.getStatus()).isEqualTo("PERMISSION_DENIED");
        verifyNoInteractions(model, service);
    }

    @Test
    void singleCharacterKeywordRequiresClarification() {
        var h = new IntentRetest1124EntryContractTest().harness();
        stubToolCalls(llm(h), "{\"keyword\":\"的\"}");
        var service = filteringService();
        var result = h.toolDispatch.executeWithTool(tool(service), "F006", IntentExecuteRequest.builder()
                .userInput("查询新世纪集团的客户").build(), intent, 42L, "operator", null);
        assertThat(result.getStatus()).isEqualTo("NEED_MORE_INFO");
        verifyNoInteractions(service);
    }

    @Test
    void listAllWithOnlyPhoneRedactedUsesScopedListing() {
        var h = new IntentRetest1124EntryContractTest().harness();
        var guard = com.cretas.aims.service.consent.LlmEgressGuard.standalone();
        ReflectionTestUtils.setField(h.toolDispatch, "llmEgressGuard", guard);
        var model = llm(h);
        stubToolCalls(model, "{\"listAll\":true}");
        var service = filteringService();
        String input = "列出本厂所有客户，联系电话：13800138000";
        String sent = guard.texts("test", "F006", "", input).text(1);
        assertThat(sent).contains("[电话").doesNotContain("13800138000");
        var data = run(h.toolDispatch, tool(service), input);
        assertThat(data.path("count").asInt()).isEqualTo(2);
        verify(model).chatWithTools(anyString(), eq(sent), anyList(), any());
        verify(service).searchCustomersInActorScope("F006", null);
    }

    @Test
    void listAllWithCompanyAndPhoneRedactedStillRefuses() {
        var h = new IntentRetest1124EntryContractTest().harness();
        var guard = com.cretas.aims.service.consent.LlmEgressGuard.standalone();
        ReflectionTestUtils.setField(h.toolDispatch, "llmEgressGuard", guard);
        var model = llm(h);
        stubToolCalls(model, "{\"listAll\":true}");
        var service = filteringService();
        String input = "查询客户：海桐食品有限公司，联系电话：13800138000";
        String sent = guard.texts("test", "F006", "", input).text(1);
        assertThat(sent).contains("[电话").doesNotContain("海桐", "13800138000");
        var result = h.toolDispatch.executeWithTool(tool(service), "F006", IntentExecuteRequest.builder()
                .userInput(input).build(), intent, 42L, "operator", null);
        assertThat(result.getStatus()).isEqualTo("NEED_MORE_INFO");
        verify(model).chatWithTools(anyString(), eq(sent), anyList(), any());
        verifyNoInteractions(service);
    }

    @Test
    void redactedCompanyKeywordRestoresAndFindsCustomer() throws Exception {
        redactedCompanyExtraction(false);
    }

    @Test
    void redactedCompanyListAllRequiresClarification() throws Exception {
        redactedCompanyExtraction(true);
    }

    private void redactedCompanyExtraction(boolean listAll) throws Exception {
        String company = "海桐食品有限公司";
        String input = "查询客户：" + company;
        var guard = com.cretas.aims.service.consent.LlmEgressGuard.standalone();
        var sample = guard.texts("test", "F006", "", input);
        String sent = sample.text(1);
        assertThat(sent).isNotEqualTo(input).doesNotContain(company);
        String token = sent.substring("查询客户：".length());
        var answers = Map.of(sent, listAll ? "{\"listAll\":true}" : mapper.writeValueAsString(Map.of("keyword", token)));
        var h = new IntentRetest1124EntryContractTest().harness();
        ReflectionTestUtils.setField(h.toolDispatch, "llmEgressGuard", guard);
        var llm = llm(h);
        var response = mock(ChatCompletionResponse.class);
        when(llm.chatWithTools(anyString(), anyString(), anyList(), any())).thenAnswer(call -> {
            String actual = call.getArgument(1);
            assertThat(answers).containsKey(actual);
            return response;
        });
        when(llm.hasToolCalls(response)).thenReturn(true);
        when(llm.getFirstToolCall(response)).thenAnswer(call -> ToolCall.of("call", "extract_parameters", answers.get(sent)));
        var service = mock(CustomerService.class);
        when(service.searchCustomersInActorScope(eq("F006"), any())).thenAnswer(call -> {
            String keyword = call.getArgument(1);
            return keyword == null ? rows : keyword.equals(company)
                    ? List.of(CustomerDTO.builder().id("C3").name(company).customerCode("C-3").build()) : List.of();
        });
        var result = h.toolDispatch.executeWithTool(tool(service), "F006", IntentExecuteRequest.builder()
                .userInput(input).build(), intent, 42L, "operator", null);
        if (listAll) {
            assertThat(result.getStatus()).isEqualTo("NEED_MORE_INFO");
            verifyNoInteractions(service);
        } else {
            assertThat(result.getStatus()).isEqualTo("SUCCESS");
            var data = mapper.valueToTree(result.getResultData());
            assertThat(data.path("count").asInt()).isEqualTo(1);
            assertThat(data.toString()).contains(company).doesNotContain("远山");
            verify(service).searchCustomersInActorScope("F006", company);
        }
    }

    private DashScopeClient llm(StreamTurnCollectorEntryParityContractTest.Harness h) {
        return (DashScopeClient) ReflectionTestUtils.getField(h.toolDispatch, "dashScopeClient");
    }

    private void stubToolCalls(DashScopeClient llm, String first, String... rest) {
        var response = mock(ChatCompletionResponse.class);
        when(llm.chatWithTools(anyString(), anyString(), anyList(), any())).thenReturn(response);
        when(llm.hasToolCalls(response)).thenReturn(true);
        ToolCall[] more = java.util.Arrays.stream(rest)
                .map(args -> ToolCall.of("call", "extract_parameters", args)).toArray(ToolCall[]::new);
        when(llm.getFirstToolCall(response)).thenReturn(ToolCall.of("call", "extract_parameters", first), more);
    }

    private CustomerService filteringService() {
        var service = mock(CustomerService.class);
        when(service.searchCustomersInActorScope(eq("F006"), any())).thenAnswer(call -> {
            String keyword = call.getArgument(1);
            return keyword == null ? rows : rows.stream().filter(row -> row.getName().contains(keyword)).toList();
        });
        return service;
    }

    private CustomerSearchTool tool(CustomerService service) {
        var tool = new CustomerSearchTool();
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "customerService", service);
        ReflectionTestUtils.setField(tool, "entityResolver", resolver);
        ReflectionTestUtils.setField(tool, "businessRowScope", CustomerScopeTestFixture.unrestricted());
        return tool;
    }

    private com.fasterxml.jackson.databind.JsonNode run(ToolDispatchService dispatch, CustomerSearchTool tool,
            String input) {
        var result = dispatch.executeWithTool(tool, "F006", IntentExecuteRequest.builder().userInput(input).build(),
                intent, 42L, "operator", null);
        assertThat(result.getStatus()).as(input + " → " + result.getMessage()).isEqualTo("SUCCESS");
        return mapper.valueToTree(result.getResultData());
    }
}

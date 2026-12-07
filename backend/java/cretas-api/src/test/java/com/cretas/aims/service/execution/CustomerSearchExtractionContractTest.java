package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.NamedReadQuery;
import com.cretas.aims.ai.tool.impl.crm.CustomerSearchTool;
import com.cretas.aims.config.NamedReadPhrases;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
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

import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CustomerSearchExtractionContractTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final List<CustomerDTO> rows = List.of(
            CustomerDTO.builder().id("C1").name("海桐").customerCode("C-1").build(),
            CustomerDTO.builder().id("C2").name("远山").customerCode("C-2").build());
    private final FactoryEntityResolver resolver = new FactoryEntityResolver(
            mock(FactoryEntityDirectoryRepository.class), mock(FlywheelMasterDataRepository.class));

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
        var llm = (DashScopeClient) ReflectionTestUtils.getField(h.toolDispatch, "dashScopeClient");
        when(llm.chatWithTools(anyString(), anyString(), anyList(), any())).thenThrow(new IllegalStateException("unavailable"));
        var service = mock(CustomerService.class);
        var tool = new CustomerSearchTool();
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "customerService", service);
        var intent = AIIntentConfig.builder().intentCode("CUSTOMER_SEARCH").intentName("客户查询")
                .intentCategory("CRM").toolName("customer_search").build();
        var result = h.toolDispatch.executeWithTool(tool, "F006", IntentExecuteRequest.builder()
                .userInput("查询新世纪集团客户").build(), intent, 42L, "operator", null);
        assertThat(result.getStatus()).isEqualTo("NEED_MORE_INFO");
        verifyNoInteractions(service);
        verify(llm).chatWithTools(anyString(), anyString(), anyList(), any());
    }

    @Test
    void dispatchExtractsOptionalCustomerNameAndPreservesUnfilteredListing() throws Exception {
        var h = new IntentRetest1124EntryContractTest().harness();
        var llm = (DashScopeClient) ReflectionTestUtils.getField(h.toolDispatch, "dashScopeClient");
        var response = mock(ChatCompletionResponse.class);
        when(llm.chatWithTools(anyString(), anyString(), anyList(), any())).thenReturn(response);
        when(llm.hasToolCalls(response)).thenReturn(true);
        when(llm.getFirstToolCall(response)).thenReturn(
                ToolCall.of("call", "extract_parameters", "{\"keyword\":\"新世纪集团\"}"),
                ToolCall.of("call", "extract_parameters", "{}"),
                ToolCall.of("call", "extract_parameters", "{\"keyword\":\"海桐\"}"));
        var service = mock(CustomerService.class);
        when(service.searchCustomersInActorScope(eq("F006"), any())).thenAnswer(call -> {
            String keyword = call.getArgument(1);
            return keyword == null ? rows : rows.stream().filter(row -> row.getName().contains(keyword)).toList();
        });
        var tool = new CustomerSearchTool();
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "customerService", service);
        ReflectionTestUtils.setField(tool, "entityResolver", resolver);
        ReflectionTestUtils.setField(tool, "businessRowScope", CustomerScopeTestFixture.unrestricted());
        var intent = AIIntentConfig.builder().intentCode("CUSTOMER_SEARCH").intentName("客户查询")
                .intentCategory("CRM").toolName("customer_search").build();

        var missing = run(h.toolDispatch, tool, intent, "查询新世纪集团客户");
        assertThat(missing.path("count").asInt(-1)).isZero();
        assertThat(missing.path("customers").size()).isZero();
        assertThat(missing.path("message").asText()).contains("没有找到匹配");
        assertThat(missing.toString()).doesNotContain("海桐", "远山");

        var all = run(h.toolDispatch, tool, intent, "列出所有客户");
        assertThat(all.path("count").asInt()).isEqualTo(2);
        assertThat(all.toString()).contains("海桐", "远山");
        var found = run(h.toolDispatch, tool, intent, "查询海桐客户");
        assertThat(found.path("count").asInt()).isEqualTo(1);
        assertThat(found.toString()).contains("海桐").doesNotContain("远山");
        verify(llm, times(3)).chatWithTools(anyString(), anyString(), anyList(), any());
    }

    /**
     * 原话已点名客户 (档案目标) 时由工具的按名档案读取负责: 不调大模型抽 keyword, 也不因模型不可用拒答;
     * 阴性对照: 没点名的「查询新世纪集团客户」仍走大模型, 模型不可用时不列客户。
     */
    @Test
    void structuredCustomerNameKeepsArchiveReadAndNeverAsksTheModel() throws Exception {
        var h = new IntentRetest1124EntryContractTest().harness();
        var llm = (DashScopeClient) ReflectionTestUtils.getField(h.toolDispatch, "dashScopeClient");
        when(llm.chatWithTools(anyString(), anyString(), anyList(), any()))
                .thenThrow(new IllegalStateException("unavailable"));
        when(llm.chatWithTools(anyString(), anyString(), anyList()))
                .thenThrow(new IllegalStateException("unavailable"));
        var service = mock(CustomerService.class);
        when(service.searchCustomersInActorScope(eq("F006"), any())).thenReturn(rows);
        var tool = new CustomerSearchTool();
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "customerService", service);
        ReflectionTestUtils.setField(tool, "entityResolver", resolver);
        ReflectionTestUtils.setField(tool, "businessRowScope", CustomerScopeTestFixture.unrestricted());
        var intent = AIIntentConfig.builder().intentCode("CUSTOMER_SEARCH").intentName("客户查询")
                .intentCategory("CRM").toolName("customer_search").build();

        var named = run(h.toolDispatch, tool, intent, "查询客户海桐的档案");
        assertThat(named.toString()).contains("海桐", "C-1").doesNotContain("远山");
        verify(service).searchCustomersInActorScope("F006", null);
        verifyNoInteractions(llm);

        var unnamed = h.toolDispatch.executeWithTool(tool, "F006", IntentExecuteRequest.builder()
                .userInput("查询新世纪集团客户").build(), intent, 42L, "operator", null);
        assertThat(unnamed.getStatus()).isEqualTo("NEED_MORE_INFO");
        verify(llm).chatWithTools(anyString(), anyString(), anyList(), any());
        verifyNoMoreInteractions(service);
    }

    private com.fasterxml.jackson.databind.JsonNode run(ToolDispatchService dispatch, CustomerSearchTool tool,
            AIIntentConfig intent, String input) {
        var result = dispatch.executeWithTool(tool, "F006", IntentExecuteRequest.builder().userInput(input).build(),
                intent, 42L, "operator", null);
        assertThat(result.getStatus()).isEqualTo("SUCCESS");
        return mapper.valueToTree(result.getResultData());
    }
}

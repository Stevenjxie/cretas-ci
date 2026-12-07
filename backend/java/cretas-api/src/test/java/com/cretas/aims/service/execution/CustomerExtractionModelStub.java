package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import java.util.Map;
import java.util.HashMap;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

final class CustomerExtractionModelStub {
    static void allowOriginalText(ToolDispatchService dispatch) {
        var guard = (com.cretas.aims.service.consent.LlmEgressGuard)
                org.springframework.test.util.ReflectionTestUtils.getField(dispatch, "llmEgressGuard");
        var secrecy = mock(com.cretas.aims.service.secrecy.FactorySecrecyConfig.class);
        guard.setFactorySecrecyConfig(secrecy);
        String input = "查询客户蓝桉公司的档案";
        if (!input.equals(guard.texts("test", "F006", "system", input).text(1))) {
            throw new AssertionError("test egress changed the original input");
        }
    }

    static void install(DashScopeClient llm) {
        Map<String, String> answers = Map.ofEntries(
            Map.entry("请问客户海桐的资料", "{\"keyword\":\"海桐\"}"),
            Map.entry("查看客户海桐", "{\"keyword\":\"海桐\"}"),
            Map.entry("查看客户海桐的档案", "{\"keyword\":\"海桐\"}"),
            Map.entry("查看“停用”的客户", "{\"listAll\":true}"),
            Map.entry("查询客户华联，联华的档案", "{\"keyword\":\"华联\"}"),
            Map.entry("查询客户蓝桉公司的档案", "{\"keyword\":\"蓝桉公司\"}"),
            Map.entry("搜索客户名为蓝桉公司", "{\"keyword\":\"蓝桉公司\"}"),
            Map.entry("查询客户资料", "{\"listAll\":true}"),
            Map.entry("查一下客户列表", "{\"listAll\":true}"),
            Map.entry("看看本厂所有客户", "{\"listAll\":true}"),
            Map.entry("看下客户列表", "{\"listAll\":true}"),
            Map.entry("列出本厂所有客户", "{\"listAll\":true}"),
            Map.entry("本厂的客户都有哪些", "{\"listAll\":true}"),
            Map.entry("帮我列一下客户名单", "{\"listAll\":true}"),
            Map.entry("查看本厂所有的客户档案", "{\"listAll\":true}"));
        Map<String, ChatCompletionResponse> responses = new HashMap<>();
        for (String json : new java.util.HashSet<>(answers.values())) {
            var response = mock(ChatCompletionResponse.class);
            when(llm.hasToolCalls(response)).thenReturn(true);
            when(llm.getFirstToolCall(response)).thenReturn(ToolCall.of("call", "extract_parameters", json));
            responses.put(json, response);
        }
        var empty = mock(ChatCompletionResponse.class);
        when(llm.hasToolCalls(empty)).thenReturn(true);
        when(llm.getFirstToolCall(empty)).thenReturn(ToolCall.of("call", "extract_parameters", "{}"));
        org.mockito.stubbing.Answer<ChatCompletionResponse> answer = call -> responses.getOrDefault(answers.get(call.getArgument(1)), empty);
        when(llm.chatWithTools(anyString(), anyString(), anyList())).thenAnswer(answer);
        when(llm.chatWithTools(anyString(), anyString(), anyList(), any())).thenAnswer(answer);
    }
}

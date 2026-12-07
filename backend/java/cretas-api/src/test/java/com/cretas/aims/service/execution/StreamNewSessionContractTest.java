package com.cretas.aims.service.execution;

import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.conversation.ConversationMessage;
import com.cretas.aims.entity.conversation.ConversationMemory;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StreamNewSessionContractTest {
    @Test
    void newStreamIsIsolatedButExplicitOwnedSessionContinues() throws Exception {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(
                StreamTurnCollectorEntryParityContractTest.Entry.STREAM);
        h.useRealSessionServices();
        ReflectionTestUtils.setField(h.memory, "windowSize", 6);
        ReflectionTestUtils.setField(h.memory, "summaryThreshold", 10);
        ReflectionTestUtils.setField(h.memory, "expireMinutes", 60);
        Map<String, ConversationMemory> rows = new HashMap<>();
        when(h.memoryRepository.save(any())).thenAnswer(i -> {
            ConversationMemory row = i.getArgument(0);
            rows.put(row.getSessionId(), row);
            return row;
        });
        when(h.memoryRepository.findBySessionId(anyString())).thenAnswer(i -> Optional.ofNullable(rows.get(i.getArgument(0))));
        when(h.memoryRepository.findLatestActiveByFactoryIdAndUserId(anyString(), anyLong()))
                .thenAnswer(i -> rows.values().stream().filter(row -> row.getUserId().equals(i.getArgument(1))).findFirst());
        h.recognizerAnswers(IntentMatchResult.builder().matchMethod(IntentMatchResult.MatchMethod.NONE)
                .confidence(0.0).questionType(QuestionType.OPERATIONAL_COMMAND).build());
        h.chatReplies("ok");
        h.build();
        ReflectionTestUtils.setField(h.sse, "recognitionHistoryResolver", new RecognitionHistoryResolver(h.memory));
        var tasks = spy(new ConversationTaskStateService(h.sessionRepository));
        tasks.setEnabled(true);
        tasks.setConversationMemoryService(h.memory);
        ReflectionTestUtils.setField(h.sse, "taskStateService", tasks);

        var first = IntentExecuteRequest.builder().userInput("查询火星牛肉的原料批次").build();
        h.send(first);
        String a = first.getSessionId();
        assertThat(a).isNotBlank();
        assertThat(mockingDetails(h.sse).getInvocations().stream().anyMatch(i ->
                "sendSseEvent".equals(i.getMethod().getName()) && "start".equals(i.getArgument(1))
                        && a.equals(((Map<?, ?>) i.getArgument(2)).get("sessionId")))).isTrue();
        h.memory.addMessage(a, ConversationMessage.user("查询火星牛肉的原料批次"));
        var answer = ConversationMessage.assistant("查询完成");
        answer.setMetadata(Map.of("readQuery", Map.of("intentCode", "MATERIAL_BATCH_QUERY", "toolName", "material_batch_query",
                "params", Map.of("materialName", "火星牛肉"))));
        h.memory.addMessage(a, answer);
        assertThat(tasks.summary("F006", 1707L, a).toString()).contains("materialName=已填");

        clearInvocations(h.sse, tasks);
        var fresh = IntentExecuteRequest.builder().userInput("查询原料批次").build();
        h.send(fresh);
        assertThat(fresh.getSessionId()).isNotBlank().isNotEqualTo(a);
        assertThat(fresh.getRecognitionHistory()).isEmpty();
        assertThat(tasks.summary("F006", 1707L, fresh.getSessionId()).toString()).doesNotContain("materialName");
        verify(tasks, atLeastOnce()).summary("F006", 1707L, fresh.getSessionId());

        clearInvocations(h.sse, tasks);
        var continued = IntentExecuteRequest.builder().userInput("查询原料批次").sessionId(a).build();
        h.send(continued);
        assertThat(continued.getSessionId()).isEqualTo(a);
        assertThat(continued.getRecognitionHistory().toString()).contains("火星牛肉");
        verify(tasks, atLeastOnce()).summary("F006", 1707L, a);
        assertThat(tasks.summary("F006", 1707L, a).toString()).contains("materialName=已填");

        clearInvocations(h.sse);
        rows.put("other", ConversationMemory.builder().sessionId("other").factoryId("F006").userId(9999L).build());
        var other = IntentExecuteRequest.builder().userInput("查询原料批次").sessionId("other").build();
        assertThat(h.send(other).getStatus()).isEqualTo("SESSION_OWNERSHIP_DENIED");
        assertThat(rows.get("other").getUserId()).isEqualTo(9999L);
    }
    @Test
    void newSessionStillReachesPermissionDenial() throws Exception {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(
                StreamTurnCollectorEntryParityContractTest.Entry.STREAM);
        h.useRealSessionServices();
        ReflectionTestUtils.setField(h.memory, "windowSize", 6);
        ReflectionTestUtils.setField(h.memory, "summaryThreshold", 10);
        ReflectionTestUtils.setField(h.memory, "expireMinutes", 60);
        when(h.memoryRepository.findBySessionId(anyString())).thenReturn(Optional.empty());
        when(h.memoryRepository.save(any())).thenAnswer(i -> i.getArgument(0));
        when(h.permissionGate.check(eq(h.readIntent), anyLong(), anyString()))
                .thenReturn(IntentPermissionGate.PermissionCheck.denied("dashboard:read"));
        h.recognizerAnswers(IntentMatchResult.builder().bestMatch(h.readIntent)
                .matchMethod(IntentMatchResult.MatchMethod.SEMANTIC).confidence(0.99)
                .requiresConfirmation(false).questionType(QuestionType.OPERATIONAL_COMMAND).build());
        var response = h.send(IntentExecuteRequest.builder().userInput("查看经营概况").build());
        assertThat(response.getStatus()).isEqualTo("NO_PERMISSION");
        assertThat(response.getMessage()).contains("你没有查看此数据的权限");
    }

}

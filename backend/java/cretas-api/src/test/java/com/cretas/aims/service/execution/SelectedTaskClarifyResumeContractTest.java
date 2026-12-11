package com.cretas.aims.service.execution;

import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.service.intent.RoleAwareIntentRepicker;
import com.cretas.aims.entity.conversation.ConversationSession;

import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SelectedTaskClarifyResumeContractTest {
    @ParameterizedTest
    @CsvSource({"EXECUTE,positive", "STREAM,positive", "EXECUTE,different", "STREAM,different",
        "EXECUTE,value", "STREAM,value", "EXECUTE,denied", "STREAM,denied",
        "EXECUTE,multi", "STREAM,multi", "EXECUTE,repick", "STREAM,repick",
        "EXECUTE,multiread", "STREAM,multiread", "EXECUTE,multireadTaskFirst", "STREAM,multireadTaskFirst"})
    void clarifyWithSuspendedTask(StreamTurnCollectorEntryParityContractTest.Entry entry, String scenario) throws Exception {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(entry);
        h.role = "denied".equals(scenario) ? "viewer" : "operator";
        var complete = h.configService.getIntentByCode("F006", "WORK_PROCESS_TASK_COMPLETE").orElseThrow();
        var top = "different".equals(scenario)
                ? h.intent("PROCESS_TASK_QUERY", "工序查询", "process_task_query",
                    com.cretas.aims.ai.tool.ToolExecutor.AccessMode.READ) : complete;
        when(h.permissionGate.check(any(), eq(1707L), eq(h.role)))
                .thenReturn("denied".equals(scenario)
                        ? IntentPermissionGate.PermissionCheck.denied("production:read_write")
                        : IntentPermissionGate.PermissionCheck.allowed());
        var session = ConversationSession.createForParameterCollection("F006", 1707L,
                "WORK_PROCESS_TASK_COMPLETE", List.of(), "请提供任务");
        session.setSessionId("slot-1");
        session.setCollectedParameters(Map.of("actualQuantity", "100"));
        session.suspend(LocalDateTime.now());
        when(h.sessionRepository.findSuspendedByFactoryAndUser("F006", 1707L))
                .thenAnswer(inv -> session.getStatus() == ConversationSession.SessionStatus.SUSPENDED
                        ? List.of(session) : List.of());
        when(h.sessionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        var admission = mock(WriteConversationAdmission.class);
        var state = new ConversationTaskStateService(h.sessionRepository);
        state.setEnabled(true);
        ReflectionTestUtils.setField(state, "writeConversationAdmission", admission);
        String candidate = top.getIntentCode();
        var match = IntentMatchResult.builder().bestMatch(top).confidence(0.8)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).requiresConfirmation(true)
                .questionType(QuestionType.OPERATIONAL_COMMAND)
                .isMultiIntent("multi".equals(scenario) || scenario.startsWith("multiread"))
                // WEIMEI-ASK-1212 × SUSPEND-RESUME: 多项只读请求没合并 ⇒ 回到改动前按钮, 候选首位恰是挂起任务也不恢复
                .additionalIntents(scenario.startsWith("multiread")
                        ? List.of(IntentMatchResult.IntentMatch.builder().intentCode("REPORT_INVENTORY")
                            .intentName("REPORT_INVENTORY").confidence(0.8).executionOrder(2).build())
                        : null)
                .timingMs("repick".equals(scenario) ? Map.of(RoleAwareIntentRepicker.REPICK_MARKER, 1L)
                        : scenario.startsWith("multiread") ? Map.of(MultiReadAnswerService.MARKER, 1L, "multiRead", 1L) : Map.of())
                // multiread: 候选首位是「继续上一件事」、紧跟挂起任务 —— 正是去掉 !multiReadDeclined 时恢复会接手的形状
                // multireadTaskFirst (B687): 挂起任务排第一、「继续」第二 —— B687 放宽后恢复也会接手的另一种先后
                .topCandidates("multireadTaskFirst".equals(scenario)
                        ? List.of(IntentMatchResult.CandidateIntent.builder().intentCode(candidate).confidence(0.8).build(),
                            IntentMatchResult.CandidateIntent.builder().intentCode("CONTEXT_CONTINUE").confidence(0.25).build(),
                            IntentMatchResult.CandidateIntent.builder().intentCode("REPORT_INVENTORY").confidence(0.6).build())
                        : scenario.startsWith("multiread")
                        ? List.of(IntentMatchResult.CandidateIntent.builder().intentCode("CONTEXT_CONTINUE").confidence(0.25).build(),
                            IntentMatchResult.CandidateIntent.builder().intentCode(candidate).confidence(0.8).build(),
                            IntentMatchResult.CandidateIntent.builder().intentCode("REPORT_INVENTORY").confidence(0.6).build())
                        : List.of(IntentMatchResult.CandidateIntent.builder().intentCode(candidate).confidence(0.8).build(),
                            IntentMatchResult.CandidateIntent.builder().intentCode("REPORT_INVENTORY").confidence(0.6).build()))
                .build();
        h.recognizerAnswers(match);
        h.build();
        ReflectionTestUtils.setField(h.sse, "taskStateService", state);
        String input = "value".equals(scenario) ? "继续报工 产量200" : "继续报工";
        var response = h.send(IntentExecuteRequest.builder().userInput(input).mode("OPERATE")
                .context("value".equals(scenario) ? Map.of("actualQuantity", 200) : Map.of()).build());
        if ("positive".equals(scenario)) {
            assertThat(response.getIntentCode()).isEqualTo("WORK_PROCESS_TASK_COMPLETE");
            assertThat(response.getStatus()).isEqualTo("NEED_MORE_INFO");
            assertThat(response.getMessage()).contains("回到刚才").doesNotContain("上次您查询的是", "actualQuantity", "taskId");
            assertThat(session.getStatus()).isEqualTo(ConversationSession.SessionStatus.ACTIVE);
            assertThat(session.getCollectedParameters()).containsEntry("actualQuantity", "100");
        } else {
            if ("denied".equals(scenario)) assertThat(response.getStatus()).isEqualTo("NO_PERMISSION");
            if ("different".equals(scenario) || "value".equals(scenario) || scenario.startsWith("multiread"))
                assertThat(response.getStatus()).isEqualTo("NEED_CLARIFICATION");
            assertThat(session.getStatus()).isEqualTo(ConversationSession.SessionStatus.SUSPENDED);
            assertThat(response.getMessage()).doesNotContain("回到刚才");
        }
        verify(h.toolDispatch, never()).executeWithTool(any(), anyString(), any(), any(), any(), any(), any());
    }
}

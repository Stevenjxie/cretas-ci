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

    /**
     * CONTINUE-RESUME-1215: 模型直接选中「继续上一件事」(不是「请选择」)。12-15 线上: Luna 超时后退路给
     * [CONTEXT_CONTINUE 0.74, WORK_PROCESS_TASK_COMPLETE 0.26] 并执行, 「继续报工」得到「上次您查询的是」。
     * next = 紧跟着的就是栈顶挂起任务 ⇒ 回到那个任务; other = 中间隔着别的事; alone = 只有继续; none = 没有挂起任务;
     * value = 带了新值; denied = 没有写权限。后五种都不恢复。
     */
    @ParameterizedTest
    @CsvSource({"EXECUTE,next", "STREAM,next", "STREAM,question", "STREAM,direct", "EXECUTE,other", "STREAM,other", "EXECUTE,alone", "STREAM,alone",
        "EXECUTE,none", "STREAM,none", "EXECUTE,value", "STREAM,value", "EXECUTE,denied", "STREAM,denied"})
    void continuationSelectedWithSuspendedTask(StreamTurnCollectorEntryParityContractTest.Entry entry, String scenario)
            throws Exception {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(entry);
        h.role = "denied".equals(scenario) ? "viewer" : "operator";
        h.configService.getIntentByCode("F006", "WORK_PROCESS_TASK_COMPLETE").orElseThrow();
        var keepGoing = h.intent("CONTEXT_CONTINUE", "继续上一件事", "context_continue",
                com.cretas.aims.ai.tool.ToolExecutor.AccessMode.READ);
        when(h.permissionGate.check(any(), eq(1707L), eq(h.role)))
                .thenAnswer(inv -> "denied".equals(scenario)
                        && "WORK_PROCESS_TASK_COMPLETE".equals(
                            ((com.cretas.aims.entity.config.AIIntentConfig) inv.getArgument(0)).getIntentCode())
                        ? IntentPermissionGate.PermissionCheck.denied("production:read_write")
                        : IntentPermissionGate.PermissionCheck.allowed());
        var session = ConversationSession.createForParameterCollection("F006", 1707L,
                "WORK_PROCESS_TASK_COMPLETE", List.of(), "请提供任务");
        session.setSessionId("slot-1");
        session.setCollectedParameters(Map.of("actualQuantity", "100"));
        session.suspend(LocalDateTime.now());
        when(h.sessionRepository.findSuspendedByFactoryAndUser("F006", 1707L))
                .thenAnswer(inv -> !"none".equals(scenario)
                        && session.getStatus() == ConversationSession.SessionStatus.SUSPENDED
                        ? List.of(session) : List.of());
        when(h.sessionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        var state = new ConversationTaskStateService(h.sessionRepository);
        state.setEnabled(true);
        ReflectionTestUtils.setField(state, "writeConversationAdmission", mock(WriteConversationAdmission.class));
        var go = IntentMatchResult.CandidateIntent.builder().intentCode("CONTEXT_CONTINUE").confidence(0.74).build();
        var task = IntentMatchResult.CandidateIntent.builder().intentCode("WORK_PROCESS_TASK_COMPLETE").confidence(0.26).build();
        var report = IntentMatchResult.CandidateIntent.builder().intentCode("REPORT_INVENTORY").confidence(0.3).build();
        boolean direct = "direct".equals(scenario);
        boolean question = direct || "question".equals(scenario);
        var match = IntentMatchResult.builder().bestMatch(direct
                ? h.configService.getIntentByCode("F006", task.getIntentCode()).orElseThrow() : keepGoing)
                .confidence(0.74).clarificationQuestion(question ? "Continue?" : null)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).requiresConfirmation(false)
                .questionType(QuestionType.OPERATIONAL_COMMAND)
                .topCandidates("other".equals(scenario) ? List.of(go, report, task)
                        : "alone".equals(scenario) ? List.of(go) : List.of(go, task))
                .build();
        h.recognizerAnswers(match);
        h.build();
        ReflectionTestUtils.setField(h.sse, "taskStateService", state);
        String input = "value".equals(scenario) ? "继续报工 产量200" : "继续报工";
        var response = h.send(IntentExecuteRequest.builder().userInput(input).mode("OPERATE")
                .context("value".equals(scenario) ? Map.of("actualQuantity", 200) : Map.of()).build());
        if (question || "next".equals(scenario)) {
            assertThat(response.getIntentCode()).isEqualTo("WORK_PROCESS_TASK_COMPLETE");
            assertThat(response.getStatus()).isEqualTo("NEED_MORE_INFO");
            assertThat(response.getMessage()).contains("回到刚才").doesNotContain("上次您查询的是", "actualQuantity", "taskId");
            assertThat(session.getStatus()).isEqualTo(ConversationSession.SessionStatus.ACTIVE);
            assertThat(session.getCollectedParameters()).containsEntry("actualQuantity", "100");
            verify(h.toolDispatch, never()).executeWithTool(any(), anyString(), any(), any(), any(), any(), any());
        } else {
            assertThat(session.getStatus()).isEqualTo(ConversationSession.SessionStatus.SUSPENDED);
            assertThat(String.valueOf(response.getMessage())).doesNotContain("回到刚才");
            if ("denied".equals(scenario)) assertThat(response.getStatus()).isEqualTo("NO_PERMISSION");
            if ("value".equals(scenario)) assertThat(response.getStatus()).isEqualTo("NEED_CLARIFICATION");
            if (List.of("other", "alone", "none").contains(scenario)) {
                // 没有「紧跟着就是挂起任务」的依据 ⇒ 与改动前一样, 照模型选的「继续上一件事」办
                assertThat(response.getIntentCode()).isEqualTo("CONTEXT_CONTINUE");
            }
        }
    }

    /**
     * CONTINUE-RESUME-1215 复审 P2: 模型排在最前的那件事是<b>更早</b>挂起的任务 (第 2 层), 不是栈顶 ⇒ 不恢复, 照旧出选项。
     * 带 fallbackWriteHeld=1 时 mayResumeSelectedTask 只要求「对得上任意一层挂起任务」, 所以这条只由
     * clarificationChoosingSuspendedTask 里「排在最前的那件事 == 栈顶挂起任务」那一行守着。
     */
    @ParameterizedTest
    @CsvSource({"EXECUTE", "STREAM"})
    void heldWriteLeadingAnOlderSuspendedTaskAsksInsteadOfResuming(StreamTurnCollectorEntryParityContractTest.Entry entry)
            throws Exception {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(entry);
        h.role = "operator";
        h.configService.getIntentByCode("F006", "WORK_PROCESS_TASK_COMPLETE").orElseThrow();
        h.intent("WORK_PROCESS_TASK_START", "开始工序", "work_process_task_start",
                com.cretas.aims.ai.tool.ToolExecutor.AccessMode.WRITE);
        h.intent("CONTEXT_CONTINUE", "继续上一件事", "context_continue",
                com.cretas.aims.ai.tool.ToolExecutor.AccessMode.READ);
        when(h.permissionGate.check(any(), eq(1707L), eq(h.role)))
                .thenReturn(IntentPermissionGate.PermissionCheck.allowed());
        var older = ConversationSession.createForParameterCollection("F006", 1707L,
                "WORK_PROCESS_TASK_COMPLETE", List.of(), "请提供任务");
        older.setSessionId("slot-older");
        older.setCollectedParameters(Map.of("actualQuantity", "100"));
        older.suspend(LocalDateTime.now().minusMinutes(5));
        var top = ConversationSession.createForParameterCollection("F006", 1707L,
                "WORK_PROCESS_TASK_START", List.of(), "请提供任务");
        top.setSessionId("slot-top");
        top.suspend(LocalDateTime.now());
        when(h.sessionRepository.findSuspendedByFactoryAndUser("F006", 1707L)).thenAnswer(inv ->
                java.util.stream.Stream.of(top, older)
                        .filter(s -> s.getStatus() == ConversationSession.SessionStatus.SUSPENDED).toList());
        when(h.sessionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        var state = new ConversationTaskStateService(h.sessionRepository);
        state.setEnabled(true);
        ReflectionTestUtils.setField(state, "writeConversationAdmission", mock(WriteConversationAdmission.class));
        var match = IntentMatchResult.builder().confidence(0.0)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).requiresConfirmation(true)
                .questionType(QuestionType.OPERATIONAL_COMMAND)
                .timingMs(Map.of("fallbackWriteHeld", 1L))
                .topCandidates(List.of(
                        IntentMatchResult.CandidateIntent.builder().intentCode("CONTEXT_CONTINUE").confidence(0.3).build(),
                        IntentMatchResult.CandidateIntent.builder().intentCode("WORK_PROCESS_TASK_COMPLETE").confidence(0.25).build(),
                        IntentMatchResult.CandidateIntent.builder().intentCode("WORK_PROCESS_TASK_START").confidence(0.1).build()))
                .build();
        h.recognizerAnswers(match);
        h.build();
        ReflectionTestUtils.setField(h.sse, "taskStateService", state);
        var response = h.send(IntentExecuteRequest.builder().userInput("继续报工").mode("OPERATE").context(Map.of()).build());
        assertThat(response.getStatus()).isEqualTo("NEED_CLARIFICATION");
        assertThat(String.valueOf(response.getMessage())).doesNotContain("回到刚才");
        assertThat(older.getStatus()).isEqualTo(ConversationSession.SessionStatus.SUSPENDED);
        assertThat(top.getStatus()).isEqualTo(ConversationSession.SessionStatus.SUSPENDED);
        verify(h.toolDispatch, never()).executeWithTool(any(), anyString(), any(), any(), any(), any(), any());
    }

    /**
     * RESUME-NEAR-TIE-1215: Luna 自己答、标了 lunaWriteWeak + lunaWriteNearTie 的「请选择」。
     * replay = 12-15 02:11 线上原数 (完成工序 0.26 / 用户没权限的周转筐报损 0.22 / 继续 0.08 / 摘要 0.07 / 开始工序 0.04,
     * 一个挂起任务) ⇒ 回到挂起的完成工序; noContinue = B540 钉住的 0.39 对 0.36、没有继续类选项 ⇒ 照旧出选项;
     * otherLeading = 有继续类选项但排在最前的不是挂起任务 ⇒ 出选项; value = 原数但带了新值 ⇒ 出选项;
     * zeroContinue = 原数但继续类选项是 0 分 ⇒ 出选项;
     * denied = 原数但没有写权限 ⇒ 不恢复; olderBest = 模型选中的是更早挂起的那个任务 (栈顶是另一个), 有继续类选项 ⇒ 出选项。
     */
    @ParameterizedTest
    @CsvSource({"EXECUTE,replay", "STREAM,replay", "EXECUTE,noContinue", "STREAM,noContinue",
        "EXECUTE,otherLeading", "STREAM,otherLeading", "EXECUTE,value", "STREAM,value",
        "EXECUTE,denied", "STREAM,denied", "EXECUTE,olderBest", "STREAM,olderBest",
        "EXECUTE,zeroContinue", "STREAM,zeroContinue"})
    void nearTieWithSuspendedTask(StreamTurnCollectorEntryParityContractTest.Entry entry, String scenario) throws Exception {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(entry);
        h.role = "denied".equals(scenario) ? "viewer" : "operator";
        var complete = h.configService.getIntentByCode("F006", "WORK_PROCESS_TASK_COMPLETE").orElseThrow();
        h.intent("WORK_PROCESS_TASK_START", "开始工序", "work_process_task_start",
                com.cretas.aims.ai.tool.ToolExecutor.AccessMode.WRITE);
        h.intent("PROCESS_TASK_QUERY", "工序查询", "process_task_query", com.cretas.aims.ai.tool.ToolExecutor.AccessMode.READ);
        h.intent("CONTEXT_CONTINUE", "继续上一件事", "context_continue", com.cretas.aims.ai.tool.ToolExecutor.AccessMode.READ);
        when(h.permissionGate.check(any(), eq(1707L), eq(h.role)))
                .thenReturn("denied".equals(scenario)
                        ? IntentPermissionGate.PermissionCheck.denied("production:read_write")
                        : IntentPermissionGate.PermissionCheck.allowed());
        var session = ConversationSession.createForParameterCollection("F006", 1707L,
                "WORK_PROCESS_TASK_COMPLETE", List.of(), "请提供任务");
        session.setSessionId("slot-1");
        session.setCollectedParameters(Map.of("actualQuantity", "100"));
        session.suspend(LocalDateTime.now().minusMinutes(5));
        var newer = ConversationSession.createForParameterCollection("F006", 1707L,
                "WORK_PROCESS_TASK_START", List.of(), "请提供任务");
        newer.setSessionId("slot-newer");
        newer.suspend(LocalDateTime.now());
        when(h.sessionRepository.findSuspendedByFactoryAndUser("F006", 1707L))
                .thenAnswer(inv -> java.util.stream.Stream.of(newer, session)
                        .filter(s -> s != newer || "olderBest".equals(scenario))
                        .filter(s -> s.getStatus() == ConversationSession.SessionStatus.SUSPENDED).toList());
        when(h.sessionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        var state = new ConversationTaskStateService(h.sessionRepository);
        state.setEnabled(true);
        ReflectionTestUtils.setField(state, "writeConversationAdmission", mock(WriteConversationAdmission.class));
        java.util.function.BiFunction<String, Double, IntentMatchResult.CandidateIntent> c =
                (code, p) -> IntentMatchResult.CandidateIntent.builder().intentCode(code).confidence(p).build();
        var candidates = "noContinue".equals(scenario)
                ? List.of(c.apply("WORK_PROCESS_TASK_COMPLETE", 0.39), c.apply("PROCESS_TASK_QUERY", 0.36))
                : "olderBest".equals(scenario)
                ? List.of(c.apply("WORK_PROCESS_TASK_COMPLETE", 0.39), c.apply("CONTEXT_CONTINUE", 0.1),
                    c.apply("WORK_PROCESS_TASK_START", 0.05))
                : "otherLeading".equals(scenario)
                ? List.of(c.apply("PROCESS_TASK_QUERY", 0.39), c.apply("WORK_PROCESS_TASK_COMPLETE", 0.36),
                    c.apply("CONTEXT_CONTINUE", 0.1))
                : List.of(c.apply("WORK_PROCESS_TASK_COMPLETE", 0.26), c.apply("REUSABLE_CONTAINER_LOSS", 0.22),
                    c.apply("CONTEXT_CONTINUE", "zeroContinue".equals(scenario) ? 0.0 : 0.08),
                    c.apply("PROCESS_TASK_SUMMARY", 0.07),
                    c.apply("WORK_PROCESS_TASK_START", 0.04));
        var builder = IntentMatchResult.builder().confidence(0.0)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).requiresConfirmation(true)
                .questionType(QuestionType.OPERATIONAL_COMMAND)
                .timingMs(Map.of("lunaWriteWeak", 1L, "lunaWriteNearTie", 1L, "decisionClarify", 1L))
                .topCandidates(candidates);
        // olderBest: 模型已选中 (带着 lunaWriteWeak 的写目标), 走「选中后恢复」那条入口
        var match = ("olderBest".equals(scenario) ? builder.bestMatch(complete).confidence(0.39) : builder).build();
        h.recognizerAnswers(match);
        h.build();
        ReflectionTestUtils.setField(h.sse, "taskStateService", state);
        String input = "value".equals(scenario) ? "继续报工 产量200" : "继续报工";
        var response = h.send(IntentExecuteRequest.builder().userInput(input).mode("OPERATE")
                .context("value".equals(scenario) ? Map.of("actualQuantity", 200) : Map.of()).build());
        if ("replay".equals(scenario)) {
            assertThat(response.getIntentCode()).isEqualTo("WORK_PROCESS_TASK_COMPLETE");
            assertThat(response.getStatus()).isEqualTo("NEED_MORE_INFO");
            assertThat(response.getMessage()).contains("回到刚才").doesNotContain("上次您查询的是", "actualQuantity", "taskId");
            assertThat(session.getStatus()).isEqualTo(ConversationSession.SessionStatus.ACTIVE);
            assertThat(session.getCollectedParameters()).containsEntry("actualQuantity", "100");
        } else {
            assertThat(response.getStatus()).isEqualTo("denied".equals(scenario) ? "NO_PERMISSION" : "NEED_CLARIFICATION");
            assertThat(String.valueOf(response.getMessage())).doesNotContain("回到刚才");
            assertThat(session.getStatus()).isEqualTo(ConversationSession.SessionStatus.SUSPENDED);
        }
        verify(h.toolDispatch, never()).executeWithTool(any(), anyString(), any(), any(), any(), any(), any());
    }
}

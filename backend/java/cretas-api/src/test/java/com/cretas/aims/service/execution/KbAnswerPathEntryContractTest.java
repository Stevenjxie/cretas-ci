package com.cretas.aims.service.execution;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cretas.aims.ai.kbanswer.KbAnswerClient;
import com.cretas.aims.ai.kbanswer.KbAnswerMode;
import com.cretas.aims.ai.kbanswer.KbAnswerPath;
import com.cretas.aims.ai.kbanswer.KbAnswerSwitch;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.service.execution.ChatNoFabricatedNumbersEntryContractTest.Entry;
import com.cretas.aims.service.execution.ChatNoFabricatedNumbersEntryContractTest.Harness;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ⑥ 通用问答 -> 大模型 + 知识库检索: 开关三态跑在产品真实入口上
 * (普通入口 = StreamTurnCollector 门面, 流式入口 = executeStreamAsync, 两者最后都进同一段通用问答流式回复)。
 *
 * <p>真的: 两个入口类、真实 {@link KbAnswerPath} + {@link KbAnswerSwitch}、真实识别后的分流 (决策层判成咨询)。
 * 桩: 识别层结果、旧路径聊天模型、Python 知识库问答 HTTP 客户端 (真实检索 / 引用校验见 Python 的
 * test_kb_answer_service.py)。
 */
@DisplayName("通用问答新路径: ai.llm-path.kb off / shadow / on 三态 + 失败拒答")
class KbAnswerPathEntryContractTest {

    private static final String INPUT = "一级召回多久内要启动";
    private static final String LEGACY = "一般建议尽快启动召回，具体时限以法规为准。";
    private static final String NEW_ANSWER = "一级召回应在知悉风险后24小时内启动、10日内完成[101]。\n依据：[101]《食品召回管理办法 - 三级召回制度》";

    private static KbAnswerClient.Result newResult() {
        return new KbAnswerClient.Result(NEW_ANSWER, true, true,
                List.of(Map.of("id", 101, "title", "食品召回管理办法 - 三级召回制度", "source", "总局令122号")),
                "ok", "mac-mini", "qwen3.8:27b", 321, 45, 12, 900, 950);
    }

    private static KbAnswerPath path(KbAnswerClient client, String mode, String configFile) {
        return new KbAnswerPath(new KbAnswerSwitch(mode, configFile), client, new ObjectMapper());
    }

    private static Harness harness(Entry entry, KbAnswerPath path) {
        Harness h = new Harness(entry);
        h.kbAnswerPath = path;
        // 前提 (读数来源: 真实短语表 / 业务问法判定): 这句不是任何固定意图
        assertThat(h.knowledgeBase.matchPhrase(INPUT, "FACTORY")).as("前提: 短语表没有").isEmpty();
        // 决策层判成咨询 (requestPurposeConsultation=1); 这里只测判定之后按开关分流, 不加句子规则
        h.recognizerAnswers(IntentMatchResult.builder().userInput(INPUT)
                .matchMethod(IntentMatchResult.MatchMethod.NONE).confidence(0.0)
                .questionType(QuestionType.GENERAL_QUESTION)
                .timingMs(Map.of("requestPurposeConsultation", 1L)).build());
        h.chatReplies(LEGACY);
        return h;
    }

    private static ListAppender<ILoggingEvent> captureLog() {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        ((Logger) LoggerFactory.getLogger(KbAnswerPath.class)).addAppender(appender);
        return appender;
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("off: 只走旧路径, 知识库问答一次都不调 (阳性对照: 旧聊天模型被调了 1 次)")
    void offUsesLegacyOnly(Entry entry) throws Exception {
        KbAnswerClient client = mock(KbAnswerClient.class);
        Harness h = harness(entry, path(client, "off", ""));

        IntentExecuteResponse shown = h.send(INPUT);

        assertThat(h.chatCalls()).as("阳性对照: 旧路径真的跑了").isEqualTo(1);
        assertThat(shown.getFormattedText()).isEqualTo(LEGACY);
        verify(client, after(300).never()).ask(anyString(), anyLong(), anyString(), anyString());
        verify(client, never()).askShadow(anyString(), anyLong(), anyString(), anyString());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("shadow: 用户只看旧答案; 新答案、引用、是否命中、模型、token、耗时落日志")
    void shadowShowsLegacyAndLogsTheDifference(Entry entry) throws Exception {
        ListAppender<ILoggingEvent> log = captureLog();
        KbAnswerClient client = mock(KbAnswerClient.class);
        when(client.askShadow(anyString(), anyLong(), anyString(), anyString())).thenReturn(newResult());
        Harness h = harness(entry, path(client, "shadow", ""));

        IntentExecuteResponse shown = h.send(INPUT);

        assertThat(shown.getFormattedText()).as("用户看到的是旧答案").isEqualTo(LEGACY);
        assertThat(h.chatCalls()).isEqualTo(1);
        verify(client, timeout(3000).times(1)).askShadow(anyString(), anyLong(), anyString(), anyString());
        List<String> lines = awaitShadowLine(log);
        assertThat(lines).hasSize(1);
        // 旧答案取自 lastStreamedResult (生产 writeSseEvent 写入); 流式 harness 把 sendSseEvent 桩掉了, 该入口读不到旧答案
        if (entry == Entry.ORDINARY) assertThat(lines.get(0)).contains("\"legacyAnswer\":\"" + LEGACY);
        assertThat(lines.get(0)).contains("\"outcome\":\"ok\"", "\"legacyAnswer\"",
                "24小时内启动", "\"hit\":true", "\"grounded\":true", "\"id\":101", "食品召回管理办法 - 三级召回制度",
                "\"model\":\"qwen3.8:27b\"", "\"inputTokens\":321", "\"outputTokens\":45", "\"elapsedMs\"");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("shadow 没抢到本地模型 / 被真实请求取消: 用户照常看旧答案, 日志记 skipped_busy / preempted")
    void shadowThatYieldsIsLoggedAndNeverAffectsTheUser(Entry entry) throws Exception {
        for (String outcome : new String[] {"skipped_busy", "preempted"}) {
            ListAppender<ILoggingEvent> log = captureLog();
            KbAnswerClient client = mock(KbAnswerClient.class);
            when(client.askShadow(anyString(), anyLong(), anyString(), anyString()))
                    .thenThrow(new KbAnswerClient.ShadowNotRun(outcome));
            Harness h = harness(entry, path(client, "shadow", ""));

            IntentExecuteResponse shown = h.send(INPUT);

            assertThat(shown.getFormattedText()).isEqualTo(LEGACY);
            List<String> lines = awaitShadowLine(log);
            assertThat(lines).hasSize(1);
            assertThat(lines.get(0)).contains("\"outcome\":\"" + outcome + "\"");
        }
    }

    @org.junit.jupiter.api.Test
    @DisplayName("影子日志里的旧答案截断到 500 字")
    void shadowLogTruncatesTheLegacyAnswerTo500Chars() throws Exception {
        ListAppender<ILoggingEvent> log = captureLog();
        KbAnswerClient client = mock(KbAnswerClient.class);
        when(client.askShadow(anyString(), anyLong(), anyString(), anyString())).thenReturn(newResult());
        Harness h = harness(Entry.ORDINARY, path(client, "shadow", ""));
        String longLegacy = "旧".repeat(900);
        h.chatReplies(longLegacy);

        h.send(INPUT);

        List<String> lines = awaitShadowLine(log);
        assertThat(lines).hasSize(1);
        String line = lines.get(0);
        assertThat(line).as("阳性对照: 旧答案进了日志").contains("\"legacyAnswer\":\"" + "旧".repeat(500) + "\"");
        assertThat(line).doesNotContain("旧".repeat(501));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("on: 用户看到新答案 (带引用), 旧聊天模型一次都不调")
    void onShowsTheNewAnswer(Entry entry) throws Exception {
        KbAnswerClient client = mock(KbAnswerClient.class);
        when(client.ask(anyString(), anyLong(), anyString(), anyString())).thenReturn(newResult());
        Harness h = harness(entry, path(client, "on", ""));

        IntentExecuteResponse shown = h.send(INPUT);

        verify(client, times(1)).ask(anyString(), anyLong(), anyString(), anyString());
        assertThat(shown.getFormattedText()).isEqualTo(NEW_ANSWER).contains("[101]", "24小时");
        assertThat(h.chatCalls()).as("新路径成功, 旧路径没跑").isZero();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("on 但新路径出错/超时: 无法确认，不回旧路径")
    void onRefusesWhenNewPathFails(Entry entry) throws Exception {
        KbAnswerClient client = mock(KbAnswerClient.class);
        when(client.ask(anyString(), anyLong(), anyString(), anyString()))
                .thenThrow(new java.net.SocketTimeoutException("timeout"));
        Harness h = harness(entry, path(client, "on", ""));
        h.chatReplies("122号令可能是笔误，原总局令第12号，72小时");

        IntentExecuteResponse shown = h.send(INPUT);

        verify(client, times(1)).ask(anyString(), anyLong(), anyString(), anyString());
        assertThat(shown.getFormattedText()).contains("无法确认").doesNotContain("72小时", "第12号", "笔误");
        assertThat(h.chatCalls()).isZero();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("按工厂按入口覆盖 + 热更新: 改文件不重启, 同一进程里 off -> on 立即生效")
    void perFactoryEntryOverrideIsHotReloaded(Entry entry, @TempDir Path dir) throws Exception {
        Path file = dir.resolve("llm-path.json");
        String entryName = entry == Entry.SSE ? "stream" : "execute";
        String other = entry == Entry.SSE ? "execute" : "stream";
        write(file, "{\"kb\":{\"default\":\"off\"}}");
        KbAnswerClient client = mock(KbAnswerClient.class);
        when(client.ask(anyString(), anyLong(), anyString(), anyString())).thenReturn(newResult());
        KbAnswerPath path = path(client, "shadow", file.toString());
        assertThat(path.mode("F006", entryName)).isEqualTo(KbAnswerMode.OFF);

        Harness off = harness(entry, path);
        assertThat(off.send(INPUT).getFormattedText()).isEqualTo(LEGACY);

        // 只开 F006 的本入口; 另一个入口与别的工厂不动
        write(file, "{\"kb\":{\"default\":\"off\",\"factories\":{\"F006\":{\"" + entryName + "\":\"on\"}}}}");
        assertThat(path.mode("F006", other)).isEqualTo(KbAnswerMode.OFF);
        assertThat(path.mode("F007", entryName)).isEqualTo(KbAnswerMode.OFF);
        Harness on = harness(entry, path);
        assertThat(on.send(INPUT).getFormattedText()).as("同一个 KbAnswerPath 实例, 热更新后用新答案").isEqualTo(NEW_ANSWER);
    }

    @org.junit.jupiter.api.Test
    void unavailableLogsOnlySafeHttpStatus() throws Exception {
        ListAppender<ILoggingEvent> log = captureLog();
        KbAnswerClient client = mock(KbAnswerClient.class);
        when(client.ask(anyString(), anyLong(), anyString(), anyString()))
                .thenThrow(new IOException("kb answer unavailable: 502"))
                .thenThrow(new IOException("private question text"));
        KbAnswerPath path = path(client, "on", "");
        assertThat(path.ask("F006", 1L, "role", "private question text")).isEmpty();
        assertThat(path.ask("F006", 1L, "role", "private question text")).isEmpty();
        assertThat(log.list).extracting(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains("kb answer unavailable: 502"))
                .noneMatch(line -> line.contains("private question text"));
        ((Logger) LoggerFactory.getLogger(KbAnswerPath.class)).detachAppender(log);
    }

    private static void write(Path file, String json) throws IOException {
        Files.writeString(file, json);
        // 部分文件系统 mtime 精度 1s: 显式把时间往后推, 保证被识别为「文件变了」
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(
                System.currentTimeMillis() + 5000L * (++writes)));
    }

    private static int writes = 0;

    private static List<String> awaitShadowLine(ListAppender<ILoggingEvent> log) throws InterruptedException {
        for (int i = 0; i < 60; i++) {
            List<String> lines = log.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .filter(m -> m.startsWith("KB_ANSWER_SHADOW ")).toList();
            if (!lines.isEmpty()) return lines;
            Thread.sleep(50);
        }
        return List.of();
    }
}

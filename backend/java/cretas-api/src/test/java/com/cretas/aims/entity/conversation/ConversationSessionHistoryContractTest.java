package com.cretas.aims.entity.conversation;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cretas.aims.entity.conversation.ConversationSession.CandidateIntent;
import com.cretas.aims.entity.conversation.ConversationSession.Message;
import com.cretas.aims.entity.conversation.ConversationSession.RequiredParameter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CONV-HISTORY-EMPTY-1201: 多轮对话历史 (messages_json) 曾因 mapper 不认 LocalDateTime 被静默存成 "[]"。
 * 全部走实体真实的 add / set / get (即生产 mapper), 不手写 JSON、不自建 ObjectMapper。
 */
class ConversationSessionHistoryContractTest {

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private Logger entityLogger;

    @BeforeEach
    void attachLog() {
        entityLogger = (Logger) LoggerFactory.getLogger(ConversationSession.class);
        logs.start();
        entityLogger.addAppender(logs);
    }

    @AfterEach
    void detachLog() {
        entityLogger.detachAppender(logs);
    }

    @Test
    void messagesRoundTripWithContentRoleAndTimestamp() {
        ConversationSession session = ConversationSession.create("F006", 7L, "查一下今天的批次");
        session.addAssistantMessage("要查哪个车间的批次?");
        LocalDateTime at = LocalDateTime.of(2026, 12, 1, 11, 3, 5, 123_000_000);
        session.addMessage(Message.builder().role("user").content("二车间").timestamp(at).build());

        assertThat(session.getMessagesJson()).isNotEqualTo("[]");
        List<Message> back = session.getMessages();
        assertThat(back).extracting(Message::getRole).containsExactly("user", "assistant", "user");
        assertThat(back).extracting(Message::getContent)
                .containsExactly("查一下今天的批次", "要查哪个车间的批次?", "二车间");
        assertThat(back.get(2).getTimestamp()).isEqualTo(at);
        assertThat(back.get(0).getTimestamp()).isNotNull();
        assertThat(logs.list).as("正常往返不该有 JSON 失败日志").isEmpty();

        // 另一个实例读同一份落库文本 (= 生产写出的 JSON), 读回一致
        ConversationSession reloaded = new ConversationSession();
        reloaded.setMessagesJson(session.getMessagesJson());
        assertThat(reloaded.getMessages()).isEqualTo(back);
        assertThat(reloaded.buildConversationHistory())
                .isEqualTo("用户: 查一下今天的批次\n\n助手: 要查哪个车间的批次?\n\n用户: 二车间\n\n");
    }

    @Test
    void candidatesRequiredAndCollectedParametersRoundTrip() {
        ConversationSession session = ConversationSession.createForParameterCollection("F006", 7L, "CUSTOMER_CREATE",
                List.of(RequiredParameter.builder().name("customerName").label("客户名称").type("string").build()),
                "请告诉我客户名称");
        session.setCandidates(List.of(CandidateIntent.builder().intentCode("A").intentName("甲").confidence(0.6).build()));
        session.addCollectedParameter("customerName", "张记");

        assertThat(session.getCandidates()).extracting(CandidateIntent::getIntentCode).containsExactly("A");
        assertThat(session.getRequiredParameters()).singleElement()
                .satisfies(p -> assertThat(p.isCollected()).isTrue())
                .satisfies(p -> assertThat(p.getValue()).isEqualTo("张记"));
        assertThat(session.getCollectedParameters()).isEqualTo(Map.of("customerName", "张记"));
        assertThat(session.getMessages()).extracting(Message::getContent).containsExactly("请告诉我客户名称");
        assertThat(logs.list).isEmpty();
    }

    @Test
    void serializationFailureKeepsTheOldHistoryAndLogsWithoutTheText() {
        ConversationSession session = ConversationSession.create("F006", 7L, "第一句");
        session.setSessionId("sess-log-1");
        session.addAssistantMessage("第二句");
        String before = session.getMessagesJson();
        assertThat(before).isNotEqualTo("[]");

        List<Message> next = new ArrayList<>(session.getMessages());
        next.add(new Message() {
            @Override
            public String getContent() {
                throw new IllegalStateException("原文 秘密 13812345678");
            }
        });
        session.setMessages(next);

        assertThat(session.getMessagesJson()).as("序列化失败不能把旧历史覆盖成 []").isEqualTo(before);
        assertThat(session.getMessages()).extracting(Message::getContent).containsExactly("第一句", "第二句");
        assertThat(logs.list).singleElement().satisfies(e -> {
            assertThat(e.getLevel()).isEqualTo(Level.WARN);
            assertThat(e.getFormattedMessage()).contains("sess-log-1", "messages_json",
                    "com.fasterxml.jackson.databind.JsonMappingException");
            assertThat(e.getFormattedMessage()).doesNotContain("秘密", "13812345678", "第一句");
            assertThat(e.getThrowableProxy()).as("不带异常栈 (栈里的 message 含原文)").isNull();
        });
    }

    @Test
    void promptHistoryKeepsOnlyTheNewestMessagesByCount() {
        ConversationSession session = ConversationSession.create("F006", 7L, "turn-start");
        for (int i = 0; i < 10; i++) {
            session.addAssistantMessage(String.format("a-turn-%02d", i));
            session.addUserMessage(String.format("u-turn-%02d", i));
        }
        // 21 条: start, a00, u00, ..., a09, u09; 最近 12 条从 a04 开始
        String history = session.buildConversationHistory();

        assertThat(history.split("\n\n")).hasSize(ConversationSession.PROMPT_HISTORY_MAX_MESSAGES);
        assertThat(history).doesNotContain("turn-start", "a-turn-03", "u-turn-03")
                .startsWith("助手: a-turn-04").endsWith("用户: u-turn-09\n\n");
    }

    @Test
    void promptHistoryKeepsOnlyTheNewestMessagesByChars() {
        ConversationSession session = ConversationSession.create("F006", 7L, "OLDEST " + "x".repeat(900));
        for (int i = 0; i < 6; i++) {
            session.addAssistantMessage(String.format("A%02d ", i) + "y".repeat(900));
        }
        String history = session.buildConversationHistory();

        assertThat(history.length()).isLessThanOrEqualTo(ConversationSession.PROMPT_HISTORY_MAX_CHARS);
        assertThat(history).doesNotContain("OLDEST", "A00 ", "A01 ").contains("A02 ", "A05 ");

        ConversationSession huge = ConversationSession.create("F006", 7L, "z".repeat(10_000));
        assertThat(huge.buildConversationHistory()).startsWith("用户: zzz")
                .hasSize(ConversationSession.PROMPT_HISTORY_MAX_CHARS);
    }

    @Test
    void storedHistoryIsCappedDroppingTheOldest() {
        ConversationSession session = ConversationSession.create("F006", 7L, "m-000");
        for (int i = 1; i <= 60; i++) {
            session.addUserMessage(String.format("m-%03d", i));
        }
        List<Message> stored = session.getMessages();
        assertThat(stored).hasSize(ConversationSession.STORED_HISTORY_MAX_MESSAGES);
        assertThat(stored.get(0).getContent()).isEqualTo("m-011");
        assertThat(stored.get(stored.size() - 1).getContent()).isEqualTo("m-060");
    }
}

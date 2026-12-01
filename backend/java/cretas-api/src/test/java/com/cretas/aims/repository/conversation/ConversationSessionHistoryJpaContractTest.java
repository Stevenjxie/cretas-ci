package com.cretas.aims.repository.conversation;

import com.cretas.aims.entity.conversation.ConversationSession;
import com.cretas.aims.entity.conversation.ConversationSession.Message;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ActiveProfiles;

import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CONV-HISTORY-EMPTY-1201: 多轮历史经真实 Hibernate 落 messages_json 再读回 (线上 1366 行全是 "[]")。
 * 只用实体真实的 add / get, 不手写 JSON。
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
class ConversationSessionHistoryJpaContractTest {

    @Autowired
    ConversationSessionRepository repository;
    @Autowired
    EntityManager entityManager;

    @Test
    void historySurvivesSaveAndReloadAcrossRounds() {
        String factory = "F-HIST-" + UUID.randomUUID().toString().substring(0, 8);
        LocalDateTime at = LocalDateTime.of(2026, 12, 1, 11, 3, 5, 123_000_000);
        ConversationSession session = ConversationSession.create(factory, 7L, "查一下今天的批次");
        session.addMessage(Message.builder().role("assistant").content("要查哪个车间?").timestamp(at).build());
        repository.saveAndFlush(session);
        entityManager.clear();

        ConversationSession round2 = repository.findById(session.getSessionId()).orElseThrow();
        assertThat(round2.getMessages()).extracting(Message::getRole).containsExactly("user", "assistant");
        assertThat(round2.getMessages()).extracting(Message::getContent).containsExactly("查一下今天的批次", "要查哪个车间?");
        assertThat(round2.getMessages().get(1).getTimestamp()).isEqualTo(at);

        round2.addUserMessage("二车间");
        repository.saveAndFlush(round2);
        entityManager.clear();

        Object raw = entityManager.createNativeQuery(
                        "SELECT messages_json FROM conversation_sessions WHERE session_id = ?1")
                .setParameter(1, session.getSessionId())
                .getSingleResult();
        assertThat(String.valueOf(raw)).as("列里真的有历史, 不是 []").isNotEqualTo("[]").contains("二车间");

        List<Message> back = repository.findById(session.getSessionId()).orElseThrow().getMessages();
        assertThat(back).extracting(Message::getContent).containsExactly("查一下今天的批次", "要查哪个车间?", "二车间");
        assertThat(back).allSatisfy(m -> assertThat(m.getTimestamp()).isNotNull());
    }
}

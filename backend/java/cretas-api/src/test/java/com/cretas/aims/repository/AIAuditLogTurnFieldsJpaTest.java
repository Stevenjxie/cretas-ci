package com.cretas.aims.repository;

import com.cretas.aims.ai.audit.AiTurnAuditFields;
import com.cretas.aims.ai.audit.AiTurnLlmUsage;
import com.cretas.aims.ai.audit.AiTurnToolTrace;
import com.cretas.aims.entity.AIAuditLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ActiveProfiles;

import jakarta.persistence.EntityManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AI-LLM-TOOLS-P01-1130 L2 (4): the new ai_audit_logs columns round-trip through real Hibernate, and
 * "unknown" is persisted as SQL NULL (read back with native SQL so no entity default can hide a 0).
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
class AIAuditLogTurnFieldsJpaTest {

    @Autowired
    AIAuditLogRepository repository;
    @Autowired
    EntityManager entityManager;

    @org.junit.jupiter.api.BeforeEach
    void openTurn() {
        // what AiTurnTraceCleanupFilter does per HTTP request
        AiTurnLlmUsage.beginTurn();
        AiTurnToolTrace.beginTurn();
    }

    @AfterEach
    void tearDown() {
        AiTurnLlmUsage.clear();
        AiTurnToolTrace.clear();
    }

    private AIAuditLog baseRow() {
        return AIAuditLog.builder().factoryId("F-AUDIT-JPA").userId(9L).questionType("followup")
                .isSuccess(true).responseTimeMs(1500L).build();
    }

    private Object[] nativeRow(Long id) {
        return (Object[]) entityManager.createNativeQuery(
                "SELECT model_provider, model_name, input_tokens, output_tokens, tool_calls, stage_timings "
                        + "FROM ai_audit_logs WHERE id = :id").setParameter("id", id).getSingleResult();
    }

    @Test
    void modelUsageToolsAndStagesPersist() {
        AiTurnLlmUsage.recordCall("dashscope", "qwen-plus", 120, 30, 800L);
        AiTurnLlmUsage.recordCall("dashscope", "qwen-plus", 80, 20, 400L);
        AiTurnLlmUsage.recordStage("aiServiceMs", 1400L);
        AiTurnToolTrace.record("cost_batch_query", 37L, "OK");
        AiTurnToolTrace.record("create_new_intent", 2L, "DENIED");

        AIAuditLog saved = repository.saveAndFlush(AiTurnAuditFields.applyAndClear(baseRow()));
        entityManager.clear();

        AIAuditLog reloaded = repository.findById(saved.getId()).orElseThrow();
        assertThat(reloaded.getModelProvider()).isEqualTo("dashscope");
        assertThat(reloaded.getModelName()).isEqualTo("qwen-plus");
        assertThat(reloaded.getInputTokens()).isEqualTo(200);
        assertThat(reloaded.getOutputTokens()).isEqualTo(50);
        assertThat(reloaded.getToolCalls())
                .contains("\"tool\":\"cost_batch_query\"").contains("\"tool\":\"create_new_intent\"")
                .contains("\"status\":\"DENIED\"");
        assertThat(reloaded.getStageTimings())
                .contains("\"aiServiceMs\":1400").contains("\"llmMs\":1200").contains("\"toolsMs\":39");
        assertThat(reloaded.getResponseTimeMs()).as("total time reuses the existing column").isEqualTo(1500L);
    }

    @Test
    void nothingRecordedPersistsSqlNullNotZero() {
        AIAuditLog saved = repository.saveAndFlush(AiTurnAuditFields.applyAndClear(baseRow()));
        entityManager.clear();

        Object[] row = nativeRow(saved.getId());
        assertThat(row).containsExactly(null, null, null, null, null, null);
    }

    @Test
    void callWithoutUsagePersistsNullTokens() {
        AiTurnLlmUsage.recordCall("dashscope", "qwen-plus", 120, 30, 800L);
        AiTurnLlmUsage.recordCall(null, null, null, null, null);

        AIAuditLog saved = repository.saveAndFlush(AiTurnAuditFields.applyAndClear(baseRow()));
        entityManager.clear();

        Object[] row = nativeRow(saved.getId());
        assertThat(row[1]).isEqualTo("qwen-plus");
        assertThat(row[2]).as("input_tokens").isNull();
        assertThat(row[3]).as("output_tokens").isNull();
    }
}

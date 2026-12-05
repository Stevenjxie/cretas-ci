package com.cretas.aims.service.execution;

import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.entity.conversation.ConversationSession;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

class TaskContinuationRuleContractTest {
    @Test
    void reportWorkIsNeitherTheDisplayNameNorAnAuditedStandalonePhrase() {
        var kb = new IntentKnowledgeBase();
        kb.initDefaults();
        var session = ConversationSession.createForParameterCollection("F006", 1L,
                "WORK_PROCESS_TASK_COMPLETE", List.of(), "请提供任务");
        assertThat(kb.matchPhrase("报工")).isEmpty();
        assertThat(TaskContinuationRule.resumeTarget("继续报工", List.of(session), kb::matchPhrase,
                code -> List.of("完成工序"))).isEmpty();
        assertThat(TaskContinuationRule.resumeTarget("继续完成工序", List.of(session), kb::matchPhrase,
                code -> List.of("完成工序"))).contains(session);
    }
}

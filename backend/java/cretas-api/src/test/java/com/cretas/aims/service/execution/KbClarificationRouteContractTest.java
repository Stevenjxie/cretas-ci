package com.cretas.aims.service.execution;

import com.cretas.aims.ai.kbanswer.KbAnswerPath;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.intent.IntentMatchResult;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class KbClarificationRouteContractTest {
    @Test
    void selectedOrderAndBatchQueriesKeepTheirOriginalRoute() throws Exception {
        for (var entry : StreamTurnCollectorEntryParityContractTest.Entry.values()) {
            for (String[] row : new String[][]{
                    {"查询订单状态", "ORDER_STATUS"}, {"查询批次溯源", "LINEAGE_QUERY"}}) {
                var h = new StreamTurnCollectorEntryParityContractTest.Harness(entry);
                var intent = h.intent(row[1], row[0], "test_read_" + row[1], ToolExecutor.AccessMode.READ);
                h.recognizerAnswers(IntentMatchResult.builder().userInput(row[0]).bestMatch(intent)
                        .confidence(.95).matchMethod(IntentMatchResult.MatchMethod.LLM)
                        .requiresConfirmation(false).questionType(QuestionType.OPERATIONAL_COMMAND).build());
                h.build();
                var kb = mock(KbAnswerPath.class);
                ReflectionTestUtils.setField(h.sse, "kbAnswerPath", kb);
                var response = h.send(IntentExecuteRequest.builder().userInput(row[0]).build());
                assertThat(response.getIntentCode()).isEqualTo(row[1]);
                assertThat(h.executedIntents).containsExactly(row[1]);
                verifyNoInteractions(kb);
            }
        }
    }
}

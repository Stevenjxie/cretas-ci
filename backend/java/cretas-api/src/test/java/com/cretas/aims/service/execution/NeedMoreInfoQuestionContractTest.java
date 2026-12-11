package com.cretas.aims.service.execution;

import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.entity.config.AIIntentConfig;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B108 (PR-3 之后的小单): NEED_MORE_INFO 补问不许把工具写好的追问换掉, 也不许把内部字段名念给用户。
 *
 * <p>入口用真实的 {@link IntentExecutionOrchestrator#enrichNeedMoreInfo} (普通与流式两个出口都调它)。
 * 样本取自生产里真有的工具追问: LineageQueryTool 的「说批次号就行 (例: SL-DEMO-BATCH-V1)」、
 * App 侧测试夹具里出现过的「请提供工序任务ID (Long)」。
 */
class NeedMoreInfoQuestionContractTest {
    private static final String FACTORY = "F006";
    private static final Long USER = 7L;

    private final IntentExecutionOrchestrator orchestrator = new IntentExecutionOrchestrator(
            null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null);

    @Test
    void toolFollowUpWithAnExampleInParenthesesIsKeptAsWritten() {
        String toolFollowUp = "为了完成操作，还需要以下信息：\n"
                + "1. 请问要查哪种批次? 原料批次 (MATERIAL_BATCH) / 生产批次 (PRODUCTION_BATCH)\n"
                + "2. 请问是哪一批? 说批次号就行 (例: SL-DEMO-BATCH-V1)\n\n请直接告诉我，我来帮您处理。";

        IntentExecuteResponse enriched = enrich(needMoreInfo(toolFollowUp));

        assertThat(enriched.getMessage()).as("工具写好的追问原样保留").isEqualTo(toolFollowUp);
        assertThat(enriched.getClarificationQuestions()).as("举例 / 枚举值括号不是缺的参数").isNullOrEmpty();
    }

    @Test
    void typeHintInParenthesesIsNotTreatedAsAMissingParameter() {
        String toolFollowUp = "请提供工序任务ID (Long)";

        IntentExecuteResponse enriched = enrich(needMoreInfo(toolFollowUp));

        assertThat(enriched.getMessage()).isEqualTo(toolFollowUp);
        assertThat(enriched.getClarificationQuestions()).isNullOrEmpty();
    }

    @Test
    void missingFullNameIsAskedInChineseNotByItsFieldName() {
        // 阳性对照: (参数名) 形式的缺参仍然会被补问 —— 上面两条的「没补问」不是因为补问整个失效。
        IntentExecuteResponse enriched = enrich(needMoreInfo("缺少必需参数 (fullName)"));

        assertThat(enriched.getStatus()).isEqualTo("NEED_MORE_INFO");
        assertThat(enriched.getClarificationQuestions()).containsExactly("请提供姓名。");
        assertThat(String.join("", enriched.getClarificationQuestions())).doesNotContain("fullName");
    }

    @Test
    void unknownFieldNameNeverReachesTheUser() {
        IntentExecuteResponse enriched = enrich(needMoreInfo("缺少必需参数 (someInternalId) (supplierId) (batchId)"));

        List<String> questions = enriched.getClarificationQuestions();
        assertThat(questions).contains(NeedMoreInfoQuestions.GENERIC_QUESTION, "请提供供应商。", "请提供批次号。");
        assertThat(String.join("", questions))
                .doesNotContain("someInternalId").doesNotContain("supplierId").doesNotContain("batchId")
                .as("不向一线用户要 ID").doesNotContain("ID");
    }

    @Test
    void questionsAlreadyWrittenByTheExitAreNotReplaced() {
        IntentExecuteResponse response = needMoreInfo("还缺信息 (batchId)");
        response.setClarificationQuestions(List.of("要领用哪个批次？请直接说批次号。"));

        IntentExecuteResponse enriched = enrich(response);

        assertThat(enriched.getClarificationQuestions()).containsExactly("要领用哪个批次？请直接说批次号。");
        assertThat(enriched.getMessage()).isEqualTo("还缺信息 (batchId)");
    }

    @Test
    void parameterNameShapeIsWhatDecidesNotTheParentheses() {
        assertThat(NeedMoreInfoQuestions.parameterNames("缺 (fullName)、(batch_number)、(例: A-1)、(MATERIAL_BATCH)、(Long)、(二选一)"))
                .containsExactly("fullName", "batch_number");
        assertThat(NeedMoreInfoQuestions.label("batch_number")).isEqualTo("批次号");
        assertThat(NeedMoreInfoQuestions.label("someInternalId")).isEqualTo("必要信息");
    }

    private IntentExecuteResponse enrich(IntentExecuteResponse response) {
        AIIntentConfig intent = new AIIntentConfig();
        intent.setIntentCode("B108_SAMPLE");
        intent.setIntentName("B108 样例");
        return orchestrator.enrichNeedMoreInfo(response, new IntentExecuteRequest(), intent, FACTORY, USER);
    }

    private static IntentExecuteResponse needMoreInfo(String message) {
        return IntentExecuteResponse.builder().intentRecognized(true).intentCode("B108_SAMPLE")
                .intentName("B108 样例").status("NEED_MORE_INFO").message(message).build();
    }
}

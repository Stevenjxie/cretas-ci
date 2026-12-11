package com.cretas.aims.service.impl;

import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.impl.hr.AttendanceStatsByDeptTool;
import com.cretas.aims.config.IntentSlotConfiguration;
import com.cretas.aims.dto.slot.RequiredSlot;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.service.ConversationService;
import com.cretas.aims.service.ParameterExtractionLearningService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SlotFillingDateQuestionsContractTest {

    private static final List<RequiredSlot> DATES = List.of(
            RequiredSlot.builder().name("startDate").type("DATE").label("日期")
                    .validationHint("请提供日期，格式：YYYY-MM-DD 或 今天/明天").build(),
            RequiredSlot.builder().name("endDate").type("DATE").label("日期")
                    .validationHint("请提供日期，格式：YYYY-MM-DD 或 今天/明天").build());

    private final ToolRegistry registry = mock(ToolRegistry.class);
    private final ConversationService conversations = mock(ConversationService.class);
    private final SlotFillingServiceImpl service = new SlotFillingServiceImpl(
            mock(IntentSlotConfiguration.class), registry, conversations,
            mock(ParameterExtractionLearningService.class));

    @Test
    void usesToolQuestionsInResponseAndContinuation() {
        var tool = new AttendanceStatsByDeptTool();
        when(registry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        var intent = AIIntentConfig.builder().intentCode("ATTENDANCE_STATS_BY_DEPT")
                .intentName("部门考勤统计").toolName(tool.getToolName()).build();

        var result = service.startSlotFilling("F006", 1L, intent, DATES, Map.of());

        var questions = List.of("请问统计的开始日期是？", "请问统计的结束日期是？");
        assertThat(result.getClarificationQuestions()).containsExactlyElementsOf(questions);
        assertThat(result.getMessage()).contains(questions.toArray(String[]::new));
        verify(conversations).startParameterCollection(eq("F006"), eq(1L),
                eq(intent.getIntentCode()), eq(intent.getIntentName()), anyList(), eq(questions), eq(Map.of()));
    }

    @Test
    void namesBothDatesWithoutABoundTool() {
        var intent = AIIntentConfig.builder().intentCode("DATE_REPORT").intentName("日期报表").build();

        var result = service.startSlotFilling("F006", 1L, intent, DATES, Map.of());

        assertThat(result.getClarificationQuestions()).containsExactly(
                "请提供开始日期，格式：YYYY-MM-DD 或 今天/明天",
                "请提供结束日期，格式：YYYY-MM-DD 或 今天/明天");
    }
}

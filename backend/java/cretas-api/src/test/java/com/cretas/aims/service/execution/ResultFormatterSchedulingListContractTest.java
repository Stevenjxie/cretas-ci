package com.cretas.aims.service.execution;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.impl.scheduling.SchedulingListTool;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.scheduling.SchedulingPlanDTO;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.service.SchedulingService;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ResultFormatterSchedulingListContractTest {
    @Test
    void legacyContentStillRendersItsRowsAndTotal() {
        IntentExecuteResponse reply = IntentExecuteResponse.builder().intentCode("SCHEDULING_LIST")
                .intentCategory("REPORT")
                .resultData(Map.of("startDate", "2026-05-20", "endDate", "2026-05-21", "totalElements", 1,
                        "content", List.of(Map.of("planName", "旧格式包装班", "planDate", "2026-05-20", "status", "已确认"))))
                .build();
        ResultFormatterServiceImpl formatter = new ResultFormatterServiceImpl();
        ReflectionTestUtils.setField(formatter, "priceView", new PriceFieldResponseAdvice());

        formatter.formatAndSet(reply, null);

        assertThat(reply.getFormattedText()).contains("共 1 个排班计划", "旧格式包装班", "已确认")
                .doesNotContain("暂无排班计划");
    }

    @Test
    void aSchedulingReplyWithPlansDoesNotBecomeAnEmptyList() throws Exception {
        String factory = "F006";
        LocalDate day = LocalDate.of(2026, 5, 20);
        String planName = "早班食品包装";
        SchedulingPlanDTO plan = new SchedulingPlanDTO();
        plan.setPlanName(planName);
        plan.setStatus("confirmed");
        SchedulingService schedules = mock(SchedulingService.class);
        when(schedules.getPlans(factory, day, day.plusDays(1), null, PageRequest.of(0, 10)))
                .thenReturn(new PageImpl<>(List.of(plan)));
        ObjectMapper mapper = new ObjectMapper();
        SchedulingListTool tool = new SchedulingListTool();
        ReflectionTestUtils.setField(tool, "schedulingService", schedules);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        String json = tool.execute(ToolCall.of("list", tool.getToolName(), "{\"date\":\"2026-05-20\"}"),
                Map.of("factoryId", factory, "userId", 11L));
        ToolDispatchService dispatcher = mock(ToolDispatchService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(dispatcher, "objectMapper", mapper);
        IntentExecuteResponse reply = dispatcher.parseToolResultToResponse(json, AIIntentConfig.builder()
                .intentCode("SCHEDULING_LIST").intentCategory("REPORT").toolName(tool.getToolName()).build());
        ResultFormatterServiceImpl formatter = new ResultFormatterServiceImpl();
        ReflectionTestUtils.setField(formatter, "priceView", new PriceFieldResponseAdvice());

        formatter.formatAndSet(reply, null);

        assertThat(reply.getStatus()).isEqualTo("SUCCESS");
        assertThat(reply.getMessage()).contains("共 1 个计划", planName);
        assertThat(reply.getFormattedText()).contains("2026-05-20 至 2026-05-21", "共 1 个排班计划", planName, "已确认")
                .doesNotContain("暂无排班计划");
    }
}

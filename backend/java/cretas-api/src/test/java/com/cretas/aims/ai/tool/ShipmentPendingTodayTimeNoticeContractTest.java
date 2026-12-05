package com.cretas.aims.ai.tool;

import com.cretas.aims.ai.tool.impl.sales.ShipmentPendingTodayTool;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ShipmentPendingTodayTimeNoticeContractTest {
    private static final String QUESTION = "今天有哪些待发货";
    private static final String NOTICE = "今日待发包含今天和之前已逾期、还没发完的订单，不能按其它日期单独查。";

    @Test
    void todayPendingReplyExplainsItsActualWindow() {
        String reply = reply(new ShipmentPendingTodayTool().getParametersSchema());
        assertThat(reply).contains(NOTICE).doesNotContain("不限时间");
    }

    @Test
    void toolWithoutCustomNoticeStillGetsGenericWording() {
        String reply = reply(Map.of("type", "object", "properties", Map.of(), "required", List.of()));
        assertThat(reply).contains("不能按时间筛选", "不限时间").doesNotContain(NOTICE);
    }

    private String reply(Map<String, Object> schema) {
        assertThat(TimeRangeFilter.mentionsTime(QUESTION)).isTrue();
        Map<String, Object> result = TimeRangeFilter.annotate(schema,
                Map.of(TimeRangeFilter.SAID, "2026-12-06~2026-12-06"), Map.of("message", "查询完成"));
        IntentExecuteResponse response = IntentExecuteResponse.builder().intentCode("SHIPMENT_PENDING_TODAY")
                .intentCategory("SHIPMENT").status("SUCCESS").resultData(result).build();
        ResultFormatterServiceImpl formatter = new ResultFormatterServiceImpl();
        PriceFieldResponseAdvice priceView = mock(PriceFieldResponseAdvice.class);
        when(priceView.maskedViewFor(any(), eq(1L))).thenAnswer(call -> call.getArgument(0));
        ReflectionTestUtils.setField(formatter, "priceView", priceView);
        try (var ignored = RequestLocaleContext.bind("zh-CN")) {
            return formatter.formatAndSet(response, 1L).getFormattedText();
        }
    }
}

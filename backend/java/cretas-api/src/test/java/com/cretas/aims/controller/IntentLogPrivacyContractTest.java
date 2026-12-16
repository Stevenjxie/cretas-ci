package com.cretas.aims.controller;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.service.IntentExecutorService;
import com.cretas.aims.utils.JwtUtil;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class IntentLogPrivacyContractTest {
    @ParameterizedTest
    @ValueSource(strings = {"青瓷密单查库存", "青瓷密单请查上个月各个车间的原料库存和生产损耗并按日期逐项列出详细记录"})
    void executeLogsOnlyFingerprint(String input) throws Exception {
        var executor = mock(IntentExecutorService.class);
        var controller = new AIIntentConfigController(null, executor, null, null, null, mock(JwtUtil.class), null);
        var http = new MockHttpServletRequest();
        http.addHeader("Authorization", "Bearer test");
        var request = IntentExecuteRequest.builder().userInput(input).build();
        when(executor.execute(eq("F001"), same(request), any(), any())).thenReturn(new IntentExecuteResponse());
        when(executor.executeMultiIntent(eq("F001"), same(request), any(), any())).thenReturn(new IntentExecuteResponse());
        when(executor.preview(eq("F001"), same(request), any(), any())).thenReturn(new IntentExecuteResponse());

        Logger logger = (Logger) LoggerFactory.getLogger(AIIntentConfigController.class);
        Level previous = logger.getLevel();
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            logger.setLevel(Level.DEBUG);
            controller.executeIntent("F001", request, http);
            controller.executeMultiIntent("F001", request, http);
            controller.previewIntent("F001", request, http);
            controller.executeIntentStream("F001", request, http);
        } finally {
            logger.detachAppender(events);
            logger.setLevel(previous);
            events.stop();
        }
        verify(executor).execute(eq("F001"), same(request), any(), any());
        assertThat(request.getUserInput()).isEqualTo(input);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(input.getBytes(StandardCharsets.UTF_8)));
        assertThat(events.list).extracting(ILoggingEvent::getFormattedMessage)
                .allSatisfy(line -> assertThat(line).doesNotContain("青瓷密单", input));
        for (String operation : new String[]{"执行AI意图", "执行多意图", "预览AI意图", "流式执行AI意图"}) {
            assertThat(events.list).extracting(ILoggingEvent::getFormattedMessage)
                    .anySatisfy(line -> assertThat(line).startsWith(operation + ":")
                            .contains("inputHash=" + hash + ", inputLength=" + input.length()));
        }
    }
}

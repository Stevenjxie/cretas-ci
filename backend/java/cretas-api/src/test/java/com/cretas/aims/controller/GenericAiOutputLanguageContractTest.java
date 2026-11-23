package com.cretas.aims.controller;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionRequest;
import com.cretas.aims.ai.dto.ChatCompletionFixture;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.dto.ai.GenericChatRequest;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.ArgumentMatchers.any;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class GenericAiOutputLanguageContractTest {
    @Test
    void requestLocaleReachesTheModelAndIncorrectLanguageIsRejectedAtTheEndpoint() {
        var model = mock(DashScopeClient.class);
        var config = mock(DashScopeConfig.class);
        when(config.getFastModel()).thenReturn("test");
        var controller = new GenericAIChatController();
        ReflectionTestUtils.setField(controller, "dashScopeConfig", config);
        ReflectionTestUtils.setField(controller, "dashScopeClient", model);
        var request = GenericChatRequest.builder().messages(List.of(
                GenericChatRequest.Message.builder().role("user").content("查一下报工").build()
        )).build();
        var sent = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        when(model.chatCompletion(sent.capture())).thenReturn(
                ChatCompletionFixture.reply("Controlla le registrazioni della produzione.", "stop"));

        try (var ignored = RequestLocaleContext.bind("it-IT")) {
            assertThat(controller.chat(request).getData().getContent()).startsWith("Controlla");
            assertThat(sent.getValue().getMessages().getFirst().getContent().toString())
                    .contains("Italian (it-IT)", "fase di produzione");

            when(model.chatCompletion(sent.capture())).thenReturn(
                    ChatCompletionFixture.reply("请到报工记录查看生产情况。", "stop"));
            assertThatThrownBy(() -> controller.chat(request)).isInstanceOf(BusinessException.class)
                    .hasMessageContaining("in italiano");
        }
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"length", "content_filter", "stop", "end_turn", "stop_sequence"})
    void onlyNormalProviderFinishesReachHttpSuccess(String finishReason) throws Exception {
        var model = mock(DashScopeClient.class);
        var config = mock(DashScopeConfig.class);
        when(config.getFastModel()).thenReturn("test");
        var controller = new GenericAIChatController();
        ReflectionTestUtils.setField(controller, "dashScopeConfig", config);
        ReflectionTestUtils.setField(controller, "dashScopeClient", model);
        ReflectionTestUtils.setField(controller, "objectMapper", new ObjectMapper());
        var mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        String answer = "La resa di produzione è del 49,0%.";
        var response = ChatCompletionFixture.reply(answer, finishReason);
        when(model.chatCompletion(any())).thenReturn(response);
        doAnswer(call -> {
            Consumer<String> token = call.getArgument(1);
            token.accept(answer);
            Consumer<ChatCompletionResponse> complete = call.getArgument(2);
            complete.accept(response);
            return null;
        }).when(model).chatCompletionStream(any(), any(), any());
        boolean complete = finishReason != null && Set.of("stop", "end_turn", "stop_sequence").contains(finishReason);
        String body = "{\"messages\":[{\"role\":\"user\",\"content\":\"查出成率\"}]}";
        try (var ignored = RequestLocaleContext.bind("it-IT")) {
            var sync = mvc.perform(post("/api/mobile/ai/chat").contentType("application/json").content(body))
                    .andExpect(status().is(complete ? 200 : 502)).andReturn().getResponse();
            var pending = mvc.perform(post("/api/mobile/ai/chat/stream").contentType("application/json").content(body))
                    .andExpect(request().asyncStarted()).andReturn();
            var stream = mvc.perform(asyncDispatch(pending)).andReturn().getResponse();
            if (complete) {
                assertThat(sync.getContentAsString(StandardCharsets.UTF_8)).contains(answer);
                assertThat(stream.getContentAsString(StandardCharsets.UTF_8)).contains("event:done", answer, finishReason);
            } else {
                assertThat(sync.getContentAsString(StandardCharsets.UTF_8)).doesNotContain(answer);
                assertThat(stream.getContentAsString(StandardCharsets.UTF_8)).contains("event:error")
                        .doesNotContain("event:token", "event:done", answer);
            }
        }
    }
}

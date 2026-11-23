package com.cretas.aims.ai.dto;

import java.util.List;

public final class ChatCompletionFixture {
    private ChatCompletionFixture() {}

    public static ChatCompletionResponse reply(String content, String finishReason) {
        var message = new ChatCompletionResponse.Message();
        message.setContent(content);
        var choice = new ChatCompletionResponse.Choice();
        choice.setMessage(message);
        choice.setFinishReason(finishReason);
        var response = new ChatCompletionResponse();
        response.setChoices(List.of(choice));
        return response;
    }
}

package com.cretas.aims.service.reports;

import com.cretas.aims.ai.dto.ChatCompletionResponse;

import java.util.List;

final class OperatingReportTestResponse {
    private OperatingReportTestResponse() {
    }

    static ChatCompletionResponse completed() {
        var message = new ChatCompletionResponse.Message();
        message.setContent("{\"conclusions\":[{\"text\":\"核对销售订单与业务员归属\",\"refs\":[]}]}");
        var choice = new ChatCompletionResponse.Choice();
        choice.setFinishReason("stop");
        choice.setMessage(message);
        var response = new ChatCompletionResponse();
        response.setChoices(List.of(choice));
        return response;
    }
}

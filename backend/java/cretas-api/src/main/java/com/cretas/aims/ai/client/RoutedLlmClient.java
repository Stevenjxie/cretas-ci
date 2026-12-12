package com.cretas.aims.ai.client;

import com.cretas.aims.ai.dto.ChatCompletionRequest;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ChatMessage;
import com.cretas.aims.ai.dto.Tool;
import com.cretas.aims.ai.dto.ToolCall;

import java.util.List;
import java.util.function.Consumer;

/** Provider-neutral API. Python chooses the model for ordinary business calls. */
public interface RoutedLlmClient {
    ChatCompletionResponse chatCompletion(ChatCompletionRequest request);

    ChatCompletionResponse chatCompletionForVision(String factoryId, ChatCompletionRequest request);

    ChatCompletionResponse chatCompletionForSopVision(String factoryId, ChatCompletionRequest request);

    String chat(String systemPrompt, String userInput);

    String chatForExtraction(String systemPrompt, String userInput);

    String chatFast(String systemPrompt, String userInput);

    String chatLowTemp(String systemPrompt, String userInput);

    ChatCompletionResponse chatWithThinking(String systemPrompt, String userInput, int thinkingBudget);

    void chatCompletionStream(ChatCompletionRequest request,
                                     Consumer<String> onToken,
                                     Consumer<ChatCompletionResponse> onComplete);

    String classifyIntent(String systemPrompt, String userInput);

    boolean isAvailable();

    ChatCompletionResponse chatCompletionWithTools(
            List<ChatMessage> messages,
            List<Tool> tools,
            Object toolChoice);

    ChatCompletionResponse chatWithTools(
            String systemPrompt,
            String userInput,
            List<Tool> tools);

    ChatCompletionResponse chatWithTools(
            String systemPrompt, String userInput, List<Tool> tools, Object toolChoice);

    ChatCompletionResponse chatWithTools(
            String systemPrompt, String userInput, List<Tool> tools, Object toolChoice, String caller);

    boolean hasToolCalls(ChatCompletionResponse response);

    ToolCall getFirstToolCall(ChatCompletionResponse response);

    List<ToolCall> getAllToolCalls(ChatCompletionResponse response);
}

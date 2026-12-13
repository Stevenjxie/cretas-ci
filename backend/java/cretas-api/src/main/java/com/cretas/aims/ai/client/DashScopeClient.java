package com.cretas.aims.ai.client;

import com.cretas.aims.ai.dto.ChatCompletionRequest;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ChatMessage;
import com.cretas.aims.ai.dto.Tool;
import com.cretas.aims.ai.dto.ToolCall;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.Consumer;

/** Explicit DashScope requests must fail before even contacting the Python gateway. */
@Slf4j
@Component
@RequiredArgsConstructor
public class DashScopeClient implements RoutedLlmClient {

    private final PythonLLMClient delegate;

    @org.springframework.beans.factory.annotation.Value(AliyunModelAccess.ENABLED)
    private boolean aliyunEnabled;

    private PythonLLMClient provider() {
        AliyunModelAccess.requireEnabled(aliyunEnabled);
        return delegate;
    }

    public ChatCompletionResponse chatCompletion(ChatCompletionRequest request) {
        return provider().chatCompletion(request);
    }

    public ChatCompletionResponse chatCompletionForVision(String factoryId, ChatCompletionRequest request) {
        return provider().chatCompletionForVision(factoryId, request);
    }

    public ChatCompletionResponse chatCompletionForSopVision(String factoryId, ChatCompletionRequest request) {
        return provider().chatCompletionForSopVision(factoryId, request);
    }

    public String chat(String systemPrompt, String userInput) {
        return provider().chat(systemPrompt, userInput);
    }

    public String chatForExtraction(String systemPrompt, String userInput) {
        return provider().chatForExtraction(systemPrompt, userInput, null);
    }

    public String chatFast(String systemPrompt, String userInput) {
        return provider().chatFast(systemPrompt, userInput);
    }

    public String chatLowTemp(String systemPrompt, String userInput) {
        return provider().chatLowTemp(systemPrompt, userInput);
    }

    public ChatCompletionResponse chatWithThinking(String systemPrompt, String userInput, int thinkingBudget) {
        return provider().chatWithThinking(systemPrompt, userInput, thinkingBudget);
    }

    public void chatCompletionStream(ChatCompletionRequest request,
                                     Consumer<String> onToken,
                                     Consumer<ChatCompletionResponse> onComplete) {
        provider().chatCompletionStream(request, onToken, onComplete);
    }

    public String classifyIntent(String systemPrompt, String userInput) {
        return provider().classifyIntent(systemPrompt, userInput);
    }

    public static boolean shouldEnableThinking(String userInput) {
        return PythonLLMClient.shouldEnableThinking(userInput);
    }

    public boolean isAvailable() {
        return aliyunEnabled && delegate.isAvailable();
    }

    public ChatCompletionResponse chatCompletionWithTools(
            List<ChatMessage> messages,
            List<Tool> tools,
            Object toolChoice) {
        return provider().chatCompletionWithTools(messages, tools, toolChoice);
    }

    public ChatCompletionResponse chatWithTools(
            String systemPrompt,
            String userInput,
            List<Tool> tools) {
        return provider().chatWithTools(systemPrompt, userInput, tools);
    }

    public ChatCompletionResponse chatWithTools(
            String systemPrompt, String userInput, List<Tool> tools, Object toolChoice) {
        return provider().chatWithTools(systemPrompt, userInput, tools, toolChoice);
    }

    public ChatCompletionResponse chatWithTools(
            String systemPrompt, String userInput, List<Tool> tools, Object toolChoice, String caller) {
        return provider().chatWithTools(systemPrompt, userInput, tools, toolChoice, caller);
    }

    public boolean hasToolCalls(ChatCompletionResponse response) {
        return delegate.hasToolCalls(response);
    }

    public ToolCall getFirstToolCall(ChatCompletionResponse response) {
        return delegate.getFirstToolCall(response);
    }

    public List<ToolCall> getAllToolCalls(ChatCompletionResponse response) {
        return delegate.getAllToolCalls(response);
    }
}

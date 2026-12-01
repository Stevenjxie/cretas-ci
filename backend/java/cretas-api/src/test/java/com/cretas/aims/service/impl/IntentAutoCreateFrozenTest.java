package com.cretas.aims.service.impl;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.impl.CreateIntentTool;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.repository.config.AIIntentConfigRepository;
import com.cretas.aims.repository.IntentOptimizationSuggestionRepository;
import com.cretas.aims.service.AIIntentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * AI-LLM-TOOLS-P01-1130 L2 (3): the LLM fallback no longer grows the intent table.
 *
 * <p>The switch values are resolved from the real {@code application.properties} through the exact
 * {@code @Value} expression on each field (so a changed key, a changed fallback or a deleted property
 * line all turn this red), then the two real fallback branch sites (DashScope direct parse and the
 * Python classify parse) are driven with an UNKNOWN classification. Nothing may be written to
 * {@code ai_intent_configs} or the suggestion table, and the create_new_intent tool is never reached.
 * A positive control with the switch on proves the same input does enter the auto-create branch.
 */
class IntentAutoCreateFrozenTest {

    @InjectMocks
    private LlmIntentFallbackClientImpl client;
    @Mock
    private DashScopeClient dashScopeClient;
    @Mock
    private IntentOptimizationSuggestionRepository suggestionRepository;
    @Mock
    private AIIntentConfigRepository intentConfigRepository;
    @Mock
    private ToolRegistry toolRegistry;

    private final StandardEnvironment env = new StandardEnvironment();

    @BeforeEach
    void setUp() throws Exception {
        MockitoAnnotations.openMocks(this);
        env.getPropertySources().addFirst(new ResourcePropertySource("classpath:application.properties"));
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("userId", 55L);
        request.setAttribute("role", "factory_super_admin");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        // tool calling would be available: only the switch can keep the fallback out of create_new_intent
        when(dashScopeClient.isAvailable()).thenReturn(true);
        when(toolRegistry.hasExecutor("create_new_intent")).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    private boolean configured(Class<?> owner, String field) throws Exception {
        Field f = owner.getDeclaredField(field);
        String expression = f.getAnnotation(Value.class).value();
        return Boolean.parseBoolean(env.resolveRequiredPlaceholders(expression));
    }

    /** Value the field gets when no property source sets the key at all (config line deleted). */
    private static boolean unconfiguredDefault(Class<?> owner, String field) throws Exception {
        String expression = owner.getDeclaredField(field).getAnnotation(Value.class).value();
        var resolver = new org.springframework.core.env.PropertySourcesPropertyResolver(
                new org.springframework.core.env.MutablePropertySources());
        return Boolean.parseBoolean(resolver.resolveRequiredPlaceholders(expression));
    }

    @Test
    void deletingTheConfigLinesDoesNotReopenAutoCreate() throws Exception {
        assertThat(unconfiguredDefault(LlmIntentFallbackClientImpl.class, "autoCreateIntentEnabled"))
                .as("@Value fallback of cretas.ai.intent.auto-create.enabled").isFalse();
        assertThat(unconfiguredDefault(LlmIntentFallbackClientImpl.class, "factoryAutoApproveEnabled"))
                .as("@Value fallback of cretas.ai.intent.auto-create.factory-auto-approve").isFalse();
        assertThat(unconfiguredDefault(CreateIntentTool.class, "autoCreateIntentEnabled"))
                .as("@Value fallback in create_new_intent tool").isFalse();
    }

    private void applyConfiguredSwitches() throws Exception {
        ReflectionTestUtils.setField(client, "autoCreateIntentEnabled",
                configured(LlmIntentFallbackClientImpl.class, "autoCreateIntentEnabled"));
        ReflectionTestUtils.setField(client, "factoryAutoApproveEnabled",
                configured(LlmIntentFallbackClientImpl.class, "factoryAutoApproveEnabled"));
    }

    private Object invokeDirectParse() throws Exception {
        Method m = LlmIntentFallbackClientImpl.class.getDeclaredMethod("parseDirectClassifyResponse",
                String.class, String.class, List.class, String.class, Long.class, String.class);
        m.setAccessible(true);
        return m.invoke(client, "{\"intent_code\":\"UNKNOWN\",\"confidence\":0.72,"
                        + "\"reasoning\":\"用户想要一个新的统计功能\"}",
                "帮我统计一下每个班组的换线次数", List.of(knownIntent()), "F001", 55L, "factory_super_admin");
    }

    private Object invokePythonParse() throws Exception {
        Method m = LlmIntentFallbackClientImpl.class.getDeclaredMethod("parseClassifyResponse",
                String.class, String.class, List.class, String.class, Long.class, String.class);
        m.setAccessible(true);
        return m.invoke(client, "{\"success\":true,\"data\":{\"success\":true,\"matched_intent_code\":\"NEW_SHIFT_STATS\","
                        + "\"confidence\":0.9,\"reasoning\":\"新功能\"}}",
                "帮我统计一下每个班组的换线次数", List.of(knownIntent()), "F001", 55L, "factory_super_admin");
    }

    private static AIIntentConfig knownIntent() {
        return AIIntentConfig.builder().intentCode("MATERIAL_BATCH_QUERY").intentName("查询原料批次")
                .intentCategory("QUERY").factoryId("F001").build();
    }

    @Test
    void shippedConfigurationTurnsBothSwitchesOff() throws Exception {
        assertThat(configured(LlmIntentFallbackClientImpl.class, "autoCreateIntentEnabled"))
                .as("cretas.ai.intent.auto-create.enabled as shipped").isFalse();
        assertThat(configured(LlmIntentFallbackClientImpl.class, "factoryAutoApproveEnabled"))
                .as("cretas.ai.intent.auto-create.factory-auto-approve as shipped").isFalse();
        assertThat(configured(CreateIntentTool.class, "autoCreateIntentEnabled"))
                .as("create_new_intent tool reads the same switch").isFalse();
    }

    @Test
    void fallbackWithUnknownIntentWritesNothingToTheIntentTables() throws Exception {
        applyConfiguredSwitches();

        invokeDirectParse();
        invokePythonParse();

        verify(intentConfigRepository, never()).save(any());
        verify(suggestionRepository, never()).save(any());
        verify(toolRegistry, never()).getExecutor(anyString());
        verify(toolRegistry, never()).hasExecutor("create_new_intent");
    }

    @Test
    void positiveControlSameInputEntersAutoCreateWhenSwitchIsOn() throws Exception {
        ReflectionTestUtils.setField(client, "autoCreateIntentEnabled", true);
        ReflectionTestUtils.setField(client, "factoryAutoApproveEnabled", true);

        invokeDirectParse();
        invokePythonParse();

        verify(toolRegistry, atLeast(2)).hasExecutor("create_new_intent");
    }

    @Test
    void createNewIntentToolRefusesWithoutWritingWhenSwitchIsOff() throws Exception {
        CreateIntentTool tool = new CreateIntentTool();
        AIIntentService intentService = mock(AIIntentService.class);
        ReflectionTestUtils.setField(tool, "aiIntentService", intentService);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(tool, "autoCreateIntentEnabled",
                configured(CreateIntentTool.class, "autoCreateIntentEnabled"));

        String result = tool.execute(createCall(), context());

        verifyNoInteractions(intentService);
        assertThat(result).contains("自动新建意图已关闭");
    }

    @Test
    void createNewIntentToolPositiveControlWritesWhenSwitchIsOn() throws Exception {
        CreateIntentTool tool = new CreateIntentTool();
        AIIntentService intentService = mock(AIIntentService.class);
        when(intentService.createIntent(any())).thenAnswer(inv -> inv.getArgument(0));
        ReflectionTestUtils.setField(tool, "aiIntentService", intentService);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(tool, "autoCreateIntentEnabled", true);

        tool.execute(createCall(), context());

        verify(intentService).createIntent(any());
    }

    private static ToolCall createCall() {
        return ToolCall.builder().id("c1").function(ToolCall.FunctionCall.builder()
                .name("create_new_intent")
                .arguments("{\"intentCode\":\"NEW_SHIFT_STATS\",\"intentName\":\"班组换线统计\","
                        + "\"category\":\"QUERY\",\"keywords\":[\"换线\",\"班组\"]}")
                .build()).build();
    }

    private static Map<String, Object> context() {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("factoryId", "F001");
        ctx.put("userId", 55L);
        ctx.put("userRole", "factory_super_admin");
        return ctx;
    }
}

package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.cache.SemanticCacheHit;
import com.cretas.aims.dto.conversation.ConversationContext;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.AnalysisRouterService;
import com.cretas.aims.service.ConversationMemoryService;
import com.cretas.aims.service.ConversationService;
import com.cretas.aims.service.SemanticCacheService;
import com.cretas.aims.service.intent.IntentAccessModeFilter;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SSE-DENY-WORDING-1203: 流式入口 ({@link SseStreamingService#executeStream}) 意图权限门拒绝时,
 * 用户看到的文案不带权限码; 查询说「查看此数据」, 写说「执行此操作」; 有权限的人照常拿到数据。
 *
 * <p>走真实入口: executeStream → 识别 → 意图权限门 → streamNoPermission / 执行, 只把 SSE 发送、识别、
 * 权限门判定、工具分发换成桩。写判定用真的 {@link IntentAccessModeFilter} + {@link WriteGuardService}
 * (声明优先: 绑定工具的 accessMode), 与生产装配一致。
 */
class SseIntentDenyWordingContractTest {
    private static final String FACTORY = "F-DENY";
    private static final long USER_ID = 77L;
    private static final String ROLE = "operator";
    /** 任何权限码形态 (模块:动作) 都不能出现在给用户的文字里 */
    private static final Pattern PERMISSION_CODE = Pattern.compile("[a-z_]+:[a-z_]+");

    private RequestAttributes previous;

    @AfterEach
    void restoreRequest() {
        if (previous == null) RequestContextHolder.resetRequestAttributes();
        else RequestContextHolder.setRequestAttributes(previous);
    }

    @Test
    void deniedQueryUsesViewWordingAndNoPermissionCode() throws Exception {
        Fixture f = new Fixture(queryIntent(), ToolExecutor.AccessMode.READ);
        f.deny("warehouse:read_write");
        try {
            IntentExecuteResponse r = f.ask("成品入库单状态怎么样");

            assertThat(r.getStatus()).isEqualTo("NO_PERMISSION");
            assertThat(r.getMessage())
                    .isEqualTo("你没有查看此数据的权限（查询成品入库单状态）。如需开通请联系管理员。");
            assertNoCode(r);
            assertThat(f.completeStatus()).isEqualTo("NO_PERMISSION");
            verify(f.gate).check(any(), eq(USER_ID), eq(ROLE));
            verify(f.dispatch, never()).executeWithTool(any(), anyString(), any(), any(), any(), anyString(), any());
        } finally {
            f.close();
        }
    }

    @Test
    void deniedWriteUsesActionWordingAndNoPermissionCode() throws Exception {
        Fixture f = new Fixture(writeIntent(), ToolExecutor.AccessMode.WRITE);
        f.deny("material:write");
        try {
            IntentExecuteResponse r = f.ask("新建一个原料批次");

            assertThat(r.getStatus()).isEqualTo("NO_PERMISSION");
            assertThat(r.getMessage())
                    .isEqualTo("你没有执行此操作的权限（创建原料批次）。如需开通请联系管理员。");
            assertThat(r.getMessage()).doesNotContain("查看此数据");
            assertNoCode(r);
            verify(f.gate).check(any(), eq(USER_ID), eq(ROLE));
        } finally {
            f.close();
        }
    }

    @Test
    void authorizedUserStillGetsData() throws Exception {
        Fixture f = new Fixture(queryIntent(), ToolExecutor.AccessMode.READ);
        try {
            IntentExecuteResponse r = f.ask("成品入库单状态怎么样");

            assertThat(r.getStatus()).isNotEqualTo("NO_PERMISSION");
            assertThat(r.getMessage()).doesNotContain("权限");
            assertThat(r.getResultData()).isEqualTo(Map.of("rows", List.of(Map.of("receiptNo", "FG-001"))));
            verify(f.gate).check(any(), eq(USER_ID), eq(ROLE));
            verify(f.dispatch).executeWithTool(any(), anyString(), any(), any(), any(), anyString(), any());
        } finally {
            f.close();
        }
    }

    private static void assertNoCode(IntentExecuteResponse r) {
        for (String text : new String[]{r.getMessage(), r.getFormattedText()}) {
            assertThat(text).isNotBlank()
                    .doesNotContain(":read").doesNotContain(":write").doesNotContain("需要权限")
                    .contains("如需开通请联系管理员");
            assertThat(PERMISSION_CODE.matcher(text).find()).as("permission code in: %s", text).isFalse();
        }
    }

    private static AIIntentConfig queryIntent() {
        return AIIntentConfig.builder().id("q").factoryId(FACTORY).businessType("FACTORY")
                .intentCode("WAREHOUSE_FINISHED_GOODS_RECEIPT_STATUS").intentName("查询成品入库单状态")
                .intentCategory("QUERY").sensitivityLevel("LOW").requiresApproval(false)
                .toolName("finished_goods_receipt_status").requiredPermission("warehouse:read_write")
                .isActive(true).build();
    }

    private static AIIntentConfig writeIntent() {
        return AIIntentConfig.builder().id("w").factoryId(FACTORY).businessType("FACTORY")
                .intentCode("MATERIAL_BATCH_CREATE").intentName("创建原料批次")
                .intentCategory("DATA_OPERATION").sensitivityLevel("MEDIUM").requiresApproval(false)
                .toolName("material_batch_create").requiredPermission("material:write")
                .isActive(true).build();
    }

    private final class Fixture implements AutoCloseable {
        final AIIntentService aiIntentService = mock(AIIntentService.class);
        final SemanticCacheService cache = mock(SemanticCacheService.class);
        final ToolRegistry registry = mock(ToolRegistry.class);
        final ToolDispatchService dispatch = mock(ToolDispatchService.class);
        final IntentPermissionGate gate = mock(IntentPermissionGate.class);
        final BusinessTypeGate businessTypeGate = mock(BusinessTypeGate.class);
        final ConversationMemoryService memory = mock(ConversationMemoryService.class);
        final SseStreamingService service;
        final List<Object[]> events = new CopyOnWriteArrayList<>();
        final CountDownLatch terminal = new CountDownLatch(1);
        final AIIntentConfig intent;

        Fixture(AIIntentConfig intent, ToolExecutor.AccessMode toolMode) {
            this.intent = intent;
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER_ID, FACTORY, ROLE));
            previous = RequestContextHolder.getRequestAttributes();
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

            ToolExecutor tool = mock(ToolExecutor.class);
            when(tool.getToolName()).thenReturn(intent.getToolName());
            when(tool.getAccessMode()).thenReturn(toolMode);
            when(tool.getParametersSchema()).thenReturn(
                    Map.of("type", "object", "properties", Map.of(), "required", List.of()));
            when(registry.getExecutor(intent.getToolName())).thenReturn(Optional.of(tool));
            when(registry.isToolEnabledForFactory(FACTORY, intent.getToolName())).thenReturn(true);

            when(gate.check(any(), any(), anyString())).thenReturn(IntentPermissionGate.PermissionCheck.allowed());
            when(businessTypeGate.check(anyString(), any())).thenReturn(Optional.empty());
            when(businessTypeGate.resolveDomain(FACTORY)).thenReturn("FACTORY");
            when(cache.queryCache(anyString(), anyString())).thenReturn(SemanticCacheHit.miss(0L));
            ConversationContext owner = ConversationContext.builder().sessionId("s-deny").factoryId(FACTORY)
                    .userId(USER_ID).recentMessages(new ArrayList<>()).build();
            when(memory.getOrCreateContext(eq(FACTORY), eq(USER_ID), org.mockito.ArgumentMatchers.<String>argThat(id -> id != null && id.matches("[0-9a-f]{8}-[0-9a-f-]{27,}"))))
                    .thenAnswer(inv -> ConversationContext.builder().sessionId(inv.getArgument(2)).factoryId(FACTORY)
                            .userId(USER_ID).recentMessages(new ArrayList<>()).build());
            when(memory.getOrCreateContext(eq(FACTORY), eq(USER_ID), isNull())).thenReturn(owner);
            when(aiIntentService.recognizeIntentWithConfidence(
                    anyString(), eq(FACTORY), eq(3), any(), eq(ROLE), any(), any(), any(), any()))
                    .thenAnswer(inv -> IntentMatchResult.builder()
                            .bestMatch(intent).confidence(0.99d)
                            .matchMethod(IntentMatchResult.MatchMethod.KEYWORD)
                            .requiresConfirmation(false)
                            .questionType(IntentKnowledgeBase.QuestionType.OPERATIONAL_COMMAND)
                            .build());
            when(aiIntentService.getIntentByCode(FACTORY, intent.getIntentCode())).thenReturn(Optional.of(intent));
            when(dispatch.executeWithTool(any(), anyString(), any(), any(), any(), anyString(), any()))
                    .thenReturn(IntentExecuteResponse.builder().intentRecognized(true)
                            .intentCode(intent.getIntentCode()).intentName(intent.getIntentName())
                            .status("COMPLETED").message("查到 1 张成品入库单")
                            .formattedText("查到 1 张成品入库单")
                            .resultData(Map.of("rows", List.of(Map.of("receiptNo", "FG-001")))).build());

            WriteGuardService writeGuard = new WriteGuardService();
            IntentAccessModeFilter accessModeFilter =
                    new IntentAccessModeFilter(mock(IntentConfigManagementService.class), writeGuard, registry);

            ObjectMapper mapper = new ObjectMapper();
            service = spy(new SseStreamingService(aiIntentService, cache, mock(IntentKnowledgeBase.class),
                    mock(AnalysisRouterService.class), mapper, registry, dispatch,
                    mock(DynamicToolSelectionService.class), mock(DashScopeClient.class),
                    mock(DashScopeConfig.class)));
            ReflectionTestUtils.setField(service, "writeConversationAdmission", mock(WriteConversationAdmission.class));
            ReflectionTestUtils.setField(service, "intentPermissionGate", gate);
            ReflectionTestUtils.setField(service, "businessTypeGate", businessTypeGate);
            ReflectionTestUtils.setField(service, "conversationMemoryService", memory);
            ReflectionTestUtils.setField(service, "conversationService", mock(ConversationService.class));
            ReflectionTestUtils.setField(service, "writeGuardService", writeGuard);
            ReflectionTestUtils.setField(service, "intentAccessModeFilter", accessModeFilter);
            try {
                doAnswer(inv -> {
                    String name = inv.getArgument(1, String.class);
                    events.add(new Object[]{name, inv.getArgument(2)});
                    if ("complete".equals(name) || "error".equals(name)) terminal.countDown();
                    return null;
                }).when(service).sendSseEvent(any(), anyString(), any());
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }

        void deny(String code) {
            when(gate.check(any(), eq(USER_ID), eq(ROLE)))
                    .thenReturn(IntentPermissionGate.PermissionCheck.denied(code));
        }

        IntentExecuteResponse ask(String input) throws InterruptedException {
            service.executeStream(FACTORY, IntentExecuteRequest.builder().userInput(input).build(), USER_ID, ROLE);
            assertThat(terminal.await(10, TimeUnit.SECONDS)).as("stream terminated").isTrue();
            return events.stream().filter(e -> "result".equals(e[0])).map(e -> e[1])
                    .filter(IntentExecuteResponse.class::isInstance).map(IntentExecuteResponse.class::cast)
                    .reduce((first, last) -> last).orElseThrow(() -> new AssertionError("no result event: "
                            + events.stream().map(e -> e[0] + "=" + e[1]).toList()));
        }

        Object completeStatus() {
            return events.stream().filter(e -> "complete".equals(e[0])).map(e -> e[1])
                    .filter(Map.class::isInstance).map(m -> ((Map<?, ?>) m).get("status"))
                    .reduce((first, last) -> last).orElse(null);
        }

        @Override
        public void close() {
            service.destroy();
        }
    }
}

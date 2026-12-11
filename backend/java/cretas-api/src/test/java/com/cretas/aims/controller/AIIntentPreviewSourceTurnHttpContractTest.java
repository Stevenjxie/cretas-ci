package com.cretas.aims.controller;

import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.IntentExecutorService;
import com.cretas.aims.service.KeywordEffectivenessService;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.impl.IntentConfigRollbackService;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.cretas.aims.utils.JwtUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B600 (B559 红线审低危): 流式确认卡的引用 {@code sourceTurnId} 经真实 HTTP 入口
 * {@code POST /api/mobile/{factoryId}/ai-intents/preview} 进到预览服务。之前只有服务层断言,
 * 请求体字段改名 / 入口清洗把它丢掉都照不出 (丢了以后流式卡片永远记不上 CONFIRMED)。
 * 同时钉住: 入口照旧去掉调用方自带的确认权 (forceExecute), 身份取自 JWT 而不是请求体;
 * 引用格式不对不让整个预览 400 (它只是审计引用, 下游按 UUID 校验后忽略)。
 */
class AIIntentPreviewSourceTurnHttpContractTest {

    private static final String FACTORY = "F006";
    private static final String TOKEN = "jwt-user-7";
    private static final String SOURCE = "0f8fad5b-d9cb-469f-a165-70867728950e";

    private IntentExecutorService executor;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        executor = mock(IntentExecutorService.class);
        JwtUtil jwtUtil = mock(JwtUtil.class);
        when(jwtUtil.getUserIdFromToken(TOKEN)).thenReturn(7L);
        when(jwtUtil.getRoleFromToken(TOKEN)).thenReturn("sales");
        when(executor.preview(eq(FACTORY), any(IntentExecuteRequest.class), eq(7L), eq("sales")))
                .thenReturn(IntentExecuteResponse.builder().status("PREVIEW").intentCode("ORDER_CREATE").build());
        AIIntentConfigController controller = new AIIntentConfigController(mock(AIIntentService.class), executor,
                mock(KeywordEffectivenessService.class), mock(IntentConfigRollbackService.class),
                mock(ParameterExtractionLearningService.class), jwtUtil, mock(IntentConfigManagementService.class));
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void previewHttpEntryCarriesTheStreamCardReferenceAndStripsCallerConfirmation() throws Exception {
        mvc.perform(post("/api/mobile/" + FACTORY + "/ai-intents/preview")
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userInput\":\"给老张家下五十斤卤鸭腿\",\"intentCode\":\"ORDER_CREATE\","
                                + "\"sourceTurnId\":\"" + SOURCE + "\",\"forceExecute\":true}"))
                .andExpect(status().isOk());

        IntentExecuteRequest seen = captured();
        assertThat(seen.getSourceTurnId()).isEqualTo(SOURCE);
        assertThat(seen.getIntentCode()).isEqualTo("ORDER_CREATE");
        assertThat(seen.getForceExecute()).isFalse();
    }

    @Test
    void malformedReferenceDoesNotRejectThePreviewRequest() throws Exception {
        mvc.perform(post("/api/mobile/" + FACTORY + "/ai-intents/preview")
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userInput\":\"x\",\"intentCode\":\"ORDER_CREATE\",\"sourceTurnId\":\"not-a-uuid\"}"))
                .andExpect(status().isOk());

        assertThat(captured().getSourceTurnId()).isEqualTo("not-a-uuid");
    }

    private IntentExecuteRequest captured() {
        ArgumentCaptor<IntentExecuteRequest> request = ArgumentCaptor.forClass(IntentExecuteRequest.class);
        verify(executor).preview(eq(FACTORY), request.capture(), eq(7L), eq("sales"));
        return request.getValue();
    }
}

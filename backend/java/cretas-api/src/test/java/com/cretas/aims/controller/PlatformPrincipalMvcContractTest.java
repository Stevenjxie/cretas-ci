package com.cretas.aims.controller;

import com.cretas.aims.ai.tool.gateway.AuthenticatedToolPrincipalFactory;
import com.cretas.aims.ai.tool.gateway.PrincipalType;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.IntentExecutorService;
import com.cretas.aims.utils.JwtUtil;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class PlatformPrincipalMvcContractTest {
    private static final AuthenticatedActor PLATFORM =
            new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 7L, null, "super_admin");

    @Test
    void missingCaptureCannotBecomeAFactoryUserAfterWorkerScopeCloses() {
        try (var empty = AuthenticatedActor.trustedAsyncScope(null)) {
            try (var captured = AuthenticatedActor.trustedAsyncScope(PLATFORM)) {
                assertThat(AuthenticatedToolPrincipalFactory.interactiveType(7L)).isEqualTo(PrincipalType.PLATFORM_USER);
            }
            assertThatThrownBy(() -> AuthenticatedToolPrincipalFactory.interactiveType(7L))
                    .isInstanceOf(SecurityException.class).hasMessage("Authenticated actor type is unavailable");
        }
    }

    @Test
    void factoryUserDenialKeepsOriginalSuccessEnvelope() throws Exception {
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "LOCAL_B05", "operator");
        var executor = mock(IntentExecutorService.class);
        var jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("factory-test")).thenReturn(42L);
        when(jwt.getRoleFromToken("factory-test")).thenReturn("operator");
        when(executor.execute(eq("LOCAL_B05"), any(), eq(42L), eq("operator"))).thenAnswer(invocation -> {
            assertThat(AuthenticatedToolPrincipalFactory.interactiveType(42L)).isEqualTo(PrincipalType.FACTORY_USER);
            return IntentExecuteResponse.builder().status("DENIED").message("无权执行该操作").build();
        });
        var controller = new AIIntentConfigController(null, executor, null, null, null, jwt, null);
        MockMvcBuilders.standaloneSetup(controller).build()
                .perform(post("/api/mobile/LOCAL_B05/ai-intents/execute")
                        .header("Authorization", "Bearer factory-test")
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                        .contentType("application/json").content("{\"userInput\":\"确认\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.status").value("DENIED"))
                .andExpect(jsonPath("$.data.message").value("无权执行该操作"))
                .andExpect(jsonPath("$.message").value("无权执行该操作"));
    }

    @Test
    void platformDispatchRefusalIsForbiddenWithOriginalStatusAndMessage() throws Exception {
        var executor = mock(IntentExecutorService.class);
        var jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("local-test")).thenReturn(7L);
        when(jwt.getRoleFromToken("local-test")).thenReturn("super_admin");
        when(executor.execute(eq("LOCAL_B05"), any(), eq(7L), eq("super_admin"))).thenAnswer(invocation -> {
            assertThat(AuthenticatedToolPrincipalFactory.interactiveType(7L)).isEqualTo(PrincipalType.PLATFORM_USER);
            return IntentExecuteResponse.builder().status("DENIED").message("平台账号暂不能执行工厂写操作").build();
        });
        var controller = new AIIntentConfigController(null, executor, null, null, null, jwt, null);
        MockMvcBuilders.standaloneSetup(controller).build()
                .perform(post("/api/mobile/LOCAL_B05/ai-intents/execute")
                        .header("Authorization", "Bearer local-test")
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, PLATFORM)
                        .contentType("application/json").content("{\"userInput\":\"确认\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(403))
                .andExpect(jsonPath("$.data.status").value("DENIED"))
                .andExpect(jsonPath("$.message").value("平台账号暂不能执行工厂写操作"));
    }
}

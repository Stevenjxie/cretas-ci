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

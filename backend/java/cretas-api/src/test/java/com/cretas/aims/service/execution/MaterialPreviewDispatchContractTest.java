package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.intent.IntentPreviewToken;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.PreviewTokenService;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.cretas.aims.ai.tool.impl.material.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import java.util.stream.Stream;

class MaterialPreviewDispatchContractTest {
    private final WriteGuardService guard = new WriteGuardService();
    private final User user = new User();
    private static final String FACTORY = "F006";
    private static final long USER = 42L;

    private final ObjectMapper mapper = new ObjectMapper();
    private final DashScopeClient model = mock(DashScopeClient.class);
    private ToolDispatchService dispatch;
    private PreviewTokenService previewTokenService;

    @BeforeEach
    void setUp() {
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        dispatch = new ToolDispatchService(
                registry,
                mapper,
                model,
                mock(ToolCallRedundancyService.class),
                mock(SelfCorrectionService.class),
                mock(CorrectionAgentService.class),
                mock(ExternalVerifierService.class),
                mock(ToolResultValidatorService.class),
                mock(ParameterExtractionLearningService.class));
        previewTokenService = mock(PreviewTokenService.class);
        ReflectionTestUtils.setField(dispatch, "previewTokenService", previewTokenService);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", guard);
        when(previewTokenService.createBoundToken(any())).thenReturn(IntentPreviewToken.builder()
                .token("tok-1").commandDigest("digest-1").expiresAt(LocalDateTime.now().plusMinutes(5)).build());
        var users = mock(UserRepository.class);
        user.setId(USER);
        user.setFactoryId(FACTORY);
        when(users.findById(USER)).thenReturn(Optional.of(user));
        var permissions = mock(PermissionService.class);
        when(permissions.hasAnyPermission(any(), any(String[].class))).thenReturn(true);
        var rbac = new ToolRbacGuard();
        ReflectionTestUtils.setField(rbac, "userRepository", users);
        ReflectionTestUtils.setField(rbac, "permissionService", permissions);
        var enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", rbac);
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", enforcer);
        var chain = new ToolPermissionChain(enforcer, mock(FrontlineAiWriteGrantService.class));
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", new WriteConversationAdmission(chain, registry, null));

    }

    static Stream<ToolExecutor> tools() {
        return Stream.of(new AbacaWeightLogTool(), new BatchConsumptionAdjustTool(), new MaterialAdjustQuantityTool(),
                new MaterialBatchConsumeTool(), new MaterialBatchReleaseTool(), new MaterialBatchReserveTool(),
                new MaterialUpdateTool());
    }

    @ParameterizedTest
    @MethodSource("tools")
    void requiresConfirmationAndRoutesToSafePreview(ToolExecutor tool) {
        assertThat(call(tool, false, Map.of()).getStatus()).isEqualTo("WRITE_CONFIRM_REQUIRED");
        var response = call(tool, true, Map.of());
        assertThat(response.getStatus()).as(tool.getToolName()).isEqualTo("NEED_MORE_INFO");
        org.mockito.Mockito.verifyNoInteractions(previewTokenService);
    }

    private IntentExecuteResponse call(ToolExecutor tool, boolean preview, Map<String, Object> params) {
        String role = "factory_super_admin";
        String code = tool.getToolName().toUpperCase(Locale.ROOT);
        user.setRoleCode(role);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, FACTORY, role);
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            var request = IntentExecuteRequest.builder().intentCode(code).previewOnly(preview)
                    .userInput("操作").context(new HashMap<>(params)).build();
            return dispatch.executeWithTool(tool, FACTORY, request, AIIntentConfig.builder()
                    .intentCode(code).intentName(tool.getDescription()).intentCategory("DATA_OPERATION")
                    .toolName(tool.getToolName()).build(), USER, role, null);
        }
    }

}

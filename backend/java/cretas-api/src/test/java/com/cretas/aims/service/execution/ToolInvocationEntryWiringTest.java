package com.cretas.aims.service.execution;

import com.cretas.aims.ai.audit.AiTurnToolTrace;
import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.gateway.ToolInvocationEntry;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.skill.SkillContext;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.repository.ToolEmbeddingRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.impl.ToolRouterServiceImpl;
import com.cretas.aims.service.skill.impl.SkillExecutorImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AI-LLM-TOOLS-P01 ①: 旧执行路径的真实入口方法都经过 {@link ToolInvocationEntry}。
 *
 * <p>判据 = 入口才写的 {@link AiTurnToolTrace} 行 (路径自己不写), 以及入口拒绝时工具没被调用。
 * 路径 C/F/SOP/MCP 由源码闸 {@code ToolInvocationEntrySourceGateTest} 保证不再有直接 execute。
 */
class ToolInvocationEntryWiringTest {

    private static final String FACTORY = "F001";
    private static final Long USER_ID = 22L;
    private static final String ROLE = "factory_super_admin";
    private final WriteGuardService writeGuard = new WriteGuardService();

    @BeforeEach
    void clearBefore() {
        // INT: the collector only records inside an open turn (HTTP filter / AiTurnContext opens it in production)
        AiTurnToolTrace.clear();
        AiTurnToolTrace.beginTurn();
    }

    @AfterEach
    void clearAfter() {
        AiTurnToolTrace.clear();
    }

    private static ToolRbacEnforcer permissiveEnforcer() {
        PermissionService perm = mock(PermissionService.class);
        when(perm.hasAnyPermission(any(), any(String[].class))).thenReturn(true);
        UserRepository userRepo = mock(UserRepository.class);
        User u = new User();
        u.setId(USER_ID);
        u.setFactoryId(FACTORY);
        u.setRoleCode(ROLE);
        when(userRepo.findById(any())).thenReturn(Optional.of(u));
        ToolRbacGuard guard = new ToolRbacGuard();
        ReflectionTestUtils.setField(guard, "userRepository", userRepo);
        ReflectionTestUtils.setField(guard, "permissionService", perm);
        ToolRbacEnforcer enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", guard);
        return enforcer;
    }

    private static ToolPermissionChain permissiveChain() {
        return new ToolPermissionChain(permissiveEnforcer(),
                new com.cretas.aims.service.intent.FrontlineAiWriteGrantService(
                        mock(com.cretas.aims.repository.config.AiFrontlineIntentGrantRepository.class),
                        new WriteGuardService(),
                        mock(com.cretas.aims.service.intent.IntentConfigManagementService.class),
                        mock(ToolRegistry.class)));
    }

    private static ToolExecutor writeTool() throws Exception {
        ToolExecutor t = mock(ToolExecutor.class);
        when(t.getToolName()).thenReturn("material_batch_delete");
        when(t.getActionType()).thenReturn(ToolExecutor.ActionType.DELETE);
        when(t.execute(any(), any())).thenReturn("{\"success\":true,\"message\":\"已删除\"}");
        return t;
    }

    private static Map<String, Object> ctx() {
        Map<String, Object> c = new HashMap<>();
        c.put("factoryId", FACTORY);
        c.put("userId", USER_ID);
        c.put("userRole", ROLE);
        return c;
    }

    private static Throwable unwrap(Exception e) {
        return e instanceof InvocationTargetException && e.getCause() != null ? e.getCause() : e;
    }

    // ---------------- SITE B: ToolDispatchService#executeWithTool ----------------

    @Test
    @DisplayName("SITE B: 已确认的写工具经入口执行 (入口登记 OK 行)")
    void siteB_confirmedWriteRunsThroughEntry() throws Exception {
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        ToolDispatchService dispatch = new ToolDispatchService(registry, new ObjectMapper(),
                mock(DashScopeClient.class),
                mock(com.cretas.aims.service.calibration.ToolCallRedundancyService.class),
                mock(com.cretas.aims.service.calibration.SelfCorrectionService.class),
                mock(com.cretas.aims.service.calibration.CorrectionAgentService.class),
                mock(com.cretas.aims.service.calibration.ExternalVerifierService.class),
                mock(com.cretas.aims.service.calibration.ToolResultValidatorService.class),
                mock(com.cretas.aims.service.ParameterExtractionLearningService.class));
        ReflectionTestUtils.setField(dispatch, "writeGuardService", writeGuard);
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", permissiveEnforcer());
        ToolExecutor tool = writeTool();
        AIIntentConfig intent = AIIntentConfig.builder().intentCode("MATERIAL_BATCH_DELETE").intentName("删除物料批次")
                .intentCategory("DATA_OP").sensitivityLevel("HIGH").requiresApproval(false)
                .toolName("material_batch_delete").build();
        IntentExecuteRequest request = IntentExecuteRequest.builder().intentCode(intent.getIntentCode())
                .userInput("删除批次 B001").context(writeGuard.withServerConfirmation(Map.of())).build();

        IntentExecuteResponse response = dispatch.executeWithTool(tool, FACTORY, request, intent, USER_ID, ROLE,
                (com.cretas.aims.dto.intent.IntentMatchResult) null);

        assertThat(response.getStatus()).isNotEqualTo("WRITE_CONFIRM_REQUIRED");
        verify(tool, times(1)).execute(any(), any());
        assertThat(AiTurnToolTrace.snapshot()).extracting(AiTurnToolTrace.Entry::toolName, AiTurnToolTrace.Entry::status)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("material_batch_delete", AiTurnToolTrace.STATUS_OK));
    }

    // ---------------- SITE E: ToolRouterServiceImpl#executeSingleTool ----------------

    private ToolRouterServiceImpl router(ToolExecutor tool) {
        ToolRouterServiceImpl router = new ToolRouterServiceImpl();
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getExecutor("material_batch_delete")).thenReturn(Optional.of(tool));
        ReflectionTestUtils.setField(router, "toolRegistry", registry);
        ReflectionTestUtils.setField(router, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(router, "toolEmbeddingRepository", mock(ToolEmbeddingRepository.class));
        ReflectionTestUtils.setField(router, "writeGuardService", writeGuard);
        ReflectionTestUtils.setField(router, "toolPermissionChain", permissiveChain());
        return router;
    }

    @Test
    @DisplayName("SITE E: 未确认的写工具被入口拒绝 (REFUSED_WRITE 行, 工具未执行); 确认后经入口执行")
    void siteE_writeGateLivesInEntry() throws Exception {
        ToolExecutor tool = writeTool();
        Method m = ToolRouterServiceImpl.class.getDeclaredMethod("executeSingleTool", String.class, Map.class);
        m.setAccessible(true);
        ToolRouterServiceImpl router = router(tool);

        Throwable refused = null;
        try {
            m.invoke(router, "material_batch_delete", ctx());
        } catch (Exception e) {
            refused = unwrap(e);
        }
        assertThat(refused).isInstanceOf(ToolInvocationEntry.Refused.class)
                .hasMessageContaining("W0 write-guard").hasMessageContaining("material_batch_delete");
        verify(tool, never()).execute(any(), any());
        assertThat(AiTurnToolTrace.snapshot()).extracting(AiTurnToolTrace.Entry::status)
                .containsExactly(AiTurnToolTrace.STATUS_REFUSED_WRITE);

        AiTurnToolTrace.beginTurn();
        m.invoke(router, "material_batch_delete", writeGuard.withServerConfirmation(ctx()));
        verify(tool, times(1)).execute(any(), any());
        assertThat(AiTurnToolTrace.snapshot()).extracting(AiTurnToolTrace.Entry::status)
                .containsExactly(AiTurnToolTrace.STATUS_OK);
    }

    // ---------------- SITE D: SkillExecutorImpl#executeSingleTool ----------------

    @Test
    @DisplayName("SITE D: 未确认的写工具被入口拒绝; 确认后经入口执行, 工具拿到的上下文不含确认标记")
    void siteD_writeGateLivesInEntry() throws Exception {
        ToolExecutor tool = writeTool();
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getExecutor("material_batch_delete")).thenReturn(Optional.of(tool));
        when(registry.isToolEnabledForFactory(eq(FACTORY), eq("material_batch_delete"))).thenReturn(true);
        SkillExecutorImpl skill = new SkillExecutorImpl(registry, mock(DashScopeClient.class), new ObjectMapper());
        ReflectionTestUtils.setField(skill, "writeGuardService", writeGuard);
        ReflectionTestUtils.setField(skill, "toolPermissionChain", permissiveChain());
        SkillContext skillContext = SkillContext.builder().factoryId(FACTORY).userId(String.valueOf(USER_ID))
                .userRole(ROLE).build();
        Method m = SkillExecutorImpl.class.getDeclaredMethod("executeSingleTool", String.class, Map.class,
                SkillContext.class);
        m.setAccessible(true);

        Throwable refused = null;
        try {
            m.invoke(skill, "material_batch_delete", new HashMap<>(), skillContext);
        } catch (Exception e) {
            refused = unwrap(e);
        }
        assertThat(refused).isInstanceOf(ToolInvocationEntry.Refused.class);
        verify(tool, never()).execute(any(), any());

        AiTurnToolTrace.beginTurn();
        m.invoke(skill, "material_batch_delete", writeGuard.withServerConfirmation(new HashMap<>()), skillContext);
        org.mockito.ArgumentCaptor<Map<String, Object>> passed = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(tool, times(1)).execute(any(), passed.capture());
        assertThat(writeGuard.isConfirmed(passed.getValue())).as("marker must not reach the tool").isFalse();
        assertThat(AiTurnToolTrace.snapshot()).extracting(AiTurnToolTrace.Entry::toolName)
                .containsExactly("material_batch_delete");
    }
}

package com.cretas.aims.security;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.controller.SopController;
import com.cretas.aims.dto.sop.SopUploadResponse;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.mcp.MCPProtocol.MCPRequest;
import com.cretas.aims.mcp.MCPServerAdapter;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.smartbi.AiAgentRuleRepository;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.OssService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.SopAgentOrchestrator;
import com.cretas.aims.service.crew.DigitalCrewExecutionGate;
import com.cretas.aims.service.execution.ToolPermissionChain;
import com.cretas.aims.service.impl.SopAgentOrchestratorImpl;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import com.cretas.aims.service.workflow.SandboxedSpelEvaluator;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ServiceToolSubjectWiringContractTest {
    private static final String FACTORY = "F006";
    private static final Long ID = 42L;
    private static final String ROLE = "production_manager";
    private static final String PERMISSION = "production:read_write";
    private static final AuthenticatedActor FACTORY_ACTOR =
            new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, ID, FACTORY, ROLE);
    private static final AuthenticatedActor PLATFORM_ACTOR =
            new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, ID, null, "super_admin");

    private final ToolRegistry registry = mock(ToolRegistry.class);
    private final UserRepository users = mock(UserRepository.class);
    private final PermissionService permissions = mock(PermissionService.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final WriteGuardService writeGuard = new WriteGuardService();
    private final User user = new User();
    private final ToolRbacGuard guard = new ToolRbacGuard();
    private ToolPermissionChain chain;

    @BeforeEach
    void wireRealPermissionChain() {
        user.setId(ID);
        user.setFactoryId(FACTORY);
        user.setRoleCode(ROLE);
        user.setIsActive(true);
        when(users.findById(ID)).thenReturn(Optional.of(user));
        when(permissions.hasAnyPermission(any(User.class), any(String[].class))).thenReturn(true);
        ReflectionTestUtils.setField(guard, "userRepository", users);
        ReflectionTestUtils.setField(guard, "permissionService", permissions);
        ToolRbacEnforcer enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", guard);
        chain = new ToolPermissionChain(enforcer, new FrontlineAiWriteGrantService(null, writeGuard, null, registry));
    }

    @Test
    void sopUploadCarriesAuthenticatedSubjectOnRequestAndAsyncWorker() throws Exception {
        List<Thread> executionThreads = new CopyOnWriteArrayList<>();
        List<Thread> metadataThreads = new CopyOnWriteArrayList<>();
        registerReadTool("sop_parse_document", executionThreads, false);
        registerReadTool("sop_analyze_complexity", null, false);
        ToolExecutor updater = registerReadTool("sku_update_complexity", metadataThreads, false);
        when(updater.getAccessMode()).thenReturn(ToolExecutor.AccessMode.WRITE);
        when(updater.getActionType()).thenReturn(ToolExecutor.ActionType.WRITE);
        when(updater.requiresPermission()).thenReturn(true);
        when(updater.hasPermission(ROLE)).thenReturn(true);

        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (var spring = new AnnotationConfigApplicationContext()) {
            spring.register(AsyncConfiguration.class, SopAgentOrchestratorImpl.class);
            spring.registerBean("taskExecutor", ExecutorService.class, () -> worker);
            spring.registerBean(ToolRegistry.class, () -> registry);
            spring.registerBean(UserRepository.class, () -> users);
            spring.registerBean(PermissionService.class, () -> permissions);
            spring.registerBean(ToolPermissionChain.class, () -> chain);
            spring.registerBean(WriteGuardService.class, () -> writeGuard);
            spring.registerBean(ObjectMapper.class, () -> mapper);
            spring.registerBean(SandboxedSpelEvaluator.class);
            spring.registerBean(AiAgentRuleRepository.class, () -> mock(AiAgentRuleRepository.class));
            spring.refresh();
            SopController controller = new SopController(spring, null, mock(OssService.class),
                    spring.getBean(SopAgentOrchestrator.class));

            SopUploadResponse denied = upload(controller, PLATFORM_ACTOR);
            assertThat(denied.getAnalysisResultMap()).containsEntry("success", false);
            assertThat(denied.getAnalysisResult().getSuccess()).isFalse();
            assertThat(denied.getAnalysisResult().getErrorMessage()).contains("本厂用户");
            worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertThat(executionThreads).isEmpty();
            assertThat(metadataThreads).isEmpty();
            verifyNoInteractions(users);

            SopUploadResponse accepted = upload(controller, FACTORY_ACTOR);
            assertThat(accepted.getAnalysisResultMap()).containsEntry("success", true);
            assertThat(accepted.getAnalysisResult().getSuccess()).isTrue();
            Thread asyncThread = worker.submit(Thread::currentThread).get(5, TimeUnit.SECONDS);
            assertThat(executionThreads).containsExactly(Thread.currentThread());
            assertThat(metadataThreads).containsExactly(Thread.currentThread());
            assertThat(asyncThread).isNotSameAs(Thread.currentThread());

            assertThat(upload(controller, FACTORY_ACTOR, false).getAnalysisResult()).isNull();
            worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertThat(executionThreads).containsExactly(Thread.currentThread(), asyncThread);
            assertThat(metadataThreads).containsExactly(Thread.currentThread(), asyncThread);

            executionThreads.clear();
            metadataThreads.clear();
            CountDownLatch queued = new CountDownLatch(1);
            worker.submit(() -> queued.await(5, TimeUnit.SECONDS));
            try {
                assertThat(upload(controller, FACTORY_ACTOR, false).getAnalysisResult()).isNull();
                when(permissions.hasAnyPermission(user, SopAgentOrchestrator.UPLOAD_PERMISSION)).thenReturn(false);
            } finally {
                queued.countDown();
            }
            worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertThat(executionThreads).isEmpty();
            assertThat(metadataThreads).isEmpty();
        } finally {
            worker.shutdownNow();
        }
    }

    @EnableAsync
    static class AsyncConfiguration {}

    @Test
    void mcpAdmissionAndActualToolUseTheConfiguredSubject() throws Exception {
        List<Thread> executions = new CopyOnWriteArrayList<>();
        registerReadTool("material_batch_query", executions, true);
        when(registry.isToolEnabledForFactory(FACTORY, "material_batch_query")).thenReturn(true);
        MCPServerAdapter adapter = mcp(ID.toString());
        ReflectionTestUtils.setField(adapter, "toolPermissionChain", chain);
        MCPRequest request = MCPRequest.builder().id("mcp-1")
                .params(Map.of("name", "material_batch_query", "arguments", Map.of())).build();

        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(requestFor(null)));
        try {
            assertThat(adapter.callTool(request, "test-key").getStatusCode().value()).isEqualTo(200);
            user.setIsActive(false);
            assertThat(adapter.callTool(request, "test-key").getStatusCode().value()).isEqualTo(403);
            user.setIsActive(true);
            user.setFactoryId("F007");
            assertThat(adapter.callTool(request, "test-key").getStatusCode().value()).isEqualTo(403);
            user.setFactoryId(FACTORY);
            user.setRoleCode("operator");
            assertThat(adapter.callTool(request, "test-key").getStatusCode().value()).isEqualTo(403);
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
        assertThat(executions).containsExactly(Thread.currentThread());
    }

    @Test
    void mcpRejectsNonPositiveConfiguredUserIdAtStartup() {
        for (String id : List.of("0", "-1")) {
            assertThatThrownBy(() -> mcp(id)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("cretas.mcp.principal.user-id");
        }
    }

    @Test
    void digitalCrewChecksCandidateWhenRequestBelongsToAnotherFactoryUser() throws Exception {
        registerReadTool("crew_review_tool", null, true);
        AIIntentConfig intent = new AIIntentConfig();
        intent.setToolName("crew_review_tool");
        AIIntentService intents = mock(AIIntentService.class);
        when(intents.getIntentByCode(FACTORY, "CREW_REVIEW")).thenReturn(Optional.of(intent));
        DigitalCrewExecutionGate gate = new DigitalCrewExecutionGate(intents, registry, chain);
        AuthenticatedActor requestActor =
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, ID + 1, FACTORY, ROLE);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(requestFor(requestActor)));
        try {
            assertThat(gate.denyReason(FACTORY, user, "CREW_REVIEW")).isEmpty();
            when(permissions.hasAnyPermission(any(User.class), any(String[].class))).thenReturn(false);
            assertThat(gate.denyReason(FACTORY, user, "CREW_REVIEW")).isPresent();
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    private MCPServerAdapter mcp(String userId) {
        return new MCPServerAdapter(registry, mapper, writeGuard, users, "test-key", FACTORY, userId, ROLE,
                "material_batch_query");
    }

    private SopUploadResponse upload(SopController controller, AuthenticatedActor uploader) {
        return upload(controller, uploader, true);
    }

    private SopUploadResponse upload(SopController controller, AuthenticatedActor uploader, boolean autoAnalyze) {
        MockMultipartFile file = new MockMultipartFile("file", "test.pdf", "application/pdf", new byte[] {1});
        return controller.uploadSop(FACTORY, file, "SKU1", null, autoAnalyze, requestFor(uploader))
                .getData();
    }

    private static MockHttpServletRequest requestFor(AuthenticatedActor actor) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, actor);
        return request;
    }

    private ToolExecutor registerReadTool(String name, List<Thread> executions, boolean requiresModulePermission)
            throws Exception {
        ToolExecutor tool = mock(ToolExecutor.class);
        when(tool.getToolName()).thenReturn(name);
        when(tool.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        when(tool.getActionType()).thenReturn(ToolExecutor.ActionType.READ);
        when(tool.getRequiredPermissions()).thenReturn(requiresModulePermission ? Set.of(PERMISSION) : Set.of());
        when(registry.getExecutor(name)).thenReturn(Optional.of(tool));
        when(tool.execute(any(ToolCall.class), anyMap())).thenAnswer(invocation -> {
            Map<String, Object> context = invocation.getArgument(1);
            if (executions != null) {
                executions.add(Thread.currentThread());
            }
            assertThat(context).containsEntry(ToolRbacGuard.SUBJECT_KEY, FACTORY_ACTOR);
            if (requiresModulePermission) {
                assertThat(guard.hasAnyPermission(context, PERMISSION)).isTrue();
            }
            return "{\"success\":true,\"data\":{}}";
        });
        return tool;
    }
}

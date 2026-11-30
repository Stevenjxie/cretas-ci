package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.*;
import com.cretas.aims.ai.tool.impl.purchase.PurchaseOrderCreateTool;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.conversation.ConversationSession;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.AIIntentConfigRepository;
import com.cretas.aims.repository.conversation.ConversationSessionRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.impl.ConversationServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.intent.ControlledPurchaseTaskExecutionService;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WriteConversationAdmissionContractTest {
    private static final String CODE = "PURCHASE_ORDER_CREATE";
    private final ConversationSessionRepository sessions = mock(ConversationSessionRepository.class);
    private final AIIntentService intents = mock(AIIntentService.class);
    private final ToolRegistry registry = mock(ToolRegistry.class);
    private final PurchaseOrderCreateTool tool = new PurchaseOrderCreateTool(mock(ControlledPurchaseTaskExecutionService.class));
    private final AIIntentConfig intent = AIIntentConfig.builder().intentCode(CODE).intentName("创建采购单")
            .toolName("purchase_order_create").build();
    private final WriteConversationAdmission admission;

    WriteConversationAdmissionContractTest() {
        User viewer = new User(); viewer.setId(10L); viewer.setFactoryId("F006"); viewer.setRoleCode("viewer");
        User admin = new User(); admin.setId(11L); admin.setFactoryId("F006"); admin.setRoleCode("procurement_manager");
        UserRepository users = mock(UserRepository.class);
        when(users.findById(10L)).thenReturn(Optional.of(viewer));
        when(users.findById(11L)).thenReturn(Optional.of(admin));
        ToolRbacGuard guard = new ToolRbacGuard();
        ReflectionTestUtils.setField(guard, "userRepository", users);
        PermissionServiceImpl permissions = new PermissionServiceImpl();
        ReflectionTestUtils.setField(permissions, "platformRepo", mock(com.cretas.aims.repository.permission.PlatformRolePermissionRepository.class));
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", mock(com.cretas.aims.repository.config.FactoryModuleConfigRepository.class));
        ReflectionTestUtils.setField(guard, "permissionService", permissions);
        ToolRbacEnforcer rbac = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(rbac, "rbacGuard", guard);
        FrontlineAiWriteGrantService frontline = mock(FrontlineAiWriteGrantService.class);
        when(frontline.denyReason(anyString(), anyString(), any(), any())).thenReturn(Optional.empty());
        admission = new WriteConversationAdmission(new ToolPermissionChain(rbac, frontline), registry, intents);
        when(intents.getIntentByCode("F006", CODE)).thenReturn(Optional.of(intent));
        when(registry.getExecutor("purchase_order_create")).thenReturn(Optional.of(tool));
        when(registry.isToolEnabledForFactory("F006", "purchase_order_create")).thenReturn(true);
    }

    private AuthenticatedActor.ActorScope actor(long id, String role) {
        return AuthenticatedActor.trustedAsyncScope(new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, "F006", role));
    }

    private ConversationServiceImpl conversations() {
        var service = new ConversationServiceImpl(sessions, mock(AIIntentConfigRepository.class), null, null);
        ReflectionTestUtils.setField(service, "writeConversationAdmission", admission);
        return service;
    }

    private IntentExecutionOrchestrator orchestrator(AIIntentConfigRepository repository) {
        var result = new IntentExecutionOrchestrator(intents, null, null, null, null, null,
                new ObjectMapper(), null, null, null, null, registry, null, null, null, null, null, null, null, null);
        ReflectionTestUtils.setField(result, "intentConfigRepository", repository);
        ReflectionTestUtils.setField(result, "writeConversationAdmission", admission);
        ReflectionTestUtils.setField(result, "writeGuardService", new WriteGuardService());
        return result;
    }

    @Test void explicitWriteStopsAtToolPermissionBeforeConfirmation() {
        var entry = orchestrator(mock(AIIntentConfigRepository.class));
        try (var ignored = actor(10, "viewer")) {
            var response = entry.explicitIntentStopBeforeExecution("F006",
                    IntentExecuteRequest.builder().userInput("创建采购单").build(), intent, 10L, "viewer", null);
            assertThat(response.getStatus()).isEqualTo("NO_PERMISSION");
            assertThat(response.getMessage()).contains("没有权限");
        }
    }

    @Test void directAdmissionRejectsForeignConfigEvenForAuthorizedProcurement() {
        intent.setFactoryId("F002");
        try (var ignored = actor(11, "procurement_manager")) {
            assertThat(admission.check(tool, "F006", 11L, intent)).isPresent();
            intent.setFactoryId("F006");
            assertThat(admission.check(tool, "F006", 11L, intent)).isEmpty();
            intent.setFactoryId(null);
            assertThat(admission.check(tool, "F006", 11L, intent)).isEmpty();
        }
    }

    @Test void choiceLookupDeniesBeforeReadingChoiceParameter() {
        ToolExecutor choiceTool = mock(ToolExecutor.class, withSettings().extraInterfaces(ParameterChoiceResolver.class));
        WriteConversationAdmission denied = mock(WriteConversationAdmission.class);
        when(denied.check(eq(choiceTool), eq("F006"), eq(10L), eq(intent)))
                .thenReturn(Optional.of("没有权限"));
        ToolDispatchService dispatch = new ToolDispatchService(registry, new ObjectMapper(), null, null,
                null, null, null, null, null);
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", denied);
        var result = dispatch.askWhichOneBeforeWriteGuard(choiceTool, "F006",
                IntentExecuteRequest.builder().userInput("创建采购单").build(), intent, 10L, "viewer", true);
        assertThat(result.getStatus()).isEqualTo("NO_PERMISSION");
        verify((ParameterChoiceResolver) choiceTool, never()).choiceParameter();
    }

    @Test void codeOwnedPurchaseAndReadIntentsWorkWithoutDatabaseRows() {
        var repository = mock(AIIntentConfigRepository.class);
        var entry = orchestrator(repository);
        ReflectionTestUtils.setField(admission, "orchestrator", entry);
        ToolExecutor read = mock(ToolExecutor.class);
        when(read.getToolName()).thenReturn(SupplierComparisonReadIntent.TOOL);
        when(read.getVersion()).thenReturn(SupplierComparisonReadIntent.VERSION);
        when(read.isEnabled()).thenReturn(true);
        when(read.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        when(read.getActionType()).thenReturn(ToolExecutor.ActionType.READ);
        when(read.requiresPermission()).thenReturn(true);
        when(read.getRequiredPermissions()).thenReturn(SupplierComparisonReadIntent.PERMISSIONS);
        when(registry.getExecutor(SupplierComparisonReadIntent.TOOL)).thenReturn(Optional.of(read));
        when(repository.findSupplierComparisonAuthority(SupplierComparisonReadIntent.CODE)).thenReturn(List.of());
        try (var ignored = actor(11, "procurement_manager")) {
            assertThat(conversations().startParameterCollection("F006", 11L, CODE, "采购", List.of(), List.of())
                    .getMessage()).doesNotContain("没有权限");
            assertThat(conversations().startParameterCollection("F006", 11L, SupplierComparisonReadIntent.CODE,
                    "比价", List.of(), List.of()).getMessage()).doesNotContain("没有权限");
            var readSession = ConversationSession.createForParameterCollection("F006", 11L,
                    SupplierComparisonReadIntent.CODE, List.of(), "比价");
            when(sessions.findBySessionIdAndFactoryIdAndUserId("read", "F006", 11L))
                    .thenReturn(Optional.of(readSession));
            assertThat(conversations().continueConversation("F006", 11L, "read", "继续")
                    .getMessage()).doesNotContain("没有权限");
            assertThat(admission.byIntent("F006", 11L, "UNKNOWN_INTENT")).isPresent();
        }
    }

    @Test void startDeniesBeforeCreatingSession() {
        try (var ignored = actor(10, "viewer")) {
            var result = conversations().startParameterCollection("F006", 10L, CODE, "采购", List.of(), List.of());
            assertThat(result.getMessage()).contains("没有权限");
            verifyNoInteractions(sessions);
        }
    }

    @Test void continuationDeniesBeforeChangingSession() {
        var session = ConversationSession.createForParameterCollection("F006", 10L, CODE, List.of(), "问题");
        when(sessions.findBySessionIdAndFactoryIdAndUserId("s", "F006", 10L)).thenReturn(Optional.of(session));
        try (var ignored = actor(10, "viewer")) {
            var result = conversations().continueConversation("F006", 10L, "s", "回答");
            assertThat(result.getMessage()).contains("没有权限");
            verify(sessions, never()).save(any());
            assertThat(session.getCurrentRound()).isEqualTo(1);
        }
    }

    @Test void dispatchDeniesBeforeExtractingParameters() {
        ToolDispatchService dispatch = new ToolDispatchService(registry, new ObjectMapper(), null, null, null, null, null, null, null);
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", admission);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
        var request = IntentExecuteRequest.builder().userInput("创建采购单").build();
        try (var ignored = actor(10, "viewer")) {
            assertThat(dispatch.executeWithTool(tool, "F006", request, intent, 10L, "viewer", null).getStatus()).isEqualTo("NO_PERMISSION");
        }
    }

    @Test void previewDeniesBeforeExtractingParameters() {
        ToolDispatchService dispatch = new ToolDispatchService(registry, new ObjectMapper(), null, null, null, null, null, null, null);
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", admission);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
        ControlledPurchaseTaskExecutionService purchase = mock(ControlledPurchaseTaskExecutionService.class);
        when(purchase.previewParameters(anyString(), anyMap())).thenReturn(java.util.Map.of());
        ReflectionTestUtils.setField(dispatch, "controlledPurchase", purchase);
        var request = IntentExecuteRequest.builder().userInput("创建采购单").build();
        try (var ignored = actor(10, "viewer")) {
            assertThat(dispatch.executeToolPreview(tool, "F006", request, intent, 10L, "viewer").getStatus()).isEqualTo("NO_PERMISSION");
        }
    }

    @Test void resumeDeniesWithoutChangingSuspendedSession() {
        var session = ConversationSession.createForParameterCollection("F006", 10L, CODE, List.of(), "问题");
        session.setSessionId("s"); session.suspend(LocalDateTime.now().minusHours(1));
        when(sessions.findSuspendedByFactoryAndUser("F006", 10L)).thenReturn(List.of(session));
        var service = new ConversationTaskStateService(sessions); service.setEnabled(true);
        ReflectionTestUtils.setField(service, "writeConversationAdmission", admission);
        try (var ignored = actor(10, "viewer")) {
            var result = service.tryResume("F006", 10L, "继续", s -> Optional.empty(), s -> List.of());
            assertThat(result).isPresent(); assertThat(result.get().denied()).isTrue();
            assertThat(session.getStatus()).isEqualTo(ConversationSession.SessionStatus.SUSPENDED);
            verify(sessions, never()).save(any());
            verify(sessions, never()).cancelActiveSessionsForUser(anyString(), anyLong(), any());
        }
    }

    @Test void otherFactoryIntentCannotAuthorizeResume() {
        var entry = orchestrator(mock(AIIntentConfigRepository.class));
        ReflectionTestUtils.setField(admission, "orchestrator", entry);
        var other = AIIntentConfig.builder().factoryId("F002").intentCode("PERIOD_REOPEN")
                .toolName("purchase_order_create").build();
        when(intents.getIntentByCode("F006", "PERIOD_REOPEN")).thenReturn(Optional.empty());
        when(intents.getIntentByCode("PERIOD_REOPEN")).thenReturn(Optional.of(other));
        var session = ConversationSession.createForParameterCollection("F006", 11L, "PERIOD_REOPEN", List.of(), "问题");
        session.setSessionId("foreign"); session.suspend(LocalDateTime.now().minusHours(1));
        when(sessions.findSuspendedByFactoryAndUser("F006", 11L)).thenReturn(List.of(session));
        var service = new ConversationTaskStateService(sessions); service.setEnabled(true);
        ReflectionTestUtils.setField(service, "writeConversationAdmission", admission);
        try (var ignored = actor(11, "procurement_manager")) {
            var result = service.tryResume("F006", 11L, "继续", s -> Optional.empty(), s -> List.of());
            assertThat(result).isPresent(); assertThat(result.get().denied()).isTrue();
            assertThat(session.getStatus()).isEqualTo(ConversationSession.SessionStatus.SUSPENDED);
            verify(sessions, never()).save(any());
            verify(sessions, never()).cancelActiveSessionsForUser(anyString(), anyLong(), any());
            verify(intents, never()).getIntentByCode("PERIOD_REOPEN");
        }
    }

    @Test void selectedResumeDeniesWithoutChangingSuspendedSession() {
        var session = ConversationSession.createForParameterCollection("F006", 10L, CODE, List.of(), "问题");
        session.setSessionId("s"); session.suspend(LocalDateTime.now().minusHours(1));
        when(sessions.findSuspendedByFactoryAndUser("F006", 10L)).thenReturn(List.of(session));
        var service = new ConversationTaskStateService(sessions); service.setEnabled(true);
        ReflectionTestUtils.setField(service, "writeConversationAdmission", admission);
        try (var ignored = actor(10, "viewer")) {
            var result = service.tryResumeSelectedTask("F006", 10L, CODE, "继续", false, s -> List.of(), null);
            assertThat(result).isPresent(); assertThat(result.get().denied()).isTrue();
            assertThat(session.getStatus()).isEqualTo(ConversationSession.SessionStatus.SUSPENDED);
            verify(sessions, never()).save(any());
            verify(sessions, never()).cancelActiveSessionsForUser(anyString(), anyLong(), any());
        }
    }

    @Test void procurementManagerIsAllowedByTheSameChain() {
        try (var ignored = actor(11, "procurement_manager")) {
            var result = conversations().startParameterCollection("F006", 11L, CODE, "采购", List.of(), List.of());
            assertThat(result.getMessage()).doesNotContain("没有权限");
            verify(sessions).save(any());
        }
    }
}

package com.cretas.aims.controller;

import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.execution.IntentPermissionGate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AIIntentPermissionPreflightContractTest {
    private static final String FACTORY = "FACTORY-A";
    private static final String INTENT = "WORK_PROCESS_TASK_COMPLETE";
    private static final String PERMISSION = "processing:read_write";
    private static final String PRECHECK = "/api/mobile/{factoryId}/ai-intents/{intentCode}/permission";

    private final AIIntentService intents = mock(AIIntentService.class);
    private final UserRepository users = mock(UserRepository.class);
    private final PermissionService permissions = mock(PermissionService.class);
    private MockMvc http;

    @BeforeEach
    void setUp() {
        ToolRbacGuard guard = new ToolRbacGuard();
        ReflectionTestUtils.setField(guard, "userRepository", users);
        ReflectionTestUtils.setField(guard, "permissionService", permissions);
        IntentPermissionGate gate = new IntentPermissionGate();
        ReflectionTestUtils.setField(gate, "rbacGuard", guard);
        AIIntentConfigController controller = new AIIntentConfigController(intents, null, null, null, null, null, null);
        ReflectionTestUtils.setField(controller, "intentPermissionGate", gate);
        http = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void declaredPermissionUsesTheSameGateAsExecutionForBothOutcomes() throws Exception {
        when(intents.getIntentByCode(FACTORY, INTENT)).thenReturn(Optional.of(AIIntentConfig.builder()
                .intentCode(INTENT).requiredPermission(PERMISSION).quotaCost(3).build()));
        User viewer = factoryUser(1L);
        User operator = factoryUser(2L);
        when(permissions.hasAnyPermission(viewer, PERMISSION)).thenReturn(false);
        when(permissions.hasAnyPermission(operator, PERMISSION)).thenReturn(true);
        // The old role-list answer would say yes to this viewer: the declared permission code must decide instead.
        when(intents.hasPermission(FACTORY, INTENT, "viewer")).thenReturn(true);

        http.perform(get(PRECHECK, FACTORY, INTENT).param("userRole", "factory_super_admin")
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor(1L, "viewer")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.hasPermission").value(false))
                .andExpect(jsonPath("$.data.userRole").value("viewer"))
                .andExpect(jsonPath("$.data.quotaCost").value(3));
        http.perform(get(PRECHECK, FACTORY, INTENT)
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor(2L, "operator")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.hasPermission").value(true));
        verify(permissions).hasAnyPermission(viewer, PERMISSION);
        verify(permissions).hasAnyPermission(operator, PERMISSION);
        verify(intents, never()).hasPermission(anyString(), anyString(), anyString());
    }

    @Test
    void legacyIntentUsesTheAuthenticatedRole() throws Exception {
        String legacy = "LEGACY_INTENT";
        when(intents.getIntentByCode(FACTORY, legacy))
                .thenReturn(Optional.of(AIIntentConfig.builder().intentCode(legacy).build()));
        when(intents.hasPermission(FACTORY, legacy, "viewer")).thenReturn(true);

        http.perform(get(PRECHECK, FACTORY, legacy).param("userRole", "unrelated_role")
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor(1L, "viewer")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.hasPermission").value(true));
        verifyNoInteractions(users, permissions);
    }

    @Test
    void missingIdentityIsUnauthorizedBeforeLookup() throws Exception {
        http.perform(get(PRECHECK, FACTORY, INTENT)).andExpect(status().isUnauthorized());
        verifyNoInteractions(intents, users, permissions);
    }

    private User factoryUser(long id) {
        User user = new User();
        user.setId(id);
        user.setFactoryId(FACTORY);
        when(users.findById(id)).thenReturn(Optional.of(user));
        return user;
    }

    private static AuthenticatedActor actor(long id, String role) {
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, FACTORY, role);
    }
}

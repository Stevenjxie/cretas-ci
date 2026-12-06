package com.cretas.aims.ai.tool;

import com.cretas.aims.ai.tool.impl.shipment.*;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.controller.ShipmentController;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.ShipmentRecordReadAccess;
import com.cretas.aims.service.ShipmentRecordService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.execution.ToolPermissionChain;
import com.cretas.aims.service.execution.TrustedExecutionContext;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import com.cretas.aims.testutil.PermissionRepositoryFixtures;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ShipmentRecordReadAccessContractTest {
    private final UserRepository users = mock(UserRepository.class);
    private final ShipmentRecordService service = mock(ShipmentRecordService.class);
    private final JwtUtil jwt = new JwtUtil();
    private MockMvc mvc;
    private ToolPermissionChain chain;
    private static final List<ToolExecutor> TOOLS = List.of(new ShipmentQueryTool(), new ShipmentByCustomerTool(),
            new ShipmentByDateTool(), new ShipmentStatsQueryTool(), new QueryTransportLineTool());

    @BeforeEach
    void setup() {
        PermissionServiceImpl permissions = new PermissionServiceImpl();
        PermissionRepositoryFixtures.installSuccessfulEmpty(permissions);
        ReflectionTestUtils.setField(jwt, "secret", "nonproduction-shipment-read-contract-secret-20261206");
        ReflectionTestUtils.setField(jwt, "expiration", 3600000L);
        JwtAuthInterceptor auth = new JwtAuthInterceptor();
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "userRepository", users);
        ReflectionTestUtils.setField(auth, "factoryRepository", mock(FactoryRepository.class));
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));
        when(service.getByFactoryId(anyString(), anyInt(), anyInt())).thenReturn(Page.empty());
        mvc = MockMvcBuilders.standaloneSetup(new ShipmentController(service))
                .addInterceptors(auth, new PermissionInterceptor(permissions, users, new ObjectMapper())).build();
        ToolRbacGuard guard = new ToolRbacGuard();
        ReflectionTestUtils.setField(guard, "userRepository", users);
        ReflectionTestUtils.setField(guard, "permissionService", permissions);
        ToolRbacEnforcer enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", guard);
        chain = new ToolPermissionChain(enforcer, new FrontlineAiWriteGrantService(
                mock(com.cretas.aims.repository.config.AiFrontlineIntentGrantRepository.class),
                new WriteGuardService(), mock(com.cretas.aims.service.intent.IntentConfigManagementService.class),
                mock(ToolRegistry.class)));
    }

    private User user(long id, String role) {
        User u = new User(); u.setId(id); u.setFactoryId("F006"); u.setRoleCode(role); u.setIsActive(true);
        when(users.findById(id)).thenReturn(Optional.of(u));
        when(users.findByIdAndFactoryId(id, "F006")).thenReturn(Optional.of(u));
        return u;
    }
    private String token(User user) {
        return "Bearer " + jwt.generateToken(user.getId(), "F006", "contract", user.getRoleCode());
    }

    @Test
    void httpUsesRealPermissionAndTenantInterceptors() throws Exception {
        User operator = user(101L, "operator");
        mvc.perform(get("/api/mobile/F006/shipments").header("Authorization", token(operator)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("权限")));
        verifyNoInteractions(service);
        for (User allowed : List.of(user(102L, "sales_manager"), user(103L, "warehouse_manager"))) {
            mvc.perform(get("/api/mobile/F006/shipments").header("Authorization", token(allowed)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
        }
        clearInvocations(service);
        mvc.perform(get("/api/mobile/F002/shipments").header("Authorization", token(user(104L, "sales_manager"))))
                .andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }

    @Test
    void toolsUseRealRbacChainAndRoleMatrix() {
        for (ToolExecutor tool : TOOLS) {
            for (String role : List.of("operator", "quality_inspector", "sales_manager", "warehouse_manager")) {
                long id = 200L + List.of("operator", "quality_inspector", "sales_manager", "warehouse_manager").indexOf(role);
                user(id, role);
                Map<String, Object> context = new HashMap<>();
                TrustedExecutionContext.enforcePrincipal(context, "F006", id, role);
                assertThat(chain.denyReason(tool, "F006", role, null, context).isPresent())
                        .as("%s / %s", tool.getToolName(), role)
                        .isEqualTo(role.equals("operator") || role.equals("quality_inspector"));
            }
        }
    }

    @Test
    void everyGetAndEveryToolUsesExactlyTheSameAnyOfRule() {
        assertThat(ShipmentRecordReadAccess.PERMISSIONS).containsExactlyInAnyOrder(
                "sales:read_write", "sales:read", "warehouse:read_write", "warehouse:read");
        int count = 0;
        for (var method : ShipmentController.class.getDeclaredMethods()) {
            RequestMapping mapping = method.getAnnotation(RequestMapping.class);
            boolean get = method.isAnnotationPresent(GetMapping.class) ||
                    (mapping != null && (mapping.method().length == 0 || Arrays.asList(mapping.method()).contains(RequestMethod.GET)));
            if (!get) continue;
            count++;
            RequirePermission gate = method.getAnnotation(RequirePermission.class);
            assertThat(gate).as(method.getName()).isNotNull();
            assertThat(Set.of(gate.value())).as(method.getName()).isEqualTo(ShipmentRecordReadAccess.PERMISSIONS);
            assertThat(gate.requireAll()).isFalse();
            assertThat(gate.alsoAny()).isEmpty();
        }
        assertThat(count).isGreaterThanOrEqualTo(7);
        for (ToolExecutor tool : TOOLS) {
            assertThat(tool.getRequiredPermissions()).as(tool.getToolName()).isEqualTo(ShipmentRecordReadAccess.PERMISSIONS);
            assertThat(tool.getAlsoRequiredPermissions()).isEmpty();
        }
    }
}

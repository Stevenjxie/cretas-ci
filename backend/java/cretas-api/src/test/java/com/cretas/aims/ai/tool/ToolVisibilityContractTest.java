package com.cretas.aims.ai.tool;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cretas.aims.ai.dto.Tool;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.gateway.ToolInvocationEntry;
import com.cretas.aims.ai.tool.gateway.readperm.ReadPermModeResolver;
import com.cretas.aims.ai.tool.gateway.readperm.ToolReadPermissionGate;
import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.finance.StatementAmountAccess;
import com.cretas.aims.service.impl.LlmIntentFallbackClientImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.*;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ToolVisibilityContractTest {
    private static final String F = "F006";
    private final MockEnvironment env = new MockEnvironment();
    private final ReadPermModeResolver modes = new ReadPermModeResolver(env, null);
    private final UserRepository users = mock(UserRepository.class);
    private final PermissionService permissions = mock(PermissionService.class);
    private final ToolRbacEnforcer rbac = new ToolRbacEnforcer();
    private final ToolRbacGuard rbacGuard = mock(ToolRbacGuard.class);
    private final WriteGuardService guard = new WriteGuardService();
    private final ToolReadPermissionGate gate = new ToolReadPermissionGate(modes, guard, users, permissions,
            mock(PriceVisibility.class), mock(StatementAmountAccess.class), new ObjectMapper());
    private final ToolRegistry registry = new ToolRegistry();

    ToolVisibilityContractTest() {
        ReflectionTestUtils.setField(registry, "readPermModes", modes);
        ReflectionTestUtils.setField(registry, "readPermissionGate", gate);
        ReflectionTestUtils.setField(registry, "rbacEnforcer", rbac);
        ReflectionTestUtils.setField(registry, "writeGuard", guard);
        ReflectionTestUtils.setField(rbac, "rbacGuard", rbacGuard);
        when(rbacGuard.roleOf(anyMap())).thenAnswer(a -> ((Map<?, ?>) a.getArgument(0)).get("userRole"));
        when(rbacGuard.hasAnyPermission(anyMap(), any(String[].class))).thenReturn(true);
        for (String name : List.of("customer_list", "customer_by_type", "customer_priority_query", "customer_purchase_history",
                "production_batch_count", "production_plan_open_list", "lineage_query", "material_catalog_search",
                "batch_full_trace", "batch_trace_by_customer_date", "indicator_alert", "indicator_comparison",
                "approval_pending_query", "trace_batch", "scale_list_devices", "undeclared_read", "material_stock_summary")) {
            registry.registerExternal(name, tool(name));
        }
    }

    private ToolExecutor tool(String name) {
        ToolExecutor t = mock(ToolExecutor.class);
        when(t.getToolName()).thenReturn(name);
        when(t.getDescription()).thenReturn(name);
        when(t.getParametersSchema()).thenReturn(Map.of("type", "object"));
        when(t.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        when(t.getActionType()).thenReturn(ToolExecutor.ActionType.READ);
        when(t.getRiskLevel()).thenReturn(ToolExecutor.RiskLevel.LOW);
        when(t.getDomainTags()).thenReturn(Set.of());
        when(t.getRequiredPermissions()).thenReturn(Set.of());
        when(t.getRequiredRoles()).thenReturn(Set.of());
        if (name.equals("indicator_alert") || name.equals("indicator_comparison")) {
            when(t.requiresPermission()).thenReturn(true);
            when(t.hasPermission(anyString())).thenAnswer(a -> a.getArgument(0).equals("factory_super_admin"));
            if (name.equals("indicator_comparison")) {
                when(t.getRequiredRoles()).thenReturn(Set.of("factory_super_admin"));
            }
        } else if (name.equals("material_stock_summary")) {
            when(t.requiresPermission()).thenReturn(true);
            when(t.getRequiredPermissions()).thenReturn(Set.of("inventory:read"));
        }
        return t;
    }

    private Map<String, Object> actor(String role, Set<String> grants) {
        User u = new User(); u.setId(7L); u.setFactoryId(F); u.setRoleCode(role); u.setIsActive(true);
        when(users.findById(7L)).thenReturn(Optional.of(u));
        when(permissions.hasAnyPermission(eq(u), any(String[].class))).thenAnswer(a ->
                Arrays.stream((String[]) a.getRawArguments()[1]).anyMatch(grants::contains));
        return Map.of("factoryId", F, "userId", 7L, "userRole", role);
    }

    private Set<String> names(Map<String, Object> c) {
        return registry.getToolDefinitionsForActor(c).stream().map(t -> t.getFunction().getName()).collect(Collectors.toSet());
    }

    private List<String> fallbackToolNames(IntentKnowledgeBase knowledgeBase, String role, String intentCode) {
        var client = new LlmIntentFallbackClientImpl(null, null, null, null, null, null, registry,
                null, null, null, null, knowledgeBase, null);
        List<Tool> tools = ReflectionTestUtils.invokeMethod(client, "getFilteredToolsForQuery",
                "", intentCode, null, role, F, 7L);
        return toolNames(tools);
    }

    private List<String> toolNames(List<Tool> tools) {
        return tools.stream().map(t -> t.getFunction().getName()).toList();
    }

    @Test void fullFallbackPreservesOffWithAndWithoutRole() {
        env.setProperty(ReadPermModeResolver.PROPERTY, "off");
        assertThat(fallbackToolNames(null, "warehouse_manager", null))
                .containsExactlyElementsOf(toolNames(registry.getToolDefinitionsForRole("warehouse_manager")))
                .contains("undeclared_read").doesNotContain("indicator_alert");
        assertThat(fallbackToolNames(null, null, null))
                .containsExactlyElementsOf(toolNames(registry.getAllToolDefinitions()))
                .contains("indicator_alert", "undeclared_read");
        verifyNoInteractions(rbacGuard, users, permissions);
    }

    @Test void fullFallbackEnforcesLegacyOnlyRoleGate() {
        env.setProperty(ReadPermModeResolver.PROPERTY, "enforce");
        actor("warehouse_manager", Set.of("warehouse:read", "analytics:read"));
        assertThat(fallbackToolNames(null, "warehouse_manager", null))
                .contains("material_catalog_search").doesNotContain("indicator_alert");
        actor("factory_super_admin", Set.of("warehouse:read", "analytics:read"));
        assertThat(fallbackToolNames(null, "factory_super_admin", null)).contains("indicator_alert");
    }

    @Test void domainCandidatesEnforceRbacWithActorContext() {
        env.setProperty(ReadPermModeResolver.PROPERTY, "enforce");
        var knowledgeBase = mock(IntentKnowledgeBase.class);
        when(knowledgeBase.getDomainFromIntentCode("CUSTOMER_LIST")).thenReturn(IntentKnowledgeBase.Domain.CUSTOMER);
        for (String name : List.of("customer_extra_1", "customer_extra_2")) {
            ToolExecutor extra = tool(name);
            when(extra.getRequiredPermissions()).thenReturn(Set.of("sales:read"));
            registry.registerExternal(name, extra);
        }
        var context = actor("warehouse_manager", Set.of("sales:read", "warehouse:read"));
        when(registry.getExecutor("customer_list").orElseThrow().getRequiredPermissions()).thenReturn(Set.of("finance:read"));
        when(rbacGuard.hasAnyPermission(eq(context), any(String[].class))).thenAnswer(a ->
                !Arrays.equals((String[]) a.getRawArguments()[1], new String[]{"finance:read"}));

        assertThat(fallbackToolNames(knowledgeBase, "warehouse_manager", "CUSTOMER_LIST"))
                .containsExactlyInAnyOrder("customer_by_type", "customer_priority_query", "customer_purchase_history",
                        "customer_extra_1", "customer_extra_2");
    }

    @Test void shadowKeepsLegacyAndLogsEachWouldHide() {
        Logger logger = (Logger) LoggerFactory.getLogger(ToolRegistry.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>(); logs.start(); logger.addAppender(logs);
        try {
            for (String role : List.of("factory_super_admin", "procurement_manager", "warehouse_manager", "finance_manager", "viewer")) {
                Map<String, Object> c = actor(role, Set.of("sales:read"));
                Set<String> result = names(c);
                assertThat(result).contains("customer_list", "material_catalog_search", "production_batch_count", "undeclared_read");
                assertThat(result.contains("indicator_alert")).isEqualTo(role.equals("factory_super_admin"));
                assertThat(logs.list.stream().map(ILoggingEvent::getFormattedMessage)).anyMatch(s ->
                        s.startsWith("tool_visibility_would_hide tool=material_catalog_search role=" + role + " factory=" + F + " reason=")
                                && s.endsWith("MISSING_PERMISSION"));
                logs.list.clear();
            }
        } finally { logger.detachAppender(logs); logs.stop(); }
    }

    @Test void shadowLogsWouldShowWithoutChangingLegacyVisibility() {
        Logger logger = (Logger) LoggerFactory.getLogger(ToolRegistry.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>(); logs.start(); logger.addAppender(logs);
        try {
            actor("warehouse_manager", Set.of("inventory:read", "warehouse:read"));
            assertThat(fallbackToolNames(null, "warehouse_manager", null))
                    .contains("material_catalog_search").doesNotContain("material_stock_summary");
            assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage).contains(
                    "tool_visibility_would_show tool=material_stock_summary role=warehouse_manager factory=" + F
                            + " reason=legacy_visibility_role");
        } finally { logger.detachAppender(logs); logs.stop(); }
    }

    @Test void enforceUsesDeclaredPermissionsAndAdditionalRole() {
        env.setProperty(ReadPermModeResolver.PROPERTY, "enforce");
        Map<String, Set<String>> grants = Map.of(
                "factory_super_admin", Set.of("sales:read", "production:read", "warehouse:read", "analytics:read"),
                "procurement_manager", Set.of("production:read", "warehouse:read"),
                "warehouse_manager", Set.of("production:read", "warehouse:read"),
                "finance_manager", Set.of("sales:read", "production:read", "analytics:read"),
                "viewer", Set.of("sales:read", "production:read", "warehouse:read", "analytics:read"));
        for (var entry : grants.entrySet()) {
            Set<String> result = names(actor(entry.getKey(), entry.getValue()));
            assertThat(result.contains("customer_list")).isEqualTo(entry.getValue().contains("sales:read"));
            assertThat(result.contains("customer_by_type")).isEqualTo(entry.getValue().contains("sales:read"));
            assertThat(result.contains("customer_priority_query")).isEqualTo(entry.getValue().contains("sales:read"));
            assertThat(result.contains("customer_purchase_history")).isEqualTo(entry.getValue().contains("sales:read"));
            assertThat(result).contains("production_batch_count").doesNotContain("undeclared_read");
            assertThat(result).contains("production_plan_open_list", "lineage_query", "approval_pending_query", "trace_batch", "scale_list_devices");
            assertThat(result.contains("material_catalog_search")).isEqualTo(entry.getValue().contains("warehouse:read"));
            assertThat(result.contains("batch_full_trace")).isEqualTo(entry.getValue().contains("warehouse:read") || entry.getValue().contains("sales:read"));
            assertThat(result.contains("batch_trace_by_customer_date")).isEqualTo(entry.getValue().contains("warehouse:read") || entry.getValue().contains("sales:read"));
            assertThat(result.contains("indicator_alert")).isEqualTo(entry.getKey().equals("factory_super_admin"));
            assertThat(result.contains("indicator_comparison")).isEqualTo(entry.getKey().equals("factory_super_admin"));
        }
    }

    @Test void invocationStillRejectsReadWithoutPermission() throws Exception {
        env.setProperty(ReadPermModeResolver.PROPERTY, "enforce");
        var previousHook = (ToolInvocationEntry.ReadPermissionHook)
                ReflectionTestUtils.getField(ToolInvocationEntry.class, "readPermissionHook");
        ToolInvocationEntry.installReadPermissionHook(gate);
        try {
            ToolExecutor t = registry.getExecutor("material_catalog_search").orElseThrow();
            var c = actor("finance_manager", Set.of("sales:read"));
            assertThatThrownBy(() -> ToolInvocationEntry.invoke(ToolInvocationEntry.Invocation
                    .of(ToolInvocationEntry.Site.TOOL_DISPATCH_B, t, ToolCall.of("1", t.getToolName(), "{}"), c)
                    .confirmRequired(guard, Map.of()).role(Optional::empty)))
                    .isInstanceOf(ToolInvocationEntry.Refused.class);
            verify(t, never()).execute(any(), any());
        } finally { ToolInvocationEntry.installReadPermissionHook(previousHook); }
    }
}

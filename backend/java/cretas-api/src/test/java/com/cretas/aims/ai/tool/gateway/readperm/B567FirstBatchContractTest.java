package com.cretas.aims.ai.tool.gateway.readperm;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.impl.shipment.ShipmentQueryTool;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.PermissionService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class B567FirstBatchContractTest {
    private static final List<String> CUSTOMER = List.of("customer_by_type", "customer_list",
            "customer_priority_query", "customer_purchase_history");
    private static final List<String> PRODUCTION = List.of("production_batch_count", "production_plan_open_list");
    private static final Set<String> NEEDS_DECISION = Set.of();
    private static final Set<String> BATCH = Set.of("approval_pending_query", "batch_full_trace",
            "batch_trace_by_customer_date", "customer_by_type", "customer_list", "customer_priority_query",
            "customer_purchase_history", "indicator_alert", "indicator_comparison", "lineage_query",
            "material_catalog_search", "production_batch_count", "production_plan_open_list",
            "scale_list_devices", "shipment_query", "trace_batch");

    @Test
    void everyBatchToolIsDeclaredOrExplicitlyNeedsDecision() {
        assertThat(BATCH).hasSize(16).containsAll(NEEDS_DECISION);
        assertThat(NEEDS_DECISION).isEmpty();
        for (String name : BATCH) {
            ToolExecutor executor = name.equals("shipment_query")
                    ? mock(ShipmentQueryTool.class, CALLS_REAL_METHODS) : tool(name);
            assertThat(ToolReadPermissionRegistry.resolve(executor).isPresent())
                    .as(name).isEqualTo(!NEEDS_DECISION.contains(name));
        }
    }

    @Test
    void explicitLoginOnlyAndEmptyDeclarationsAreDistinct() {
        assertThat(ToolReadPermissionRegistry.LOGIN_ONLY_TOOLS).contains(
                "approval_pending_query", "trace_batch", "scale_list_devices");
        assertThat(ToolReadPermissionRegistry.resolve(tool("unknown_empty"))).isEmpty();
        for (String name : ToolReadPermissionRegistry.LOGIN_ONLY_TOOLS) {
            assertThat(ToolReadPermissionRegistry.resolve(tool(name))).isPresent()
                    .get().satisfies(d -> assertThat(d.toolPermissions()).isEmpty());
        }
    }

    @Test
    void newDeclarationsEnforceRolesAndSameFactoryActivePrincipal() {
        User user = new User();
        user.setId(7L);
        user.setFactoryId("F006");
        user.setIsActive(true);
        UserRepository users = mock(UserRepository.class);
        when(users.findById(7L)).thenReturn(Optional.of(user));
        PermissionService permissions = mock(PermissionService.class);
        ToolReadPermissionGate gate = new ToolReadPermissionGate(null, null, users, permissions, null, null, null);
        Map<String, Object> context = Map.of("factoryId", "F006", "userId", 7L);
        for (String name : List.of("batch_full_trace", "batch_trace_by_customer_date")) {
            for (String allowed : List.of("sales:read", "sales:read_write", "warehouse:read", "warehouse:read_write"))
                check(gate, permissions, user, context, tool(name), allowed, "production:read");
            check(gate, permissions, user, context, tool(name), "sales:read", "analytics:read");
        }
        for (String name : List.of("indicator_alert", "indicator_comparison")) {
            for (String allowed : List.of("analytics:read", "analytics:read_write"))
                check(gate, permissions, user, context, tool(name), allowed, "production:read");
        }
        check(gate, permissions, user, context, tool("lineage_query"), "production:read", "sales:read");
        check(gate, permissions, user, context, tool("lineage_query"), "production:read_write", "sales:read");
        for (String name : ToolReadPermissionRegistry.LOGIN_ONLY_TOOLS) {
            assertThat(gate.denyReason(tool(name), context)).as(name).isEmpty();
            user.setFactoryId("OTHER");
            assertThat(gate.denyReason(tool(name), context)).as(name).contains(ToolReadPermissionGate.DenyReason.UNKNOWN_ACTOR);
            user.setFactoryId("F006");
            user.setIsActive(false);
            assertThat(gate.denyReason(tool(name), context)).as(name).contains(ToolReadPermissionGate.DenyReason.UNKNOWN_ACTOR);
            user.setIsActive(true);
            assertThat(gate.denyReason(tool(name), Map.of("factoryId", "F006"))).as(name)
                    .contains(ToolReadPermissionGate.DenyReason.UNKNOWN_ACTOR);
        }
    }

    @Test
    void allReadToolsWithEffectiveRbacCodesAgreeWithTheRegistry() throws Exception {
        var enforcer = new com.cretas.aims.ai.tool.ToolRbacEnforcer();
        int checked = 0;
        Set<String> pending = Set.of("bom_expansion_calculate", "business_link_query", "material_worker_count",
                "print_document", "scale_protocol_detect");
        for (ToolExecutor tool : ToolReadPermissionShadowProbeTest.readTools()) {
            String name = tool.getToolName();
            assertThat(ToolReadPermissionRegistry.resolve(tool).isPresent()).as(name)
                    .isEqualTo(!pending.contains(name));
            if (ToolReadPermissionRegistry.ROLE_TOOLS.contains(name)) {
                assertThat(tool.requiresPermission()).as(name).isTrue();
                assertThat(tool.hasPermission("viewer")).as(name).isFalse();
            }
            Set<String> codes = enforcer.resolveRequiredPermissions(tool);
            if (!codes.isEmpty()) {
                checked++;
                assertThat(ToolReadPermissionRegistry.resolve(tool)).as(tool.getToolName()).isPresent()
                        .get().extracting(ToolReadPermissionRegistry.ToolReadPermission::toolPermissions)
                        .isEqualTo(codes);
            }
        }
        assertThat(checked).isGreaterThan(100);
    }

    @Test
    void pageCodesAndExplicitLoginRemainDistinct() {
        assertThat(ToolReadPermissionRegistry.resolve(tool("indicator_query")).orElseThrow().toolPermissions())
                .containsExactlyInAnyOrder("analytics:read", "analytics:read_write");
        assertThat(ToolReadPermissionRegistry.resolve(tool("supplier_list")).orElseThrow().toolPermissions()).isEmpty();
        assertThat(ToolReadPermissionRegistry.resolve(tool("dahua_device_discovery")).orElseThrow().toolPermissions())
                .containsExactlyInAnyOrder("system:read_write", "equipment:read_write");
    }

    private ToolExecutor tool(String name) {
        ToolExecutor t = mock(ToolExecutor.class);
        when(t.getToolName()).thenReturn(name);
        when(t.getRequiredPermissions()).thenReturn(Set.of());
        return t;
    }

    @Test
    void declaredToolsUseTheirDomainPermissions() {
        User user = new User();
        user.setId(7L);
        user.setFactoryId("F006");
        user.setIsActive(true);
        UserRepository users = mock(UserRepository.class);
        when(users.findById(7L)).thenReturn(Optional.of(user));
        PermissionService permissions = mock(PermissionService.class);
        ToolReadPermissionGate gate = new ToolReadPermissionGate(null, null, users, permissions, null, null, null);
        Map<String, Object> context = Map.of("factoryId", "F006", "userId", 7L);
        for (String name : CUSTOMER) check(gate, permissions, user, context, tool(name), "sales:read", "production:read");
        for (String name : PRODUCTION) check(gate, permissions, user, context, tool(name), "production:read", "sales:read");
        check(gate, permissions, user, context, tool("material_catalog_search"), "warehouse:read", "sales:read");
        ShipmentQueryTool shipment = mock(ShipmentQueryTool.class, CALLS_REAL_METHODS);
        check(gate, permissions, user, context, shipment, "sales:read", "production:read");
    }

    private void check(ToolReadPermissionGate gate, PermissionService permissions, User user,
                       Map<String, Object> context, ToolExecutor tool, String allowed, String denied) {
        for (String held : List.of(denied, allowed)) {
            when(permissions.hasAnyPermission(eq(user), any(String[].class))).thenAnswer(invocation -> {
                String[] required = (String[]) invocation.getRawArguments()[1];
                return Set.of(required).contains(held);
            });
            Optional<ToolReadPermissionGate.DenyReason> result = gate.denyReason(tool, context);
            if (held.equals(allowed)) assertThat(result).as(tool.getToolName()).isEmpty();
            else assertThat(result).as(tool.getToolName()).contains(ToolReadPermissionGate.DenyReason.MISSING_PERMISSION);
        }
    }
}

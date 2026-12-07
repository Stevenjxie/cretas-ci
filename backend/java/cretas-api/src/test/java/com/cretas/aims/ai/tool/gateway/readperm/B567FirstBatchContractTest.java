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
    private static final Set<String> NEEDS_DECISION = Set.of("approval_pending_query", "batch_full_trace",
            "batch_trace_by_customer_date", "indicator_alert", "indicator_comparison", "lineage_query",
            "scale_list_devices", "trace_batch");
    private static final Set<String> BATCH = Set.of("approval_pending_query", "batch_full_trace",
            "batch_trace_by_customer_date", "customer_by_type", "customer_list", "customer_priority_query",
            "customer_purchase_history", "indicator_alert", "indicator_comparison", "lineage_query",
            "material_catalog_search", "production_batch_count", "production_plan_open_list",
            "scale_list_devices", "shipment_query", "trace_batch");

    @Test
    void everyBatchToolIsDeclaredOrExplicitlyNeedsDecision() {
        assertThat(BATCH).hasSize(16).containsAll(NEEDS_DECISION);
        for (String name : BATCH) {
            ToolExecutor executor = name.equals("shipment_query")
                    ? mock(ShipmentQueryTool.class, CALLS_REAL_METHODS) : tool(name);
            assertThat(ToolReadPermissionRegistry.resolve(executor).isPresent())
                    .as(name).isEqualTo(!NEEDS_DECISION.contains(name));
        }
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

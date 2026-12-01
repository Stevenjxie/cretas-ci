package com.cretas.aims.ai.tool.gateway;

import com.cretas.aims.ai.audit.AiTurnToolTrace;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.WriteGuardService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ToolInvocationEntryTest {

    private final WriteGuardService guard = new WriteGuardService();
    private final ToolCall call = ToolCall.of("id-1", "t", "{}");

    @BeforeEach
    void openTurn() {
        // INT: the collector only records inside an open turn (HTTP filter / AiTurnContext opens it in production)
        AiTurnToolTrace.clear();
        AiTurnToolTrace.beginTurn();
    }

    @AfterEach
    void clear() {
        AiTurnToolTrace.clear();
    }

    private static ToolExecutor tool(String name, boolean write) throws Exception {
        ToolExecutor t = mock(ToolExecutor.class);
        when(t.getToolName()).thenReturn(name);
        when(t.getActionType()).thenReturn(write ? ToolExecutor.ActionType.DELETE : ToolExecutor.ActionType.READ);
        when(t.getAccessMode()).thenReturn(write ? ToolExecutor.AccessMode.WRITE : ToolExecutor.AccessMode.READ);
        when(t.execute(any(), any())).thenReturn("{\"success\":true}");
        return t;
    }

    private static ToolInvocationEntry.RoleGate allow() {
        return Optional::empty;
    }

    @Test
    void unconfirmedWriteIsRefusedBeforeRoleGateAndNeverExecutes() throws Exception {
        ToolExecutor w = tool("customer_delete", true);
        boolean[] roleAsked = {false};
        assertThatThrownBy(() -> ToolInvocationEntry.invoke(ToolInvocationEntry.Invocation
                .of(ToolInvocationEntry.Site.TOOL_CHAIN_E, w, call, new HashMap<>())
                .confirmRequired(guard, Map.of("confirmed", true))
                .role(() -> {
                    roleAsked[0] = true;
                    return Optional.empty();
                })))
                .isInstanceOf(ToolInvocationEntry.Refused.class)
                .hasMessage("W0 write-guard: tool 'customer_delete' 需要显式确认后才能执行");
        assertThat(roleAsked[0]).isFalse();
        verify(w, never()).execute(any(), any());
        assertThat(AiTurnToolTrace.snapshot()).extracting(AiTurnToolTrace.Entry::status)
                .containsExactly(AiTurnToolTrace.STATUS_REFUSED_WRITE);
    }

    @Test
    void writeIntentFlagMakesReadToolRequireConfirmation() throws Exception {
        ToolExecutor r = tool("worker_assign_lookup", false);
        assertThatThrownBy(() -> ToolInvocationEntry.invoke(ToolInvocationEntry.Invocation
                .of(ToolInvocationEntry.Site.TOOL_DISPATCH_B, r, call, Map.of())
                .confirmRequired(guard, Map.of()).writeIntent(true).role(allow())))
                .isInstanceOf(ToolInvocationEntry.Refused.class);
        verify(r, never()).execute(any(), any());
    }

    @Test
    void roleDenialUsesGateMessage() throws Exception {
        ToolExecutor r = tool("report_finance", false);
        assertThatThrownBy(() -> ToolInvocationEntry.invoke(ToolInvocationEntry.Invocation
                .of(ToolInvocationEntry.Site.LLM_FALLBACK_F, r, call, Map.of())
                .confirmRequired(guard, Map.of())
                .role(() -> Optional.of("您没有权限"))))
                .isInstanceOf(ToolInvocationEntry.Refused.class)
                .hasMessage("您没有权限")
                .extracting(e -> ((ToolInvocationEntry.Refused) e).getReason())
                .isEqualTo(ToolInvocationEntry.Reason.PERMISSION_DENIED);
        verify(r, never()).execute(any(), any());
    }

    @Test
    void missingGuardOrRoleGateFailsClosed() throws Exception {
        ToolExecutor r = tool("x_query", false);
        assertThatThrownBy(() -> ToolInvocationEntry.invoke(ToolInvocationEntry.Invocation
                .of(ToolInvocationEntry.Site.AUTO_PLAN_C, r, call, Map.of()).role(allow())))
                .isInstanceOf(ToolInvocationEntry.Refused.class);
        assertThatThrownBy(() -> ToolInvocationEntry.invoke(ToolInvocationEntry.Invocation
                .of(ToolInvocationEntry.Site.AUTO_PLAN_C, r, call, Map.of()).confirmRequired(guard, Map.of())))
                .isInstanceOf(ToolInvocationEntry.Refused.class);
        verify(r, never()).execute(any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void confirmedWriteExecutesWithoutMarkerAndIsTraced() throws Exception {
        ToolExecutor w = tool("customer_delete", true);
        Map<String, Object> ctx = guard.withServerConfirmation(new HashMap<>(Map.of("factoryId", "F001")));
        String out = ToolInvocationEntry.invoke(ToolInvocationEntry.Invocation
                .of(ToolInvocationEntry.Site.SKILL_D, w, call, ctx)
                .confirmRequired(guard, ctx).role(allow()));
        assertThat(out).isEqualTo("{\"success\":true}");
        ArgumentCaptor<Map<String, Object>> passed = ArgumentCaptor.forClass(Map.class);
        verify(w).execute(any(), passed.capture());
        assertThat(guard.isConfirmed(passed.getValue())).isFalse();
        assertThat(passed.getValue()).containsEntry("factoryId", "F001");
        assertThat(AiTurnToolTrace.snapshot()).singleElement()
                .satisfies(e -> {
                    assertThat(e.toolName()).isEqualTo("customer_delete");
                    assertThat(e.status()).isEqualTo(AiTurnToolTrace.STATUS_OK);
                });
    }

    @Test
    void toolExceptionPropagatesAndIsTracedAsFailed() throws Exception {
        ToolExecutor r = tool("x_query", false);
        when(r.execute(any(), any())).thenThrow(new RuntimeException("boom"));
        assertThatThrownBy(() -> ToolInvocationEntry.invoke(ToolInvocationEntry.Invocation
                .of(ToolInvocationEntry.Site.MCP_READ, r, call, Map.of()).readOnly(guard)
                .role(ToolInvocationEntry.RoleGate.checkedWhileResolvingActor(ToolInvocationEntry.Site.MCP_READ))))
                .hasMessage("boom");
        assertThat(AiTurnToolTrace.snapshot()).extracting(AiTurnToolTrace.Entry::status)
                .containsExactly(AiTurnToolTrace.STATUS_FAILED);
    }

    @Test
    void readOnlyAndAllowlistPolicies() throws Exception {
        ToolExecutor w = tool("sku_update_complexity", true);
        assertThatThrownBy(() -> ToolInvocationEntry.invoke(ToolInvocationEntry.Invocation
                .of(ToolInvocationEntry.Site.MCP_READ, w, call, Map.of()).readOnly(guard).role(allow())))
                .isInstanceOf(ToolInvocationEntry.Refused.class);
        ToolInvocationEntry.invoke(ToolInvocationEntry.Invocation
                .of(ToolInvocationEntry.Site.SOP_CHAIN, w, call, Map.of())
                .allowlistedWritesOnly(guard, Set.of("sku_update_complexity")).role(allow()));
        ToolExecutor other = tool("inventory_adjust", true);
        assertThatThrownBy(() -> ToolInvocationEntry.invoke(ToolInvocationEntry.Invocation
                .of(ToolInvocationEntry.Site.SOP_CHAIN, other, call, Map.of())
                .allowlistedWritesOnly(guard, Set.of("sku_update_complexity")).role(allow())))
                .hasMessageContaining("SOP 自动流程不允许");
        verify(other, never()).execute(any(), any());
    }

    @Test
    void checkedWhileResolvingActorIsOnlyForRegisteredSites() {
        assertThatThrownBy(() -> ToolInvocationEntry.RoleGate.checkedWhileResolvingActor(
                ToolInvocationEntry.Site.TOOL_CHAIN_E)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void governedPathOnlyTracesAndExecutes() throws Exception {
        ToolExecutor w = tool("customer_delete", true);
        assertThat(ToolInvocationEntry.invokeGoverned(w, call, Map.of())).isEqualTo("{\"success\":true}");
        assertThat(AiTurnToolTrace.snapshot()).extracting(AiTurnToolTrace.Entry::toolName)
                .containsExactly("customer_delete");
    }
}

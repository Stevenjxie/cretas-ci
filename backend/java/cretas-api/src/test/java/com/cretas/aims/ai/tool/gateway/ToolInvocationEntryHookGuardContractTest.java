package com.cretas.aims.ai.tool.gateway;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.gateway.readperm.ReadPermModeResolver;
import com.cretas.aims.ai.tool.gateway.readperm.ToolReadPermissionGate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Optional;

import static com.cretas.aims.ai.tool.gateway.ToolInvocationEntry.Site.GOVERNED_GATEWAY;
import static com.cretas.aims.ai.tool.gateway.readperm.ReadPermModeResolver.Mode.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ToolInvocationEntryHookGuardContractTest {
    private final ToolExecutor tool = mock(ToolExecutor.class);
    private final ToolCall call = ToolCall.of("id", "lookup", "{}");
    private final Map<String, Object> context = Map.of("factoryId", "F1");
    private final String raw = new String("{\"amount\":123}");
    private final ReadPermModeResolver modes = mock(ReadPermModeResolver.class);
    private final ToolReadPermissionGate hook = spy(new ToolReadPermissionGate(modes, null, null, null, null, null, null));
    private ToolInvocationEntry.ReadPermissionHook previous;

    @BeforeEach
    void install() throws Exception {
        previous = ToolInvocationEntry.readPermissionHook();
        when(tool.getToolName()).thenReturn("lookup");
        when(tool.execute(call, context)).thenReturn(raw);
        when(modes.mode("F1")).thenReturn(SHADOW);
        doReturn(Optional.empty()).when(hook).beforeRead(GOVERNED_GATEWAY, tool, context);
        doReturn(raw).when(hook).afterRead(GOVERNED_GATEWAY, tool, context, raw);
        ToolInvocationEntry.installReadPermissionHook(hook);
    }

    @AfterEach
    void restore() {
        ToolInvocationEntry.installReadPermissionHook(previous);
    }

    private String invoke() throws Exception {
        return ToolInvocationEntry.invokeGoverned(tool, call, context);
    }

    @Test
    void shadowAfterPreservesIdentityAndLogsOnce() throws Exception {
        doThrow(new IllegalStateException("scan")).when(hook).afterRead(GOVERNED_GATEWAY, tool, context, raw);
        Logger logger = (Logger) LoggerFactory.getLogger(ToolInvocationEntry.class);
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        logger.addAppender(events);
        try {
            assertSame(raw, invoke());
            verify(tool).execute(call, context);
            var errors = events.list.stream().filter(e -> e.getFormattedMessage().contains("AI_READ_PERM_GATE_ERROR")).toList();
            assertEquals(1, errors.size());
            assertEquals(Level.ERROR, errors.get(0).getLevel());
            assertNull(errors.get(0).getThrowableProxy());
            assertEquals("AI_READ_PERM_GATE_ERROR phase=after tool=lookup site=GOVERNED_GATEWAY java.lang.IllegalStateException: scan",
                    errors.get(0).getFormattedMessage());
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    @Test
    void shadowBeforeStillExecutesOnce() throws Exception {
        doThrow(new StackOverflowError()).when(hook).beforeRead(GOVERNED_GATEWAY, tool, context);
        assertSame(raw, invoke());
        verify(tool).execute(call, context);
        verify(hook).afterRead(GOVERNED_GATEWAY, tool, context, raw);
    }

    @Test
    void enforceAfterWithholdsResult() throws Exception {
        when(modes.mode("F1")).thenReturn(ENFORCE);
        doThrow(new StackOverflowError()).when(hook).afterRead(GOVERNED_GATEWAY, tool, context, raw);
        assertEquals("{\"success\":false,\"errorCode\":403,\"message\":\"按权限不显示\"}", invoke());
        verify(tool).execute(call, context);
    }

    @Test
    void enforceBeforeRefusesWithoutExecuting() throws Exception {
        when(modes.mode("F1")).thenReturn(ENFORCE);
        doThrow(new IllegalStateException()).when(hook).beforeRead(GOVERNED_GATEWAY, tool, context);
        var refused = assertThrows(ToolInvocationEntry.Refused.class, this::invoke);
        assertEquals(ToolInvocationEntry.Reason.PERMISSION_DENIED, refused.getReason());
        assertEquals("没有读取「lookup」数据的权限，未执行任何操作。", refused.getMessage());
        verify(tool, never()).execute(any(), any());
    }

    @Test
    void toolFailurePropagatesUnchanged() throws Exception {
        var failure = new IllegalStateException("tool");
        when(tool.execute(call, context)).thenThrow(failure);
        assertSame(failure, assertThrows(IllegalStateException.class, this::invoke));
        verify(hook, never()).afterRead(any(), any(), any(), any());
    }

    @Test
    void successfulHookControlsResult() throws Exception {
        doReturn("filtered").when(hook).afterRead(GOVERNED_GATEWAY, tool, context, raw);
        assertEquals("filtered", invoke());
        verifyNoInteractions(modes);
    }

    @Test
    void offAndUnavailableModePreserveResult() throws Exception {
        when(modes.mode("F1")).thenReturn(OFF).thenThrow(new IllegalStateException("mode"));
        doThrow(new IllegalStateException()).when(hook).afterRead(GOVERNED_GATEWAY, tool, context, raw);
        assertSame(raw, invoke());
        assertSame(raw, invoke());
        verify(modes, times(2)).mode("F1");
    }
}

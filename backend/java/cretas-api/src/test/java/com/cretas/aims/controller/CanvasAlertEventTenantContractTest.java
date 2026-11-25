package com.cretas.aims.controller;

import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.entity.alerts.AlertEvent;
import com.cretas.aims.entity.alerts.AlertEventStatus;
import com.cretas.aims.entity.alerts.AlertRule;
import com.cretas.aims.entity.alerts.AlertSeverity;
import com.cretas.aims.repository.alerts.AlertEventRepository;
import com.cretas.aims.repository.alerts.AlertRuleRepository;
import com.cretas.aims.service.alerts.impl.AlertEngineServiceImpl;
import com.cretas.aims.service.workflow.SandboxedSpelEvaluator;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * B470: ack / resolve look the event up by (eventId, factoryId) BEFORE any write. A foreign
 * factory's event id is answered exactly like a missing one (404), never writes, never notifies,
 * and never echoes the other factory's id. Real service + real controller, only repositories mocked.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("告警事件确认/解决按厂先查再改 (B470)")
class CanvasAlertEventTenantContractTest {

    private static final String MINE = "F001";
    private static final String OTHER = "F-OTHER-999";

    @Mock AlertRuleRepository ruleRepository;
    @Mock AlertEventRepository eventRepository;
    @Mock ApplicationEventPublisher publisher;

    private AlertEngineServiceImpl service;
    private CanvasAlertController controller;
    private HttpServletRequest request;

    @BeforeEach
    void setUp() {
        service = new AlertEngineServiceImpl();
        ReflectionTestUtils.setField(service, "eventRepository", eventRepository);
        ReflectionTestUtils.setField(service, "ruleRepository", ruleRepository);
        ReflectionTestUtils.setField(service, "eventPublisher", publisher);
        controller = new CanvasAlertController(ruleRepository, service, new SandboxedSpelEvaluator());
        request = mock(HttpServletRequest.class);
        lenient().when(request.getAttribute("userId")).thenReturn(7L);
    }

    private AlertEvent event(String factory, AlertEventStatus status) {
        return AlertEvent.builder().id(UUID.randomUUID()).ruleId(UUID.randomUUID())
                .factoryId(factory).status(status).severity(AlertSeverity.MID).message("m").build();
    }

    @Test
    @DisplayName("本厂事件 ack 成功")
    void ownEventAckSucceeds() {
        AlertEvent e = event(MINE, AlertEventStatus.OPEN);
        when(eventRepository.findByIdAndFactoryId(e.getId(), MINE)).thenReturn(Optional.of(e));
        when(eventRepository.save(any(AlertEvent.class))).thenAnswer(i -> i.getArgument(0));

        ApiResponse<?> r = controller.acknowledgeEvent(MINE, e.getId().toString(), request);

        assertTrue(r.getSuccess());
        assertEquals(AlertEventStatus.ACKNOWLEDGED, e.getStatus());
        verify(eventRepository).save(e);
    }

    @Test
    @DisplayName("本厂事件 resolve 成功")
    void ownEventResolveSucceeds() {
        AlertEvent e = event(MINE, AlertEventStatus.OPEN);
        when(eventRepository.findByIdAndFactoryId(e.getId(), MINE)).thenReturn(Optional.of(e));
        when(eventRepository.save(any(AlertEvent.class))).thenAnswer(i -> i.getArgument(0));

        ApiResponse<?> r = controller.resolveEvent(MINE, e.getId().toString(), request);

        assertTrue(r.getSuccess());
        assertEquals(AlertEventStatus.RESOLVED, e.getStatus());
    }

    @Test
    @DisplayName("别厂 eventId ack -> 404 不存在, 不 save 不通知, 状态不变, 不回显对方厂")
    void foreignEventAckIsNotFoundAndWritesNothing() {
        AlertEvent foreign = event(OTHER, AlertEventStatus.OPEN);
        when(eventRepository.findByIdAndFactoryId(foreign.getId(), MINE)).thenReturn(Optional.empty());

        ApiResponse<?> r = controller.acknowledgeEvent(MINE, foreign.getId().toString(), request);

        assertFalse(r.getSuccess());
        assertEquals(404, r.getCode());
        assertFalse(String.valueOf(r.getMessage()).contains(OTHER));
        assertEquals(AlertEventStatus.OPEN, foreign.getStatus());
        verify(eventRepository, never()).save(any());
        verify(eventRepository, never()).findById(any());
        verifyNoInteractions(publisher);
    }

    @Test
    @DisplayName("别厂 eventId resolve -> 404 不存在, 不 save 不通知, 状态不变")
    void foreignEventResolveIsNotFoundAndWritesNothing() {
        AlertEvent foreign = event(OTHER, AlertEventStatus.OPEN);
        when(eventRepository.findByIdAndFactoryId(foreign.getId(), MINE)).thenReturn(Optional.empty());

        ApiResponse<?> r = controller.resolveEvent(MINE, foreign.getId().toString(), request);

        assertEquals(404, r.getCode());
        assertFalse(String.valueOf(r.getMessage()).contains(OTHER));
        assertEquals(AlertEventStatus.OPEN, foreign.getStatus());
        verify(eventRepository, never()).save(any());
        verify(eventRepository, never()).findById(any());
        verifyNoInteractions(publisher);
    }

    @Test
    @DisplayName("非法 eventId -> 400, 不查库")
    void invalidIdIs400() {
        assertEquals(400, controller.acknowledgeEvent(MINE, "not-a-uuid", request).getCode());
        assertEquals(400, controller.resolveEvent(MINE, "not-a-uuid", request).getCode());
        verifyNoInteractions(eventRepository);
    }

    @Test
    @DisplayName("系统自动 clear (userId=null, 带事件所属厂) 仍可 resolve")
    void systemAutoClearStillWorks() {
        AlertEvent e = event(MINE, AlertEventStatus.OPEN);
        when(eventRepository.findByIdAndFactoryId(e.getId(), MINE)).thenReturn(Optional.of(e));
        when(eventRepository.save(any(AlertEvent.class))).thenAnswer(i -> i.getArgument(0));

        AlertEvent out = service.resolve(e.getId(), MINE, null);

        assertEquals(AlertEventStatus.RESOLVED, out.getStatus());
        assertNull(out.getResolvedByUserId());
    }

    @Test
    @DisplayName("规则 put/patch/delete/toggle: 别厂 id 与不存在同一答复(400), 不回显对方厂, 不写")
    void foreignRuleEqualsMissingOnEveryWritePath() {
        AlertRule rule = AlertRule.builder().id(UUID.randomUUID()).factoryId(OTHER).build();
        String id = rule.getId().toString();
        java.util.Map<String, Object> body = new java.util.HashMap<>();
        body.put("ruleName", "hijack");
        java.util.Map<String, java.util.function.Supplier<ApiResponse<?>>> paths = new java.util.LinkedHashMap<>();
        paths.put("put", () -> controller.updateRule(MINE, id, body));
        paths.put("patch", () -> controller.patchRule(MINE, id, body));
        paths.put("delete", () -> controller.deleteRule(MINE, id));
        paths.put("toggle", () -> controller.toggleRule(MINE, id));

        java.util.Map<String, ApiResponse<?>> foreign = new java.util.LinkedHashMap<>();
        when(ruleRepository.findById(rule.getId())).thenReturn(Optional.of(rule));
        paths.forEach((name, call) -> foreign.put(name, call.get()));

        when(ruleRepository.findById(rule.getId())).thenReturn(Optional.empty());
        paths.forEach((name, call) -> {
            ApiResponse<?> missing = call.get();
            ApiResponse<?> other = foreign.get(name);
            assertFalse(other.getSuccess(), name);
            assertEquals(400, other.getCode(), name);
            assertEquals(400, missing.getCode(), name);
            assertEquals(missing.getMessage(), other.getMessage(), name + " message foreign==missing");
            assertEquals(missing.getActionHint(), other.getActionHint(), name + " hint foreign==missing");
            assertFalse(String.valueOf(other.getMessage()).contains(OTHER), name);
        });
        verify(ruleRepository, never()).save(any());
        verify(ruleRepository, never()).flush();
        assertNull(rule.getDeletedAt());
    }
}

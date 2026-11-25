package com.cretas.aims.ai.tool.impl.alerts;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.entity.alerts.AlertEvent;
import com.cretas.aims.entity.alerts.AlertEventStatus;
import com.cretas.aims.entity.alerts.AlertRule;
import com.cretas.aims.entity.alerts.AlertSeverity;
import com.cretas.aims.entity.alerts.AlertType;
import com.cretas.aims.repository.alerts.AlertEventRepository;
import com.cretas.aims.repository.alerts.AlertRuleRepository;
import com.cretas.aims.service.alerts.AlertEngineService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B470: the three alert write tools (acknowledge / rule update / rule delete) answer another
 * factory's id exactly like a missing id, never echo the other factory, and never write.
 * Real tool instances (real preview / execute entry), only repositories and the engine mocked.
 * Positive control per tool proves the same call does write for the owning factory.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("告警写工具别厂 id 等同不存在 (B470)")
class AlertToolsTenantContractTest {

    private static final String MINE = "F001";
    private static final String OTHER = "F-OTHER-999";

    private final ObjectMapper mapper = new ObjectMapper();

    @Mock AlertEventRepository eventRepository;
    @Mock AlertRuleRepository ruleRepository;
    @Mock AlertEngineService engine;

    private AlertEventAcknowledgeTool ackTool;
    private AlertRuleUpdateTool updateTool;
    private AlertRuleDeleteTool deleteTool;
    private Map<String, Object> context;

    @BeforeEach
    void setUp() {
        ackTool = new AlertEventAcknowledgeTool();
        ReflectionTestUtils.setField(ackTool, "alertEngineService", engine);
        ReflectionTestUtils.setField(ackTool, "eventRepository", eventRepository);
        ReflectionTestUtils.setField(ackTool, "objectMapper", mapper);

        updateTool = new AlertRuleUpdateTool();
        ReflectionTestUtils.setField(updateTool, "ruleRepository", ruleRepository);
        ReflectionTestUtils.setField(updateTool, "objectMapper", mapper);

        deleteTool = new AlertRuleDeleteTool();
        ReflectionTestUtils.setField(deleteTool, "ruleRepository", ruleRepository);
        ReflectionTestUtils.setField(deleteTool, "eventRepository", eventRepository);
        ReflectionTestUtils.setField(deleteTool, "objectMapper", mapper);

        context = new HashMap<>();
        context.put("factoryId", MINE);
        context.put("userId", 7L);
    }

    private static ToolCall call(String tool, String json) {
        return ToolCall.of("c1", tool, json);
    }

    private AlertEvent event(String factory) {
        return AlertEvent.builder().id(UUID.randomUUID()).ruleId(UUID.randomUUID()).factoryId(factory)
                .status(AlertEventStatus.OPEN).severity(AlertSeverity.MID).message("m").build();
    }

    private AlertRule rule(String factory) {
        return AlertRule.builder().id(UUID.randomUUID()).factoryId(factory).ruleName("r1")
                .alertType(AlertType.INVENTORY_LOW).severity(AlertSeverity.MID).build();
    }

    private void assertNoWrites() {
        verify(ruleRepository, never()).save(any());
        verify(ruleRepository, never()).saveAll(any());
        verify(eventRepository, never()).save(any());
        verify(engine, never()).acknowledge(any(), anyString(), anyLong());
        verify(engine, never()).resolve(any(), anyString(), any());
    }

    /** Same id, run once with a foreign row and once with nothing; replies must be identical. */
    private void assertForeignEqualsMissing(String label, Supplier<String> foreignCall, Runnable stubMissing,
                                            Supplier<String> missingCall) throws Exception {
        String foreignReply = foreignCall.get();
        stubMissing.run();
        String missingReply = missingCall.get();

        JsonNode node = mapper.readTree(foreignReply);
        assertFalse(node.path("success").asBoolean(true), label + " must fail: " + foreignReply);
        assertFalse(foreignReply.contains(OTHER), label + " leaks other factory: " + foreignReply);
        assertEquals(missingReply, foreignReply, label + " foreign must equal missing");
        assertNoWrites();
    }

    // ---------------- acknowledge ----------------

    @Test
    @DisplayName("ack: 别厂事件 preview/execute 与不存在同答复, 不含对方厂, 零写")
    void ackForeignEqualsMissing() throws Exception {
        AlertEvent foreign = event(OTHER);
        String args = "{\"eventId\":\"" + foreign.getId() + "\"}";
        when(eventRepository.findById(foreign.getId())).thenReturn(Optional.of(foreign));

        assertForeignEqualsMissing("ack.preview",
                () -> run(() -> ackTool.preview(call("alert_event_acknowledge", args), context)),
                () -> when(eventRepository.findById(foreign.getId())).thenReturn(Optional.empty()),
                () -> run(() -> ackTool.preview(call("alert_event_acknowledge", args), context)));

        when(eventRepository.findById(foreign.getId())).thenReturn(Optional.of(foreign));
        assertForeignEqualsMissing("ack.execute",
                () -> run(() -> ackTool.execute(call("alert_event_acknowledge", args), context)),
                () -> when(eventRepository.findById(foreign.getId())).thenReturn(Optional.empty()),
                () -> run(() -> ackTool.execute(call("alert_event_acknowledge", args), context)));
    }

    @Test
    @DisplayName("ack 对照: 本厂事件 execute 真的调用 acknowledge")
    void ackOwnWrites() throws Exception {
        AlertEvent own = event(MINE);
        when(eventRepository.findById(own.getId())).thenReturn(Optional.of(own));
        when(engine.acknowledge(own.getId(), MINE, 7L)).thenAnswer(i -> {
            own.setStatus(AlertEventStatus.ACKNOWLEDGED);
            return own;
        });

        String reply = ackTool.execute(call("alert_event_acknowledge",
                "{\"eventId\":\"" + own.getId() + "\"}"), context);

        assertTrue(mapper.readTree(reply).path("success").asBoolean(false), reply);
        verify(engine).acknowledge(own.getId(), MINE, 7L);
        assertEquals(AlertEventStatus.ACKNOWLEDGED, own.getStatus());
    }

    // ---------------- rule update ----------------

    @Test
    @DisplayName("update: 别厂规则 preview/execute 与不存在同答复, 不含对方厂, 零写")
    void updateForeignEqualsMissing() throws Exception {
        AlertRule foreign = rule(OTHER);
        String args = "{\"ruleId\":\"" + foreign.getId() + "\",\"ruleName\":\"hijack\",\"severity\":\"HIGH\"}";
        when(ruleRepository.findById(foreign.getId())).thenReturn(Optional.of(foreign));

        assertForeignEqualsMissing("update.preview",
                () -> run(() -> updateTool.preview(call("alert_rule_update", args), context)),
                () -> when(ruleRepository.findById(foreign.getId())).thenReturn(Optional.empty()),
                () -> run(() -> updateTool.preview(call("alert_rule_update", args), context)));

        when(ruleRepository.findById(foreign.getId())).thenReturn(Optional.of(foreign));
        assertForeignEqualsMissing("update.execute",
                () -> run(() -> updateTool.execute(call("alert_rule_update", args), context)),
                () -> when(ruleRepository.findById(foreign.getId())).thenReturn(Optional.empty()),
                () -> run(() -> updateTool.execute(call("alert_rule_update", args), context)));
        assertEquals("r1", foreign.getRuleName());
        assertEquals(AlertSeverity.MID, foreign.getSeverity());
    }

    @Test
    @DisplayName("update 对照: 本厂规则 execute 真的 save 且改了字段")
    void updateOwnWrites() throws Exception {
        AlertRule own = rule(MINE);
        when(ruleRepository.findById(own.getId())).thenReturn(Optional.of(own));
        when(ruleRepository.save(any(AlertRule.class))).thenAnswer(i -> i.getArgument(0));

        String reply = updateTool.execute(call("alert_rule_update",
                "{\"ruleId\":\"" + own.getId() + "\",\"severity\":\"HIGH\"}"), context);

        assertTrue(mapper.readTree(reply).path("success").asBoolean(false), reply);
        verify(ruleRepository).save(own);
        assertEquals(AlertSeverity.HIGH, own.getSeverity());
    }

    // ---------------- rule delete ----------------

    @Test
    @DisplayName("delete: 别厂规则 preview/execute 与不存在同答复, 不含对方厂, 零写, 不软删")
    void deleteForeignEqualsMissing() throws Exception {
        AlertRule foreign = rule(OTHER);
        String args = "{\"ruleId\":\"" + foreign.getId() + "\"}";
        when(ruleRepository.findById(foreign.getId())).thenReturn(Optional.of(foreign));

        assertForeignEqualsMissing("delete.preview",
                () -> run(() -> deleteTool.preview(call("alert_rule_delete", args), context)),
                () -> when(ruleRepository.findById(foreign.getId())).thenReturn(Optional.empty()),
                () -> run(() -> deleteTool.preview(call("alert_rule_delete", args), context)));

        when(ruleRepository.findById(foreign.getId())).thenReturn(Optional.of(foreign));
        assertForeignEqualsMissing("delete.execute",
                () -> run(() -> deleteTool.execute(call("alert_rule_delete", args), context)),
                () -> when(ruleRepository.findById(foreign.getId())).thenReturn(Optional.empty()),
                () -> run(() -> deleteTool.execute(call("alert_rule_delete", args), context)));
        assertNull(foreign.getDeletedAt());
        verify(eventRepository, never()).countByRuleIdAndStatus(any(), any());
    }

    @Test
    @DisplayName("delete 对照: 本厂规则 execute 真的软删并 save")
    void deleteOwnWrites() throws Exception {
        AlertRule own = rule(MINE);
        when(ruleRepository.findById(own.getId())).thenReturn(Optional.of(own));
        when(ruleRepository.save(any(AlertRule.class))).thenAnswer(i -> i.getArgument(0));

        String reply = deleteTool.execute(call("alert_rule_delete",
                "{\"ruleId\":\"" + own.getId() + "\"}"), context);

        assertTrue(mapper.readTree(reply).path("success").asBoolean(false), reply);
        verify(ruleRepository).save(own);
        assertNotNull(own.getDeletedAt());
    }

    // ---------------- helpers ----------------

    private interface Thrower { String get() throws Exception; }

    private static String run(Thrower t) {
        try {
            return t.get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}

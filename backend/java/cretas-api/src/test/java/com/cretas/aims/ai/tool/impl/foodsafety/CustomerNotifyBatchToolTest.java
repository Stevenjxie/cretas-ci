package com.cretas.aims.ai.tool.impl.foodsafety;

import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.ShipmentRecord;
import com.cretas.aims.entity.foodsafety.RecallAction;
import com.cretas.aims.entity.foodsafety.RecallEvent;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.ShipmentRecordRepository;
import com.cretas.aims.repository.foodsafety.RecallActionRepository;
import com.cretas.aims.repository.foodsafety.RecallEventRepository;
import com.cretas.aims.service.notification.NotificationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Unit tests for {@link CustomerNotifyBatchTool} (Sprint 8 P3 Phase B). */
@ExtendWith(MockitoExtension.class)
class CustomerNotifyBatchToolTest {

    private static final String FACTORY_ID = "F006";
    private static final String BATCH = "B-20260518-A03";
    private static final Long EVENT_ID = 100L;

    @InjectMocks
    private CustomerNotifyBatchTool tool;

    @Mock private com.cretas.aims.security.BusinessRowScope businessRowScope;

    @Mock
    private ShipmentRecordRepository shipmentRecordRepository;
    @Mock
    private CustomerRepository customerRepository;
    @Mock
    private RecallEventRepository recallEventRepository;
    @Mock
    private RecallActionRepository recallActionRepository;
    @Mock
    private NotificationService notificationService;

    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        injectField(tool, "objectMapper", objectMapper);
        lenient().when(businessRowScope.recordAccessForExecution(anyString(), any(), any()))
                .thenReturn(new com.cretas.aims.security.BusinessRowScope.RecordAccess(null, "sales", true));
    }

    @Test
    @DisplayName("UT-CN-01: metadata + supportsPreview + WRITE")
    void metadata() {
        assertEquals("customer_notify_batch", tool.getToolName());
        assertTrue(tool.supportsPreview());
        assertEquals(com.cretas.aims.ai.tool.ToolExecutor.ActionType.WRITE, tool.getActionType());
    }

    @Test
    @DisplayName("UT-CN-02: doPreview — customers found → canDo=true + smsDraft populated")
    @SuppressWarnings("unchecked")
    void previewWithCustomers() throws Exception {
        RecallEvent event = RecallEvent.builder()
                .id(EVENT_ID).factoryId(FACTORY_ID).eventCode("RECALL-20260518-001")
                .triggerReason("客户投诉拉肚子")
                .triggerTime(LocalDateTime.now())
                .build();
        when(recallEventRepository.findById(EVENT_ID)).thenReturn(Optional.of(event));
        when(recallActionRepository.findByRecallEventIdOrderByCreatedAtAsc(EVENT_ID))
                .thenReturn(List.of());

        ShipmentRecord s = new ShipmentRecord();
        s.setCustomerId("c1");
        when(shipmentRecordRepository.findByFactoryIdAndBatchNumber(FACTORY_ID, BATCH))
                .thenReturn(List.of(s));

        Customer c = new Customer();
        c.setId("c1");
        c.setName("鲜湘缘餐厅");
        lenient().when(customerRepository.findByIdAndFactoryId("c1", FACTORY_ID))
                .thenReturn(Optional.of(c));

        Map<String, Object> params = Map.of("batchNumber", BATCH, "recallEventId", EVENT_ID);
        Map<String, Object> result = invoke("doPreview", FACTORY_ID, params, ctx());

        assertEquals(true, result.get("canDo"));
        assertEquals(1, result.get("customerCount"));
        assertNotNull(result.get("smsDraft"));
    }

    @Test
    @DisplayName("UT-CN-03: doExecute — sends notification + saves RecallAction + updates event")
    @SuppressWarnings("unchecked")
    void executeSendsAndAudits() throws Exception {
        RecallEvent event = RecallEvent.builder()
                .id(EVENT_ID).factoryId(FACTORY_ID).eventCode("RECALL-20260518-001")
                .triggerReason("拉肚子").triggerTime(LocalDateTime.now())
                .status("INVESTIGATING")
                .build();
        when(recallEventRepository.findById(EVENT_ID)).thenReturn(Optional.of(event));
        when(recallActionRepository.findByRecallEventIdOrderByCreatedAtAsc(EVENT_ID))
                .thenReturn(List.of());
        when(recallActionRepository.save(any(RecallAction.class)))
                .thenAnswer(inv -> {
                    RecallAction a = inv.getArgument(0);
                    a.setId(999L);
                    return a;
                });

        ShipmentRecord s = new ShipmentRecord();
        s.setCustomerId("c1");
        ShipmentRecord s2 = new ShipmentRecord(); s2.setCustomerId("c2");
        when(shipmentRecordRepository.findByFactoryIdAndBatchNumber(FACTORY_ID, BATCH))
                .thenReturn(List.of(s, s2));
        Customer c = new Customer();
        c.setId("c1");
        c.setName("鲜湘缘餐厅");
        lenient().when(customerRepository.findByIdAndFactoryId("c1", FACTORY_ID))
                .thenReturn(Optional.of(c));

        var call = com.cretas.aims.ai.dto.ToolCall.builder().id("recall")
                .function(com.cretas.aims.ai.dto.ToolCall.FunctionCall.builder().name(tool.getToolName())
                        .arguments("{\"batchNumber\":\"" + BATCH + "\",\"recallEventId\":100,\"message\":\"鲜湘缘餐厅\"}").build()).build();
        String response = tool.execute(call, ctx());
        var data = objectMapper.readTree(response).path("data").path("data");

        assertEquals(0, data.path("sentCount").asInt());
        assertEquals(1, data.path("broadcastCount").asInt());
        assertEquals(2, data.path("customerCount").asInt());
        var body = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(notificationService, times(1)).broadcastFactory(anyString(), anyString(), body.capture());
        assertTrue(body.getValue().contains(BATCH));
        assertTrue(body.getValue().contains("2 家客户"));
        assertTrue(body.getValue().contains("详情见召回单"));
        assertFalse(body.getValue().contains("鲜湘缘餐厅"));
        var action = org.mockito.ArgumentCaptor.forClass(RecallAction.class);
        verify(recallActionRepository, times(1)).save(action.capture());
        assertTrue(action.getValue().getExecutionNotes().contains("涉及客户数=2"));
        assertTrue(action.getValue().getExecutionNotes().contains("站内通知成功条数=1"));
        assertTrue(action.getValue().getExecutionNotes().contains("未向客户发送"));
        verify(recallEventRepository, times(1)).save(any(RecallEvent.class));
        assertEquals("NOTIFYING", event.getStatus());  // INVESTIGATING → NOTIFYING
    }

    @Test
    @DisplayName("UT-CN-04: doExecute — RecallEvent not found → BusinessException 404")
    void executeEventNotFound() {
        when(recallEventRepository.findById(anyLong())).thenReturn(Optional.empty());
        Map<String, Object> params = Map.of("batchNumber", BATCH, "recallEventId", 99999L);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> invoke("doExecute", FACTORY_ID, params, ctx()));
        assertEquals(404, ex.getCode());
    }

    @Test
    void failedBroadcastIsRecordedAsFailedAndCanBeRetried() throws Exception {
        RecallEvent event = RecallEvent.builder().id(EVENT_ID).factoryId(FACTORY_ID)
                .eventCode("RECALL-RETRY").triggerReason("test").triggerTime(LocalDateTime.now()).build();
        when(recallEventRepository.findById(EVENT_ID)).thenReturn(Optional.of(event));
        ShipmentRecord shipment = new ShipmentRecord(); shipment.setCustomerId("c1");
        when(shipmentRecordRepository.findByFactoryIdAndBatchNumber(FACTORY_ID, BATCH)).thenReturn(List.of(shipment));
        var actions = new java.util.ArrayList<RecallAction>();
        when(recallActionRepository.findByRecallEventIdOrderByCreatedAtAsc(EVENT_ID)).thenAnswer(inv -> List.copyOf(actions));
        when(recallActionRepository.save(any(RecallAction.class))).thenAnswer(inv -> { RecallAction a = inv.getArgument(0); actions.add(a); return a; });
        org.mockito.Mockito.doThrow(new RuntimeException("offline")).doNothing().when(notificationService).broadcastFactory(anyString(), anyString(), anyString());
        var call = com.cretas.aims.ai.dto.ToolCall.builder().id("retry").function(
                com.cretas.aims.ai.dto.ToolCall.FunctionCall.builder().name(tool.getToolName())
                        .arguments("{\"batchNumber\":\"" + BATCH + "\",\"recallEventId\":100}").build()).build();
        var first = objectMapper.readTree(tool.execute(call, ctx())).path("data").path("data");
        assertEquals(1, first.path("broadcastFailedCount").asInt());
        assertEquals("FAILED", actions.get(0).getStatus());
        var second = objectMapper.readTree(tool.execute(call, ctx())).path("data").path("data");
        assertEquals(1, second.path("broadcastCount").asInt());
        assertEquals("COMPLETED", actions.get(1).getStatus());
        verify(notificationService, times(2)).broadcastFactory(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("UT-CN-05: doExecute — already notified → ALREADY_NOTIFIED (idempotent)")
    @SuppressWarnings("unchecked")
    void executeAlreadyNotified() throws Exception {
        RecallEvent event = RecallEvent.builder()
                .id(EVENT_ID).factoryId(FACTORY_ID)
                .eventCode("RECALL-1").triggerReason("X").triggerTime(LocalDateTime.now())
                .build();
        when(recallEventRepository.findById(EVENT_ID)).thenReturn(Optional.of(event));

        RecallAction existing = RecallAction.builder()
                .actionType("NOTIFY_CUSTOMER").status("COMPLETED").build();
        when(recallActionRepository.findByRecallEventIdOrderByCreatedAtAsc(EVENT_ID))
                .thenReturn(List.of(existing));

        Map<String, Object> params = Map.of("batchNumber", BATCH, "recallEventId", EVENT_ID);
        Map<String, Object> result = invoke("doExecute", FACTORY_ID, params, ctx());

        assertEquals("ALREADY_NOTIFIED", result.get("status"));
    }

    // ── helpers ──
    private Map<String, Object> ctx() {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("factoryId", FACTORY_ID);
        ctx.put("userId", 1L);
        return ctx;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> invoke(String name, String factoryId,
            Map<String, Object> params, Map<String, Object> context) throws Exception {
        var method = findMethod(tool.getClass(), name);
        method.setAccessible(true);
        try {
            return (Map<String, Object>) method.invoke(tool, factoryId, params, context);
        } catch (java.lang.reflect.InvocationTargetException ite) {
            if (ite.getCause() instanceof RuntimeException re) throw re;
            if (ite.getCause() instanceof Exception ee) throw ee;
            throw ite;
        }
    }

    private java.lang.reflect.Method findMethod(Class<?> clazz, String name) {
        while (clazz != null) {
            for (var m : clazz.getDeclaredMethods()) {
                if (m.getName().equals(name)) return m;
            }
            clazz = clazz.getSuperclass();
        }
        throw new IllegalArgumentException("Method not found: " + name);
    }

    private void injectField(Object target, String name, Object value) throws Exception {
        Field f = findField(target.getClass(), name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private Field findField(Class<?> clazz, String name) {
        while (clazz != null) {
            try {
                return clazz.getDeclaredField(name);
            } catch (NoSuchFieldException e) {
                clazz = clazz.getSuperclass();
            }
        }
        throw new IllegalArgumentException("Field not found: " + name);
    }
}

package com.cretas.aims.ai.tool.impl.foodsafety;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.ShipmentRecord;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.entity.foodsafety.RecallEvent;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.ShipmentRecordRepository;
import com.cretas.aims.repository.foodsafety.RecallActionRepository;
import com.cretas.aims.repository.foodsafety.RecallEventRepository;
import com.cretas.aims.security.*;
import com.cretas.aims.service.notification.NotificationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CustomerNotifyPreviewScopeContractTest {
    @Test
    void previewShowsOnlyVisibleNamesAndAllKeepsBoth() throws Exception {
        var tool = new CustomerNotifyBatchTool();
        var scopes = mock(DataScopeResolver.class);
        var customers = mock(CustomerRepository.class);
        var shipments = mock(ShipmentRecordRepository.class);
        var events = mock(RecallEventRepository.class);
        var actions = mock(RecallActionRepository.class);
        var notifications = mock(NotificationService.class);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(tool, "businessRowScope", new BusinessRowScope(scopes, mock(JdbcTemplate.class)));
        ReflectionTestUtils.setField(tool, "customerRepository", customers);
        ReflectionTestUtils.setField(tool, "shipmentRecordRepository", shipments);
        ReflectionTestUtils.setField(tool, "recallEventRepository", events);
        ReflectionTestUtils.setField(tool, "recallActionRepository", actions);
        ReflectionTestUtils.setField(tool, "notificationService", notifications);
        when(events.findById(100L)).thenReturn(Optional.of(RecallEvent.builder().id(100L).factoryId("F006").build()));
        when(actions.findByRecallEventIdOrderByCreatedAtAsc(100L)).thenReturn(List.of());
        var a = new ShipmentRecord(); a.setCustomerId("own");
        var b = new ShipmentRecord(); b.setCustomerId("other");
        when(shipments.findByFactoryIdAndBatchNumber("F006", "B-1")).thenReturn(List.of(a, b));
        // findByIdAndFactoryId only returns rows of that factory; same factory, so only the owner decides visibility.
        var own = new Customer(); own.setName("visible-customer"); own.setCreatedBy(42L); own.setFactoryId("F006");
        var other = new Customer(); other.setName("private-customer"); other.setCreatedBy(99L); other.setFactoryId("F006");
        when(customers.findByIdAndFactoryId("own", "F006")).thenReturn(Optional.of(own));
        when(customers.findByIdAndFactoryId("other", "F006")).thenReturn(Optional.of(other));
        when(scopes.resolveCreatedByChain(any())).thenReturn(List.of(42L));
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "F006", "sales");
        var context = Map.<String,Object>of("factoryId", "F006", "userId", 42L, "userRole", "sales");
        var call = ToolCall.of("preview", "customer_notify_batch", "{\"batchNumber\":\"B-1\",\"recallEventId\":100}");
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            for (DataScope scope : List.of(DataScope.SELF, DataScope.DEPT_AND_BELOW)) {
                when(scopes.resolve(42L)).thenReturn(DataScopeContext.builder().factoryId("F006").userId(42L).scope(scope).build());
                assertThat(tool.preview(call, context)).contains("visible-customer").doesNotContain("private-customer");
            }
            when(scopes.resolve(42L)).thenReturn(DataScopeContext.builder().factoryId("F006").userId(42L).scope(DataScope.ALL).build());
            assertThat(tool.preview(call, context)).contains("visible-customer", "private-customer");
        }
        verifyNoInteractions(notifications);
    }

    @Test
    void allScopeStillSamplesOnlyFirstFiveIdsWhenSomeAreMissing() throws Exception {
        var tool = new CustomerNotifyBatchTool();
        var customers = mock(CustomerRepository.class);
        var shipments = mock(ShipmentRecordRepository.class);
        var events = mock(RecallEventRepository.class);
        var actions = mock(RecallActionRepository.class);
        var scopes = mock(DataScopeResolver.class);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(tool, "businessRowScope", new BusinessRowScope(scopes, mock(JdbcTemplate.class)));
        ReflectionTestUtils.setField(tool, "customerRepository", customers);
        ReflectionTestUtils.setField(tool, "shipmentRecordRepository", shipments);
        ReflectionTestUtils.setField(tool, "recallEventRepository", events);
        ReflectionTestUtils.setField(tool, "recallActionRepository", actions);
        when(events.findById(100L)).thenReturn(Optional.of(RecallEvent.builder().id(100L).factoryId("F006").build()));
        when(actions.findByRecallEventIdOrderByCreatedAtAsc(100L)).thenReturn(List.of());
        var rows = new java.util.ArrayList<ShipmentRecord>();
        for (int i = 1; i <= 6; i++) { var row = new ShipmentRecord(); row.setCustomerId("c" + i); rows.add(row); }
        when(shipments.findByFactoryIdAndBatchNumber("F006", "B-1")).thenReturn(rows);
        when(scopes.resolve(42L)).thenReturn(DataScopeContext.builder().factoryId("F006").userId(42L).scope(DataScope.ALL).build());
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "F006", "sales");
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            tool.preview(ToolCall.of("preview", "customer_notify_batch", "{\"batchNumber\":\"B-1\",\"recallEventId\":100}"),
                    Map.of("factoryId", "F006", "userId", 42L, "userRole", "sales"));
        }
        verify(customers, times(5)).findByIdAndFactoryId(anyString(), eq("F006"));
        verify(customers, never()).findByIdAndFactoryId("c6", "F006");
    }
}

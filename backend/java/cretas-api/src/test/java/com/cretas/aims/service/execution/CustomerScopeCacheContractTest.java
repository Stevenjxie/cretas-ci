package com.cretas.aims.service.execution;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.*;
import com.cretas.aims.dto.ai.*;
import com.cretas.aims.entity.calibration.ToolCallRecord;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.repository.calibration.*;
import com.cretas.aims.security.*;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.calibration.*;
import com.cretas.aims.service.calibration.impl.ToolCallRedundancyServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import com.cretas.aims.entity.enums.DataScope;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CustomerScopeCacheContractTest {
    @ParameterizedTest
    @ValueSource(strings = {"customer_active", "customer_list", "customer_priority_query", "customer_by_type",
            "customer_crm_status_query", "customer_price_memory_query", "customer_purchase_history", "batch_trace_by_customer_date", "batch_full_trace",
            "call_record_followup_pending", "wechat_record_recent_query", "opportunity_stage_alert", "product_sales_ranking", "order_list", "order_query", "order_today", "customer_notify_batch",
            "customer_tracking_recent_query", "customer_revenue_trend", "customer_stats", "customer_quality_standard", "production_demand_query", "shortage_analyze",
            "finance_invoice_status", "shipment_pending_today", "scheduling_rush_order_impact"})
    void scopeChangeCannotReplayOldCustomerList(String name) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ToolCallRecordRepository records = mock(ToolCallRecordRepository.class);
        ToolCallCacheRepository cache = mock(ToolCallCacheRepository.class);
        when(records.save(any())).thenAnswer(i -> { ToolCallRecord r = i.getArgument(0); r.setId(1L); return r; });
        when(records.findFirstBySessionIdAndToolNameAndParametersHashAndCreatedAtAfterOrderByCreatedAtDesc(
                anyString(), anyString(), anyString(), any())).thenReturn(Optional.empty());
        when(cache.findValidCache(anyString(), any())).thenReturn(Optional.empty());
        when(cache.findByCacheKey(anyString())).thenReturn(Optional.empty());
        ToolCallRedundancyServiceImpl redundancy = spy(new ToolCallRedundancyServiceImpl(records, cache, mapper));
        ReflectionTestUtils.setField(redundancy, "memoryCacheEnabled", true);
        ReflectionTestUtils.setField(redundancy, "defaultCacheTtlMinutes", 5);
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory("F006", name)).thenReturn(true);
        ToolDispatchService dispatch = new ToolDispatchService(registry, mapper, null, redundancy,
                mock(SelfCorrectionService.class), mock(CorrectionAgentService.class),
                mock(ExternalVerifierService.class), mock(ToolResultValidatorService.class),
                mock(ParameterExtractionLearningService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
        ToolRbacEnforcer rbac = mock(ToolRbacEnforcer.class);
        when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.allow());
        when(rbac.isAllowed(any(), anyMap())).thenReturn(true);
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", rbac);
        AuthenticatedActor actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "F006", "sales");
        PriceFieldResponseAdvice prices = mock(PriceFieldResponseAdvice.class);
        when(prices.toolPriceDecision(any())).thenReturn(new PriceFieldResponseAdvice.ToolPriceDecision(actor, Set.of()));
        ReflectionTestUtils.setField(dispatch, "toolPriceAdvice", prices);
        AtomicReference<DataScope> scope = new AtomicReference<>(DataScope.ALL);
        DataScopeResolver scopes = mock(DataScopeResolver.class);
        when(scopes.resolve(42L)).thenAnswer(i -> DataScopeContext.builder().factoryId("F006")
                .userId(42L).scope(scope.get()).build());
        ToolExecutor tool = new ToolExecutor() {
            public AccessMode getAccessMode() { return AccessMode.READ; }
            public String getToolName() { return name; }
            public String getDescription() { return "customer read"; }
            public Map<String, Object> getParametersSchema() {
                return Map.of("type", "object", "properties", Map.of(), "required", List.of());
            }
            public String execute(ToolCall call, Map<String, Object> context) {
                return scopes.resolve(42L).getScope() == DataScope.ALL ? "{\"success\":true,\"data\":{\"name\":\"old-customer\"}}"
                        : "{\"success\":false,\"message\":\"denied\"}";
            }
        };
        AIIntentConfig intent = AIIntentConfig.builder().intentCode("CUSTOMER_READ").intentName("customer")
                .intentCategory("QUERY").toolName(name).build();
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            assertThat(execute(dispatch, tool, intent).getResultData().toString()).contains("old-customer");
            if ("production_demand_query".equals(name)) {
                // Row-scoped read tool (ToolDispatchService.ROW_SCOPED_READ_TOOLS): never consults the
                // session cache at all, so a narrowed scope must re-execute and hide the old customer.
                verify(redundancy, org.mockito.Mockito.never()).isRedundant(anyString(), anyString(), anyMap());
                verify(redundancy, org.mockito.Mockito.never()).getCachedResult(anyString(), anyString(), anyMap());
                scope.set(DataScope.SELF);
                assertThat(String.valueOf(execute(dispatch, tool, intent).getResultData())).doesNotContain("old-customer");
                return;
            }
            // An entry written by the previous version may still exist during its TTL.
            var captured = org.mockito.ArgumentCaptor.forClass(Map.class);
            verify(redundancy).isRedundant(eq("same-session"), eq(name), captured.capture());
            @SuppressWarnings("unchecked") Map<String, Object> keyParams = captured.getValue();
            String key = com.cretas.aims.entity.calibration.ToolCallCache.generateCacheKey("same-session", name,
                    redundancy.computeParametersHash(keyParams));
            String payload = mapper.writeValueAsString(new PriceScopedToolResult(
                    "{\"success\":true,\"data\":{\"name\":\"old-customer\"}}", Set.of()));
            Class<?> entry = Class.forName(ToolCallRedundancyServiceImpl.class.getName() + "$MemoryCacheEntry");
            var constructor = entry.getDeclaredConstructors()[0];
            constructor.setAccessible(true);
            @SuppressWarnings("unchecked") var memory = (Map<String, Object>) ReflectionTestUtils.getField(redundancy, "memoryCache");
            memory.put(key, constructor.newInstance(payload, 1L, java.time.LocalDateTime.now().plusMinutes(5)));
            assertThat(memory).containsKey(key);
            assertThat(execute(dispatch, tool, intent).getResultData().toString()).contains("old-customer");
            scope.set(DataScope.SELF);
            assertThat(String.valueOf(execute(dispatch, tool, intent).getResultData())).doesNotContain("old-customer");
        }
    }

    private IntentExecuteResponse execute(ToolDispatchService dispatch, ToolExecutor tool, AIIntentConfig intent) {
        return dispatch.executeWithTool(tool, "F006", IntentExecuteRequest.builder().sessionId("same-session")
                .userInput("customer list").context(new HashMap<>()).build(), intent, 42L, "sales", null);
    }
}

package com.cretas.aims.ai.tool.impl.foodsafety;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.dto.traceability.TraceabilityDTO;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.ShipmentRecord;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ShipmentRecordRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.DataScopeContext;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.service.TraceabilityService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.never;

/**
 * SEC-CUSTLIST-1130: batch_full_trace must keep the full chain for SELF / DEPT roles (quality inspectors,
 * warehouse workers, operators are SELF by default) while hiding customer identity outside the caller's
 * scope. Before this, a blanket refusal took full-chain traceability away from every non-ALL role.
 * Runs through the real tool entry (execute) under a trusted actor and the real BusinessRowScope.
 */
class BatchFullTraceCustomerScopeContractTest {

    private static final String FACTORY = "F006";
    private static final String OUT_BATCH = "PB-LSM-OUT-001";
    private static final String MIXED_BATCH = "PB-LSM-MIX-002";
    private static final String PRIVATE_NAME = "private-customer-xyz";
    private static final String PRIVATE_ID = "cust-private-007";
    private static final String OWN_NAME = "visible-customer-abc";
    private static final String OWN_ID = "cust-own-001";

    private final DataScopeResolver scopes = mock(DataScopeResolver.class);
    private final BusinessRowScope rowScope = new BusinessRowScope(scopes, mock(JdbcTemplate.class));
    private final TraceabilityService traceability = mock(TraceabilityService.class);
    private final ShipmentRecordRepository shipmentRecords = mock(ShipmentRecordRepository.class);
    private final CustomerRepository customers = mock(CustomerRepository.class);
    private final SalesDeliveryRecordRepository deliveries = mock(SalesDeliveryRecordRepository.class);
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final AuthenticatedActor inspector =
            new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, FACTORY, "quality_inspector");
    private final Map<String, Object> context =
            Map.of("factoryId", FACTORY, "userId", 42L, "userRole", "quality_inspector");
    private BatchFullTraceTool tool;

    @BeforeEach
    void setUp() {
        tool = new BatchFullTraceTool();
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "businessRowScope", rowScope);
        ReflectionTestUtils.setField(tool, "traceabilityService", traceability);
        ReflectionTestUtils.setField(tool, "shipmentRecordRepository", shipmentRecords);
        ReflectionTestUtils.setField(tool, "productionBatchRepository", mock(ProductionBatchRepository.class));
        ReflectionTestUtils.setField(tool, "customerRepository", customers);
        ReflectionTestUtils.setField(tool, "salesDeliveryRecordRepository", deliveries);

        Customer own = new Customer(); own.setId(OWN_ID); own.setFactoryId(FACTORY); own.setName(OWN_NAME); own.setCreatedBy(42L);
        Customer other = new Customer(); other.setId(PRIVATE_ID); other.setFactoryId(FACTORY); other.setName(PRIVATE_NAME); other.setCreatedBy(99L);
        when(customers.findAllById(any())).thenReturn(List.of(own, other));
        when(customers.findByIdAndFactoryId(OWN_ID, FACTORY)).thenReturn(Optional.of(own));
        when(customers.findByIdAndFactoryId(PRIVATE_ID, FACTORY)).thenReturn(Optional.of(other));
        SalesDeliveryRecord delivery = new SalesDeliveryRecord();
        delivery.setId("sd-out"); delivery.setFactoryId(FACTORY); delivery.setDeliveryNumber("SD-OUT-9");
        delivery.setCustomerId(PRIVATE_ID);
        when(deliveries.findAllById(any())).thenReturn(List.of(delivery));
        when(deliveries.findByFactoryIdAndDeliveryNumber(FACTORY, "SD-OUT-9")).thenReturn(Optional.of(delivery));
        when(deliveries.findByIdAndFactoryId("sd-out", FACTORY)).thenReturn(Optional.of(delivery));
        when(scopes.resolveCreatedByChain(any())).thenReturn(List.of(42L));

        when(traceability.getFullTrace(FACTORY, OUT_BATCH)).thenAnswer(inv -> trace(OUT_BATCH, false));
        when(traceability.getFullTrace(FACTORY, MIXED_BATCH)).thenAnswer(inv -> trace(MIXED_BATCH, true));
        when(shipmentRecords.findByFactoryIdAndBatchNumber(FACTORY, OUT_BATCH))
                .thenAnswer(inv -> List.of(record("SH-OUT-1", PRIVATE_ID)));
        when(shipmentRecords.findByFactoryIdAndBatchNumber(FACTORY, MIXED_BATCH))
                .thenAnswer(inv -> List.of(record("SH-OUT-1", PRIVATE_ID), record("SH-OWN-1", OWN_ID)));
    }

    /** Fresh DTO per call, shaped like TraceabilityServiceImpl output: legacy + sales-delivery rows + lineage node. */
    private static TraceabilityDTO.FullTraceResponse trace(String batch, boolean withOwn) {
        TraceabilityDTO.MaterialInfo m = new TraceabilityDTO.MaterialInfo();
        m.setBatchNumber("MB-BEEF-9"); m.setMaterialName("牛腱"); m.setSupplierName("甲供应商");
        TraceabilityDTO.ProcessingStageInfo stage = new TraceabilityDTO.ProcessingStageInfo();
        stage.setStageName("卤制工序"); stage.setOperatorName("张师傅");
        TraceabilityDTO.QualityInfo qc = new TraceabilityDTO.QualityInfo();
        qc.setInspectionId("QC-77"); qc.setResult("PASS");
        TraceabilityDTO.ProductionInfo production = new TraceabilityDTO.ProductionInfo();
        production.setBatchNumber(batch); production.setProductName("卤牛肉");
        List<TraceabilityDTO.ShipmentInfo> ships = new java.util.ArrayList<>();
        ships.add(TraceabilityDTO.ShipmentInfo.builder().shipmentNumber("SH-OUT-1").sourceCustomerId(PRIVATE_ID).customerName(PRIVATE_NAME).build());
        ships.add(TraceabilityDTO.ShipmentInfo.builder().shipmentNumber("SD-OUT-9").sourceCustomerId(PRIVATE_ID).customerName(PRIVATE_NAME).build());
        if (withOwn) ships.add(TraceabilityDTO.ShipmentInfo.builder().shipmentNumber("SH-OWN-1").sourceCustomerId(OWN_ID).customerName(OWN_NAME).build());
        TraceabilityDTO.LineageNode node = TraceabilityDTO.LineageNode.builder()
                .nodeType("SHIPMENT_RECORD").nodeId("sd-out").batchNumber("SD-OUT-9").name(PRIVATE_NAME).resolved(true).build();
        TraceabilityDTO.LineageSection lineage = TraceabilityDTO.LineageSection.builder()
                .descendants(List.of(TraceabilityDTO.LineageDepthGroup.builder().depth(1).nodes(List.of(node)).build()))
                .build();
        return TraceabilityDTO.FullTraceResponse.builder().production(production).materials(List.of(m))
                .processingStages(List.of(stage)).qualityInspections(List.of(qc)).shipments(ships)
                .lineage(lineage).build();
    }

    private static ShipmentRecord record(String number, String customerId) {
        ShipmentRecord s = new ShipmentRecord();
        s.setShipmentNumber(number); s.setCustomerId(customerId); s.setProductName("卤牛肉");
        s.setQuantity(new BigDecimal("10"));
        return s;
    }

    private void scope(DataScope scope) {
        when(scopes.resolve(42L)).thenReturn(DataScopeContext.builder().factoryId(FACTORY).userId(42L).scope(scope).build());
    }

    private String call(String batch) throws Exception {
        var call = ToolCall.builder().id("trace").function(ToolCall.FunctionCall.builder()
                .name("batch_full_trace").arguments("{\"batchNumber\":\"" + batch + "\"}").build()).build();
        try (var ignored = AuthenticatedActor.trustedAsyncScope(inspector)) {
            return tool.execute(call, context);
        }
    }

    private static void assertChainPresent(String out, String batch) {
        assertThat(out).contains(batch, "MB-BEEF-9", "牛腱", "甲供应商", "卤制工序", "QC-77", "SH-OUT-1", "SD-OUT-9")
                .doesNotContain("数据范围不支持");
    }

    @Test
    void selfQualityInspectorTracesOutOfScopeBatchWithCustomerHidden() throws Exception {
        for (DataScope s : List.of(DataScope.SELF, DataScope.DEPT_AND_BELOW)) {
            scope(s);
            String out = call(OUT_BATCH);
            assertChainPresent(out, OUT_BATCH);
            assertThat(out).doesNotContain(PRIVATE_NAME).doesNotContain(PRIVATE_ID);
            JsonNode data = mapper.readTree(out).path("data").path("data");
            assertThat(data.path("affectedShipmentCount").asInt()).isEqualTo(1);
            assertThat(data.path("affectedCustomerCount").asInt()).isEqualTo(1);
            assertThat(data.path("customerScopeLimited").asBoolean()).isTrue();
        }
    }

    @Test
    void selfCallerStillSeesInScopeCustomer() throws Exception {
        scope(DataScope.SELF);
        String out = call(MIXED_BATCH);
        assertChainPresent(out, MIXED_BATCH);
        assertThat(out).contains(OWN_NAME, OWN_ID, "SH-OWN-1").doesNotContain(PRIVATE_NAME).doesNotContain(PRIVATE_ID);
    }

    @Test
    void allScopeTraceUnchanged() throws Exception {
        scope(DataScope.ALL);
        String out = call(OUT_BATCH);
        assertChainPresent(out, OUT_BATCH);
        assertThat(out).contains(PRIVATE_NAME, PRIVATE_ID).doesNotContain("customerScopeLimited");
        JsonNode data = mapper.readTree(out).path("data").path("data");
        // Same trace DTO, ids and message as the pre-change tool for an ALL caller.
        assertThat(data.path("trace")).isEqualTo(mapper.valueToTree(trace(OUT_BATCH, false)));
        assertThat(data.path("affectedCustomerIds")).isEqualTo(mapper.valueToTree(List.of(PRIVATE_ID)));
        assertThat(data.path("affectedShipments").get(0).path("customerId").asText()).isEqualTo(PRIVATE_ID);
        assertThat(mapper.readTree(out).path("data").path("message").asText())
                .isEqualTo(BatchFullTraceTool.traceMessage(OUT_BATCH, trace(OUT_BATCH, false), 1, 1));
    }

    @Test
    void unreadableCustomerOwnershipFailsClosedButKeepsTrace() throws Exception {
        scope(DataScope.SELF);
        when(customers.findAllById(any())).thenThrow(new IllegalStateException("db down"));
        String out = call(MIXED_BATCH);
        assertChainPresent(out, MIXED_BATCH);
        assertThat(out).doesNotContain(PRIVATE_NAME, PRIVATE_ID, OWN_NAME, OWN_ID);
    }

    @Test
    void collidingNumbersUseActualCustomerAndBatchOwnershipLookups() throws Exception {
        scope(DataScope.SELF);
        when(traceability.getFullTrace(FACTORY, MIXED_BATCH)).thenAnswer(inv -> {
            var result = trace(MIXED_BATCH, true);
            result.getShipments().get(1).setShipmentNumber("SH-OWN-1");
            return result;
        });
        String out = call(MIXED_BATCH);
        assertThat(out).contains(OWN_NAME, OWN_ID).doesNotContain(PRIVATE_NAME, PRIVATE_ID);
        verify(customers, times(1)).findAllById(any());
        verify(deliveries, times(1)).findAllById(any());
        verify(customers, never()).findByIdAndFactoryId(anyString(), anyString());
        verify(deliveries, never()).findByFactoryIdAndDeliveryNumber(anyString(), anyString());
    }
}

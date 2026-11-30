package com.cretas.aims.service.execution;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.lineage.LineageQueryTool;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.traceability.TraceabilityDTO;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.lineage.BatchLineageEdge;
import com.cretas.aims.repository.lineage.BatchLineageEdgeRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.RealToolRowScopeFixture;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.lineage.LineageGraphAssembler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LineageShipmentScopeContractTest {
    private static final String FACTORY = "TRACE-FIXTURE";
    private static final String FOREIGN = "OTHER-FIXTURE";
    private static final String ROOT = "FINISHED-FIXTURE";
    private static final String SHIPMENT = "SHIPMENT_RECORD";
    private static final String FINISHED = "FINISHED_BATCH";
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final LineageGraphAssembler graph = mock(LineageGraphAssembler.class);
    private final BatchLineageEdgeRepository edges = mock(BatchLineageEdgeRepository.class);
    private RealToolRowScopeFixture fixture;
    private AuthenticatedActor self;
    private AuthenticatedActor all;
    private LineageQueryTool tool;

    @BeforeEach
    void setUp() {
        fixture = new RealToolRowScopeFixture();
        self = fixture.factoryActor(FACTORY, 71L, "sales_manager", "SELF");
        all = fixture.factoryActor(FACTORY, 72L, "factory_super_admin", "ALL");
        fixture.jdbc.execute("CREATE TABLE sales_orders (factory_id varchar, id varchar, created_by bigint)");
        fixture.jdbc.execute("CREATE TABLE customers (factory_id varchar, id varchar, created_by bigint)");
        fixture.jdbc.execute("CREATE TABLE sales_delivery_records (factory_id varchar, id varchar, sales_order_id varchar, customer_id varchar)");
        fixture.jdbc.update("INSERT INTO sales_orders VALUES (?, ?, ?), (?, ?, ?), (?, ?, ?)",
                FACTORY, "ORDER-A", self.id(), FACTORY, "ORDER-B", all.id(), FOREIGN, "FOREIGN-ORDER", self.id());
        fixture.jdbc.update("INSERT INTO customers VALUES (?, ?, ?)", FACTORY, "CUSTOMER-A", self.id());
        fixture.jdbc.update("INSERT INTO sales_delivery_records VALUES (?, ?, ?, ?), (?, ?, ?, ?), (?, ?, ?, ?), (?, ?, ?, ?)",
                FACTORY, "OWN-DELIVERY", "ORDER-A", null, FACTORY, "OTHER-DELIVERY", "ORDER-B", "CUSTOMER-A",
                FACTORY, "SAMPLE-DELIVERY", "", "CUSTOMER-A", FACTORY, "ORPHAN-DELIVERY", "FOREIGN-ORDER", null);
        tool = new LineageQueryTool();
        ReflectionTestUtils.setField(tool, "rbac", fixture.guard);
        ReflectionTestUtils.setField(tool, "businessRowScope", fixture.scope);
        ReflectionTestUtils.setField(tool, "lineageGraphAssembler", graph);
        ReflectionTestUtils.setField(tool, "edgeRepository", edges);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
    }

    @AfterEach
    void close() {
        if (fixture != null) fixture.close();
    }

    @Test
    void shipmentRootUsesOrderOwnerAndStandaloneSampleUsesCustomerOwner() throws Exception {
        assertThat(execute(self, SHIPMENT, "OWN-DELIVERY").path("success").asBoolean()).isTrue();
        assertThat(execute(self, SHIPMENT, "SAMPLE-DELIVERY").path("success").asBoolean()).isTrue();
        assertThat(execute(self, SHIPMENT, "OTHER-DELIVERY").path("success").asBoolean()).isFalse();
        assertThat(execute(self, SHIPMENT, "ORPHAN-DELIVERY").path("success").asBoolean()).isFalse();
        assertThat(execute(all, SHIPMENT, "OTHER-DELIVERY").path("success").asBoolean()).isTrue();
        verify(graph, times(1)).assemble(eq(FACTORY), eq(SHIPMENT), eq("OTHER-DELIVERY"), anyInt(), anyBoolean(), anyBoolean());
        verify(graph, never()).assemble(eq(FACTORY), eq(SHIPMENT), eq("ORPHAN-DELIVERY"), anyInt(), anyBoolean(), anyBoolean());
    }

    @Test
    void ordinaryGraphRetainsAuthorizedShipmentNodesEdgesAndCounts() throws Exception {
        graphFixture();
        JsonNode scoped = execute(self, FINISHED, ROOT).path("data").path("data");
        assertThat(scoped.path("descendantCount").asInt()).isOne();
        assertThat(scoped.path("directEdgeCount").asInt()).isOne();
        assertThat(scoped.path("ancestorCount").asInt()).isOne();
        assertThat(scoped.path("descendants").toString()).contains("OWN-DELIVERY").doesNotContain("OTHER-DELIVERY");
        assertThat(scoped.path("edges").toString()).contains("OWN-DELIVERY").doesNotContain("OTHER-DELIVERY");
        JsonNode full = execute(all, FINISHED, ROOT).path("data").path("data");
        assertThat(full.path("descendantCount").asInt()).isEqualTo(2);
        assertThat(full.path("directEdgeCount").asInt()).isEqualTo(2);
    }

    @Test
    void foreignAndPlatformSubjectsCannotBorrowTheFactoryAccountIdentity() throws Exception {
        var foreign = fixture.factoryActor(FOREIGN, 73L, "sales_manager", "ALL");
        var platformWithoutFactoryGrant = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN,
                self.id(), null, "operation_admin");
        var platformWithFactoryGrant = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN,
                self.id(), null, "platform_admin");
        clearInvocations(fixture.users);
        assertThat(execute(foreign, SHIPMENT, "OWN-DELIVERY").path("success").asBoolean()).isFalse();
        assertThat(execute(platformWithoutFactoryGrant, SHIPMENT, "OWN-DELIVERY").path("success").asBoolean()).isFalse();
        assertThat(execute(platformWithFactoryGrant, SHIPMENT, "OWN-DELIVERY").path("success").asBoolean()).isTrue();
        verifyNoInteractions(fixture.users);
        verify(graph, times(1)).assemble(eq(FACTORY), eq(SHIPMENT), eq("OWN-DELIVERY"), anyInt(), anyBoolean(), anyBoolean());
    }

    /**
     * The tool entries already bind the subject to the context factory, so this layer is pinned directly:
     * the record scope used by lineage and demand reads must itself refuse an actor bound to another
     * factory and a platform subject whose numeric ID collides with a factory user.
     */
    @Test
    void recordScopeRefusesOtherFactoryActorAndSameNumberedPlatformSubject() {
        fixture.factoryActor(FACTORY, 74L, "sales_manager", "SELF");
        var bound = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 74L, FACTORY, "sales_manager");
        assertThat(fixture.scope.recordCreatorIdsForSubject(FACTORY, bound)).contains(74L);
        clearInvocations(fixture.users);

        var otherFactory = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 74L, FOREIGN, "sales_manager");
        var platform = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 74L, null, "operation_admin");
        for (var subject : List.of(otherFactory, platform)) {
            var denied = org.assertj.core.api.Assertions.catchThrowableOfType(
                    () -> fixture.scope.recordCreatorIdsForSubject(FACTORY, subject),
                    com.cretas.aims.exception.BusinessException.class);
            assertThat(denied).as(subject.toString()).isNotNull();
            assertThat(denied.getCode()).isEqualTo(403);
        }
        verifyNoInteractions(fixture.users);
    }

    @Test
    void realDispatchRunsScopedLineageWithoutConsultingTheSessionResultCache() throws Exception {
        graphFixture();
        var redundancy = staleCache();
        var dispatch = realDispatch(redundancy);
        var request = cacheRequest();
        try (var ignored = AuthenticatedActor.trustedAsyncScope(self)) {
            var response = dispatch.executeWithTool(tool, FACTORY, request, intent(tool), self.id(), self.role(), null);
            assertThat(response.getStatus()).isEqualTo("SUCCESS");
            assertThat(mapper.valueToTree(response.getResultData()).toString())
                    .contains("OWN-DELIVERY").doesNotContain("OTHER-DELIVERY", "cache control fixture");
            verify(redundancy, never()).isRedundant(anyString(), eq("lineage_query"), anyMap());
            verify(redundancy, never()).getCachedResult(anyString(), eq("lineage_query"), anyMap());

            // Positive control: the same stale envelope does replay for an ordinary cacheable read tool.
            var ordinary = dispatch.executeWithTool(freshTool("public_read_fixture"), FACTORY, request,
                    intent(freshTool("public_read_fixture")), self.id(), self.role(), null);
            assertThat(ordinary.getMessage()).isEqualTo("cache control fixture");
            verify(redundancy).getCachedResult(anyString(), eq("public_read_fixture"), anyMap());
        }
    }

    /**
     * Every row-scoped read tool registered in ToolDispatchService must re-execute through the real
     * dispatch instead of replaying an older session result computed under a wider scope.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "lineage_query", "production_demand_query", "report_cost_trend_analysis"})
    void rowScopedReadToolsNeverReplayAnOlderSessionResult(String toolName) throws Exception {
        var redundancy = staleCache();
        var dispatch = realDispatch(redundancy);
        var request = cacheRequest();
        try (var ignored = AuthenticatedActor.trustedAsyncScope(self)) {
            var scoped = freshTool(toolName);
            var response = dispatch.executeWithTool(scoped, FACTORY, request, intent(scoped), self.id(), self.role(), null);
            String observed = mapper.valueToTree(response).toString();
            assertThat(observed).as(toolName).contains("fresh scoped fixture")
                    .doesNotContain("OTHER-DELIVERY", "cache control fixture");
            verify(redundancy, never()).getCachedResult(anyString(), eq(toolName), anyMap());
            var ordinary = freshTool("public_read_fixture");
            assertThat(dispatch.executeWithTool(ordinary, FACTORY, request, intent(ordinary), self.id(), self.role(), null)
                    .getMessage()).isEqualTo("cache control fixture");
        }
    }

    private ToolCallRedundancyService staleCache() throws Exception {
        String stale = cachedFullScopeResult();
        var redundancy = mock(ToolCallRedundancyService.class);
        when(redundancy.computeParametersHash(anyMap())).thenReturn("fixture-hash");
        when(redundancy.isRedundant(anyString(), anyString(), anyMap())).thenReturn(true);
        when(redundancy.getCachedResult(anyString(), anyString(), anyMap())).thenReturn(Optional.of(stale));
        return redundancy;
    }

    private ToolDispatchService realDispatch(ToolCallRedundancyService redundancy) {
        var registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        var dispatch = new ToolDispatchService(registry, mapper, null, redundancy,
                mock(SelfCorrectionService.class), mock(CorrectionAgentService.class),
                mock(ExternalVerifierService.class), mock(ToolResultValidatorService.class),
                mock(ParameterExtractionLearningService.class));
        var enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", fixture.guard);
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", enforcer);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
        var advice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(advice, "userRepository", fixture.users);
        ReflectionTestUtils.setField(advice, "permissionService", fixture.permissions);
        ReflectionTestUtils.setField(dispatch, "toolPriceAdvice", advice);
        return dispatch;
    }

    private static IntentExecuteRequest cacheRequest() {
        return IntentExecuteRequest.builder().userInput("查看批次溯源").sessionId("trace-cache-fixture")
                .context(new HashMap<>(Map.of("batch_type", FINISHED, "batch_id", ROOT))).build();
    }

    /** A read tool stub that answers with a fresh, scoped result when it actually executes. */
    private ToolExecutor freshTool(String name) throws Exception {
        String fresh = mapper.writeValueAsString(Map.of("success", true, "message", "fresh scoped fixture",
                "data", Map.of("rows", List.of("OWN-DELIVERY"))));
        ToolExecutor executor = mock(ToolExecutor.class);
        when(executor.getToolName()).thenReturn(name);
        when(executor.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        when(executor.getParametersSchema()).thenReturn(Map.of());
        when(executor.execute(any(), anyMap())).thenReturn(fresh);
        return executor;
    }

    /** A real cache envelope holding an older, wider-scope lineage answer that names the hidden delivery. */
    private String cachedFullScopeResult() throws Exception {
        String payload = mapper.writeValueAsString(Map.of("success", true, "message", "cache control fixture",
                "data", Map.of("descendants", List.of(Map.of("nodeType", SHIPMENT, "nodeId", "OTHER-DELIVERY")))));
        return mapper.writeValueAsString(Map.of("payload", payload, "visiblePriceKeys", List.of()));
    }

    private void graphFixture() {
        var nodes = List.of(node("OWN-DELIVERY"), node("OTHER-DELIVERY"));
        when(graph.assemble(eq(FACTORY), eq(FINISHED), eq(ROOT), anyInt(), anyBoolean(), anyBoolean()))
                .thenReturn(TraceabilityDTO.LineageSection.builder()
                        .ancestors(List.of(TraceabilityDTO.LineageDepthGroup.builder().depth(1).nodes(List.of(
                                TraceabilityDTO.LineageNode.builder().nodeType("MATERIAL_BATCH").nodeId("MATERIAL").build())).build()))
                        .descendants(List.of(TraceabilityDTO.LineageDepthGroup.builder().depth(1).nodes(nodes).build()))
                        .build());
        when(edges.findByFactoryIdAndSourceIdAndSourceType(FACTORY, ROOT, FINISHED))
                .thenReturn(List.of(edge("OWN-DELIVERY"), edge("OTHER-DELIVERY")));
    }

    private JsonNode execute(AuthenticatedActor actor, String type, String id) throws Exception {
        if (SHIPMENT.equals(type)) {
            when(graph.assemble(eq(FACTORY), eq(type), eq(id), anyInt(), anyBoolean(), anyBoolean()))
                    .thenReturn(TraceabilityDTO.LineageSection.builder().build());
        }
        String params = mapper.writeValueAsString(Map.of("batch_type", type, "batch_id", id));
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            return mapper.readTree(tool.execute(ToolCall.of("trace-fixture", tool.getToolName(), params),
                    Map.of("factoryId", FACTORY, "userId", actor.id(), "userRole", actor.role())));
        }
    }

    private static TraceabilityDTO.LineageNode node(String id) {
        return TraceabilityDTO.LineageNode.builder().nodeType(SHIPMENT).nodeId(id).batchNumber(id).build();
    }

    private static BatchLineageEdge edge(String id) {
        var edge = new BatchLineageEdge();
        edge.setSourceType(FINISHED);
        edge.setSourceId(ROOT);
        edge.setTargetType(SHIPMENT);
        edge.setTargetId(id);
        return edge;
    }

    private static AIIntentConfig intent(ToolExecutor executor) {
        return AIIntentConfig.builder().intentCode("TRACE_SCOPE_FIXTURE").intentName("批次溯源")
                .intentCategory("QUERY").toolName(executor.getToolName()).build();
    }
}

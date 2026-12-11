package com.cretas.aims.controller;

import com.cretas.aims.testutil.FactoryActorScopeFixture;
import org.junit.jupiter.api.extension.RegisterExtension;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.gateway.ToolExecutionCommand;
import com.cretas.aims.ai.tool.gateway.ToolExecutionGateway;
import com.cretas.aims.ai.tool.gateway.ToolExecutionMode;
import com.cretas.aims.ai.tool.gateway.ToolExecutionResult;
import com.cretas.aims.ai.tool.gateway.ToolExecutionSource;
import com.cretas.aims.ai.tool.gateway.ToolExecutionStatus;
import com.cretas.aims.ai.tool.impl.workprocess.ProductProcessWorkflowConfigTool;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.governance.ToolSimilarityService;
import com.cretas.aims.service.validation.ProductProcessWorkflowValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CanvasAIWorkflowConfigTest {
    @RegisterExtension
    final FactoryActorScopeFixture identity = new FactoryActorScopeFixture(7L, "F006", "factory_super_admin");


    private static final String TOOL_NAME = "canvas_product_process_workflow_config";

    @Mock
    private ToolRegistry toolRegistry;
    @Mock
    private DashScopeClient dashScopeClient;
    @Mock
    private MobileService mobileService;
    @Mock
    private ToolExecutor workflowTool;
    @Mock
    private ToolExecutionGateway toolExecutionGateway;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private CanvasAIController controller;

    @BeforeEach
    void setUp() {
        controller = new CanvasAIController(
                toolRegistry, objectMapper, dashScopeClient, mobileService, toolExecutionGateway);
    }

    @Test
    void workflowModuleReturnsValidatedSpecAndNeverExecutes() throws Exception {
        CanvasAIController.AIRequest request = workflowRequest();

        when(toolRegistry.getExecutor(TOOL_NAME)).thenReturn(Optional.of(workflowTool));
        when(dashScopeClient.chatLowTemp(any(String.class), eq("Change the conversion rule")))
                .thenReturn("{\"steps\":[{\"processName\":\"分切\",\"outputType\":\"SEMI_FINISHED\"}]}");

        ApiResponse<CanvasAIController.AIResponse> envelope =
                controller.chat("F006", null, request);

        CanvasAIController.AIResponse response = envelope.getData();
        assertFalse(response.isApplied());
        assertEquals(1, response.getDiffs().size());
        assertEquals("PRODUCT_PROCESS_WORKFLOW_SPEC", response.getDiffs().get(0).get("type"));
        Map<String, Object> diffParams = readMap(response.getDiffs().get(0).get("params"));
        Map<String, Object> spec = readMap(diffParams.get("spec"));
        assertEquals(1, ((List<?>) spec.get("steps")).size());
        verify(workflowTool, never()).preview(any(ToolCall.class), anyMap());
        verify(workflowTool, never()).execute(any(ToolCall.class), anyMap());
    }

    /**
     * BP-38: 「检查投入与产出单位、数量换算是否完整」曾生成 253 项整画布替换补丁。
     * 检查意图必须只回结论文字: 即便模型仍交回一份规格 JSON, 也不能变成 diff。
     */
    @Test
    void workflowCheckIntentReturnsConclusionTextAndNoDiff() throws Exception {
        CanvasAIController.AIRequest request = workflowRequest();
        request.setMessage("检查投入与产出单位、数量换算是否完整");
        request.setParams(Map.of(
                "intent", "check",
                "context", Map.of("definition", Map.of("nodes", List.of(), "edges", List.of()))));
        when(toolRegistry.getExecutor(TOOL_NAME)).thenReturn(Optional.of(workflowTool));
        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        when(dashScopeClient.chatLowTemp(prompt.capture(), eq("检查投入与产出单位、数量换算是否完整")))
                .thenReturn("{\"steps\":[{\"process\":\"卤制\"}]}");

        CanvasAIController.AIResponse response = controller.chat("F006", null, request).getData();

        assertFalse(response.isApplied());
        assertTrue(response.getDiffs().isEmpty(), "检查类问题不许带回任何补丁/规格 diff");
        assertTrue(prompt.getValue().contains("READ-ONLY"), "检查意图必须用只读提示词");
        assertFalse(prompt.getValue().contains("Output shape (JSON only"), "检查意图不许套规格提示词");
        verify(workflowTool, never()).execute(any(ToolCall.class), anyMap());
    }

    @Test
    void workflowWithoutCheckIntentStillUsesSpecRoute() throws Exception {
        CanvasAIController.AIRequest request = workflowRequest();
        when(toolRegistry.getExecutor(TOOL_NAME)).thenReturn(Optional.of(workflowTool));
        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        when(dashScopeClient.chatLowTemp(prompt.capture(), any(String.class)))
                .thenReturn("{\"steps\":[{\"process\":\"卤制\"}]}");

        CanvasAIController.AIResponse response = controller.chat("F006", null, request).getData();

        assertEquals(1, response.getDiffs().size());
        assertFalse(prompt.getValue().contains("READ-ONLY"));
    }

    @Test
    void invalidWorkflowSpecReturnsNoDiffAndNeverExecutes() throws Exception {
        CanvasAIController.AIRequest request = workflowRequest();
        when(toolRegistry.getExecutor(TOOL_NAME)).thenReturn(Optional.of(workflowTool));
        when(dashScopeClient.chatLowTemp(any(String.class), any(String.class)))
                .thenReturn("{\"steps\":[]}");

        CanvasAIController.AIResponse response = controller.chat("F006", null, request).getData();

        assertFalse(response.isApplied());
        assertTrue(response.getDiffs().isEmpty());
        assertTrue(response.getReply().contains("未能从描述里解析"));
        verify(workflowTool, never()).preview(any(ToolCall.class), anyMap());
        verify(workflowTool, never()).execute(any(ToolCall.class), anyMap());
    }

    @Test
    void approvalWorkflowModuleReturnsLocalDraftSpecWithoutExecutingTools() throws Exception {
        when(dashScopeClient.chatLowTemp(any(String.class), eq("金额超过五万元给管理员审批")))
                .thenReturn("""
                        {
                          "name":"采购订单审批",
                          "startNodeId":"start",
                          "nodes":[
                            {"id":"start","type":"start","label":"开始","config":{}},
                            {"id":"ai_admin","type":"approval","label":"管理员审批",
                             "config":{"approverUserIds":["42"],"requiredApprovers":1}},
                            {"id":"end","type":"end","label":"审批通过",
                             "config":{"outcome":"APPROVED"}}
                          ],
                          "edges":[
                            {"id":"ai_edge_1","source":"start","target":"ai_admin","priority":0},
                            {"id":"ai_edge_2","source":"ai_admin","target":"end","priority":0}
                          ]
                        }
                        """);

        CanvasAIController.AIResponse response =
                controller.chat("F006", null, approvalWorkflowRequest()).getData();

        assertFalse(response.isApplied());
        assertEquals("当前审批草稿已更新", response.getReply());
        assertEquals(1, response.getDiffs().size());
        assertEquals("APPROVAL_WORKFLOW_SPEC", response.getDiffs().get(0).get("type"));
        verify(toolRegistry, never()).getExecutor(any(String.class));
        verify(toolExecutionGateway, never()).execute(any(ToolExecutionCommand.class));
    }

    @Test
    void invalidApprovalWorkflowSpecReturnsNoDiffAndNeverWrites() throws Exception {
        when(dashScopeClient.chatLowTemp(any(String.class), any(String.class)))
                .thenReturn("{\"error\":\"找不到 liushanmen_admin，请先确认人员目录\"}");

        CanvasAIController.AIResponse response =
                controller.chat("F006", null, approvalWorkflowRequest()).getData();

        assertFalse(response.isApplied());
        assertTrue(response.getDiffs().isEmpty());
        assertTrue(response.getReply().contains("liushanmen_admin"));
        verify(toolRegistry, never()).getExecutor(any(String.class));
        verify(toolExecutionGateway, never()).execute(any(ToolExecutionCommand.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{\"op\":\"SET_NODE_FIELD\"}", "[{not-json]"})
    void emptyNonArrayOrMalformedLlmOutputReturnsSafeNoDiffResponse(String llmOutput) throws Exception {
        when(toolRegistry.getExecutor(TOOL_NAME)).thenReturn(Optional.of(workflowTool));
        when(dashScopeClient.chatLowTemp(any(String.class), any(String.class)))
                .thenReturn(llmOutput);

        CanvasAIController.AIResponse response =
                controller.chat("F006", null, workflowRequest()).getData();

        assertFalse(response.isApplied());
        assertTrue(response.getDiffs().isEmpty());
        assertEquals("AI 未能从描述里解析出可用的工序步骤，请把每一步的工序名和产出说清楚后重试", response.getReply());
        verify(workflowTool, never()).preview(any(ToolCall.class), anyMap());
        verify(workflowTool, never()).execute(any(ToolCall.class), anyMap());
    }

    @Test
    void applyDiffsHardRejectsWorkflowPreviewToolWithoutExecute() throws Exception {
        UserDTO actor = new UserDTO();
        actor.setId(7L);
        actor.setFactoryId("F006");
        actor.setFactoryType("FACTORY");
        actor.setRoleCode(FactoryUserRole.factory_super_admin);
        when(mobileService.getUserFromToken("local-test")).thenReturn(actor);
        var previewTokens = mock(com.cretas.aims.service.PreviewTokenService.class);
        Field proofField = CanvasAIController.class.getDeclaredField("previewTokenService");
        proofField.setAccessible(true);
        proofField.set(controller, previewTokens);
        ApiResponse<CanvasAIController.ApplyDiffsResult> response = controller.applyDiffs(
                "F006",
                "Bearer local-test",
                List.of(Map.of(
                        "tool", TOOL_NAME,
                        "params", Map.of("patches", List.of()))));

        assertFalse(response.getSuccess());
        assertEquals(0, response.getData().applied());
        assertEquals("FAILURE", response.getData().items().get(0).status());
        // The raw internal entry now hits the same proof guard as HTTP. The
        // otherwise-valid-claim preview-only cases are guarded in the ContractTest.
        assertTrue(response.getData().items().get(0).message().contains("确认凭据"));
        org.mockito.Mockito.verifyNoInteractions(previewTokens);
        verify(workflowTool, never()).execute(any(ToolCall.class), anyMap());
        verify(toolRegistry, never()).getExecutor(TOOL_NAME);
    }

    @Test
    void workProcessCatalogAutopilotOnlyPreviewsUntilApplyIsExplicitlyConfirmed() throws Exception {
        String catalogTool = "canvas_work_process_catalog";
        CanvasAIController.AIRequest request = new CanvasAIController.AIRequest();
        request.setModuleCode("work_process_catalog");
        request.setMode("autopilot");
        request.setMessage("新增腌制工序");
        request.setParams(Map.of(
                "role", "factory_super_admin",
                "permissions", List.of("*:admin")));

        stubAuthenticated(FactoryUserRole.permission_admin);
        // canvas_work_process_catalog takes typed parameters, and prose is turned into
        // them on the server. Before that step existed nothing produced `action`, so the
        // tool rejected every real request while this test still went green off the
        // stubbed gateway — the safety assertions below were never wrong, they just
        // never depended on the request being usable. Stub the extraction so the route
        // is exercised the way production runs it.
        when(dashScopeClient.chatLowTemp(any(String.class), any(String.class)))
                .thenReturn("{\"action\":\"create\",\"processName\":\"腌制工序\"}");
        when(toolExecutionGateway.execute(any())).thenReturn(gatewayResult(
                ToolExecutionStatus.SUCCEEDED,
                Map.of("success", true, "data", Map.of(
                        "action", "create", "processName", "腌制工序", "message", "已生成预览")),
                "Tool preview succeeded"));

        CanvasAIController.AIResponse response =
                controller.chat("F006", "Bearer test-token", request).getData();

        assertFalse(response.isApplied());
        assertEquals(1, response.getDiffs().size());
        assertTrue(response.getReply().contains("首次仅预览"));
        ArgumentCaptor<ToolExecutionCommand> commandCaptor =
                ArgumentCaptor.forClass(ToolExecutionCommand.class);
        verify(toolExecutionGateway).execute(commandCaptor.capture());
        ToolExecutionCommand command = commandCaptor.getValue();
        assertEquals(ToolExecutionMode.PREVIEW, command.mode());
        assertEquals(ToolExecutionSource.HTTP_CONTROLLER, command.source());
        assertEquals(Set.of("permission_admin"), command.principal().roles());
        assertTrue(command.principal().permissions().isEmpty());
        verify(toolRegistry, never()).getExecutor(catalogTool);
        verify(workflowTool, never()).execute(any(ToolCall.class), anyMap());
    }

    @Test
    void workProcessCatalogActionModeOnlyAnalyzesAndDoesNotExposeAnApplyDiff() throws Exception {
        String catalogTool = "canvas_work_process_catalog";
        CanvasAIController.AIRequest request = new CanvasAIController.AIRequest();
        request.setModuleCode("work_process_catalog");
        request.setMode("action");
        request.setMessage("新增腌制工序有什么影响");

        stubAuthenticated(FactoryUserRole.factory_super_admin);
        // See the autopilot test above: prose → typed parameters happens server-side.
        when(dashScopeClient.chatLowTemp(any(String.class), any(String.class)))
                .thenReturn("{\"action\":\"create\",\"processName\":\"腌制工序\"}");
        when(toolExecutionGateway.execute(any())).thenReturn(gatewayResult(
                ToolExecutionStatus.SUCCEEDED,
                Map.of("success", true, "data", Map.of("message", "影响分析已生成")),
                "Tool preview succeeded"));

        CanvasAIController.AIResponse response =
                controller.chat("F006", "Bearer test-token", request).getData();

        assertFalse(response.isApplied());
        assertTrue(response.getDiffs().isEmpty());
        assertTrue(response.getReply().contains("仅分析"));
        verify(workflowTool, never()).execute(any(ToolCall.class), anyMap());
    }

    @Test
    void productWorkProcessToolWithoutPreviewIsRejectedWithoutAWrite() throws Exception {
        String productWorkProcessTool = "canvas_product_work_process_draft_preview";
        CanvasAIController.AIRequest request = new CanvasAIController.AIRequest();
        request.setModuleCode("product_work_process_config");
        request.setMode("autopilot");
        request.setMessage("配置工序");

        stubAuthenticated(FactoryUserRole.factory_super_admin);
        when(toolExecutionGateway.execute(any())).thenReturn(gatewayResult(
                ToolExecutionStatus.PREVIEW_UNSUPPORTED,
                Map.of(),
                "Preview is not supported"));

        CanvasAIController.AIResponse response =
                controller.chat("F006", "Bearer test-token", request).getData();

        assertFalse(response.isApplied());
        assertTrue(response.getReply().contains("不支持无写入预览"));
        verify(workflowTool, never()).execute(any(ToolCall.class), anyMap());
        verify(workflowTool, never()).preview(any(ToolCall.class), anyMap());
    }

    @Test
    void productWorkProcessPreviewUsesGatewayAndForcesApplyFalse() throws Exception {
        String productTool = "canvas_product_work_process_draft_preview";
        CanvasAIController.AIRequest request = new CanvasAIController.AIRequest();
        request.setModuleCode("product_work_process_config");
        request.setMode("autopilot");
        request.setMessage("修油，再滚揉");
        request.setParams(Map.of(
                "productTypeId", "PT-1",
                "apply", true,
                "factoryId", "ATTACKER"));
        stubAuthenticated(FactoryUserRole.factory_super_admin);
        when(toolExecutionGateway.execute(any())).thenReturn(new ToolExecutionResult(
                "request-product",
                productTool,
                "1.0.0",
                "audit-product",
                "trace-product",
                ToolExecutionStatus.SUCCEEDED,
                objectMapper.valueToTree(Map.of(
                        "success", true,
                        "data", Map.of("message", "已生成草稿", "draft", List.of()))),
                "Tool preview succeeded",
                false));

        CanvasAIController.AIResponse response =
                controller.chat("F006", "Bearer test-token", request).getData();

        assertFalse(response.isApplied());
        assertEquals(1, response.getDiffs().size());
        assertFalse(response.getDiffs().get(0).containsKey("proof"),
                "product work-process draft is saved by its own human-reviewed flow");
        ArgumentCaptor<ToolExecutionCommand> captor =
                ArgumentCaptor.forClass(ToolExecutionCommand.class);
        verify(toolExecutionGateway).execute(captor.capture());
        assertEquals(productTool, captor.getValue().toolName());
        assertFalse(captor.getValue().parameters().path("apply").asBoolean());
        assertEquals("F006", captor.getValue().principal().tenantId());
        verify(toolRegistry, never()).getExecutor(productTool);
        verify(workflowTool, never()).execute(any(), anyMap());
    }

    @Test
    void realRegistryResolvesRealWorkflowToolForControllerPreview() throws Exception {
        ProductProcessWorkflowConfigTool realTool = new ProductProcessWorkflowConfigTool(
                objectMapper, new ProductProcessWorkflowValidator());
        ToolRegistry realRegistry = new ToolRegistry();
        Field executors = ToolRegistry.class.getDeclaredField("toolExecutors");
        executors.setAccessible(true);
        executors.set(realRegistry, List.of(realTool));
        Field similarityService = ToolRegistry.class.getDeclaredField("toolSimilarityService");
        similarityService.setAccessible(true);
        similarityService.set(realRegistry, mock(ToolSimilarityService.class));
        realRegistry.init();
        CanvasAIController realController = new CanvasAIController(
                realRegistry, objectMapper, dashScopeClient, mobileService, toolExecutionGateway);
        when(dashScopeClient.chatLowTemp(any(String.class), any(String.class)))
                .thenReturn("{\"steps\":[{\"processName\":\"分切\",\"outputType\":\"SEMI_FINISHED\"}]}");

        CanvasAIController.AIResponse response =
                realController.chat("F006", null, workflowRequest()).getData();

        assertTrue(realRegistry.getExecutor(TOOL_NAME).isPresent());
        assertEquals(ProductProcessWorkflowConfigTool.class,
                realRegistry.getExecutor(TOOL_NAME).orElseThrow().getClass());
        assertFalse(response.isApplied());
        assertEquals(1, response.getDiffs().size());
    }

    private CanvasAIController.AIRequest workflowRequest() {
        CanvasAIController.AIRequest request = new CanvasAIController.AIRequest();
        request.setModuleCode("product_process_workflow_config");
        request.setMode("autopilot");
        request.setMessage("Change the conversion rule");
        request.setParams(Map.of("context", Map.of(
                "definition", Map.of(
                        "schemaVersion", 1,
                        "status", "DRAFT",
                        "version", 1,
                        "nodes", List.of(),
                        "edges", List.of(),
                        "viewport", Map.of("x", 0, "y", 0, "zoom", 1)),
                "selectedNodeId", "process:1")));
        return request;
    }

    private CanvasAIController.AIRequest approvalWorkflowRequest() {
        CanvasAIController.AIRequest request = new CanvasAIController.AIRequest();
        request.setModuleCode("approval_workflow_config");
        request.setMode("plan");
        request.setMessage("金额超过五万元给管理员审批");
        request.setParams(Map.of("context", Map.of(
                "decisionType", "PURCHASE_ORDER_APPROVAL",
                "selectedNodeIds", List.of(),
                "workflow", Map.of(
                        "name", "采购订单审批",
                        "startNodeId", "start",
                        "nodes", List.of(),
                        "edges", List.of()),
                "roles", List.of(Map.of("code", "factory_super_admin", "label", "工厂总管理员")),
                "users", List.of(Map.of("id", "42", "username", "liushanmen_admin")))));
        return request;
    }

    private com.cretas.aims.security.AuthenticatedActor.ActorScope previewIdentity;

    @org.junit.jupiter.api.AfterEach
    void clearPreviewIdentity() {
        if (previewIdentity != null) previewIdentity.close();
    }

    private void stubAuthenticated(FactoryUserRole role) {
        if (previewIdentity != null) previewIdentity.close();
        previewIdentity = com.cretas.aims.security.AuthenticatedActor.trustedAsyncScope(
                new com.cretas.aims.security.AuthenticatedActor(
                        com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, 42L, "F006", role.name()));
        when(mobileService.getUserFromToken("test-token")).thenReturn(UserDTO.builder()
                .id(42L)
                .factoryId("F006")
                .factoryType("FACTORY")
                .roleCode(role)
                .isActive(true)
                .build());
    }

    private ToolExecutionResult gatewayResult(
            ToolExecutionStatus status,
            Map<String, Object> payload,
            String message) {
        return new ToolExecutionResult(
                "request-1",
                "canvas_work_process_catalog",
                "1.0.0",
                "audit-1",
                "trace-1",
                status,
                objectMapper.valueToTree(payload),
                message,
                false);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readMap(Object value) {
        return (Map<String, Object>) value;
    }
}

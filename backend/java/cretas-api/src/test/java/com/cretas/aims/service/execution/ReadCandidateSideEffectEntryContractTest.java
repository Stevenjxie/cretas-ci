package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchCreateTool;
import com.cretas.aims.ai.tool.impl.report.ReportInventoryTool;
import com.cretas.aims.cache.IntentResultCache;
import com.cretas.aims.client.PythonAiMatcherClient;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.intent.PythonIntentMatchRequest;
import com.cretas.aims.dto.skill.SkillDefinition;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.service.impl.AIIntentServiceImpl;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import com.cretas.aims.service.intent.IntentAccessModeFilter;
import com.cretas.aims.service.intent.IntentRecognitionPipelineService;
import com.cretas.aims.service.skill.SkillExecutor;
import com.cretas.aims.service.skill.SkillRegistry;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ReadCandidateSideEffectEntryContractTest {
    @ParameterizedTest
    @ValueSource(strings = {"factory_super_admin", "viewer"})
    void executeReadProjectsRegisteredEffectsAndExistingPermissions(String role) throws Exception {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(StreamTurnCollectorEntryParityContractTest.Entry.EXECUTE);
        var actor = new AuthenticatedActor(h.actor().type(), h.actor().id(), h.actor().factoryId(), role);
        String factory = actor.factoryId();
        Long user = actor.id();
        boolean authorized = role.equals("factory_super_admin");
        var inventoryTool = new ReportInventoryTool();
        var writeTool = new MaterialBatchCreateTool();
        // Same registration contract as #2349, which owns the receipt-status capability.
        var receiptTool = mock(ToolExecutor.class);
        when(receiptTool.getToolName()).thenReturn("finished_goods_receipt_status");
        when(receiptTool.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        when(receiptTool.getActionType()).thenReturn(ToolExecutor.ActionType.READ);
        for (var tool : List.of(inventoryTool, writeTool, receiptTool)) {
            when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
            when(h.toolRegistry.isToolEnabledForFactory(factory, tool.getToolName())).thenReturn(true);
        }

        var inventory = config("inventory", "REPORT_INVENTORY", inventoryTool.getToolName(), "finance:read_write");
        var receipt = config("receipt", "WAREHOUSE_FINISHED_GOODS_RECEIPT_STATUS", receiptTool.getToolName(),
                "warehouse:read_write");
        var write = config("write", "MATERIAL_BATCH_CREATE", writeTool.getToolName(), "inventory:write");
        var unknown = config("unknown", "CUSTOM_UNRESOLVED", "unregistered_tool", "inventory:read");
        var readableSkill = config("report-skill", "CUSTOM_REPORT", null, "finance:read_write");
        var writingSkill = config("write-skill", "CUSTOM_PIPELINE", null, "finance:read_write");
        var platformShadowed = config("platform", "CUSTOM_SHADOW", inventoryTool.getToolName(), "finance:read_write");
        var tenantUnknown = config("tenant", "CUSTOM_SHADOW", "unregistered_tool", "finance:read_write");
        tenantUnknown.setFactoryId(factory);
        when(h.configService.getAllIntents(factory)).thenReturn(
                List.of(inventory, receipt, write, unknown, readableSkill, writingSkill, tenantUnknown, platformShadowed));
        when(h.permissionGate.check(any(), eq(user), eq(role))).thenAnswer(call -> {
            AIIntentConfig config = call.getArgument(0);
            return authorized || config == receipt
                    ? IntentPermissionGate.PermissionCheck.allowed()
                    : IntentPermissionGate.PermissionCheck.denied(config.getRequiredPermission());
        });

        var skills = mock(SkillRegistry.class);
        when(skills.getSkillForFactory(factory, "custom-report")).thenReturn(SkillDefinition.builder()
                .accessMode("READ").tools(List.of(inventoryTool.getToolName())).build());
        when(skills.getSkillForFactory(factory, "custom-pipeline")).thenReturn(SkillDefinition.builder()
                .accessMode("READ").executionGraph(List.of(SkillDefinition.ExecutionNode.builder()
                        .toolName(inventoryTool.getToolName()).fallbackTool(writeTool.getToolName()).build())).build());
        var guard = new WriteGuardService();
        var filter = new IntentAccessModeFilter(h.configService, guard, h.toolRegistry);
        var chain = mock(ToolPermissionChain.class);
        var candidates = new ClarificationCandidateService(h.configService, h.permissionGate, filter, guard,
                mock(FrontlineAiWriteGrantService.class), h.toolRegistry, chain);
        ReflectionTestUtils.setField(candidates, "skillRegistry", skills);
        ReflectionTestUtils.setField(candidates, "skillExecutor", mock(SkillExecutor.class));
        var recognizer = new AIIntentServiceImpl(mock(IntentRecognitionPipelineService.class), h.configService, null);
        var python = mock(PythonAiMatcherClient.class);
        when(python.match(any())).thenReturn(IntentMatchResult.empty("当前货物数量和收货进度"));
        ReflectionTestUtils.setField(recognizer, "pythonClient", python);
        ReflectionTestUtils.setField(recognizer, "intentResultCache", mock(IntentResultCache.class));
        ReflectionTestUtils.setField(recognizer, "usePythonMatcher", true);
        ReflectionTestUtils.setField(recognizer, "clarificationCandidates", candidates);
        var executor = h.facade();
        ReflectionTestUtils.setField(h.sse, "aiIntentService", recognizer);
        var jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("test-token")).thenReturn(user);
        when(jwt.getRoleFromToken("test-token")).thenReturn(role);
        var controller = new AIIntentConfigController(recognizer, executor, null, null, null, jwt, h.configService);
        var mapper = new ObjectMapper();

        MockMvcBuilders.standaloneSetup(controller).build()
                .perform(post("/api/mobile/{factoryId}/ai-intents/execute", factory)
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                        .header("Authorization", "Bearer test-token").contentType("application/json")
                        .content(mapper.writeValueAsString(Map.of("userInput", "当前货物数量和收货进度", "mode", "READ"))))
                .andExpect(status().isOk());

        var sent = ArgumentCaptor.forClass(PythonIntentMatchRequest.class);
        verify(python).match(sent.capture());
        var body = mapper.valueToTree(sent.getValue());
        assertThat(body.path("mode").asText()).isEqualTo("READ");
        var catalog = body.path("readCandidateModes");
        assertThat(catalog.path("receipt:1:WAREHOUSE_FINISHED_GOODS_RECEIPT_STATUS:finished_goods_receipt_status").asText())
                .isEqualTo("READ");
        assertThat(catalog.path("write:1:MATERIAL_BATCH_CREATE:material_batch_create").asText()).isEqualTo("WRITE");
        assertThat(catalog.path("write-skill:1:CUSTOM_PIPELINE:").asText()).isEqualTo("WRITE");
        assertThat(catalog.has("inventory:1:REPORT_INVENTORY:report_inventory")).isEqualTo(authorized);
        assertThat(catalog.has("report-skill:1:CUSTOM_REPORT:")).isEqualTo(authorized);
        assertThat(catalog.size()).isEqualTo(authorized ? 5 : 3);
        verify(h.permissionGate).check(same(inventory), eq(user), eq(role));
        assertThat(h.executedIntents).isEmpty();
    }

    private static AIIntentConfig config(String id, String code, String tool, String permission) {
        return AIIntentConfig.builder().id(id).intentCode(code).intentName(code).toolName(tool)
                .businessType("FACTORY").sensitivityLevel("LOW").requiredPermission(permission)
                .isActive(true).configVersion(1).build();
    }
}

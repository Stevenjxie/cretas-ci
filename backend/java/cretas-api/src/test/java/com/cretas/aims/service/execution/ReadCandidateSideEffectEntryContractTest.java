package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.crm.OrderListTool;
import com.cretas.aims.ai.tool.impl.factorycatalog.ProductSalesRankingTool;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchCreateTool;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchQueryTool;
import com.cretas.aims.ai.tool.impl.report.ReportInventoryTool;
import com.cretas.aims.ai.tool.impl.system.UnsupportedCapabilityTool;
import com.cretas.aims.cache.IntentResultCache;
import com.cretas.aims.client.PythonAiMatcherClient;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.intent.PythonIntentMatchRequest;
import com.cretas.aims.dto.skill.SkillDefinition;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.service.execution.StreamTurnCollectorEntryParityContractTest.Entry;
import com.cretas.aims.service.impl.AIIntentServiceImpl;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import com.cretas.aims.service.intent.IntentAccessModeFilter;
import com.cretas.aims.service.intent.IntentRecognitionPipelineService;
import com.cretas.aims.service.intent.RoleAwareIntentRepicker;
import com.cretas.aims.service.intent.catalog.ProductSalesRankingService;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.service.skill.SkillExecutor;
import com.cretas.aims.service.skill.SkillRegistry;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ReadCandidateSideEffectEntryContractTest {
    @ParameterizedTest
    @ValueSource(strings = {"factory_super_admin", "viewer"})
    void executeReadProjectsOnlyRegisteredEffects(String role) throws Exception {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(StreamTurnCollectorEntryParityContractTest.Entry.EXECUTE);
        var actor = new AuthenticatedActor(h.actor().type(), h.actor().id(), h.actor().factoryId(), role);
        String factory = actor.factoryId();
        Long user = actor.id();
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
        when(h.permissionGate.check(any(), eq(user), eq(role)))
                .thenReturn(IntentPermissionGate.PermissionCheck.denied("finance:read_write"));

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
        when(python.match(any())).thenReturn(IntentMatchResult.empty("当前货物数量和收货进度").toBuilder()
                .matchMethod(IntentMatchResult.MatchMethod.LLM).timingMs(Map.of("decisionNone", 1L)).build());
        var controller = controller(h, actor, recognizer, python, candidates);
        var mapper = new ObjectMapper();
        performExecute(controller, actor, "当前货物数量和收货进度").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("NEED_CLARIFICATION"));

        var sent = ArgumentCaptor.forClass(PythonIntentMatchRequest.class);
        verify(python).match(sent.capture());
        var body = mapper.valueToTree(sent.getValue());
        assertThat(body.path("mode").asText()).isEqualTo("READ");
        var catalog = body.path("readCandidateModes");
        assertThat(catalog.path("receipt:1:WAREHOUSE_FINISHED_GOODS_RECEIPT_STATUS:finished_goods_receipt_status").asText())
                .isEqualTo("READ");
        assertThat(catalog.path("write:1:MATERIAL_BATCH_CREATE:material_batch_create").asText()).isEqualTo("WRITE");
        assertThat(catalog.path("write-skill:1:CUSTOM_PIPELINE:").asText()).isEqualTo("WRITE");
        assertThat(catalog.path("inventory:1:REPORT_INVENTORY:report_inventory").asText()).isEqualTo("READ");
        assertThat(catalog.path("report-skill:1:CUSTOM_REPORT:").asText()).isEqualTo("READ");
        assertThat(catalog.size()).isEqualTo(5);
        verify(h.permissionGate, never()).check(any(), any(), any());
        assertThat(h.executedIntents).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"EXECUTE, false, true", "EXECUTE, true, true", "STREAM, false, true", "STREAM, true, true",
            "EXECUTE, false, false"})
    void salesRankingDenialSurvivesUnsupportedReadRepick(Entry entry, boolean intentAllowed, boolean usePython)
            throws Exception {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(entry);
        String role = "hr_admin";
        var actor = new AuthenticatedActor(h.actor().type(), h.actor().id(), h.actor().factoryId(), role);
        String factory = actor.factoryId();
        Long user = actor.id();
        String query = "本月产品销售排行按销售数量排，不按金额，有哪些？";
        var rankingService = mock(ProductSalesRankingService.class);
        var rankingTool = new ProductSalesRankingTool(rankingService);
        var unsupportedTool = new UnsupportedCapabilityTool();
        var ranking = config("ranking", "PRODUCT_PRODUCT_SALES_RANKING", rankingTool.getToolName(), "sales:read");
        var unsupported = config("unsupported", "UNSUPPORTED_CAPABILITY", unsupportedTool.getToolName(), "system:read");
        for (var tool : List.of(rankingTool, unsupportedTool)) {
            when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
            when(h.toolRegistry.isToolEnabledForFactory(factory, tool.getToolName())).thenReturn(true);
        }
        when(h.configService.getAllIntents(factory)).thenReturn(List.of(ranking, unsupported));
        when(h.configService.getIntentByCode(factory, ranking.getIntentCode())).thenReturn(Optional.of(ranking));
        when(h.configService.getIntentByCode(factory, unsupported.getIntentCode())).thenReturn(Optional.of(unsupported));
        var gate = new IntentPermissionGate();
        var rbac = mock(ToolRbacGuard.class);
        when(rbac.hasAnyPermission(Map.of("userId", user), "sales:read")).thenReturn(intentAllowed);
        when(rbac.hasAnyPermission(Map.of("userId", user), "system:read")).thenReturn(true);
        ReflectionTestUtils.setField(gate, "rbacGuard", rbac);
        var guard = new WriteGuardService();
        var filter = new IntentAccessModeFilter(h.configService, guard, h.toolRegistry);
        var chain = mock(ToolPermissionChain.class);
        when(chain.denyReason(same(rankingTool), eq(factory), eq(role), any(), any()))
                .thenReturn(Optional.of("您没有权限查询销量排行。"));
        var candidates = new ClarificationCandidateService(h.configService, gate, filter, guard,
                mock(FrontlineAiWriteGrantService.class), h.toolRegistry, chain);
        var pipeline = mock(IntentRecognitionPipelineService.class);
        var recognizer = new AIIntentServiceImpl(pipeline, h.configService, null);
        var enforcer = mock(ToolRbacEnforcer.class);
        when(enforcer.isAllowed(same(unsupportedTool), anyMap())).thenReturn(true);
        wireRepicker(h, recognizer, filter, gate, enforcer);
        var python = mock(PythonAiMatcherClient.class);
        var first = IntentMatchResult.builder().userInput(query).bestMatch(ranking).confidence(0.23)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).timingMs(Map.of("decisionLayer", 1L)).build();
        if (usePython) {
            when(python.match(any())).thenReturn(first,
                    IntentMatchResult.builder().userInput(query).bestMatch(unsupported).confidence(0.39)
                            .matchMethod(IntentMatchResult.MatchMethod.LLM)
                            .timingMs(Map.of("decisionLayer", 1L, "authorizedReadOptions", 1L)).build());
        } else {
            assertThat(candidates.canUseRegisteredRead(unsupported, factory, user, role)).isTrue();
            when(pipeline.recognizeIntentWithConfidence(eq(query), eq(factory), anyInt(), eq(user), eq(role), any()))
                    .thenReturn(first.toBuilder().topCandidates(List.of(IntentMatchResult.CandidateIntent.fromConfig(
                            unsupported, 0.95, 0, List.of(), IntentMatchResult.MatchMethod.LLM))).build());
        }
        var controller = controller(h, actor, recognizer, python, candidates);
        ReflectionTestUtils.setField(recognizer, "usePythonMatcher", usePython);
        ReflectionTestUtils.setField(h.sse, "intentPermissionGate", gate);

        if (entry == Entry.STREAM) {
            var mvc = MockMvcBuilders.standaloneSetup(controller).build();
            try {
                var pending = mvc.perform(readRequest("/execute/stream", actor, query))
                        .andExpect(request().asyncStarted()).andReturn();
                mvc.perform(asyncDispatch(pending)).andExpect(status().isOk());
            } finally {
                h.sse.getSseExecutor().shutdown();
            }
            var sentResult = ArgumentCaptor.forClass(IntentExecuteResponse.class);
            verify(h.sse).sendSseEvent(any(), eq("result"), sentResult.capture());
            var result = sentResult.getValue();
            assertThat(result.getIntentCode()).isEqualTo(ranking.getIntentCode());
            assertThat(result.getStatus()).isEqualTo("NO_PERMISSION");
            assertThat(result.getResultData()).isNull();
            assertThat(result.getSuggestedActions()).isNullOrEmpty();
            verify(h.sse, never()).sendSseEvent(any(), eq("intent_recognized"), any());
        } else {
            performExecute(controller, actor, query).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.intentCode").value(ranking.getIntentCode()))
                    .andExpect(jsonPath("$.data.status").value("NO_PERMISSION"))
                    .andExpect(jsonPath("$.data.resultData").doesNotExist())
                    .andExpect(jsonPath("$.data.suggestedActions").doesNotExist());
        }
        if (usePython) {
            var sent = ArgumentCaptor.forClass(PythonIntentMatchRequest.class);
            verify(python, times(2)).match(sent.capture());
            verify(pipeline, never()).recognizeIntentWithConfidence(anyString(), anyString(), anyInt(),
                    anyLong(), anyString(), any());
            assertThat(sent.getAllValues().get(0).getAllowedReadIntentCodes()).isNull();
            assertThat(sent.getAllValues().get(1).getAllowedReadIntentCodes()).containsExactly(unsupported.getIntentCode());
        } else {
            verify(pipeline).recognizeIntentWithConfidence(eq(query), eq(factory), anyInt(), eq(user), eq(role), any());
            verifyNoInteractions(python);
        }
        assertThat(h.executedIntents).isEmpty();
        verifyNoInteractions(rankingService, h.slotFilling);
    }

    @ParameterizedTest
    @CsvSource({
            "今天生产了几批, PRODUCTION_BATCH_COUNT_QUERY, REPORT_PRODUCTION",
            "查一下员工小王在哪个车间, HR_EMPLOYEE_WORK_LOCATION_QUERY, ATTENDANCE_HISTORY"
    })
    void executeDispatchesTheReadSelectedByTheMatcher(
            String query, String targetCode, String otherCode) throws Exception {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(StreamTurnCollectorEntryParityContractTest.Entry.EXECUTE);
        var actor = h.actor();
        String factory = actor.factoryId();
        var target = config("1", targetCode, targetCode.toLowerCase(Locale.ROOT), "factory:read_write");
        var other = config("2", otherCode, otherCode.toLowerCase(Locale.ROOT), "factory:read_write");
        for (var intent : List.of(target, other)) {
            var tool = mock(ToolExecutor.class);
            when(tool.getToolName()).thenReturn(intent.getToolName());
            when(tool.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
            when(tool.getActionType()).thenReturn(ToolExecutor.ActionType.READ);
            when(h.toolRegistry.getExecutor(intent.getToolName())).thenReturn(Optional.of(tool));
            when(h.toolRegistry.isToolEnabledForFactory(factory, intent.getToolName())).thenReturn(true);
            when(h.configService.getIntentByCode(factory, intent.getIntentCode())).thenReturn(Optional.of(intent));
        }
        when(h.configService.getAllIntents(factory)).thenReturn(List.of(target, other));
        var guard = new WriteGuardService();
        var candidates = new ClarificationCandidateService(h.configService, h.permissionGate,
                new IntentAccessModeFilter(h.configService, guard, h.toolRegistry), guard,
                mock(FrontlineAiWriteGrantService.class), h.toolRegistry, mock(ToolPermissionChain.class));
        var recognizer = new AIIntentServiceImpl(mock(IntentRecognitionPipelineService.class), h.configService, null);
        var python = mock(PythonAiMatcherClient.class);
        when(python.match(any())).thenReturn(IntentMatchResult.builder().userInput(query)
                .bestMatch(target).confidence(0.95).matchMethod(IntentMatchResult.MatchMethod.LLM)
                .timingMs(Map.of("decisionLayer", 1L, "rerankOk", 1L))
                .topCandidates(List.of(IntentMatchResult.CandidateIntent.fromConfig(
                        other, 0.01, 0, List.of(), IntentMatchResult.MatchMethod.LLM))).build());
        var controller = controller(h, actor, recognizer, python, candidates);

        performExecute(controller, actor, query).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUCCESS"))
                .andExpect(jsonPath("$.data.intentCode").value(targetCode));
        var sent = ArgumentCaptor.forClass(PythonIntentMatchRequest.class);
        verify(python).match(sent.capture());
        assertThat(sent.getValue().getReadCandidateModes()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "1:1:" + targetCode + ":" + target.getToolName(), ToolExecutor.AccessMode.READ,
                "2:1:" + otherCode + ":" + other.getToolName(), ToolExecutor.AccessMode.READ));
        assertThat(sent.getValue().getAllowedReadIntentCodes()).isNull();
        assertThat(h.executedIntents).containsExactly(targetCode);
    }

    @ParameterizedTest
    @CsvSource({
            "hr_admin, false, false, false",
            "hr_admin, false, false, true",
            "hr_admin, true, false, true",
            "factory_super_admin, true, true, false"
    })
    void executeRecognizedSalesReadUsesJavaAuthorizationBeforeDataOrButtons(
            String role, boolean intentAllowed, boolean toolAllowed, boolean requiresConfirmation) throws Exception {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(StreamTurnCollectorEntryParityContractTest.Entry.EXECUTE);
        var actor = new AuthenticatedActor(h.actor().type(), h.actor().id(), h.actor().factoryId(), role);
        String factory = actor.factoryId();
        Long user = actor.id();
        String query = "查一下今天的销售订单";

        var sales = mock(SalesService.class);
        var tool = new OrderListTool(sales);
        var orders = config("order", "ORDER_LIST", tool.getToolName(), "sales:read");
        when(h.configService.getAllIntents(factory)).thenReturn(List.of(orders));
        when(h.configService.getIntentByCode(factory, orders.getIntentCode())).thenReturn(Optional.of(orders));
        when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        when(h.toolRegistry.isToolEnabledForFactory(factory, tool.getToolName())).thenReturn(true);

        var gate = new IntentPermissionGate();
        var rbac = mock(ToolRbacGuard.class);
        when(rbac.hasAnyPermission(Map.of("userId", user), "sales:read")).thenReturn(intentAllowed);
        ReflectionTestUtils.setField(gate, "rbacGuard", rbac);
        var chain = mock(ToolPermissionChain.class);
        when(chain.denyReason(same(tool), eq(factory), eq(role), any(), any()))
                .thenReturn(toolAllowed ? Optional.empty() : Optional.of("您没有权限查看销售订单。"));
        var guard = new WriteGuardService();
        var filter = new IntentAccessModeFilter(h.configService, guard, h.toolRegistry);
        var candidates = new ClarificationCandidateService(h.configService, gate, filter, guard,
                mock(FrontlineAiWriteGrantService.class), h.toolRegistry, chain);
        var recognizer = new AIIntentServiceImpl(mock(IntentRecognitionPipelineService.class), h.configService, null);
        var enforcer = mock(ToolRbacEnforcer.class);
        wireRepicker(h, recognizer, filter, gate, enforcer);
        var python = mock(PythonAiMatcherClient.class);
        when(python.match(any())).thenReturn(IntentMatchResult.builder().userInput(query)
                .bestMatch(orders).confidence(0.93).matchMethod(IntentMatchResult.MatchMethod.LLM)
                .requiresConfirmation(requiresConfirmation).timingMs(Map.of("phraseDecisionRouting", 1L)).build());
        var controller = controller(h, actor, recognizer, python, candidates);
        ReflectionTestUtils.setField(h.sse, "intentPermissionGate", gate);

        boolean allowed = intentAllowed && toolAllowed;
        var response = performExecute(controller, actor, query).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.intentRecognized").value(true))
                .andExpect(jsonPath("$.data.intentCode").value("ORDER_LIST"))
                .andExpect(jsonPath("$.data.status").value(allowed ? "SUCCESS" : "NO_PERMISSION"));
        if (allowed) {
            assertThat(h.executedIntents).containsExactly("ORDER_LIST");
        } else {
            response.andExpect(jsonPath("$.data.message").value(org.hamcrest.Matchers.containsString("没有权限")))
                    .andExpect(jsonPath("$.data.resultData").doesNotExist())
                    .andExpect(jsonPath("$.data.suggestedActions").doesNotExist());
            assertThat(h.executedIntents).isEmpty();
            verifyNoInteractions(h.slotFilling);
            verifyNoInteractions(sales);
            verify(h.sse, never()).sendSseEvent(any(), eq("intent_recognized"), any());
        }
        verify(rbac, atLeastOnce()).hasAnyPermission(Map.of("userId", user), "sales:read");
        var sent = ArgumentCaptor.forClass(PythonIntentMatchRequest.class);
        verify(python).match(sent.capture());
        assertThat(sent.getValue().getReadCandidateModes()).containsEntry(
                "order:1:ORDER_LIST:order_list", ToolExecutor.AccessMode.READ);
        assertThat(sent.getValue().getAllowedReadIntentCodes()).isNull();
    }

    @ParameterizedTest
    @CsvSource({"true, false", "true, true", "false, false"})
    void warehouseReadRepicksOnceAndExecutesAuthorizedInventoryQuery(
            boolean usePython, boolean reportIntentAllowed) throws Exception {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(StreamTurnCollectorEntryParityContractTest.Entry.EXECUTE);
        String role = "warehouse_worker";
        var actor = new AuthenticatedActor(h.actor().type(), h.actor().id(), h.actor().factoryId(), role);
        String factory = actor.factoryId();
        Long user = actor.id();
        String query = "查库存";
        var reportTool = new ReportInventoryTool();
        var batchTool = new MaterialBatchQueryTool();
        var writeTool = new MaterialBatchCreateTool();
        var report = config("report", "REPORT_INVENTORY", reportTool.getToolName(), "finance:read");
        var batch = config("batch", "MATERIAL_BATCH_QUERY", batchTool.getToolName(), "warehouse:read");
        var write = config("create", "MATERIAL_BATCH_CREATE", writeTool.getToolName(), "warehouse:read");
        for (var tool : List.of(reportTool, batchTool, writeTool)) {
            when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
            when(h.toolRegistry.isToolEnabledForFactory(factory, tool.getToolName())).thenReturn(true);
        }
        when(h.configService.getAllIntents(factory)).thenReturn(List.of(report, batch, write));
        for (var config : List.of(report, batch, write)) {
            when(h.configService.getIntentByCode(factory, config.getIntentCode())).thenReturn(Optional.of(config));
        }
        var gate = new IntentPermissionGate();
        var rbac = mock(ToolRbacGuard.class);
        when(rbac.hasAnyPermission(Map.of("userId", user), "finance:read")).thenReturn(reportIntentAllowed);
        when(rbac.hasAnyPermission(Map.of("userId", user), "warehouse:read")).thenReturn(true);
        ReflectionTestUtils.setField(gate, "rbacGuard", rbac);
        var guard = new WriteGuardService();
        var filter = new IntentAccessModeFilter(h.configService, guard, h.toolRegistry);
        var chain = mock(ToolPermissionChain.class);
        when(chain.denyReason(same(reportTool), eq(factory), eq(role), any(), any()))
                .thenReturn(Optional.of("您没有权限查看库存报表。"));
        var candidates = new ClarificationCandidateService(h.configService, gate, filter, guard,
                mock(FrontlineAiWriteGrantService.class), h.toolRegistry, chain);
        var pipeline = mock(IntentRecognitionPipelineService.class);
        var first = IntentMatchResult.builder().userInput(query).bestMatch(report).confidence(0.95)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).timingMs(Map.of("decisionLayer", 1L))
                .topCandidates(List.of(
                        IntentMatchResult.CandidateIntent.fromConfig(write, 0.94, 0, List.of(), IntentMatchResult.MatchMethod.LLM),
                        IntentMatchResult.CandidateIntent.fromConfig(batch, 0.88, 0, List.of(), IntentMatchResult.MatchMethod.LLM)))
                .build();
        when(pipeline.recognizeIntentWithConfidence(eq(query), eq(factory), anyInt(), eq(user), eq(role), any()))
                .thenReturn(first);
        var recognizer = new AIIntentServiceImpl(pipeline, h.configService, null);
        var enforcer = mock(ToolRbacEnforcer.class);
        when(enforcer.isAllowed(same(batchTool), anyMap())).thenReturn(true);
        wireRepicker(h, recognizer, filter, gate, enforcer);
        var python = mock(PythonAiMatcherClient.class);
        when(python.match(any())).thenReturn(first, IntentMatchResult.builder().userInput(query)
                .bestMatch(batch).confidence(0.93).matchMethod(IntentMatchResult.MatchMethod.LLM)
                .timingMs(Map.of("decisionLayer", 1L, "authorizedReadOptions", 1L)).build());
        var controller = controller(h, actor, recognizer, python, candidates);
        ReflectionTestUtils.setField(h.sse, "intentPermissionGate", gate);
        ReflectionTestUtils.setField(recognizer, "usePythonMatcher", usePython);

        performExecute(controller, actor, query).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUCCESS"))
                .andExpect(jsonPath("$.data.intentCode").value("MATERIAL_BATCH_QUERY"));
        assertThat(h.executedIntents).containsExactly("MATERIAL_BATCH_QUERY");
        if (usePython) {
            var sent = ArgumentCaptor.forClass(PythonIntentMatchRequest.class);
            verify(python, times(2)).match(sent.capture());
            var calls = sent.getAllValues();
            assertThat(calls.get(0).getAllowedReadIntentCodes()).isNull();
            assertThat(calls.get(1).getAllowedReadIntentCodes()).containsExactly("MATERIAL_BATCH_QUERY");
            assertThat(calls.get(1).getRequireDecision()).isTrue();
            assertThat(calls.get(1).getMode()).isEqualTo("READ");
            assertThat(calls.get(1).getReadCandidateModes()).isEqualTo(calls.get(0).getReadCandidateModes());
        } else {
            verifyNoInteractions(python);
            verify(pipeline).recognizeIntentWithConfidence(eq(query), eq(factory), anyInt(), eq(user), eq(role), any());
        }
    }

    @Test
    void streamReadChecksIntentPermissionOnlyOnce() throws Exception {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(StreamTurnCollectorEntryParityContractTest.Entry.STREAM);
        var actor = h.actor();
        var read = h.readIntent;
        read.setRequiredPermission("inventory:read");
        when(h.toolRegistry.isToolEnabledForFactory(actor.factoryId(), read.getToolName())).thenReturn(true);
        String query = "查看经营概况";
        h.recognizerAnswers(IntentMatchResult.builder().userInput(query).bestMatch(read).confidence(0.95)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).build());
        h.build();
        var guard = new WriteGuardService();
        var candidates = new ClarificationCandidateService(h.configService, h.permissionGate,
                new IntentAccessModeFilter(h.configService, guard, h.toolRegistry),
                guard, mock(FrontlineAiWriteGrantService.class), h.toolRegistry, mock(ToolPermissionChain.class));
        ReflectionTestUtils.setField(h.sse, "clarificationCandidateService", candidates);

        var result = h.send(IntentExecuteRequest.builder().userInput(query).mode("READ").build());
        assertThat(result.getStatus()).isEqualTo("SUCCESS");
        assertThat(h.executedIntents).containsExactly(read.getIntentCode());
        verify(h.permissionGate, times(1)).check(same(read), eq(actor.id()), eq(actor.role()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"unregistered", "disabled", "missing-chain", "gate-error"})
    void streamReadFailsClosedBeforeRecognitionEventOrParameterPrompt(String denial) throws Exception {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(StreamTurnCollectorEntryParityContractTest.Entry.STREAM);
        var actor = h.actor();
        var read = h.readIntent;
        read.setRequiredPermission("inventory:read");
        var tool = h.tools.get(read.getToolName());
        String factory = actor.factoryId();
        when(h.toolRegistry.isToolEnabledForFactory(factory, read.getToolName())).thenReturn(true);
        String query = "查看经营概况";
        h.recognizerAnswers(IntentMatchResult.builder().userInput(query).bestMatch(read).confidence(0.95)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).requiresConfirmation(true).build());
        var chain = mock(ToolPermissionChain.class);
        switch (denial) {
            case "unregistered" -> when(h.toolRegistry.getExecutor(read.getToolName())).thenReturn(Optional.empty());
            case "disabled" -> when(h.toolRegistry.isToolEnabledForFactory(factory, read.getToolName())).thenReturn(false);
            case "gate-error" -> when(chain.denyReason(same(tool), eq(factory), eq(actor.role()), any(), any()))
                    .thenThrow(new IllegalStateException("test preflight failure"));
        }
        h.build();
        var guard = new WriteGuardService();
        var candidates = new ClarificationCandidateService(h.configService, h.permissionGate,
                new IntentAccessModeFilter(h.configService, guard, h.toolRegistry),
                guard, mock(FrontlineAiWriteGrantService.class), h.toolRegistry,
                "missing-chain".equals(denial) ? null : chain);
        ReflectionTestUtils.setField(h.sse, "clarificationCandidateService", candidates);

        var result = h.send(IntentExecuteRequest.builder().userInput(query).mode("READ").build());
        assertThat(result.getStatus()).isEqualTo("NO_PERMISSION");
        assertThat(result.getMessage()).contains("当前无法使用这项查询");
        assertThat(result.getResultData()).isNull();
        assertThat(result.getSuggestedActions()).isNullOrEmpty();
        assertThat(h.executedIntents).isEmpty();
        verifyNoInteractions(h.slotFilling);
        verify(h.sse, never()).sendSseEvent(any(), eq("intent_recognized"), any());
        if ("gate-error".equals(denial)) {
            verify(chain).denyReason(same(tool), eq(factory), eq(actor.role()), any(), any());
        }
    }

    private static void wireRepicker(StreamTurnCollectorEntryParityContractTest.Harness h,
            AIIntentServiceImpl recognizer, IntentAccessModeFilter filter, IntentPermissionGate gate,
            ToolRbacEnforcer enforcer) {
        var repicker = new RoleAwareIntentRepicker(h.configService, filter);
        ReflectionTestUtils.setField(repicker, "permissionGate", gate);
        ReflectionTestUtils.setField(repicker, "toolRegistry", h.toolRegistry);
        ReflectionTestUtils.setField(repicker, "toolRbacEnforcer", enforcer);
        ReflectionTestUtils.setField(recognizer, "accessModeFilter", filter);
        ReflectionTestUtils.setField(recognizer, "roleRepicker", repicker);
    }

    private static AIIntentConfigController controller(StreamTurnCollectorEntryParityContractTest.Harness h,
            AuthenticatedActor actor, AIIntentServiceImpl recognizer, PythonAiMatcherClient python,
            ClarificationCandidateService candidates) throws Exception {
        ReflectionTestUtils.setField(recognizer, "pythonClient", python);
        ReflectionTestUtils.setField(recognizer, "intentResultCache", mock(IntentResultCache.class));
        ReflectionTestUtils.setField(recognizer, "usePythonMatcher", true);
        ReflectionTestUtils.setField(recognizer, "clarificationCandidates", candidates);
        var executor = h.facade();
        ReflectionTestUtils.setField(h.sse, "aiIntentService", recognizer);
        ReflectionTestUtils.setField(h.sse, "clarificationCandidateService", candidates);
        var jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("test-token")).thenReturn(actor.id());
        when(jwt.getRoleFromToken("test-token")).thenReturn(actor.role());
        return new AIIntentConfigController(recognizer, executor, null, null, null, jwt, h.configService);
    }

    private static org.springframework.test.web.servlet.ResultActions performExecute(
            AIIntentConfigController controller, AuthenticatedActor actor, String query) throws Exception {
        return MockMvcBuilders.standaloneSetup(controller).build()
                .perform(readRequest("/execute", actor, query));
    }

    private static MockHttpServletRequestBuilder readRequest(String path, AuthenticatedActor actor, String query)
            throws Exception {
        return post("/api/mobile/{factoryId}/ai-intents" + path, actor.factoryId())
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                .header("Authorization", "Bearer test-token").contentType("application/json")
                .content(new ObjectMapper().writeValueAsString(Map.of("userInput", query, "mode", "READ")));
    }

    private static AIIntentConfig config(String id, String code, String tool, String permission) {
        return AIIntentConfig.builder().id(id).intentCode(code).intentName(code).toolName(tool)
                .businessType("FACTORY").sensitivityLevel("LOW").requiredPermission(permission)
                .isActive(true).configVersion(1).build();
    }
}

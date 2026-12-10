package com.cretas.aims.controller;

import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.InsightPriceAccess;
import com.cretas.aims.service.IntentExecutorService;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;
import static org.assertj.core.api.Assertions.assertThat;

class SmartBIUnifiedQueryContractTest {
    @Test void uploadDisabledInvalidOrForeignIsDeniedBeforeExecution() throws Exception {
        var executor = mock(IntentExecutorService.class);
        var uploads = mock(com.cretas.aims.service.execution.UploadAnalysisEntryService.class);
        when(uploads.enabledFor("F1")).thenReturn(false, true, true);
        when(uploads.verify("F1", 123L)).thenReturn(new com.cretas.aims.service.execution.UploadAnalysisEntryService.Verification(123L, null));
        when(uploads.verify("F1", 999L)).thenReturn(new com.cretas.aims.service.execution.UploadAnalysisEntryService.Verification(null,
                IntentExecuteResponse.builder().status("FAILED").build()));
        var controller = new SmartBIAnalysisController(null,null,null,null,null,null,null,null);
        ReflectionTestUtils.setField(controller, "intentExecutorService", executor);
        ReflectionTestUtils.setField(controller, "uploadAnalysisEntry", uploads);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER,1L,"F1","finance_manager");
        var mvc = standaloneSetup(controller).build();
        for (String id : java.util.List.of("123", "\"invalid\"", "999")) {
            mvc.perform(post("/api/mobile/F1/smart-bi/query").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,actor)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"query\":\"毛利\",\"context\":{\"uploadId\":" + id + "}}"))
                    .andExpect(jsonPath("$.success").value(false));
            assertThat(com.cretas.aims.service.execution.UploadedToolScope.active()).isFalse();
        }
        verifyNoInteractions(executor);
    }
    @Test void uploadedSelectionRequiresVerifiedUploadContext() throws Exception {
        var executor = mock(IntentExecutorService.class);
        when(executor.execute(eq("F1"), any(), eq(1L), eq("finance_manager"))).thenAnswer(call -> {
            boolean upload = com.cretas.aims.service.execution.UploadedToolScope.active();
            return IntentExecuteResponse.builder().status("SUCCESS").message(upload ? "上传表工具" : "系统数据工具").build();
        });
        var uploadService = mock(com.cretas.aims.service.execution.UploadAnalysisEntryService.class);
        when(uploadService.enabledFor("F1")).thenReturn(true);
        when(uploadService.verify("F1", 123L)).thenReturn(new com.cretas.aims.service.execution.UploadAnalysisEntryService.Verification(123L, null));
        var prices = mock(InsightPriceAccess.class);
        when(prices.current("F1")).thenReturn(true);
        var controller = new SmartBIAnalysisController(null,null,null,null,null,null,null,null);
        ReflectionTestUtils.setField(controller, "intentExecutorService", executor);
        ReflectionTestUtils.setField(controller, "uploadAnalysisEntry", uploadService);
        ReflectionTestUtils.setField(controller, "insightPrices", prices);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER,1L,"F1","finance_manager");
        var mvc = standaloneSetup(controller).build();
        mvc.perform(post("/api/mobile/F1/smart-bi/query").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,actor)
                .contentType(MediaType.APPLICATION_JSON).content("{\"query\":\"毛利\"}"))
                .andExpect(jsonPath("$.data.responseText").value("系统数据工具"));
        mvc.perform(post("/api/mobile/F1/smart-bi/query").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,actor)
                .contentType(MediaType.APPLICATION_JSON).content("{\"query\":\"毛利\",\"context\":{\"uploadId\":123}}"))
                .andExpect(jsonPath("$.data.responseText").value("上传表工具"));
        assertThat(com.cretas.aims.service.execution.UploadedToolScope.active()).isFalse();
    }
    @Test void dynamicShippedProfitUsesFinanceScopeAndSkipsHistory() throws Exception {
        var router = mock(com.cretas.aims.service.ToolRouterService.class);
        var registry = mock(com.cretas.aims.ai.tool.ToolRegistry.class);
        var dynamic = new com.cretas.aims.service.execution.DynamicToolSelectionService(router, registry, new com.fasterxml.jackson.databind.ObjectMapper());
        String tool = "report_shipped_gross_profit";
        var candidate = com.cretas.aims.service.ToolRouterService.ToolCandidate.builder().toolName(tool).similarity(0.9).build();
        var selected = com.cretas.aims.service.ToolRouterService.SelectedTools.builder()
                .tools(java.util.List.of(com.cretas.aims.service.ToolRouterService.SelectedTools.SelectedTool.builder().toolName(tool).order(1).build())).build();
        when(router.retrieveCandidateTools(anyString(), anyInt())).thenReturn(java.util.List.of(candidate));
        when(router.selectTools(anyString(), any(), anyList())).thenReturn(selected);
        when(router.executeToolChain(any(), anyMap())).thenReturn(java.util.Map.of(tool, java.util.Map.of("message", "发货毛利 98765.43")));
        var intent = com.cretas.aims.entity.config.AIIntentConfig.builder().intentCode("QUERY").intentName("查询").intentCategory("REPORT").build();
        var executor = mock(IntentExecutorService.class);
        when(executor.execute(eq("F1"), any(), eq(1L), eq("finance_manager")))
                .thenAnswer(call -> dynamic.executeWithDynamicToolSelection("F1", call.getArgument(1), intent, null, 1L, "finance_manager"));
        var usage = mock(com.cretas.aims.repository.smartbi.SmartBiUsageRecordRepository.class);
        var billing = mock(com.cretas.aims.repository.smartbi.SmartBiBillingConfigRepository.class);
        var history = mock(com.cretas.aims.repository.smartbi.SmartBiQueryHistoryRepository.class);
        var service = new com.cretas.aims.service.smartbi.impl.SmartBIServiceImpl(null,null,null,null,null,null,null,null,usage,billing,history,null,new com.fasterxml.jackson.databind.ObjectMapper());
        var controller = new SmartBIAnalysisController(null,null,null,null,null,null,null,service);
        var prices = mock(InsightPriceAccess.class);
        when(prices.currentFinance("F1")).thenReturn(true);
        when(prices.current("F1")).thenReturn(false);
        ReflectionTestUtils.setField(controller,"intentExecutorService",executor);
        ReflectionTestUtils.setField(controller,"insightPrices",prices);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER,1L,"F1","finance_manager");
        standaloneSetup(controller).build().perform(post("/api/mobile/F1/smart-bi/query")
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,actor).contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"本月发货毛利是多少\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.responseText").value("发货毛利 98765.43"));
        verify(history, never()).save(any());
        verify(usage).save(any());
    }
    @Test void exhaustedSmartBiQuotaDoesNotCallTheUnifiedExecutor() throws Exception {
        var service = mock(com.cretas.aims.service.smartbi.SmartBIService.class);
        when(service.checkQuota("F1")).thenReturn(false);
        var executor = mock(IntentExecutorService.class);
        var controller = new SmartBIAnalysisController(null,null,null,null,null,null,null,service);
        ReflectionTestUtils.setField(controller,"intentExecutorService",executor);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER,1L,"F1","finance_manager");
        standaloneSetup(controller).build().perform(post("/api/mobile/F1/smart-bi/query")
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,actor).contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"本月营收\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(false));
        verifyNoInteractions(executor);
        verify(service, never()).recordUnifiedQuery(anyString(),any(),any(),any(),any(),any(),anyInt());
    }
    @Test void ordinaryRevenueRemainsVisibleWithoutPurchasePricePermission() throws Exception {
        var executor = mock(IntentExecutorService.class);
        when(executor.execute(eq("F1"), any(), eq(1L), eq("finance_manager"))).thenReturn(
                IntentExecuteResponse.builder().status("SUCCESS").intentCode("SALES_ANALYSIS")
                        .formattedText("本月营收 98765.43").build());
        var prices = mock(InsightPriceAccess.class);
        when(prices.current("F1")).thenReturn(true);
        when(prices.currentPrice("F1")).thenReturn(false);
        var controller = new SmartBIAnalysisController(null,null,null,null,null,null,null,null);
        ReflectionTestUtils.setField(controller,"intentExecutorService",executor);
        ReflectionTestUtils.setField(controller,"insightPrices",prices);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER,1L,"F1","finance_manager");
        standaloneSetup(controller).build().perform(post("/api/mobile/F1/smart-bi/query")
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,actor).contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"本月营收\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.responseText").value("本月营收 98765.43"));
    }
    @Test void shippedProfitUsesFinancePermissionRatherThanPurchasePricePermission() throws Exception {
        var executor = mock(IntentExecutorService.class);
        when(executor.execute(eq("F1"), any(), eq(1L), eq("finance_manager"))).thenReturn(
                IntentExecuteResponse.builder().status("SUCCESS").metadata(java.util.Map.of("toolName", "report_shipped_gross_profit"))
                        .formattedText("发货收入 98765.43").build());
        var prices = mock(InsightPriceAccess.class);
        when(prices.current("F1")).thenReturn(true);
        when(prices.currentPrice("F1")).thenReturn(false);
        when(prices.currentFinance("F1")).thenReturn(true, false);
        var controller = new SmartBIAnalysisController(null, null, null, null, null, null, null, null);
        ReflectionTestUtils.setField(controller, "intentExecutorService", executor);
        ReflectionTestUtils.setField(controller, "insightPrices", prices);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, "F1", "finance_manager");
        String response = standaloneSetup(controller).build().perform(post("/api/mobile/F1/smart-bi/query")
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor).contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"本期毛利\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(response).contains("98765.43");
        String denied = standaloneSetup(controller).build().perform(post("/api/mobile/F1/smart-bi/query")
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor).contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"本期毛利\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(denied).doesNotContain("98765.43");
        verify(executor, times(2)).execute(eq("F1"), any(), eq(1L), eq("finance_manager"));
    }

    @Test void legacyQueryUsesUnifiedReadDecisionAndNeverTrustsCallerContext() throws Exception {
        var executor = mock(IntentExecutorService.class);
        when(executor.execute(eq("F1"), any(), eq(1L), eq("finance_manager"))).thenAnswer(call -> {
            IntentExecuteRequest input = call.getArgument(1);
            assertThat(input.getMode()).isEqualTo("READ");
            assertThat(input.getContext()).doesNotContainKey("confirmed");
            return IntentExecuteResponse.builder().status("SUCCESS").intentCode("INCOME_STATEMENT_QUERY")
                    .formattedText("已过账净利润 12").build();
        });
        var prices = mock(InsightPriceAccess.class);
        when(prices.current("F1")).thenReturn(true);
        when(prices.currentPrice("F1")).thenReturn(false);
        var controller = new SmartBIAnalysisController(null, null, null, null, null, null, null, null);
        ReflectionTestUtils.setField(controller, "intentExecutorService", executor);
        ReflectionTestUtils.setField(controller, "insightPrices", prices);
        var statementAmounts = mock(com.cretas.aims.service.finance.StatementAmountAccess.class);
        when(statementAmounts.canView("F1", null)).thenReturn(true);
        ReflectionTestUtils.setField(controller, "statementAmounts", statementAmounts);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, "F1", "finance_manager");
        standaloneSetup(controller).build().perform(post("/api/mobile/F1/smart-bi/query")
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor).contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"本期净利润\",\"context\":{\"confirmed\":true}}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.intent").value("INCOME_STATEMENT_QUERY"))
                .andExpect(jsonPath("$.data.responseText").value("已过账净利润 12"));
        verify(executor).execute(eq("F1"), any(), eq(1L), eq("finance_manager"));
        var foreign = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 2L, "F2", "finance_manager");
        standaloneSetup(controller).build().perform(post("/api/mobile/F1/smart-bi/query")
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, foreign).contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"本期净利润\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(false));
        verifyNoMoreInteractions(executor);
    }
    /**
     * A Gold-primary (Blacklake-sourced) factory must keep the SmartBI analysis path, the only one that reads Gold;
     * every other factory goes through the unified entry. GoldDashboardSourceFailureContractTest covers the Gold
     * failure answer on the same route.
     */
    @Test void goldPrimaryFactoryKeepsTheSmartBiAnalysisPathAndOthersUseTheUnifiedEntry() throws Exception {
        var sales = mock(com.cretas.aims.service.smartbi.SalesAnalysisService.class);
        when(sales.servesGoldPrimary("LSMDEMO")).thenReturn(true);
        var service = mock(com.cretas.aims.service.smartbi.SmartBIService.class);
        when(service.checkQuota(anyString())).thenReturn(true);
        when(service.processQuery(eq("LSMDEMO"), isNull(), any())).thenReturn(
                com.cretas.aims.dto.smartbi.NLQueryResponse.builder().responseText("Gold 销售概览").build());
        var executor = mock(IntentExecutorService.class);
        when(executor.execute(eq("F1"), any(), eq(1L), eq("finance_manager"))).thenReturn(
                IntentExecuteResponse.builder().status("SUCCESS").intentCode("SALES_ANALYSIS")
                        .formattedText("统一入口回答").build());
        var prices = mock(InsightPriceAccess.class);
        when(prices.current(anyString())).thenReturn(true);
        var controller = new SmartBIAnalysisController(sales,null,null,null,null,null,null,service);
        ReflectionTestUtils.setField(controller,"intentExecutorService",executor);
        ReflectionTestUtils.setField(controller,"insightPrices",prices);
        var mvc = standaloneSetup(controller).build();

        var goldActor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER,2L,"LSMDEMO","finance_manager");
        mvc.perform(post("/api/mobile/LSMDEMO/smart-bi/query").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,goldActor)
                .contentType(MediaType.APPLICATION_JSON).content("{\"query\":\"9月销售概览\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.responseText").value("Gold 销售概览"));
        verify(service).processQuery(eq("LSMDEMO"), isNull(), any());
        verifyNoInteractions(executor);

        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER,1L,"F1","finance_manager");
        mvc.perform(post("/api/mobile/F1/smart-bi/query").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,actor)
                .contentType(MediaType.APPLICATION_JSON).content("{\"query\":\"9月销售概览\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.responseText").value("统一入口回答"));
        verify(executor).execute(eq("F1"), any(), eq(1L), eq("finance_manager"));
        verify(service, never()).processQuery(eq("F1"), any(), any());
    }
}

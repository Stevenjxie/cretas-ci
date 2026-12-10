package com.cretas.aims.service.impl;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.client.PythonLLMClient;
import com.cretas.aims.ai.grounding.FactoryNumberProvenance;
import com.cretas.aims.config.IndustryKnowledgeConfig;
import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.dto.ai.AnalysisContext;
import com.cretas.aims.dto.ai.AnalysisTopic;
import com.cretas.aims.service.KnowledgeFeedbackService;
import com.cretas.aims.service.RetrievalEvaluatorService;
import com.cretas.aims.service.ToolRouterService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class AnalysisNumberUnitExitsContractTest {
    private AnalysisContext context() {
        return AnalysisContext.builder().userInput("请分析库存").topic(AnalysisTopic.PRODUCT_STATUS)
                .factoryId("F006").userId(1L).sessionId("s-1").enableThinking(false).build();
    }

    @Test
    void analysisRouterRejectsMoneyForWeightSource() {
        var llm = mock(PythonLLMClient.class);
        var knowledge = mock(IndustryKnowledgeConfig.class);
        when(knowledge.getKnowledgeForTopic(anyString())).thenReturn("库存重量 38 kg。");
        when(llm.chat(anyString(), anyString())).thenReturn("金额为 38 元。建议复核库存记录并按实际数据继续跟踪。");
        var router = new AnalysisRouterServiceImpl(mock(ToolRouterService.class), llm, knowledge, mock(IntentKnowledgeBase.class));
        ReflectionTestUtils.setField(router, "numberProvenance", new FactoryNumberProvenance());
        assertThat(router.executeAnalysis(context()).getFormattedAnalysis()).doesNotContain("38 元");
    }

    @Test
    void agentAnalysisRejectsMoneyForWeightSource() {
        var llm = mock(DashScopeClient.class);
        var knowledge = mock(IndustryKnowledgeConfig.class);
        when(knowledge.getKnowledgeForTopic(anyString())).thenReturn("库存重量 38 kg。");
        when(llm.chat(anyString(), anyString())).thenReturn("金额为 38 元。建议复核库存记录并按实际数据继续跟踪。");
        var agents = new AgentOrchestratorImpl(mock(RetrievalEvaluatorService.class), mock(KnowledgeFeedbackService.class), knowledge, llm);
        ReflectionTestUtils.setField(agents, "complexityThreshold", 0.6);
        ReflectionTestUtils.setField(agents, "numberProvenance", new FactoryNumberProvenance());
        assertThat(agents.executeCollaborativeAnalysis(context()).getFormattedAnalysis()).doesNotContain("38 元");
    }
}

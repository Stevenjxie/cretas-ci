package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.Tool;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.impl.report.ReportProductionTool;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.calibration.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UnsupportedConditionsContractTest {
    @Test void extractionSchemaAndGroundingAreScoped() {
        var llm = mock(DashScopeClient.class);
        var dispatch = new ToolDispatchService(mock(ToolRegistry.class), new ObjectMapper(), llm,
                mock(ToolCallRedundancyService.class), mock(SelfCorrectionService.class),
                mock(CorrectionAgentService.class), mock(ExternalVerifierService.class),
                mock(ToolResultValidatorService.class), mock(ParameterExtractionLearningService.class));
        var response = mock(ChatCompletionResponse.class);
        when(llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(response);
        when(llm.hasToolCalls(response)).thenReturn(true);
        when(llm.getFirstToolCall(response)).thenReturn(ToolCall.of("1", "extract_parameters",
                "{\"unsupportedConditions\":[\"3号产线\",\"虚构条件\"]}"));
        var report = new ReportProductionTool();
        var values = dispatch.extractParametersWithLLM("查询3号产线这周的生产报表", report, Map.of());
        assertThat(values.get("unsupportedConditions")).isEqualTo(List.of("3号产线"));
        var captor = ArgumentCaptor.forClass(List.class);
        verify(llm).chatWithTools(anyString(), anyString(), captor.capture());
        Tool tool = (Tool) captor.getValue().get(0);
        assertThat(((Map<?, ?>) tool.getFunction().getParameters().get("properties")).containsKey("unsupportedConditions")).isTrue();
        clearInvocations(llm);
        ReflectionTestUtils.setField(dispatch, "unsupportedConditionsEnabled", false);
        assertThat(dispatch.extractParametersWithLLM("查询报表", report, Map.of())).isEmpty();
        verify(llm, never()).chatWithTools(anyString(), anyString(), anyList());
        var optional = mock(ToolExecutor.class);
        when(optional.getParametersSchema()).thenReturn(Map.of("type", "object", "properties", Map.of("filter", Map.of("type", "string")), "required", List.of()));
        when(optional.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        assertThat(dispatch.extractParametersWithLLM("查询", optional, Map.of())).isEmpty();
        verify(llm, never()).chatWithTools(anyString(), anyString(), anyList());
        assertThat(((Map<?, ?>) optional.getParametersSchema().get("properties")).containsKey("unsupportedConditions")).isFalse();
        var write = mock(ToolExecutor.class);
        when(write.getToolName()).thenReturn("write_example");
        when(write.getAccessMode()).thenReturn(ToolExecutor.AccessMode.WRITE);
        when(write.getParametersSchema()).thenReturn(Map.of("type", "object", "properties", Map.of("name", Map.of("type", "string")), "required", List.of("name")));
        dispatch.extractParametersWithLLM("名称", write, Map.of());
        var writeCaptor = ArgumentCaptor.forClass(List.class);
        verify(llm).chatWithTools(anyString(), anyString(), writeCaptor.capture());
        Tool writeSchema = (Tool) writeCaptor.getValue().get(0);
        assertThat(((Map<?, ?>) writeSchema.getFunction().getParameters().get("properties")).containsKey("unsupportedConditions")).isFalse();
    }

    @Test void carriedValuesAndDatesAreRemovedButAdditionalConditionsRemain() {
        var schema = Map.<String, Object>of("properties", Map.of(
                "materialName", Map.of("type", "string"),
                "startDate", Map.of("type", "string"), "endDate", Map.of("type", "string")));
        var range = new com.cretas.aims.config.TimeNormalizationRules().normalize("本周", java.time.LocalDateTime.now()).orElseThrow();
        var params = Map.<String, Object>of("materialName", "青豆", "startDate", range.getStart().toLocalDate().toString(),
                "endDate", range.getEnd().toLocalDate().toString());
        List<String> remaining = ReflectionTestUtils.invokeMethod(ToolDispatchService.class,
                "remainingUnsupportedConditions", List.of("青豆", "本周", "3号产线本周"), schema, params);
        assertThat(remaining).containsExactly("3号产线本周");
    }

    @Test void unsupportedConditionIsCheckedBeforeEntityDirectoryRead() {
        var llm = mock(DashScopeClient.class);
        var resolver = mock(com.cretas.aims.service.entity.FactoryEntityResolver.class);
        var dispatch = new ToolDispatchService(mock(ToolRegistry.class), new ObjectMapper(), llm,
                mock(ToolCallRedundancyService.class), mock(SelfCorrectionService.class),
                mock(CorrectionAgentService.class), mock(ExternalVerifierService.class),
                mock(ToolResultValidatorService.class), mock(ParameterExtractionLearningService.class));
        ReflectionTestUtils.setField(dispatch, "factoryEntityResolver", resolver);
        var response = mock(ChatCompletionResponse.class);
        when(llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(response);
        when(llm.hasToolCalls(response)).thenReturn(true);
        when(llm.getFirstToolCall(response)).thenReturn(ToolCall.of("1", "extract_parameters",
                "{\"materialName\":\"青豆\",\"unsupportedConditions\":[\"一号仓库\"]}"));
        var tool = mock(ToolExecutor.class);
        when(tool.getToolName()).thenReturn("material_query_example");
        when(tool.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        when(tool.getParametersSchema()).thenReturn(Map.of("type", "object", "x-llm-extract-optional", true,
                "properties", Map.of("materialName", Map.of("type", "string")), "required", List.of()));
        var extracted = dispatch.extractParametersWithLLM("F006", "查一号仓库的青豆", tool, Map.of());
        assertThat(extracted.get("unsupportedConditions")).isEqualTo(List.of("一号仓库"));
        verifyNoInteractions(resolver);
    }
}

package com.cretas.aims.service;

import com.cretas.aims.ai.grounding.FactoryNumberProvenance;
import com.cretas.aims.client.PythonSmartBIClient;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.dto.python.PythonGeneralAnalysisResponse;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CostNumberUnitExitContractTest {
    @Test
    void costEntryKeepsCountFromListLength() throws Exception {
        var service = new AIAnalysisService();
        var client = mock(PythonSmartBIClient.class);
        var config = mock(DashScopeConfig.class);
        when(config.isAvailable()).thenReturn(false);
        ReflectionTestUtils.setField(service, "dashScopeConfig", config);
        ReflectionTestUtils.setField(service, "pythonSmartBIClient", client);
        var gate = new FactoryNumberProvenance();
        ReflectionTestUtils.setField(service, "numberProvenance", gate);
        when(client.analyzeGeneral(anyString(), anyString(), any())).thenReturn(
                PythonGeneralAnalysisResponse.builder().success(true).answer("共 3 个批次。").build());
        var rows = java.util.List.of(Map.of("netWeight", 3), Map.of("netWeight", 7), Map.of("netWeight", 9));
        var result = service.analyzeCost("F006", 42L, "batch-7", Map.of("rows", rows), null, "请分析", false, 0);
        assertThat(result.get("aiAnalysis")).isEqualTo("共 3 个批次。");
        assertThat(gate.count("cost-analysis", FactoryNumberProvenance.Decision.PASS)).isEqualTo(1);
    }
    @Test
    void costEntryRejectsMoneyForWeight() throws Exception {
        var service = new AIAnalysisService();
        var client = mock(PythonSmartBIClient.class);
        var config = mock(DashScopeConfig.class);
        when(config.isAvailable()).thenReturn(false);
        ReflectionTestUtils.setField(service, "dashScopeConfig", config);
        ReflectionTestUtils.setField(service, "pythonSmartBIClient", client);
        ReflectionTestUtils.setField(service, "numberProvenance", new FactoryNumberProvenance());
        when(client.analyzeGeneral(anyString(), anyString(), any())).thenReturn(
                PythonGeneralAnalysisResponse.builder().success(true)
                        .answer("金额为 38 元。建议复核库存记录并按实际数据继续跟踪。").build());
        var result = service.analyzeCost("F006", 42L, "batch-7", Map.of("netWeight", 38),
                null, "请分析本批数据", false, 0);
        assertThat(result.get("aiAnalysis")).asString().doesNotContain("38 元");
    }
}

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

package com.cretas.aims.ai.tool;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ToolDiscoveryDescriptionsContractTest {
    @Test void bothProfitToolsExposeExamplesFromInventory() {
        ToolExecutor shipped = mock(ToolExecutor.class);
        ToolExecutor uploaded = mock(ToolExecutor.class);
        ToolExecutor other = mock(ToolExecutor.class);
        when(shipped.getToolName()).thenReturn("report_shipped_gross_profit");
        when(uploaded.getToolName()).thenReturn("report_sheet_gross_profit");
        when(other.getToolName()).thenReturn("other");
        when(other.getDescription()).thenReturn("fallback");
        assertThat(ToolDiscoveryDescriptions.forTool(shipped)).contains("本月发货毛利是多少");
        assertThat(ToolDiscoveryDescriptions.forTool(uploaded)).contains("按上传的财务表算本月毛利");
        assertThat(ToolDiscoveryDescriptions.forTool(other)).isEqualTo("fallback");
    }
}

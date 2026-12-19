package com.cretas.aims.ai.tool;

import com.cretas.aims.ai.tool.impl.alerts.AlertEventAcknowledgeTool;
import com.cretas.aims.ai.tool.impl.finance.InvoiceApproveTool;
import com.cretas.aims.ai.tool.impl.finance.InvoiceStatusTool;
import com.cretas.aims.ai.tool.impl.finance.PaymentRecordTool;
import com.cretas.aims.ai.tool.impl.hr.ClockInTool;
import com.cretas.aims.ai.tool.impl.hr.ClockOutTool;
import com.cretas.aims.ai.tool.impl.material.BatchConsumptionAdjustTool;
import com.cretas.aims.ai.tool.impl.material.MaterialAdjustQuantityTool;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchConsumeTool;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchReleaseTool;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchReserveTool;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchUseTool;
import com.cretas.aims.ai.tool.impl.quality.QualityDefectRecordTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WritePreviewMetadataContractTest {

    static Stream<Class<? extends AbstractBusinessTool>> writeTools() {
        return Stream.of(
                AlertEventAcknowledgeTool.class,
                InvoiceApproveTool.class,
                PaymentRecordTool.class,
                ClockInTool.class,
                ClockOutTool.class,
                BatchConsumptionAdjustTool.class,
                MaterialAdjustQuantityTool.class,
                MaterialBatchConsumeTool.class,
                MaterialBatchReleaseTool.class,
                MaterialBatchReserveTool.class,
                MaterialBatchUseTool.class,
                QualityDefectRecordTool.class);
    }

    @ParameterizedTest
    @MethodSource("writeTools")
    void previewDescribesTheConfirmedWrite(Class<? extends AbstractBusinessTool> type) {
        // Run the concrete metadata methods without wiring business services.
        var tool = mock(type, CALLS_REAL_METHODS);
        assertThat(tool.supportsPreview()).isTrue();
        assertThat(tool.getAccessMode()).isEqualTo(ToolExecutor.AccessMode.WRITE);
        assertThat(tool.getActionType()).isEqualTo(ToolExecutor.ActionType.WRITE);
        assertThat(tool.getRiskLevel()).isEqualTo(ToolExecutor.RiskLevel.MEDIUM);
    }

    @Test
    void previewAloneDoesNotImplyWrite() {
        var lookup = mock(InvoiceStatusTool.class, CALLS_REAL_METHODS);
        when(lookup.supportsPreview()).thenReturn(true);
        assertThat(lookup.getActionType()).isEqualTo(ToolExecutor.ActionType.READ);
        assertThat(lookup.getRiskLevel()).isEqualTo(ToolExecutor.RiskLevel.LOW);
    }

    @Test
    void preserveSpecificActionAndNonPreviewFallback() {
        var tool = mock(ClockInTool.class, CALLS_REAL_METHODS);
        when(tool.supportsPreview()).thenReturn(false);
        assertThat(tool.getActionType()).isEqualTo(ToolExecutor.ActionType.READ);
        when(tool.supportsPreview()).thenReturn(true);
        when(tool.getToolName()).thenReturn("example_delete");
        assertThat(tool.getActionType()).isEqualTo(ToolExecutor.ActionType.DELETE);
    }

    @Test
    void invoiceLookupRemainsReadOnly() {
        var lookup = mock(InvoiceStatusTool.class, CALLS_REAL_METHODS);
        assertThat(lookup.getAccessMode()).isEqualTo(ToolExecutor.AccessMode.READ);
        assertThat(lookup.getActionType()).isEqualTo(ToolExecutor.ActionType.READ);
        assertThat(lookup.getRiskLevel()).isEqualTo(ToolExecutor.RiskLevel.LOW);
    }
}

package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.impl.material.MaterialBatchQueryTool;
import com.cretas.aims.ai.tool.impl.shipment.ShipmentQueryTool;
import com.cretas.aims.ai.tool.impl.system.ReminderQueryTool;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class LlmStatusGroundingContractTest {
    private final Map<String, Object> schema = new MaterialBatchQueryTool().getParametersSchema();

    @Test void inventedStatusIsDroppedAndOtherEnumsAreUntouched() {
        var result = LlmParameterGrounding.ground(Map.of("status", "IN_STOCK", "queryScope", "ALL"), Map.of(), "查询原料批次", schema);
        assertThat(result.dropped()).containsEntry("status", "状态不在用户原话中");
        assertThat(result.accepted()).containsEntry("queryScope", "ALL").doesNotContainKey("status");
    }

    @Test void statedStatusWinsAndExistingStatusIsPreserved() {
        assertThat(LlmParameterGrounding.ground(Map.of("status", "USED_UP"), Map.of(), "查询已用完的原料批次", schema).accepted()).containsEntry("status", "USED_UP");
        assertThat(LlmParameterGrounding.ground(Map.of("status", "IN_STOCK"), Map.of(), "查询已用完的原料批次", schema).accepted()).containsEntry("status", "USED_UP");
        assertThat(LlmParameterGrounding.ground(Map.of("status", "IN_STOCK"), Map.of("status", "IN_STOCK"), "查询原料批次", schema).accepted()).containsEntry("status", "IN_STOCK");
    }

    @Test void shipmentUsesItsOwnVocabulary() {
        var result = LlmParameterGrounding.ground(Map.of("status", "SHIPPED"), Map.of(), "查询已发货的出货单", new ShipmentQueryTool().getParametersSchema());
        assertThat(result.accepted()).containsEntry("status", "SHIPPED");
    }

    @Test void differentModelStatusDoesNotReplaceExistingStatus() {
        var existing = Map.<String, Object>of("status", "USED_UP");
        var result = LlmParameterGrounding.ground(Map.of("status", "EXPIRED"), existing, "查询原料批次", schema);
        var merged = new java.util.HashMap<>(existing);
        merged.putAll(result.accepted());
        assertThat(merged).containsEntry("status", "USED_UP");
    }

    @Test void ambiguousStatusIsDroppedForToolToClarify() {
        for (String input : java.util.List.of("快过期的原料批次", "已用完和已过期的批次", "状态为奇怪的原料批次")) {
            var result = LlmParameterGrounding.ground(Map.of("status", "EXPIRED"), Map.of(), input, schema);
            assertThat(result.dropped()).containsEntry("status", "状态说法需由工具确认");
            assertThat(result.accepted()).doesNotContainKey("status");
        }
    }

    @Test void statusVocabularyAlsoAppliesWhenMultipleStatusSchemaHasNoEnum() {
        var result = LlmParameterGrounding.ground(Map.of("status", "DISMISSED"), Map.of(), "查询提醒", new ReminderQueryTool().getParametersSchema());
        assertThat(result.dropped()).containsEntry("status", "状态不在用户原话中");
    }
}

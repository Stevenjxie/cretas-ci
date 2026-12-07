package com.cretas.aims.service.impl;

import com.cretas.aims.dto.ai.IntentExecuteResponse;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ResultFormatterMaterialQuantityContractTest {
    private final ResultFormatterServiceImpl formatter = new ResultFormatterServiceImpl();

    private String format(Map<String, Object> row) {
        return formatter.format(IntentExecuteResponse.builder()
                .intentCategory("MATERIAL").intentCode("MATERIAL_BATCH_QUERY")
                .resultData(Map.of("content", List.of(row), "totalElements", 1)).build());
    }

    private Map<String, Object> row() {
        Map<String, Object> row = new HashMap<>();
        row.put("materialName", "原料");
        row.put("status", "AVAILABLE");
        row.put("quantityUnit", "kg");
        row.put("currentQuantity", null);
        row.put("quantity", null);
        row.put("remainingQuantity", null);
        row.put("receiptQuantity", null);
        return row;
    }

    @Test void productionShapeUsesRemainingQuantity() {
        var row = row();
        row.put("remainingQuantity", 1);
        row.put("receiptQuantity", 1);
        String text = format(row);
        assertTrue(text.contains("账面数量 1kg"), text);
        assertFalse(text.contains("数量未提供"), text);
    }

    @Test void allNullDoesNotInventQuantity() {
        String text = format(row());
        assertTrue(text.contains("数量未提供"), text);
        assertFalse(text.contains("0kg"), text);
    }

    @Test void receiptOnlyIsNotDescribedAsCurrentStock() {
        var row = row();
        row.put("receiptQuantity", 1);
        String text = format(row);
        assertTrue(text.contains("入库数量 1kg"), text);
        assertFalse(text.contains("账面数量"), text);
    }
}

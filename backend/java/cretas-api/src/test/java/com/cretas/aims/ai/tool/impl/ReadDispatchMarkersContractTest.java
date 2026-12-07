package com.cretas.aims.ai.tool.impl;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;
import static org.assertj.core.api.Assertions.assertThat;

class ReadDispatchMarkersContractTest {
    @Test void everyLiteralDispatchWriteIsClassifiedAndPrincipalWritesAreMarkers() throws Exception {
        String base = "src/main/java/com/cretas/aims/service/execution/";
        String dispatch = Files.readString(Path.of(base + "ToolDispatchService.java"));
        var matcher = Pattern.compile("params\\.put\\(\\\"([^\\\"]+)\\\"").matcher(dispatch);
        Set<String> writes = new HashSet<>();
        while (matcher.find()) writes.add(matcher.group(1));
        // These are real business filters, never internal markers: new writes require explicit classification.
        Set<String> filters = Set.of("status", "startDate", "endDate", "date", "view", "batchId", "batchNumber",
                "supplierId", "productId", "store_name", "store_id", "dish_name", "dish_id");
        assertThat(writes).containsAll(filters);
        assertThat(filters).doesNotContainAnyElementsOf(AbstractBusinessTool.READ_INTERNAL_MARKERS);
        writes.removeAll(filters);
        assertThat(AbstractBusinessTool.READ_INTERNAL_MARKERS).containsAll(writes);
        String principal = Files.readString(Path.of(base + "TrustedExecutionContext.java"));
        matcher = Pattern.compile("context\\.put\\(\\\"([^\\\"]+)\\\"").matcher(principal);
        while (matcher.find()) assertThat(AbstractBusinessTool.READ_INTERNAL_MARKERS).contains(matcher.group(1));
        assertThat(dispatch).contains("TimeRangeFilter.SAID", "TimeRangeFilter.DEFAULT_WINDOW");
        assertThat(AbstractBusinessTool.READ_INTERNAL_MARKERS).contains(
                com.cretas.aims.ai.tool.TimeRangeFilter.SAID, com.cretas.aims.ai.tool.TimeRangeFilter.DEFAULT_WINDOW);
    }
}

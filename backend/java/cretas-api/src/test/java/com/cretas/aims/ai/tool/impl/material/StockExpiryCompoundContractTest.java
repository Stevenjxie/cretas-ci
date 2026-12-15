package com.cretas.aims.ai.tool.impl.material;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.impl.workdesk.StockAlertWorkdeskTool;
import com.cretas.aims.dto.material.MaterialBatchDTO;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.MaterialBatchService.LowStockAssessment;
import com.cretas.aims.service.MaterialBatchService.UnconfiguredMaterial;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 库存数字专员 D: 「哪些原料库存快不够了？有没有快过期的？」两问都要答 (修前回「今日待收清单」)。
 */
class StockExpiryCompoundContractTest {

    private final MaterialBatchService service = mock(MaterialBatchService.class);

    private static Map<String, Object> warning() {
        Map<String, Object> w = new HashMap<>();
        w.put("materialName", "牛腱");
        w.put("currentStock", new BigDecimal("12"));
        w.put("safetyStock", new BigDecimal("50"));
        w.put("unit", "kg");
        return w;
    }

    private static MaterialBatchDTO expiring() {
        MaterialBatchDTO b = new MaterialBatchDTO();
        b.setBatchNumber("MB-1");
        b.setMaterialName("花椒");
        b.setExpireDate(LocalDate.now().plusDays(2));
        b.setRemainingDays(2);
        b.setCurrentQuantity(new BigDecimal("8"));
        b.setUnit("kg");
        return b;
    }

    private String reply(Map<String, Object> result, String code) {
        return new ResultFormatterServiceImpl().format(IntentExecuteResponse.builder()
                .intentCode(code).intentCategory("MATERIAL").status("SUCCESS").resultData(result).build());
    }

    @Test
    void lowStockSentenceWithExpiryAlsoAnswersExpiring() throws Exception {
        MaterialLowStockAlertTool tool = new MaterialLowStockAlertTool();
        ReflectionTestUtils.setField(tool, "materialBatchService", service);
        when(service.assessLowStock("F", null)).thenReturn(new LowStockAssessment(1, List.of(warning()), List.of()));
        when(service.getExpiringBatches("F", 7)).thenReturn(List.of(expiring()));

        Map<String, Object> result = tool.doExecute("F",
                new HashMap<>(Map.of("originalUserInput", "哪些原料库存快不够了？有没有快过期的？")), Map.of());
        String reply = reply(result, "MATERIAL_LOW_STOCK_ALERT");

        assertThat(reply).contains("牛腱", "安全库存 50kg", "花椒", expiring().getExpireDate().toString());
        assertThat(reply).doesNotContain("待收");
    }

    @Test
    void lowStockOnlySentenceDoesNotQueryExpiring() throws Exception {
        // 阴性对照: 只问库存, 不额外去查临期
        MaterialLowStockAlertTool tool = new MaterialLowStockAlertTool();
        ReflectionTestUtils.setField(tool, "materialBatchService", service);
        when(service.assessLowStock("F", null)).thenReturn(new LowStockAssessment(1, List.of(warning()), List.of()));

        Map<String, Object> result = tool.doExecute("F", new HashMap<>(Map.of("originalUserInput", "哪些原料库存不够了")), Map.of());

        assertThat(result).doesNotContainKey("expiringBatches");
        verify(service, never()).getExpiringBatches("F", 7);
        // 修前这条回复读 alerts/minStock, 有预警也会说「库存充足」
        assertThat(reply(result, "MATERIAL_LOW_STOCK_ALERT")).contains("牛腱").doesNotContain("库存都在安全库存以上");
    }

    @Test
    void emptyCatalogCannotEstablishSufficientStock() throws Exception {
        when(service.assessLowStock("F", null)).thenReturn(new LowStockAssessment(0, List.of(), List.of()));

        Map<String, Object> result = assess();
        assertThat(result.get("message").toString()).contains("没有原材料", "无法判断");
        assertThat(reply(result, "MATERIAL_LOW_STOCK_ALERT")).contains("没有原材料", "无法判断");
    }

    @Test
    void missingThresholdsAreNamedInBothToolAndFinalReply() throws Exception {
        var missing = new UnconfiguredMaterial("RM-1", "花椒");
        when(service.assessLowStock("F", null)).thenReturn(new LowStockAssessment(2, List.of(), List.of(missing)));

        Map<String, Object> result = assess();
        assertThat(result.get("message").toString()).contains("1 种物料未设安全库存", "无法判断", "花椒");
        assertThat(reply(result, "MATERIAL_LOW_STOCK_ALERT"))
                .contains("1 种物料未设安全库存", "无法判断", "花椒")
                .doesNotContain("均达到安全库存");
    }

    @Test
    void fullyConfiguredCatalogWithoutWarningsCanReportSufficientStock() throws Exception {
        when(service.assessLowStock("F", null)).thenReturn(new LowStockAssessment(2, List.of(), List.of()));

        Map<String, Object> result = assess();
        assertThat(reply(result, "MATERIAL_LOW_STOCK_ALERT")).contains("均达到安全库存").doesNotContain("无法判断");
    }

    @Test
    void warningRowsAndMissingThresholdsCanAppearTogether() throws Exception {
        var missing = new UnconfiguredMaterial("RM-1", "花椒");
        when(service.assessLowStock("F", null)).thenReturn(new LowStockAssessment(2, List.of(warning()), List.of(missing)));

        assertThat(reply(assess(), "MATERIAL_LOW_STOCK_ALERT"))
                .contains("牛腱", "1 种物料未设安全库存", "花椒", "无法判断");
    }

    @ParameterizedTest
    @ValueSource(strings = {"material_low_stock_alert", "material_pending_quantity", "material_expiring_alert", "stock_alert"})
    void allMissingThresholdsListAtMostTenMaterialsAndGiveTotal(String toolName) throws Exception {
        var missing = IntStream.rangeClosed(1, 12)
                .mapToObj(i -> new UnconfiguredMaterial("RM-" + i, "原料%02d".formatted(i)))
                .toList();
        when(service.assessLowStock("F", null)).thenReturn(new LowStockAssessment(12, List.of(), missing));

        AbstractBusinessTool tool = switch (toolName) {
            case "material_low_stock_alert" -> new MaterialLowStockAlertTool();
            case "material_pending_quantity" -> new MaterialPendingQuantityTool();
            case "material_expiring_alert" -> new MaterialExpiringAlertTool();
            case "stock_alert" -> new StockAlertWorkdeskTool();
            default -> throw new IllegalArgumentException(toolName);
        };
        boolean compound = tool instanceof MaterialExpiringAlertTool;
        if (compound) {
            when(service.getExpiringBatches("F", 7)).thenReturn(List.of(expiring()));
        }
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "materialBatchService", service);
        String arguments = compound ? "{\"originalUserInput\":\"有没有快过期的？库存够不够？\"}" : "{}";
        var response = mapper.readTree(tool.execute(ToolCall.of("stock-cap", toolName, arguments),
                Map.of("factoryId", "F", "userId", 1L)));

        assertThat(response.path("success").asBoolean()).isTrue();
        var result = response.path("data");
        if (compound) {
            assertThat(result.has("lowStockWarnings")).isFalse();
            verify(service, never()).assessLowStock("F", null);
            result = mapper.valueToTree(assess());
            toolName = "material_low_stock_alert";
        }
        boolean workdesk = tool instanceof StockAlertWorkdeskTool;
        var assessmentData = workdesk ? result.path("data") : result;
        var expectedItems = missing.subList(0, 10).stream()
                .map(item -> Map.of("materialTypeId", item.materialTypeId(), "materialName", item.materialName()))
                .toList();
        assertThat(assessmentData.path("missingThresholds")).isEqualTo(mapper.valueToTree(expectedItems));
        assertThat(assessmentData.path("missingThresholdCount").intValue()).isEqualTo(12);
        assertThat(assessmentData.path("thresholdNotice").asText())
                .contains("12 种物料均未设置安全库存", "无法判断", "原料01", "原料10等 12 种")
                .doesNotContain("原料11", "原料12");
        if (compound) {
            assertThat(result.path("message").asText()).startsWith(result.path("thresholdNotice").asText());
        }
        String finalReply = workdesk ? result.path("message").asText()
                : reply(mapper.convertValue(result, new TypeReference<Map<String, Object>>() {}),
                        toolName.toUpperCase(Locale.ROOT));
        assertThat(finalReply)
                .contains("12 种物料均未设置安全库存", "无法判断", "原料01", "原料10等 12 种")
                .doesNotContain("暂无低库存预警", "均达到安全库存", "原料11", "原料12");
        verify(service).assessLowStock("F", null);
    }

    private Map<String, Object> assess() throws Exception {
        MaterialLowStockAlertTool tool = new MaterialLowStockAlertTool();
        ReflectionTestUtils.setField(tool, "materialBatchService", service);
        return tool.doExecute("F", Map.of(), Map.of());
    }

    @Test
    void expiringSentenceWithLowStockAlsoAnswersLowStock() throws Exception {
        when(service.assessLowStock("F", null)).thenReturn(new LowStockAssessment(2, List.of(warning()),
                List.of(new UnconfiguredMaterial("RM-missing", "桂皮"))));
        String result = assessCompound();
        assertThat(result).contains("牛腱", "花椒", "桂皮", "无法判断");
        verify(service).assessLowStock("F", null);
        verify(service, never()).getLowStockWarnings("F");
    }

    @Test
    void compoundEmptyCatalogCannotEstablishSufficientStock() throws Exception {
        when(service.assessLowStock("F", null)).thenReturn(new LowStockAssessment(0, List.of(), List.of()));

        String result = assessCompound();
        assertThat(result)
                .contains("没有原材料", "无法判断", "花椒").doesNotContain("均达到安全库存");
    }

    @Test
    void compoundAllMissingThresholdsAreNamedAlongsideExpiringBatches() throws Exception {
        when(service.assessLowStock("F", null)).thenReturn(new LowStockAssessment(1, List.of(),
                List.of(new UnconfiguredMaterial("RM-missing", "桂皮"))));

        String result = assessCompound();
        assertThat(result)
                .contains("均未设置安全库存", "无法判断", "桂皮", "花椒").doesNotContain("暂无低库存预警");
    }

    @Test
    void compoundWithCompleteAssessmentCanReportSufficientStock() throws Exception {
        when(service.assessLowStock("F", null)).thenReturn(new LowStockAssessment(2, List.of(), List.of()));

        assertThat(assessCompound())
                .contains("均达到安全库存", "花椒").doesNotContain("无法判断");
    }

    @Test
    void legacyCompoundWithOnlyEmptyWarningsCannotEstablishSufficientStock() {
        assertThat(reply(Map.of("lowStockWarnings", List.of(), "batches", List.of()), "MATERIAL_EXPIRING_ALERT"))
                .contains("无法判断").doesNotContain("暂无低库存预警");
    }

    private String assessCompound() throws Exception {
        MaterialExpiringAlertTool tool = new MaterialExpiringAlertTool();
        ReflectionTestUtils.setField(tool, "materialBatchService", service);
        when(service.getExpiringBatches("F", 7)).thenReturn(List.of(expiring()));
        var expiry = tool.doExecute("F",
                new HashMap<>(Map.of("originalUserInput", "有没有快过期的？库存够不够？")), Map.of());
        verify(service, never()).assessLowStock("F", null);
        return reply(expiry, "MATERIAL_EXPIRING_ALERT") + "\n" + reply(assess(), "MATERIAL_LOW_STOCK_ALERT");
    }

    @Test
    void expiringOnlySentenceDoesNotQueryLowStock() throws Exception {
        MaterialExpiringAlertTool tool = new MaterialExpiringAlertTool();
        ReflectionTestUtils.setField(tool, "materialBatchService", service);
        when(service.getExpiringBatches("F", 7)).thenReturn(List.of(expiring()));
        Map<String, Object> result = tool.doExecute("F", new HashMap<>(Map.of("originalUserInput", "哪些原料批次快过期了")), Map.of());
        assertThat(result).doesNotContainKey("lowStockWarnings");
        assertThat(reply(result, "MATERIAL_EXPIRING_ALERT")).contains("花椒").doesNotContain("安全库存");
        verify(service, never()).assessLowStock("F", null);
        verify(service, never()).getLowStockWarnings("F");
    }

    @Test
    void pendingQuantityReportsUnconfiguredMaterialsAlongsideWarnings() throws Exception {
        when(service.assessLowStock("F", null)).thenReturn(new LowStockAssessment(2, List.of(warning()),
                List.of(new UnconfiguredMaterial("RM-missing", "桂皮"))));
        Map<String, Object> result = assessPendingQuantity();

        assertThat(result.get("lowStockItems")).isEqualTo(List.of(warning()));
        assertThat(reply(result, "MATERIAL_PENDING_QUANTITY"))
                .contains("1 种原材料库存低于安全水平", "桂皮", "无法判断").doesNotContain("无缺料情况");
        verify(service).assessLowStock("F", null);
        verify(service, never()).getLowStockWarnings("F");
    }

    @Test
    void pendingQuantitySeparatesEmptyCatalogFromFullyConfiguredStock() throws Exception {
        when(service.assessLowStock("F", null)).thenReturn(
                new LowStockAssessment(0, List.of(), List.of()),
                new LowStockAssessment(1, List.of(), List.of()));

        assertThat(reply(assessPendingQuantity(), "MATERIAL_PENDING_QUANTITY"))
                .contains("没有原材料", "无法判断").doesNotContain("均达到安全库存", "无缺料情况");
        assertThat(reply(assessPendingQuantity(), "MATERIAL_PENDING_QUANTITY"))
                .contains("均达到安全库存").doesNotContain("无法判断");
    }

    private Map<String, Object> assessPendingQuantity() throws Exception {
        MaterialPendingQuantityTool tool = new MaterialPendingQuantityTool();
        ReflectionTestUtils.setField(tool, "materialBatchService", service);
        return tool.doExecute("F", Map.of(), Map.of());
    }
}

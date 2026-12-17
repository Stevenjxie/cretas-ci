package com.cretas.aims.controller;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

class BatchCostPurchasePriceDerivedFieldsContractTest {
    // Reuse the real MVC wiring and single-material fixture without inheriting the AI tests.
    private final BatchCostApiMaskingContractTest fixture = new BatchCostApiMaskingContractTest();

    @BeforeEach
    void setUp() throws Exception {
        fixture.wire();
    }

    @AfterEach
    void tearDown() {
        fixture.cleanup();
    }

    private JsonNode get(long user, String factory, String suffix) {
        String path = "/api/mobile/" + factory + "/processing/batches/77/cost-analysis" + suffix;
        JsonNode response = ReflectionTestUtils.invokeMethod(fixture, "call", user, factory, path);
        assertThat(response.path("success").asBoolean()).as(path).isTrue();
        return response.path("data");
    }

    private static void assertMasked(JsonNode data, String... paths) {
        for (String path : paths) {
            assertThat(data.at(path).isNull()).as("expected explicit null at %s", path).isTrue();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"105,F008", "107,F006", "102,F006"})
    void purchaseRevokedOrFinanceMissingHidesMaterialAndDerivatives(long user, String factory) {
        JsonNode plain = get(user, factory, "");
        JsonNode enhanced = get(user, factory, "/enhanced");
        assertThat(enhanced.path("materialConsumptions").size()).isEqualTo(1);
        assertThat(enhanced.at("/materialConsumptions/0/quantity").decimalValue()).isEqualByComparingTo("100.05");
        assertMasked(enhanced, "/materialConsumptions/0/unitPrice", "/materialConsumptions/0/cost",
                "/totalMaterialCost", "/costSummary/materialCost", "/costBreakdown/rawMaterialCost",
                "/costSummary/totalCost", "/costSummary/unitCost", "/costBreakdown/totalCost",
                "/costSummary/materialCostRatio", "/costSummary/laborCostRatio", "/costSummary/equipmentCostRatio",
                "/costBreakdown/rawMaterialPercentage", "/costBreakdown/laborPercentage", "/costBreakdown/equipmentPercentage");
        assertMasked(plain, "/materialCost", "/totalCost", "/unitCost", "/materialCostRatio",
                "/laborCostRatio", "/equipmentCostRatio", "/otherCostRatio");
        assertThat(enhanced.path("risks").toString()).doesNotContain("原材料成本占比过高（");
        if (user == 105L) {
            assertThat(plain.path("laborCost").decimalValue()).isEqualByComparingTo("345.67");
        } else {
            assertMasked(plain, "/laborCost", "/equipmentCost", "/otherCost");
            assertMasked(enhanced, "/totalLaborCost", "/costSummary/laborCost", "/costBreakdown/laborCost",
                    "/totalEquipmentCost", "/costSummary/equipmentCost", "/costSummary/otherCost");
        }
    }

    @Test
    void defaultFinanceRetainsLineAndAggregateAmounts() {
        JsonNode plain = get(103L, "F006", "");
        JsonNode enhanced = get(103L, "F006", "/enhanced");
        assertThat(plain.path("materialCost").decimalValue()).isEqualByComparingTo("1234.56");
        assertThat(plain.path("totalCost").decimalValue()).isEqualByComparingTo("1680.44");
        assertThat(enhanced.at("/materialConsumptions/0/unitPrice").decimalValue()).isEqualByComparingTo("12.34");
        for (String path : new String[]{"/materialConsumptions/0/cost", "/totalMaterialCost",
                "/costSummary/materialCost", "/costBreakdown/rawMaterialCost"}) {
            assertThat(enhanced.at(path).decimalValue()).as(path).isEqualByComparingTo("1234.56");
        }
        assertThat(enhanced.at("/costSummary/totalCost").decimalValue()).isEqualByComparingTo("1680.44");
        assertThat(enhanced.path("risks").toString()).contains("原材料成本占比过高（");
    }
}

package com.cretas.aims.security;

import com.cretas.aims.config.PriceSensitiveJacksonConfig;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ToolResultPriceMaskContractTest {
    /** 同一 JVM 里别的测试可能留下「隐藏价格」的线程状态（线上由 PriceSensitiveContextFilter 清）。 */
    @org.junit.jupiter.api.BeforeEach
    @org.junit.jupiter.api.AfterEach
    void isolatePriceContext() {
        com.cretas.aims.security.PriceSensitiveContext.clear();
    }


    private final ObjectMapper mapper = new ObjectMapper();

    record NewToolRow(@JsonProperty("reported") @PriceSensitive(permission = PriceSensitive.PURCHASE)
                      BigDecimal amount, int quantity) {}

    static final class GetterRow {
        @PriceSensitive(permission = PriceSensitive.PURCHASE)
        public int getProjected() {
            throw new AssertionError("Denied computed getter ran");
        }

        public int getQuantity() {
            return 23;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void newAnnotatedToolDtoIsProtectedAndSameNameOutsideDtoSurvives(boolean existingModule) throws Exception {
        if (existingModule) mapper.registerModule(PriceSensitiveJacksonConfig.newPriceSensitiveModule());
        Map<String, Object> data = Map.of(
                "rows", List.of(new NewToolRow(new BigDecimal("91423.16"), 7)),
                "statistics", Map.of("reported", 3));
        String hidden = ToolResultPriceMask.writeSuccess(mapper, "a_new_tool", data, spec -> false);
        String shown = ToolResultPriceMask.writeSuccess(mapper, "a_new_tool", data, PriceSensitive.PURCHASE::equals);
        JsonNode row = mapper.readTree(hidden).at("/data/rows/0");
        assertThat(row.path("reported").isNull()).isTrue();
        assertThat(row.path("quantity").intValue()).isEqualTo(7);
        assertThat(mapper.readTree(hidden).at("/data/statistics/reported").intValue()).isEqualTo(3);
        assertThat(mapper.readTree(shown).at("/data/rows/0/reported").decimalValue()).isEqualByComparingTo("91423.16");
        assertThat(mapper.readTree(hidden).size()).isEqualTo(2);
        assertThat(mapper.readTree(shown).size()).isEqualTo(2);
    }

    @Test
    void unknownIdentitySuppressesGetterBeforeItIsCalled() throws Exception {
        String restricted = ToolResultPriceMask.writeSuccess(mapper, "a_new_tool", new GetterRow(), null);
        JsonNode node = mapper.readTree(restricted).path("data");
        assertThat(node.path("projected").isNull()).isTrue();
        assertThat(node.path("quantity").intValue()).isEqualTo(23);
    }

    @Test
    void untypedBatchRowsRetainKnownNonMoneyFieldsAndReportUnresolvedShape() throws Exception {
        Map<String, Object> batch = Map.of(
                "batchNumber", "MB-1", "receiptDate", "2026-01-10", "receiptQuantity", 27,
                "totalValue", new BigDecimal("99007.23"), "unitPrice", 32,
                "totalPrice", 98223, "unresolvedCell", 17438);
        Map<String, Object> data = Map.of("content", List.of(mapper.valueToTree(batch)), "totalElements", 1);
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ToolResultPriceMask.class);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        String hidden;
        try {
            hidden = ToolResultPriceMask.writeSuccess(mapper, "material_batch_query", data, spec -> false);
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
        JsonNode row = mapper.readTree(hidden).at("/data/content/0");
        assertThat(row.path("totalValue").isNull()).isTrue();
        assertThat(row.path("unitPrice").isNull()).isTrue();
        assertThat(row.path("totalPrice").isNull()).isTrue();
        assertThat(row.has("unresolvedCell")).isFalse();
        assertThat(row.path("receiptQuantity").intValue()).isEqualTo(27);
        assertThat(row.path("batchNumber").asText()).isEqualTo("MB-1");
        assertThat(row.path("receiptDate").asText()).isEqualTo("2026-01-10");
        assertThat(events.list).anySatisfy(event -> assertThat(event.getFormattedMessage())
                .contains("material_batch_query", "content", "unresolved").doesNotContain("99007.23", "17438"));
        JsonNode unrelated = mapper.readTree(ToolResultPriceMask.writeSuccess(
                mapper, "unrelated_tool", data, spec -> false)).at("/data/content/0");
        assertThat(unrelated.path("totalValue").decimalValue()).isEqualByComparingTo("99007.23");
    }

    @Test
    void voucherMapUsesAnnotationAtVoucherAndEntryPositions() throws Exception {
        var data = Map.of("data", Map.of("voucherId", "V-1", "totalDebit", 210, "totalCredit", 210,
                "entries", List.of(Map.of("lineNo", 1, "debit", 210, "credit", 0))));
        JsonNode visible = mapper.readTree(ToolResultPriceMask.writeSuccess(
                mapper, "voucher_generate", data, spec -> true)).at("/data/data");
        JsonNode hidden = mapper.readTree(ToolResultPriceMask.writeSuccess(
                mapper, "voucher_generate", data, spec -> false)).at("/data/data");
        assertThat(visible.path("totalDebit").intValue()).isEqualTo(210);
        assertThat(visible.at("/entries/0/debit").intValue()).isEqualTo(210);
        assertThat(hidden.path("totalCredit").isNull()).isTrue();
        assertThat(hidden.path("totalDebit").isNull()).isTrue();
        assertThat(hidden.at("/entries/0/debit").isNull()).isTrue();
        assertThat(hidden.at("/entries/0/credit").isNull()).isTrue();
        assertThat(hidden.at("/entries/0/lineNo").intValue()).isEqualTo(1);
        assertThat(hidden.path("voucherId").asText()).isEqualTo("V-1");
    }

    @Test
    void unknownResultSlotRetainsPageCountsWithoutReleasingUnverifiedValues() throws Exception {
        var data = Map.of("unexpectedRows", List.of(Map.of("totalValue", 976543.21)), "totalElements", 1,
                "_sameName", Map.of("kind", "材料", "total", 2, "totalValue", 83766,
                        "listed", List.of(Map.of("name", "有效材料", "id", "RAW-1", "totalValue", 66985))),
                "data", Map.of("materialName", "材料", "matchCount", 2, "totalValue", 92667));
        var hidden = mapper.readTree(ToolResultPriceMask.writeSuccess(mapper, "material_batch_query", data, spec -> false));
        assertThat(hidden.at("/data/totalElements").intValue()).isEqualTo(1);
        assertThat(hidden.at("/data/unexpectedRows").isMissingNode()).isTrue();
        assertThat(hidden.at("/data/_sameName/total").intValue()).isEqualTo(2);
        assertThat(hidden.at("/data/_sameName/listed/0/id").asText()).isEqualTo("RAW-1");
        assertThat(hidden.at("/data/data/materialName").asText()).isEqualTo("材料");
        assertThat(hidden.at("/data/data/matchCount").asInt()).isEqualTo(2);
        assertThat(hidden.toString()).doesNotContain("976543.21", "83766", "66985", "92667");
    }

    @Test
    void nestedRawPurchaseOrderItemsUseTheDeclaredItemType() throws Exception {
        var rows = Map.of("content", List.of(Map.of("orderNumber", "P-1", "totalAmount", 999,
                "items", List.of(Map.of("quantity", 2, "unitPrice", 789.01, "referencePrice", 456.78),
                        List.of(Map.of("unitPrice", 123456.78))))));
        var hidden = mapper.readTree(ToolResultPriceMask.writeSuccess(mapper, "purchase_order_list", rows, spec -> false));
        var visible = mapper.readTree(ToolResultPriceMask.writeSuccess(mapper, "purchase_order_list", rows, spec -> true));
        var item = hidden.at("/data/content/0/items/0");
        assertThat(item.path("quantity").asInt()).isEqualTo(2);
        assertThat(item.path("unitPrice").isNull()).isTrue();
        assertThat(item.path("referencePrice").isNull()).isTrue();
        assertThat(hidden.at("/data/content/0/items/1").isNull()).isTrue();
        assertThat(visible.at("/data/content/0/items/0/unitPrice").decimalValue()).isEqualByComparingTo("789.01");
    }

    @Test
    void registeredBatchCostProjectionRetainsNonPriceColumnsAndHonorsOuterDenial() throws Exception {
        var data = Map.of("batchId", "PB-1", "workerCount", 12, "costData", Map.of("unitCost", 9, "laborCost", 108));
        try (var restricted = PriceSensitiveContext.scopedSpecs(java.util.Set.of(
                PriceFieldResponseAdvice.FINANCE_READ_PERMISSION))) {
            var hidden = mapper.readTree(ToolResultPriceMask.writeSuccess(mapper, "processing_batch_detail", data,
                    spec -> true));
            assertThat(hidden.at("/data/costData/unitCost").isNull()).isTrue();
            assertThat(hidden.at("/data/costData/laborCost").isNull()).isTrue();
            assertThat(hidden.at("/data/batchId").asText()).isEqualTo("PB-1");
            assertThat(hidden.at("/data/workerCount").asInt()).isEqualTo(12);
        }
        try (var priceOnlyRestricted = PriceSensitiveContext.scopedSpecs(java.util.Set.of(
                PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION))) {
            var financeAllowed = mapper.readTree(ToolResultPriceMask.writeSuccess(mapper, "processing_batch_detail", data,
                    spec -> true));
            assertThat(financeAllowed.at("/data/costData/laborCost").intValue()).isEqualTo(108);
        }
        var allowed = mapper.readTree(ToolResultPriceMask.writeSuccess(mapper, "processing_batch_detail", data,
                spec -> true));
        assertThat(allowed.at("/data/costData/laborCost").intValue()).isEqualTo(108);
    }

    @Test
    void typedPlatformAndFactoryIdentityCannotBorrowAnUnrelatedPriceGrant() {
        var users = org.mockito.Mockito.mock(com.cretas.aims.repository.UserRepository.class);
        var user = new com.cretas.aims.entity.User();
        user.setId(7L);
        user.setFactoryId("TEST-FACTORY");
        user.setRoleCode("factory_super_admin");
        org.mockito.Mockito.when(users.findById(7L)).thenReturn(java.util.Optional.of(user));
        org.mockito.Mockito.when(users.findByIdAndFactoryId(7L, "TEST-FACTORY")).thenReturn(java.util.Optional.of(user));
        var advice = new PriceFieldResponseAdvice();
        org.springframework.test.util.ReflectionTestUtils.setField(advice, "userRepository", users);
        org.springframework.test.util.ReflectionTestUtils.setField(advice, "permissionService",
                new com.cretas.aims.service.impl.PermissionServiceImpl());
        assertThat(advice.toolPriceVisibility(7L).test(PriceSensitive.PURCHASE_OR_FINANCE)).isFalse();
        var actual = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, "TEST-FACTORY", "factory_super_admin");
        try (var scope = AuthenticatedActor.trustedAsyncScope(actual)) {
            assertThat(advice.toolPriceVisibility(7L).test(PriceSensitive.PURCHASE_OR_FINANCE)).isTrue();
        }
        var platform = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 7L, null, "platform_admin");
        var otherFactory = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, "OTHER", "factory_super_admin");
        for (var actor : List.of(platform, otherFactory)) {
            try (var scope = AuthenticatedActor.trustedAsyncScope(actor)) {
                assertThat(advice.toolPriceVisibility(7L).test(PriceSensitive.PURCHASE_OR_FINANCE)).isFalse();
            }
        }
    }

    @Test
    void fullAccessToolDecisionKeepsOriginalObjectShape() {
        var users = org.mockito.Mockito.mock(com.cretas.aims.repository.UserRepository.class);
        var user = new com.cretas.aims.entity.User();
        user.setId(71L);
        user.setFactoryId("TEST-FACTORY");
        user.setRoleCode("factory_super_admin");
        user.setIsActive(true);
        org.mockito.Mockito.when(users.findByIdAndFactoryId(71L, "TEST-FACTORY"))
                .thenReturn(java.util.Optional.of(user));
        var advice = new PriceFieldResponseAdvice();
        org.springframework.test.util.ReflectionTestUtils.setField(advice, "userRepository", users);
        org.springframework.test.util.ReflectionTestUtils.setField(advice, "permissionService",
                new com.cretas.aims.service.impl.PermissionServiceImpl());
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 71L, "TEST-FACTORY", "factory_super_admin");
        var decision = advice.toolPriceDecision(actor);
        assertThat(decision.canView(PriceSensitive.PURCHASE_PRICE)).isTrue();
        var original = List.of(new NewToolRow(new BigDecimal("12.34"), 2));
        try (var bound = decision.bind()) {
            assertThat(advice.maskedViewFor(original, 71L)).isSameAs(original);
        }
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, actor);
        request.setAttribute("userId", 71L);
        Object httpResult = advice.beforeBodyWrite(original, null, org.springframework.http.MediaType.APPLICATION_JSON,
                null, new org.springframework.http.server.ServletServerHttpRequest(request),
                new org.springframework.http.server.ServletServerHttpResponse(new org.springframework.mock.web.MockHttpServletResponse()));
        assertThat(httpResult).isSameAs(original);
    }

    @Test
    void sameActorGrantChangeProducesADifferentCacheFingerprint() {
        var users = org.mockito.Mockito.mock(com.cretas.aims.repository.UserRepository.class);
        var permissions = org.mockito.Mockito.mock(com.cretas.aims.service.PermissionService.class);
        var user = new com.cretas.aims.entity.User();
        user.setId(31L);
        user.setFactoryId("TEST-FACTORY");
        user.setRoleCode("viewer");
        user.setIsActive(true);
        org.mockito.Mockito.when(users.findById(31L)).thenReturn(java.util.Optional.of(user));
        org.mockito.Mockito.when(users.findByIdAndFactoryId(31L, "TEST-FACTORY")).thenReturn(java.util.Optional.of(user));
        var advice = new PriceFieldResponseAdvice();
        org.springframework.test.util.ReflectionTestUtils.setField(advice, "userRepository", users);
        org.springframework.test.util.ReflectionTestUtils.setField(advice, "permissionService", permissions);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 31L, "TEST-FACTORY", "viewer");
        var before = advice.toolPriceDecision(actor);
        org.mockito.Mockito.when(permissions.hasConfiguredPermission(
                org.mockito.ArgumentMatchers.eq(user), org.mockito.ArgumentMatchers.eq(PriceSensitive.PURCHASE),
                org.mockito.ArgumentMatchers.anySet())).thenReturn(true);
        var after = advice.toolPriceDecision(actor);
        assertThat(before.canView(PriceSensitive.PURCHASE_OR_FINANCE)).isFalse();
        assertThat(after.canView(PriceSensitive.PURCHASE_OR_FINANCE)).isTrue();
        assertThat(before.cacheFingerprint()).isNotEmpty().isNotEqualTo(after.cacheFingerprint());
    }

    @Test
    void chartDatasetAndExportTableConsumeTheSameMaskedRows() throws Exception {
        var rows = List.of(new NewToolRow(new BigDecimal("59832.15"), 11));
        var data = Map.of("chartConfig", Map.of("option", Map.of("dataset", Map.of("source", rows))),
                "table", Map.of("data", rows));
        var restricted = mapper.readTree(ToolResultPriceMask.writeSuccess(mapper, "chart_and_export_tool", data,
                spec -> false));
        var allowed = mapper.readTree(ToolResultPriceMask.writeSuccess(mapper, "chart_and_export_tool", data,
                PriceSensitive.PURCHASE::equals));
        for (String path : List.of("/data/chartConfig/option/dataset/source/0", "/data/table/data/0")) {
            assertThat(restricted.at(path).path("quantity").intValue()).isEqualTo(11);
            assertThat(restricted.at(path).path("reported").isNull()).isTrue();
            assertThat(allowed.at(path).path("reported").decimalValue()).isEqualByComparingTo("59832.15");
        }
    }
}

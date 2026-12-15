package com.cretas.aims.controller;

import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.security.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.math.BigDecimal;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SalesOrderAmountContractTest {
    private final ObjectMapper mapper = new ObjectMapper().registerModule(
            new SimpleModule().setSerializerModifier(new PriceSensitiveSerializerModifier()));

    private SalesOrder order() {
        var order = new SalesOrder();
        order.setTotalAmount(BigDecimal.TEN);
        order.setEstimatedCost(BigDecimal.ONE);
        var item = new SalesOrderItem();
        item.setUnitPrice(BigDecimal.TEN);
        item.setCostUnitPrice(BigDecimal.ONE);
        item.setQuantity(BigDecimal.ONE);
        order.setItems(List.of(item));
        return order;
    }

    private PriceSensitiveContext.Scope viewer(boolean sales) {
        return PriceSensitiveContext.scopedSpecs(Set.of(sales ? "procurement:price:view" : PriceSensitive.SALES));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void list(boolean sales) {
        try (var scope = viewer(sales)) {
            var row = mapper.valueToTree(Map.of("content", List.of(order()))).at("/content/0");
            assertThat(row.get("totalAmount").isNumber()).isEqualTo(sales);
            assertThat(row.get("estimatedCost").isNumber()).isEqualTo(!sales);
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void detail(boolean sales) {
        try (var scope = viewer(sales)) {
            var row = mapper.valueToTree(order());
            assertThat(row.get("payableAmount").isNumber()).isEqualTo(sales);
            assertThat(row.at("/items/0/unitPrice").isNumber()).isEqualTo(sales);
            assertThat(row.at("/items/0/lineAmount").isNumber()).isEqualTo(sales);
            assertThat(row.at("/items/0/costUnitPrice").isNumber()).isEqualTo(!sales);
            assertThat(row.at("/items/0/costTotal").isNumber()).isEqualTo(!sales);
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void pdfExportAndPreview(boolean sales) {
        var resolver = mock(PriceMaskResolver.class);
        when(resolver.shouldMaskPrice("auth")).thenReturn(sales);
        when(resolver.shouldMaskPrice("auth", PriceSensitive.SALES)).thenReturn(!sales);
        var controller = new PrintController(mock(org.springframework.web.client.RestTemplate.class), "local", resolver);
        for (var doc : List.of("sales-order", "PRINT_SALES_ORDER", "purchase-order")) {
            Map<String,Object> data = new HashMap<>();
            data.put("totalAmount", 123);
            data.put("items", List.of(new HashMap<>(Map.of("unitPrice", 123))));
            controller.applyPriceMask(data, "auth", doc, true);
            assertThat(data.toString().contains("123")).isEqualTo(doc.equals("purchase-order") ? !sales : sales);
        }
    }

    @org.junit.jupiter.api.Test
    void allSalesFieldsUseConfiguredSpec() throws Exception {
        salesFields(SalesOrder.class, "totalAmount discountAmount taxAmount shippingFee actualShippedAmount defaultTaxRate invoicedAmount paidAmount commissionPreview commissionRatePct");
        salesFields(SalesOrderItem.class, "unitPrice quotedGrossUnitPrice discountRate taxRate priceSource priceRef");
        salesFields(com.cretas.aims.dto.sales.ExtraFeeItem.class, "amount");
        salesFields(com.cretas.aims.dto.inventory.FinanceCostBreakdown.class, "totalAmount taxAmount totalAmountWithTax");
        salesFields(com.cretas.aims.dto.inventory.FinanceCostBreakdown.LineCostBreakdown.class, "unitPrice lineAmount");
        salesFields(com.cretas.aims.dto.report.SalesProductProfitRowDTO.class, "unitPrice discountAmount taxAmount historicalAvgPrice priceTrend");
        salesFields(com.cretas.aims.dto.inventory.SalesPriceTrendDTO.class, "unitPrice");
        salesFields(com.cretas.aims.entity.CustomerPriceHistory.class, "unitPrice");
        salesFields(com.cretas.aims.dto.inventory.CustomerPriceMemoryView.class, "unitPrice");
        salesFields(com.cretas.aims.dto.sales.AdjustPriceResponse.class, "oldPrice newPrice");
        salesFields(com.cretas.aims.dto.sales.SalesPriceAdjustmentRecordDTO.class, "oldUnitPrice newUnitPrice changePct");
        for (String getter : List.of("getLineAmount", "getLineAmountWithTax", "getShippedAmount")) {
            assertThat(SalesOrderItem.class.getMethod(getter).getAnnotation(PriceSensitive.class).permission())
                    .as(getter).isEqualTo("sales_amount:view");
        }
    }

    private void salesFields(Class<?> type, String fields) throws Exception {
        for (String name : fields.split(" ")) {
            assertThat(type.getDeclaredField(name).getAnnotation(PriceSensitive.class).permission())
                    .as("%s.%s", type.getSimpleName(), name).isEqualTo("sales_amount:view");
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void tracesAndApproval(boolean sales) {
        var access = mock(InsightPriceAccess.class);
        when(access.currentSales("F")).thenReturn(sales);
        var so = order();
        so.setFactoryId("F");
        so.setOrderNumber("SO-A");
        for (var type : List.of(com.cretas.aims.service.trace.BusinessDocumentTraceService.class,
                com.cretas.aims.service.production.ProductionDocumentTraceService.class)) {
            Object service = mock(type, CALLS_REAL_METHODS);
            org.springframework.test.util.ReflectionTestUtils.setField(service, "salesAccess", access);
            Object fields = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "detailsOf", so);
            assertThat(mapper.valueToTree(fields).toString().contains("订单金额")).isEqualTo(sales);
        }
        var controller = mock(com.cretas.aims.controller.workflow.WorkflowInstanceController.class, CALLS_REAL_METHODS);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "salesAccess", access);
        var instance = new com.cretas.aims.entity.workflow.ApprovalWorkflowInstance();
        instance.setModuleCode("SALES_ORDER");
        instance.setBusinessEntityId("id");
        var dto = com.cretas.aims.dto.workflow.WorkflowInstancePendingDTO.builder().build();
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(controller, "fillStructuredBusinessFields",
                dto, instance, Map.of(), Map.of("id", so), Map.of(), Map.of(), !sales);
        assertThat(dto.getBusinessAmount() != null).isEqualTo(sales);
        String text = org.springframework.test.util.ReflectionTestUtils.invokeMethod(controller, "buildBusinessSummary",
                instance, Map.of(), Map.of("id", so), Map.of(), Map.of(), !sales, Map.of());
        assertThat(text).contains("SO-A");
        assertThat(text.contains("¥10")).isEqualTo(sales);
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void selectableOrders(boolean sales) {
        var controller = mock(ProductionPlanController.class, CALLS_REAL_METHODS);
        var orders = mock(com.cretas.aims.repository.inventory.SalesOrderRepository.class);
        var access = mock(InsightPriceAccess.class);
        when(access.currentSales("F")).thenReturn(sales);
        when(orders.findByFactoryIdAndStatusInOrderByCreatedAtDesc(eq("F"), any(), any())).thenReturn(List.of(order()));
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "salesAccess", access);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "salesOrderRepository", orders);
        var row = controller.getSelectableSalesOrders("F").getData().getFirst();
        assertThat(row.get("totalAmount") != null).isEqualTo(sales);
        if (sales) assertThat(PriceSensitiveContext.approvedKeys(row)).containsExactly("totalAmount");
        PriceSensitiveContext.clear();
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void shareRechecksIssuer(boolean sales) {
        var links = mock(com.cretas.aims.repository.share.ShareLinkRepository.class);
        var orders = mock(com.cretas.aims.repository.inventory.SalesOrderRepository.class);
        var users = mock(com.cretas.aims.repository.UserRepository.class);
        var visibility = mock(PriceVisibility.class);
        var issuer = new com.cretas.aims.entity.User();
        issuer.setIsActive(true);
        when(users.findByIdAndFactoryId(42L, "F")).thenReturn(Optional.of(issuer));
        when(visibility.canView(issuer, "sales_amount:view")).thenReturn(sales);
        var link = mock(com.cretas.aims.entity.share.ShareLink.class);
        when(link.getEntityType()).thenReturn("SalesOrder");
        when(link.getEntityId()).thenReturn("id");
        when(link.getFactoryId()).thenReturn("F");
        when(link.getCreatedBy()).thenReturn(42L);
        when(link.getIncludePrice()).thenReturn(true);
        when(links.findByToken("test")).thenReturn(Optional.of(link));
        var order = order();
        order.setFactoryId("F");
        when(orders.findById("id")).thenReturn(Optional.of(order));
        var service = new com.cretas.aims.service.share.impl.ShareLinkServiceImpl(links, null, orders);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "users", users);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "visibility", visibility);
        var response = mapper.valueToTree(service.resolveShareLink("test"));
        assertThat(response.at("/payload/totalAmount").isNumber()).isEqualTo(sales);
        assertThat(response.at("/payload/items/0/unitPrice").isNumber()).isEqualTo(sales);
        when(link.getIncludePrice()).thenReturn(false);
        assertThat(service.resolveShareLink("test").toString()).doesNotContain("totalAmount", "unitPrice");
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void webSnapshotUsesConfiguredSalesRatherThanMenuOrPurchase(boolean sales) {
        var users = mock(com.cretas.aims.repository.UserRepository.class);
        var permissions = mock(com.cretas.aims.service.PermissionService.class);
        var user = new com.cretas.aims.entity.User();
        user.setFactoryId("F");
        user.setRoleCode("viewer");
        user.setIsActive(true);
        when(users.findById(9L)).thenReturn(Optional.of(user));
        when(permissions.hasPermission(user, "sales_amount:view")).thenReturn(sales);
        when(permissions.hasPermission(user, "procurement:price:view")).thenReturn(!sales);
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 9L, "F", "viewer"));
        var response = new org.springframework.mock.web.MockHttpServletResponse();
        var controller = new CurrentPermissionsController(users, permissions);
        assertThat(controller.salesAmountVisibility("F", request, response).getData()).isEqualTo(sales);
        assertThat(controller.priceVisibility("F", request, response).getData()).isEqualTo(!sales);
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void lastOrderPriceAndText(boolean sales) {
        var tool = new com.cretas.aims.ai.tool.impl.crm.CustomerPriceMemoryQueryTool();
        var customers = mock(com.cretas.aims.service.CustomerService.class);
        var products = mock(com.cretas.aims.repository.ProductTypeRepository.class);
        var memory = mock(com.cretas.aims.service.CustomerPriceMemoryService.class);
        var advice = mock(PriceFieldResponseAdvice.class);
        var customer = mock(com.cretas.aims.dto.customer.CustomerDTO.class);
        when(customer.getId()).thenReturn("C");
        when(customers.searchCustomersInActorScope("F", null)).thenReturn(List.of(customer));
        var history = mock(com.cretas.aims.entity.CustomerPriceHistory.class);
        when(history.getUnitPrice()).thenReturn(new BigDecimal("9234.50"));
        when(history.getOrderDate()).thenReturn(java.time.LocalDate.now());
        when(history.getSourceOrderNumber()).thenReturn("SO-A");
        when(memory.getLatest("F", "C", "P")).thenReturn(Optional.of(history));
        when(advice.showsSpec(42L, "sales_amount:view")).thenReturn(sales);
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "customerService", customers);
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "productTypeRepository", products);
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "priceMemoryService", memory);
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "priceView", advice);
        Object result = org.springframework.test.util.ReflectionTestUtils.invokeMethod(tool, "doExecute",
                "F", Map.of("customerId", "C", "productTypeId", "P"), Map.of("userId", 42L));
        assertThat(result.toString()).contains("SO-A");
        assertThat(result.toString().contains("unitPrice=9234.50")).isEqualTo(sales);
        assertThat(result.toString().contains("¥9234.50")).isEqualTo(sales);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"super_admin,true", "platform_admin,true", "developer,true", "viewer,false"})
    void platformSnapshotKeepsOldBypassWithoutFactoryUserLookup(String role, boolean visible) {
        var users = mock(com.cretas.aims.repository.UserRepository.class);
        var permissions = mock(com.cretas.aims.service.PermissionService.class);
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 9L, null, role));
        var response = new org.springframework.mock.web.MockHttpServletResponse();
        var controller = new CurrentPermissionsController(users, permissions);
        assertThat(controller.priceVisibility("F", request, response).getData()).isEqualTo(visible);
        assertThat(controller.salesAmountVisibility("F", request, response).getData()).isEqualTo(visible);
        request.setAttribute(com.cretas.aims.security.PlatformFactoryViewReadPolicy.REQUEST_ATTRIBUTE, true);
        var previous = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        try {
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                    new org.springframework.web.context.request.ServletRequestAttributes(request));
            var access = new com.cretas.aims.security.InsightPriceAccess(users, new com.cretas.aims.security.PriceVisibility(permissions));
            assertThat(access.currentSales("F")).isFalse();
        } finally {
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(previous);
        }
        org.mockito.Mockito.verifyNoInteractions(users, permissions);
    }
}

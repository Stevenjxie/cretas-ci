package com.cretas.aims.ai.tool.impl.crm;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.impl.workdesk.CustomerPriorityQueryTool;
import com.cretas.aims.ai.tool.impl.workdesk.AccountsReceivableAgingTool;
import com.cretas.aims.ai.tool.impl.workdesk.CallRecordFollowupPendingTool;
import com.cretas.aims.ai.tool.impl.workdesk.WechatRecordRecentQueryTool;
import com.cretas.aims.ai.tool.impl.workdesk.OpportunityStageAlertTool;
import com.cretas.aims.ai.tool.impl.factorycatalog.ProductSalesRankingTool;
import com.cretas.aims.dto.customer.CustomerDTO;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.SalesOpportunityRepository;
import com.cretas.aims.security.*;
import com.cretas.aims.service.CustomerService;
import com.cretas.aims.service.entity.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CustomerListScopeContractTest {
    private final DataScopeResolver scopes = mock(DataScopeResolver.class);
    private final BusinessRowScope rowScope = new BusinessRowScope(scopes, mock(JdbcTemplate.class));
    private final CustomerService customers = mock(CustomerService.class);
    private final FactoryEntityResolver resolver = spy(new FactoryEntityResolver(
            mock(com.cretas.aims.repository.FactoryEntityDirectoryRepository.class), null));
    private final AuthenticatedActor actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "F006", "sales");
    private final Map<String,Object> context = Map.of("factoryId", "F006", "userId", 42L, "userRole", "sales");

    private void scope(DataScope scope) {
        when(scopes.resolve(42L)).thenReturn(DataScopeContext.builder().factoryId("F006").userId(42L).scope(scope).build());
    }
    private void setup(AbstractBusinessTool tool) {
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        if (org.springframework.util.ReflectionUtils.findField(tool.getClass(), "businessRowScope") != null)
            ReflectionTestUtils.setField(tool, "businessRowScope", rowScope);
    }
    private String call(AbstractBusinessTool tool, String args) throws Exception {
        var call = ToolCall.builder().id("scope").function(ToolCall.FunctionCall.builder()
                .name(tool.getToolName()).arguments(args).build()).build();
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) { return tool.execute(call, context); }
    }
    @Test
    void individualToolsRejectHiddenAndMissingCustomersIdenticallyAndAllowVisible() throws Exception {
        var repo = mock(CustomerRepository.class);
        var own = new Customer(); own.setId("own"); own.setFactoryId("F006"); own.setCreatedBy(42L); own.setName("visible-customer");
        var other = new Customer(); other.setId("other"); other.setFactoryId("F006"); other.setCreatedBy(99L); other.setName("private-customer");
        var foreign = new Customer(); foreign.setId("foreign"); foreign.setFactoryId("F-OTHER"); foreign.setCreatedBy(42L); foreign.setName("foreign-customer");
        when(repo.findByIdAndFactoryId("own", "F006")).thenReturn(Optional.of(own));
        when(repo.findByIdAndFactoryId("other", "F006")).thenReturn(Optional.of(other));
        when(repo.findByIdAndFactoryId("foreign", "F006")).thenReturn(Optional.of(foreign));
        when(scopes.resolveCreatedByChain(any())).thenReturn(List.of(42L));
        var tracking = new CustomerTrackingRecentQueryTool(); setup(tracking);
        ReflectionTestUtils.setField(tracking, "customerRepository", repo);
        ReflectionTestUtils.setField(tracking, "customerTrackingRecordRepository", mock(com.cretas.aims.repository.CustomerTrackingRecordRepository.class));
        var revenue = new com.cretas.aims.ai.tool.impl.workdesk.CustomerRevenueTrendTool(); setup(revenue);
        ReflectionTestUtils.setField(revenue, "customerRepository", repo);
        ReflectionTestUtils.setField(revenue, "salesOrderRepository", mock(com.cretas.aims.repository.inventory.SalesOrderRepository.class));
        var stats = new CustomerStatsTool(); setup(stats);
        ReflectionTestUtils.setField(stats, "customerRepository", repo);
        ReflectionTestUtils.setField(stats, "customerService", customers);
        when(customers.getCustomerStatistics("F006", "own")).thenReturn(Map.of("customerName", "visible-customer"));
        for (var tool : List.of(tracking, revenue, stats)) {
            scope(DataScope.SELF);
            String denied = call(tool, "{\"customerId\":\"other\"}");
            assertThat(denied).contains("未找到可访问的客户").doesNotContain("private-customer");
            assertThat(call(tool, "{\"customerId\":\"missing\"}")).isEqualTo(denied);
            assertThat(call(tool, "{\"customerId\":\"foreign\"}")).isEqualTo(denied);
            assertThat(call(tool, "{\"customerId\":\"own\"}")).contains("visible-customer");
            scope(DataScope.ALL);
            when(customers.getCustomerStatistics("F006", "other")).thenReturn(Map.of("customerName", "private-customer"));
            assertThat(call(tool, "{\"customerId\":\"other\"}")).contains("private-customer");
        }
        scope(DataScope.SELF);
        assertThat(call(revenue, "{}")).contains("数据范围");
        assertThat(call(stats, "{}")).contains("数据范围");
    }
    @Test
    void invoiceAndShipmentEntriesProjectCustomerIdentity() throws Exception {
        var repo = mock(CustomerRepository.class);
        var customer = new Customer(); customer.setFactoryId("F006"); customer.setCreatedBy(99L);
        when(repo.findByIdAndFactoryId("outside", "F006")).thenReturn(Optional.of(customer));
        when(scopes.resolveCreatedByChain(any())).thenReturn(List.of(42L));
        var invoice = new com.cretas.aims.ai.tool.impl.finance.InvoiceStatusTool(); setup(invoice);
        var invoiceService = mock(com.cretas.aims.service.finance.InvoiceService.class);
        ReflectionTestUtils.setField(invoice, "invoiceService", invoiceService);
        ReflectionTestUtils.setField(invoice, "customerRepository", repo);
        var record = new com.cretas.aims.entity.finance.InvoiceRecord();
        record.setCustomerId("outside"); record.setCustomerName("private-customer");
        when(invoiceService.getInvoice("F006", "inv")).thenReturn(record);
        var shipment = new com.cretas.aims.ai.tool.impl.sales.ShipmentConfirmCreateTool(); setup(shipment);
        ReflectionTestUtils.setField(shipment, "objectMapper", new ObjectMapper().findAndRegisterModules());
        var pending = new com.cretas.aims.ai.tool.impl.sales.ShipmentPendingTodayTool(); setup(pending);
        ReflectionTestUtils.setField(pending, "objectMapper", new ObjectMapper().findAndRegisterModules());
        ReflectionTestUtils.setField(pending, "shipments", shipment);
        ReflectionTestUtils.setField(shipment, "customerRepository", repo);
        var sales = mock(com.cretas.aims.service.inventory.SalesService.class);
        ReflectionTestUtils.setField(shipment, "salesService", sales);
        var order = new com.cretas.aims.entity.inventory.SalesOrder();
        order.setId("order"); order.setFactoryId("F006"); order.setOrderNumber("SO-TEST"); order.setCreatedBy(42L);
        order.setStatus(com.cretas.aims.entity.enums.SalesOrderStatus.CONFIRMED);
        order.setCustomerId("outside"); order.setCustomerName("private-customer");
        var item = new com.cretas.aims.entity.inventory.SalesOrderItem();
        item.setId(1L);
        item.setQuantity(java.math.BigDecimal.TEN); item.setDeliveredQuantity(java.math.BigDecimal.ZERO);
        order.setItems(List.of(item));
        when(sales.getSalesOrdersInExecutionScope(eq("F006"), isNull(), isNull(), isNull(), eq(1), eq(200), eq(42L), eq("sales")))
                .thenReturn(com.cretas.aims.dto.common.PageResponse.of(List.of(order), 1, 200, 1L));
        var orderRepo = mock(com.cretas.aims.repository.inventory.SalesOrderRepository.class);
        var deliveryRepo = mock(com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository.class);
        ReflectionTestUtils.setField(shipment, "salesOrderRepository", orderRepo);
        ReflectionTestUtils.setField(shipment, "deliveryRecordRepository", deliveryRepo);
        when(orderRepo.findById("order")).thenReturn(Optional.of(order));
        var delivery = new com.cretas.aims.entity.inventory.SalesDeliveryRecord();
        delivery.setId("delivery"); delivery.setDeliveryNumber("DLV-TEST");
        var createdDeliveries = new ArrayList<com.cretas.aims.entity.inventory.SalesDeliveryRecord>();
        when(sales.createDeliveryRecord(eq("F006"), any(), eq(42L))).thenAnswer(inv -> {
            createdDeliveries.add(delivery); return delivery;
        });
        when(deliveryRepo.save(any())).thenReturn(delivery);
        String confirm = "{\"salesOrderId\":\"order\",\"items\":[{\"salesOrderItemId\":1,\"actualQty\":1}]}";
        scope(DataScope.SELF);
        order.setCreatedBy(99L);
        int before = createdDeliveries.size();
        String denied = call(shipment, confirm);
        assertThat(denied).contains("销售订单不存在或无权访问");
        assertThat(createdDeliveries).hasSize(before);
        verify(sales, never()).createDeliveryRecord(anyString(), any(), anyLong());
        assertThat(call(shipment, confirm.replace("order", "missing"))).isEqualTo(denied);
        order.setCreatedBy(42L);
        assertThat(call(invoice, "{\"invoiceId\":\"inv\"}")).contains("invoices").doesNotContain("private-customer", "outside");
        assertThat(call(shipment, "{}")).contains("SO-TEST").doesNotContain("private-customer", "outside");
        assertThat(call(pending, "{}")).contains("SO-TEST").doesNotContain("private-customer", "outside");
        assertThat(call(shipment, confirm)).contains("DLV-TEST").doesNotContain("private-customer", "outside");
        assertThat(createdDeliveries).hasSize(before + 1);
        customer.setCreatedBy(42L);
        assertThat(call(invoice, "{\"invoiceId\":\"inv\"}")).contains("private-customer");
        assertThat(call(shipment, "{}")).contains("private-customer");
        assertThat(call(pending, "{}")).contains("private-customer");
        assertThat(call(shipment, confirm)).contains("private-customer");
        scope(DataScope.ALL);
        order.setCreatedBy(99L);
        assertThat(call(invoice, "{\"invoiceId\":\"inv\"}")).contains("private-customer");
        assertThat(call(shipment, "{}")).contains("private-customer");
        assertThat(call(shipment, confirm)).contains("private-customer");
    }
    @Test
    void typeAndPriorityDenySelfAndDepartmentButAllReturnsCustomer() throws Exception {
        var type = new CustomerByTypeTool(); setup(type);
        ReflectionTestUtils.setField(type, "customerService", customers);
        var dto = new CustomerDTO(); dto.setName("private-customer");
        when(customers.getCustomersByType("F006", "DEALER")).thenReturn(List.of(dto));
        var priority = new CustomerPriorityQueryTool(); setup(priority);
        var repo = mock(CustomerRepository.class);
        var opportunities = mock(SalesOpportunityRepository.class);
        ReflectionTestUtils.setField(priority, "customerRepository", repo);
        ReflectionTestUtils.setField(priority, "salesOpportunityRepository", opportunities);
        var customer = new Customer(); customer.setId("other"); customer.setName("private-customer");
        when(repo.findByFactoryIdAndIsActiveTrue(eq("F006"), any())).thenReturn(new PageImpl<>(List.of(customer)));
        when(opportunities.findByFactoryIdAndCustomerIdAndDeletedAtIsNullOrderByCreatedAtDesc("F006", "other")).thenReturn(List.of());
        for (DataScope s : List.of(DataScope.SELF, DataScope.DEPT_AND_BELOW)) {
            scope(s);
            assertThat(call(type, "{\"type\":\"DEALER\"}")).doesNotContain("private-customer");
            assertThat(call(priority, "{}")).doesNotContain("private-customer");
        }
        verify(customers, never()).getCustomersByType(anyString(), anyString());
        verify(repo, never()).findByFactoryIdAndIsActiveTrue(anyString(), any());
        scope(DataScope.ALL);
        assertThat(call(type, "{\"type\":\"DEALER\"}")).contains("private-customer");
        assertThat(call(priority, "{}")).contains("private-customer");
    }
    @Test
    void crmExactIdUsesVisibleCatalogAndDeniedCandidatesDoNotLeak() throws Exception {
        var tool = new CustomerCrmStatusQueryTool(); setup(tool);
        ReflectionTestUtils.setField(tool, "customerService", customers);
        ReflectionTestUtils.setField(tool, "entityResolver", resolver);
        var own = new CustomerDTO(); own.setId("own"); own.setName("visible-customer");
        when(customers.searchCustomersInActorScope("F006", null)).thenReturn(List.of(own));
        var other = new CustomerDTO(); other.setId("other"); other.setName("private-customer");
        when(customers.getCustomerById("F006", "own")).thenReturn(own);
        when(customers.getCustomerById("F006", "other")).thenReturn(other);
        scope(DataScope.SELF);
        assertThat(call(tool, "{\"customerId\":\"own\"}")).contains("visible-customer");
        assertThat(call(tool, "{\"customerId\":\"other\"}")).contains("未找到客户").doesNotContain("private-customer");
        var candidate = new FactoryEntityResolver.Candidate("other", "private-customer", "", Map.of(), true);
        when(resolver.resolve("F006", EntityKind.CUSTOMER, "missing")).thenReturn(
                new FactoryEntityResolver.Resolution(EntityKind.CUSTOMER, "missing", List.of(), List.of(candidate),
                        FactoryEntityResolver.SuggestionBasis.CONTAINS));
        for (DataScope s : List.of(DataScope.SELF, DataScope.DEPT_AND_BELOW)) {
            scope(s);
            assertThat(call(tool, "{\"customerName\":\"missing\"}")).doesNotContain("private-customer");
        }
        scope(DataScope.ALL);
        assertThat(call(tool, "{\"customerName\":\"missing\"}")).contains("private-customer");
    }
    @Test
    void listFiltersVisibleCustomersAndOtherFactoryListsRefuseRestrictedScopes() throws Exception {
        var list = new CustomerListTool(); setup(list);
        ReflectionTestUtils.setField(list, "customerService", customers);
        var finance = new AccountsReceivableAgingTool(); setup(finance);
        com.cretas.aims.security.ArApAccessFixture.use(finance, f -> null);
        var callRecords = new CallRecordFollowupPendingTool(); setup(callRecords);
        var wechat = new WechatRecordRecentQueryTool(); setup(wechat);
        var opportunities = new OpportunityStageAlertTool(); setup(opportunities);
        var orders = new OrderListTool(mock(com.cretas.aims.service.inventory.SalesService.class)); setup(orders);
        var orderQuery = new OrderQueryTool(mock(com.cretas.aims.service.inventory.SalesService.class),
                mock(com.cretas.aims.repository.inventory.SalesOrderRepository.class),
                mock(com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository.class)); setup(orderQuery);
        var orderToday = new OrderTodayTool(mock(com.cretas.aims.repository.inventory.SalesOrderRepository.class)); setup(orderToday);
        var own = new CustomerDTO(); own.setName("visible-customer");
        when(customers.getCustomerListInActorScope(eq("F006"), any())).thenReturn(
                com.cretas.aims.dto.common.PageResponse.of(List.of(own), 1, 10, 1L));
        for (DataScope s : List.of(DataScope.SELF, DataScope.DEPT_AND_BELOW)) {
            scope(s);
            assertThat(call(list, "{}")).contains("visible-customer").doesNotContain("private-customer");
            assertThat(call(finance, "{}")).contains("数据范围").doesNotContain("private-customer");
            // batch_full_trace no longer refuses restricted roles: it keeps the chain and hides out-of-scope
            // customers. That property is pinned in BatchFullTraceCustomerScopeContractTest.
            assertThat(call(callRecords, "{}")).contains("数据范围");
            assertThat(call(wechat, "{}")).contains("数据范围");
            assertThat(call(opportunities, "{}")).contains("数据范围");
            assertThat(call(orders, "{\"groupBy\":\"customer\"}")).contains("数据范围");
            assertThat(call(orderQuery, "{}")).contains("数据范围");
            assertThat(call(orderToday, "{}")).contains("数据范围");
        }
    }
    @Test
    void priceAndHistoryCandidatesRefuseRestrictedScopeAndExactVisibleIdSurvives() throws Exception {
        var price = new CustomerPriceMemoryQueryTool(); setup(price);
        ReflectionTestUtils.setField(price, "customerService", customers);
        ReflectionTestUtils.setField(price, "entityResolver", resolver);
        var history = new CustomerPurchaseHistoryTool(); setup(history);
        ReflectionTestUtils.setField(history, "customerService", customers);
        ReflectionTestUtils.setField(history, "entityResolver", resolver);
        var candidate = new FactoryEntityResolver.Candidate("other", "private-customer", "", Map.of(), true);
        when(resolver.resolve("F006", EntityKind.CUSTOMER, "missing")).thenReturn(
                new FactoryEntityResolver.Resolution(EntityKind.CUSTOMER, "missing", List.of(), List.of(candidate),
                        FactoryEntityResolver.SuggestionBasis.CONTAINS));
        var own = new CustomerDTO(); own.setId("own"); own.setName("visible-customer");
        when(customers.searchCustomersInActorScope("F006", null)).thenReturn(List.of(own));
        for (DataScope s : List.of(DataScope.SELF, DataScope.DEPT_AND_BELOW)) {
            scope(s);
            assertThat(call(price, "{\"customerName\":\"missing\",\"productTypeId\":\"p\"}")).contains("未找到唯一可访问").doesNotContain("private-customer");
            assertThat(call(history, "{\"customerId\":\"missing\"}")).contains("数据范围").doesNotContain("private-customer");
        }
        when(customers.getCustomerPurchaseHistory("F006", "own")).thenReturn(List.of());
        assertThat(call(history, "{\"customerId\":\"own\"}")).contains("visible-customer");
    }
    @Test
    void visibleExactNameSurvivesAnOutOfScopeNamesake() throws Exception {
        var tool = new CustomerCrmStatusQueryTool(); setup(tool);
        ReflectionTestUtils.setField(tool, "customerService", customers);
        ReflectionTestUtils.setField(tool, "entityResolver", resolver);
        var own = new CustomerDTO(); own.setId("own"); own.setName("same-name");
        when(customers.searchCustomersInActorScope("F006", null)).thenReturn(List.of(own));
        scope(DataScope.SELF);
        assertThat(call(tool, "{\"customerName\":\"same-name\"}")).contains("own", "same-name");
        verify(resolver, never()).resolve("F006", EntityKind.CUSTOMER, "same-name");
    }
    @Test
    void restrictedOrderReadKeepsOrdersButHidesOtherCustomerIdentity() throws Exception {
        var sales = mock(com.cretas.aims.service.inventory.SalesService.class);
        var repository = mock(CustomerRepository.class);
        var tool = new OrderListTool(sales); setup(tool);
        ReflectionTestUtils.setField(tool, "customerRepository", repository);
        var own = new Customer(); own.setId("own"); own.setFactoryId("F006"); own.setCreatedBy(42L);
        var other = new Customer(); other.setId("other"); other.setCreatedBy(99L);
        when(repository.findByIdAndFactoryId("own", "F006")).thenReturn(Optional.of(own));
        when(repository.findByIdAndFactoryId("other", "F006")).thenReturn(Optional.of(other));
        var a = new com.cretas.aims.entity.inventory.SalesOrder(); a.setId("order-a"); a.setCustomerId("own"); a.setCustomerName("visible-customer");
        var b = new com.cretas.aims.entity.inventory.SalesOrder(); b.setId("order-b"); b.setCustomerId("other"); b.setCustomerName("private-customer");
        when(sales.getSalesOrders("F006", 1, 20)).thenReturn(com.cretas.aims.dto.common.PageResponse.of(List.of(a, b), 1, 20, 2L));
        when(sales.getSalesOrdersInExecutionScope("F006", null, null, null, 1, 20, 42L, "sales"))
                .thenReturn(com.cretas.aims.dto.common.PageResponse.of(List.of(a, b), 1, 20, 2L));
        when(scopes.resolveCreatedByChain(any())).thenReturn(List.of(42L));
        scope(DataScope.SELF);
        assertThat(call(tool, "{}")).contains("order-a", "order-b", "visible-customer")
                .doesNotContain("private-customer", "other");
        scope(DataScope.ALL);
        assertThat(call(tool, "{}")).contains("private-customer");
    }
    @Test
    void restrictedFinanceAgingOnlyIncludesVisibleCustomers() throws Exception {
        var finance = new AccountsReceivableAgingTool(); setup(finance);
        com.cretas.aims.security.ArApAccessFixture.use(finance, f -> List.of(42L));
        var repository = mock(CustomerRepository.class);
        var service = mock(com.cretas.aims.service.finance.ArApService.class);
        ReflectionTestUtils.setField(finance, "customerRepository", repository);
        ReflectionTestUtils.setField(finance, "arApService", service);
        var own = new Customer(); own.setId("own"); own.setFactoryId("F006"); own.setCreatedBy(42L);
        var other = new Customer(); other.setId("other"); other.setCreatedBy(99L);
        when(repository.findByIdAndFactoryId("own", "F006")).thenReturn(Optional.of(own));
        when(repository.findByIdAndFactoryId("other", "F006")).thenReturn(Optional.of(other));
        when(service.getAgingAnalysis("F006", com.cretas.aims.entity.enums.CounterpartyType.CUSTOMER)).thenReturn(List.of(
                Map.of("counterpartyId", "own", "counterpartyName", "visible-customer", "total", 10),
                Map.of("counterpartyId", "other", "counterpartyName", "private-customer", "total", 20)));
        when(scopes.resolveCreatedByChain(any())).thenReturn(List.of(42L));
        scope(DataScope.SELF);
        assertThat(call(finance, "{\"view\":\"aging\"}")).contains("visible-customer").doesNotContain("private-customer");
    }
    @Test
    void customerGrowthBreakdownRefusesRestrictedScopeButAllowsAll() throws Exception {
        var ranking = mock(com.cretas.aims.service.intent.catalog.ProductSalesRankingService.class);
        var sales = mock(com.cretas.aims.service.inventory.SalesService.class);
        var tool = new ProductSalesRankingTool(ranking); setup(tool);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper().findAndRegisterModules());
        ReflectionTestUtils.setField(tool, "salesService", sales);
        when(ranking.rank(anyString(), any(), any())).thenReturn(List.of());
        when(sales.getSalesOrdersFiltered(anyString(), isNull(), any(), any(), anyInt(), anyInt()))
                .thenReturn(com.cretas.aims.dto.common.PageResponse.of(List.of(), 1, 100, 0L));
        String args = "{\"originalUserInput\":\"10月比9月涨了哪个客户带来的\"}";
        for (DataScope s : List.of(DataScope.SELF, DataScope.DEPT_AND_BELOW)) {
            scope(s);
            assertThat(call(tool, args)).contains("数据范围");
        }
        scope(DataScope.ALL);
        assertThat(call(tool, args)).contains("byCustomer");
    }
    @Test
    void wechatExactCustomerAllowsOwnerAndRejectsOtherOwner() throws Exception {
        var tool = new WechatRecordRecentQueryTool(); setup(tool);
        var customersRepo = mock(CustomerRepository.class);
        var wechatRepo = mock(com.cretas.aims.repository.WechatRecordRepository.class);
        ReflectionTestUtils.setField(tool, "customerRepository", customersRepo);
        ReflectionTestUtils.setField(tool, "wechatRecordRepository", wechatRepo);
        var own = new Customer(); own.setId("own"); own.setFactoryId("F006"); own.setCreatedBy(42L);
        var other = new Customer(); other.setId("other"); other.setCreatedBy(99L);
        when(customersRepo.findByIdAndFactoryId("own", "F006")).thenReturn(Optional.of(own));
        when(customersRepo.findByIdAndFactoryId("other", "F006")).thenReturn(Optional.of(other));
        when(scopes.resolveCreatedByChain(any())).thenReturn(List.of(42L));
        scope(DataScope.SELF);
        assertThat(call(tool, "{\"customerId\":\"own\"}")).contains("own");
        assertThat(call(tool, "{\"customerId\":\"other\"}")).contains("未找到可访问的客户").doesNotContain("other");
    }
    @Test
    void exactOrderUsesOrderOwnerAndHidesOtherCustomer() throws Exception {
        var sales = mock(com.cretas.aims.service.inventory.SalesService.class);
        var repository = mock(CustomerRepository.class);
        var tool = new OrderQueryTool(sales, mock(com.cretas.aims.repository.inventory.SalesOrderRepository.class),
                mock(com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository.class)); setup(tool);
        ReflectionTestUtils.setField(tool, "customerRepository", repository);
        var other = new Customer(); other.setId("other"); other.setCreatedBy(99L);
        when(repository.findByIdAndFactoryId("other", "F006")).thenReturn(Optional.of(other));
        var order = new com.cretas.aims.entity.inventory.SalesOrder();
        order.setId("order-a"); order.setOrderNumber("SO-001"); order.setCreatedBy(42L);
        order.setCustomerId("other"); order.setCustomerName("private-customer");
        when(sales.getSalesOrderById("F006", "order-a")).thenReturn(order);
        when(scopes.resolveCreatedByChain(any())).thenReturn(List.of(42L));
        scope(DataScope.SELF);
        assertThat(call(tool, "{\"orderId\":\"order-a\"}")).contains("SO-001").doesNotContain("private-customer");
        order.setCreatedBy(99L);
        assertThat(call(tool, "{\"orderId\":\"order-a\"}")).doesNotContain("SO-001", "private-customer");
    }
    @Test
    void unknownAndInaccessibleOrderIdsAndNumbersHaveSameResponse() throws Exception {
        var sales = mock(com.cretas.aims.service.inventory.SalesService.class);
        var orders = mock(com.cretas.aims.repository.inventory.SalesOrderRepository.class);
        var tool = new OrderQueryTool(sales, orders, mock(com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository.class)); setup(tool);
        var outside = new com.cretas.aims.entity.inventory.SalesOrder(); outside.setId("outside"); outside.setCreatedBy(99L);
        when(sales.getSalesOrderById("F006", "outside")).thenReturn(outside);
        when(sales.getSalesOrderById("F006", "missing")).thenThrow(new com.cretas.aims.exception.ResourceNotFoundException("missing"));
        when(sales.getSalesOrderById("F006", "foreign")).thenThrow(new com.cretas.aims.exception.BusinessException(403, "其他工厂"));
        when(sales.getSalesOrderById("F006", "SO-OTHER")).thenThrow(new com.cretas.aims.exception.ResourceNotFoundException("missing"));
        when(orders.findByFactoryIdAndOrderNumber("F006", "SO-OTHER")).thenReturn(Optional.of(outside));
        when(orders.findByFactoryIdAndOrderNumber("F006", "missing")).thenReturn(Optional.empty());
        when(scopes.resolveCreatedByChain(any())).thenReturn(List.of(42L));
        scope(DataScope.SELF);
        var mapper = new ObjectMapper();
        assertThat(mapper.readTree(call(tool, "{\"orderId\":\"outside\"}")))
                .isEqualTo(mapper.readTree(call(tool, "{\"orderId\":\"missing\"}")))
                .isEqualTo(mapper.readTree(call(tool, "{\"orderId\":\"foreign\"}")))
                .isEqualTo(mapper.readTree(call(tool, "{\"orderId\":\"SO-OTHER\"}")));
    }
}

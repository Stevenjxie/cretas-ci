package com.cretas.aims.security;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.impl.sales.ShipmentConfirmCreateTool;
import com.cretas.aims.ai.tool.impl.sales.SalesCreateDeliveryTool;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.inventory.*;
import com.cretas.aims.service.inventory.impl.SalesServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import java.math.BigDecimal;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real tool and service with a real H2/JPA delivery repository; order fixtures are controlled mocks. */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
class ShipmentScopePersistenceContractTest {
    @Autowired EntityManager em;
    @Autowired SalesDeliveryRecordRepository deliveries;

    @Test void selfDeniedWritesNoDeliveryButSelfAndAllCreatePersistedRows() throws Exception {
        em.createNativeQuery("SET REFERENTIAL_INTEGRITY FALSE").executeUpdate();
        try {
            var order = new SalesOrder(); order.setId("SCOPE-ORDER"); order.setFactoryId("SCOPE-TEST");
            order.setOrderNumber("SCOPE-ORDER"); order.setCustomerId("SCOPE-CUSTOMER");
            order.setCreatedBy(99L); order.setStatus(SalesOrderStatus.CONFIRMED); order.setDeliveryAddress("test address");
            var item = new SalesOrderItem(); item.setId(123L); item.setProductTypeId("SCOPE-PRODUCT");
            item.setProductName("test product"); item.setQuantity(BigDecimal.TEN); item.setDeliveredQuantity(BigDecimal.ZERO);
            item.setUnit("kg"); order.setItems(List.of(item));
            var orders = mock(SalesOrderRepository.class); var items = mock(SalesOrderItemRepository.class);
            var customers = mock(CustomerRepository.class); var customer = new Customer();
            customer.setFactoryId("SCOPE-TEST"); customer.setCreatedBy(42L); customer.setShippingAddress("test address");
            when(orders.findById("SCOPE-ORDER")).thenReturn(Optional.of(order));
            when(orders.findByIdAndFactoryIdForUpdate("SCOPE-ORDER", "SCOPE-TEST")).thenReturn(Optional.of(order));
            when(items.findBySalesOrderId("SCOPE-ORDER")).thenReturn(List.of(item));
            when(customers.findByIdAndFactoryId("SCOPE-CUSTOMER", "SCOPE-TEST")).thenReturn(Optional.of(customer));
            var scope = mock(BusinessRowScope.class);
            when(scope.recordAccessForExecution("SCOPE-TEST", 42L, "sales"))
                    .thenReturn(new BusinessRowScope.RecordAccess(List.of(42L), "sales", true));
            var service = mock(SalesServiceImpl.class, CALLS_REAL_METHODS);
            ReflectionTestUtils.setField(service, "salesOrderRepository", orders);
            ReflectionTestUtils.setField(service, "salesOrderItemRepository", items);
            ReflectionTestUtils.setField(service, "customerRepository", customers);
            ReflectionTestUtils.setField(service, "deliveryRecordRepository", deliveries);
            ReflectionTestUtils.setField(service, "businessRowScope", scope);
            var tool = new ShipmentConfirmCreateTool();
            ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper().findAndRegisterModules());
            ReflectionTestUtils.setField(tool, "salesService", service);
            ReflectionTestUtils.setField(tool, "salesOrderRepository", orders);
            ReflectionTestUtils.setField(tool, "deliveryRecordRepository", deliveries);
            ReflectionTestUtils.setField(tool, "customerRepository", customers);
            ReflectionTestUtils.setField(tool, "businessRowScope", scope);
            var call = ToolCall.builder().id("scope").function(ToolCall.FunctionCall.builder()
                    .name(tool.getToolName()).arguments("{\"salesOrderId\":\"SCOPE-ORDER\",\"items\":[{\"salesOrderItemId\":123,\"actualQty\":1}]}").build()).build();
            var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "SCOPE-TEST", "sales");
            var context = Map.<String,Object>of("factoryId", "SCOPE-TEST", "userId", 42L, "userRole", "sales");
            try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
                long before = count();
                assertThat(tool.execute(call, context)).contains("销售订单不存在或无权访问");
                assertThat(count()).isEqualTo(before);
                order.setCreatedBy(42L);
                assertThat(tool.execute(call, context)).contains("CREATED");
                assertThat(count()).isEqualTo(before + 1);
                order.setCreatedBy(99L);
                when(scope.recordAccessForExecution("SCOPE-TEST", 42L, "sales"))
                        .thenReturn(new BusinessRowScope.RecordAccess(null, "sales", true));
                assertThat(tool.execute(call, context)).contains("CREATED");
                assertThat(count()).isEqualTo(before + 2);
            }
            // Synchronous AI runs inside the servlet thread, without the sales_orders route attribute.
            var aiTool = new SalesCreateDeliveryTool();
            var validation = mock(com.cretas.aims.engine.ValidationRuleEvaluator.class);
            ReflectionTestUtils.setField(service, "validationRuleEvaluator", validation);
            ReflectionTestUtils.setField(aiTool, "objectMapper", new ObjectMapper().findAndRegisterModules());
            ReflectionTestUtils.setField(aiTool, "salesService", service);
            var aiCall = ToolCall.builder().id("sync-scope").function(ToolCall.FunctionCall.builder()
                    .name(aiTool.getToolName()).arguments("{\"salesOrderId\":\"SCOPE-ORDER\",\"customerId\":\"SCOPE-CUSTOMER\",\"productTypeId\":\"SCOPE-PRODUCT\",\"productName\":\"test product\",\"quantity\":1,\"unit\":\"kg\"}").build()).build();
            var servlet = new org.springframework.mock.web.MockHttpServletRequest();
            servlet.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, actor);
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(new org.springframework.web.context.request.ServletRequestAttributes(servlet));
            try {
                when(scope.recordAccessForExecution("SCOPE-TEST", 42L, "sales"))
                        .thenReturn(new BusinessRowScope.RecordAccess(List.of(42L), "sales", true));
                long before = count();
                assertThat(aiTool.execute(aiCall, context)).contains("销售订单不存在或无权访问");
                assertThat(count()).isEqualTo(before);
                verify(validation, never()).validate(anyString(), anyString(), anyString(), anyMap());
                var invalidCustomerCall = ToolCall.builder().id("sync-invalid-customer").function(ToolCall.FunctionCall.builder()
                        .name(aiTool.getToolName()).arguments("{\"salesOrderId\":\"SCOPE-ORDER\",\"customerId\":\"MISSING\",\"productTypeId\":\"SCOPE-PRODUCT\",\"quantity\":1,\"unit\":\"kg\"}").build()).build();
                clearInvocations(customers);
                assertThat(aiTool.execute(invalidCustomerCall, context)).contains("销售订单不存在或无权访问");
                verify(customers, never()).findByIdAndFactoryId(anyString(), anyString());
                var missingOrderCall = ToolCall.builder().id("sync-missing-order").function(ToolCall.FunctionCall.builder()
                        .name(aiTool.getToolName()).arguments("{\"salesOrderId\":\"MISSING\",\"customerId\":\"MISSING\",\"productTypeId\":\"SCOPE-PRODUCT\",\"quantity\":1,\"unit\":\"kg\"}").build()).build();
                assertThat(aiTool.execute(missingOrderCall, context)).contains("销售订单不存在或无权访问");
                assertThat(count()).isEqualTo(before);
                order.setCreatedBy(42L);
                assertThat(aiTool.execute(aiCall, context)).contains("发货单创建成功");
                assertThat(count()).isEqualTo(before + 1);
                order.setCreatedBy(99L);
                when(scope.recordAccessForExecution("SCOPE-TEST", 42L, "sales"))
                        .thenReturn(new BusinessRowScope.RecordAccess(null, "sales", true));
                assertThat(aiTool.execute(aiCall, context)).contains("发货单创建成功");
                assertThat(count()).isEqualTo(before + 2);

                var other = new Customer(); other.setFactoryId("SCOPE-TEST"); other.setCreatedBy(99L);
                other.setShippingAddress("test address");
                when(customers.findByIdAndFactoryId("OTHER", "SCOPE-TEST")).thenReturn(Optional.of(other));
                var noOrder = ToolCall.builder().id("no-order").function(ToolCall.FunctionCall.builder()
                        .name(aiTool.getToolName()).arguments("{\"customerId\":\"OTHER\",\"productTypeId\":\"SCOPE-PRODUCT\",\"productName\":\"test product\",\"quantity\":1,\"unit\":\"kg\"}").build()).build();
                var ownNoOrder = ToolCall.builder().id("own-no-order").function(ToolCall.FunctionCall.builder()
                        .name(aiTool.getToolName()).arguments("{\"customerId\":\"SCOPE-CUSTOMER\",\"productTypeId\":\"SCOPE-PRODUCT\",\"productName\":\"test product\",\"quantity\":1,\"unit\":\"kg\"}").build()).build();
                var mismatch = ToolCall.builder().id("mismatch").function(ToolCall.FunctionCall.builder()
                        .name(aiTool.getToolName()).arguments("{\"salesOrderId\":\"SCOPE-ORDER\",\"customerId\":\"OTHER\",\"productTypeId\":\"SCOPE-PRODUCT\",\"productName\":\"test product\",\"quantity\":1,\"unit\":\"kg\"}").build()).build();
                when(scope.recordAccessForExecution("SCOPE-TEST", 42L, "sales"))
                        .thenReturn(new BusinessRowScope.RecordAccess(List.of(42L), "sales", true));
                long c3Before = count();
                assertThatThrownBy(() -> service.createDeliveryRecord("SCOPE-TEST", noOrderRequest("OTHER"), 42L))
                        .hasMessageContaining("客户不存在或不属于当前组织");
                assertThat(count()).isEqualTo(c3Before);
                assertThat(aiTool.execute(noOrder, context)).contains("客户不存在或不属于当前组织");
                assertThat(count()).isEqualTo(c3Before);
                assertThat(aiTool.execute(ownNoOrder, context)).contains("客户/订单未维护收货地址");
                assertThat(count()).isEqualTo(c3Before);
                service.createDeliveryRecord("SCOPE-TEST", noOrderRequest("SCOPE-CUSTOMER"), 42L);
                assertThat(count()).isEqualTo(c3Before + 1);
                order.setCreatedBy(42L);
                assertThat(aiTool.execute(mismatch, context)).contains("发货客户与订单客户不一致");
                assertThat(count()).isEqualTo(c3Before + 1);
                when(scope.recordAccessForExecution("SCOPE-TEST", 42L, "sales"))
                        .thenReturn(new BusinessRowScope.RecordAccess(null, "sales", true));
                service.createDeliveryRecord("SCOPE-TEST", noOrderRequest("OTHER"), 42L);
                assertThat(count()).isEqualTo(c3Before + 2);
            } finally {
                org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
            }
            // Exercise the controller, JSON binding and exception handler with the route's resource attribute.
            var resolver = mock(DataScopeResolver.class);
            order.setCreatedBy(99L);
            ReflectionTestUtils.setField(service, "dataScopeResolver", resolver);
            doThrow(new com.cretas.aims.exception.BusinessException(403, "outside scope"))
                    .when(resolver).assertCanAccess("SCOPE-TEST", 99L);
            var controller = mock(com.cretas.aims.controller.inventory.SalesController.class, CALLS_REAL_METHODS);
            var mobile = mock(com.cretas.aims.service.MobileService.class);
            var user = new com.cretas.aims.dto.user.UserDTO(); user.setId(42L);
            when(mobile.getUserFromToken(anyString())).thenReturn(user);
            ReflectionTestUtils.setField(controller, "salesService", service);
            ReflectionTestUtils.setField(controller, "mobileService", mobile);
            var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller)
                    .setControllerAdvice(new com.cretas.aims.exception.GlobalExceptionHandler()).build();
            String body = "{\"salesOrderId\":\"SCOPE-ORDER\",\"customerId\":\"SCOPE-CUSTOMER\",\"deliveryDate\":\"2026-01-01\",\"items\":[{\"salesOrderItemId\":123,\"productTypeId\":\"SCOPE-PRODUCT\",\"deliveredQuantity\":1,\"unit\":\"kg\"}]}";
            long httpBefore = count();
            var denied = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/mobile/SCOPE-TEST/sales/deliveries")
                    .header("Authorization", "Bearer test").requestAttr(DataScopeRouteInterceptor.RESOURCE_ATTRIBUTE, "sales_orders")
                    .contentType("application/json").content(body)).andReturn().getResponse();
            var missing = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/mobile/SCOPE-TEST/sales/deliveries")
                    .header("Authorization", "Bearer test").requestAttr(DataScopeRouteInterceptor.RESOURCE_ATTRIBUTE, "sales_orders")
                    .contentType("application/json").content(body.replace("SCOPE-ORDER", "MISSING"))).andReturn().getResponse();
            assertThat(denied.getStatus()).isEqualTo(404);
            assertThat(missing.getStatus()).isEqualTo(denied.getStatus());
            var mapper = new ObjectMapper();
            var deniedBody = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(denied.getContentAsByteArray());
            var missingBody = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(missing.getContentAsByteArray());
            deniedBody.remove("timestamp"); missingBody.remove("timestamp");
            assertThat(missingBody).isEqualTo(deniedBody);
            assertThat(count()).isEqualTo(httpBefore);
            order.setCreatedBy(42L);
            var own = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/mobile/SCOPE-TEST/sales/deliveries")
                    .header("Authorization", "Bearer test").requestAttr(DataScopeRouteInterceptor.RESOURCE_ATTRIBUTE, "sales_orders")
                    .contentType("application/json").content(body)).andReturn().getResponse();
            assertThat(own.getStatus()).isEqualTo(200);
            assertThat(count()).isEqualTo(httpBefore + 1);
            order.setCreatedBy(99L); reset(resolver);
            var all = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/mobile/SCOPE-TEST/sales/deliveries")
                    .header("Authorization", "Bearer test").requestAttr(DataScopeRouteInterceptor.RESOURCE_ATTRIBUTE, "sales_orders")
                    .contentType("application/json").content(body)).andReturn().getResponse();
            assertThat(all.getStatus()).isEqualTo(200);
            assertThat(count()).isEqualTo(httpBefore + 2);
        } finally {
            em.flush();
            em.createNativeQuery("DELETE FROM sales_delivery_items WHERE delivery_record_id IN (SELECT id FROM sales_delivery_records WHERE factory_id='SCOPE-TEST')").executeUpdate();
            em.createNativeQuery("DELETE FROM sales_delivery_records WHERE factory_id='SCOPE-TEST'").executeUpdate();
            em.createNativeQuery("SET REFERENTIAL_INTEGRITY TRUE").executeUpdate();
        }
    }
    private com.cretas.aims.dto.inventory.CreateDeliveryRequest noOrderRequest(String customerId) {
        var request = new com.cretas.aims.dto.inventory.CreateDeliveryRequest();
        request.setCustomerId(customerId);
        request.setDeliveryAddress("test address");
        request.setDeliveryDate(java.time.LocalDate.now());
        var item = new com.cretas.aims.dto.inventory.CreateDeliveryRequest.DeliveryItemDTO();
        item.setProductTypeId("SCOPE-PRODUCT");
        item.setProductName("test product");
        item.setDeliveredQuantity(BigDecimal.ONE);
        item.setUnit("kg");
        request.setItems(List.of(item));
        return request;
    }
    private long count() {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM sales_delivery_records WHERE factory_id='SCOPE-TEST'").getSingleResult()).longValue();
    }
}

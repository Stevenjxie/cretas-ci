package com.cretas.aims.controller;

import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.service.inventory.SalesOrderPrintPayloadService;
import com.cretas.aims.service.inventory.SalesService;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SalesOrderPrintPayloadContractTest {
    private final SalesService sales = mock(SalesService.class);
    private final FactoryRepository factories = mock(FactoryRepository.class);
    private final SalesOrderPrintPayloadService service = new SalesOrderPrintPayloadService(sales, factories);

    @Test
    void printsOnlyOrderFieldsAndMasksBeforeRendering() {
        SalesOrder order = mock(SalesOrder.class);
        SalesOrderItem item = mock(SalesOrderItem.class);
        when(sales.getSalesOrderById("F", "id")).thenReturn(order);
        when(order.getFactoryId()).thenReturn("F");
        when(order.getOrderNumber()).thenReturn("SO-12");
        when(order.getCustomerName()).thenReturn("Customer");
        when(order.getItems()).thenReturn(List.of(item));
        when(order.getTotalAmount()).thenReturn(new BigDecimal("18.00"));
        when(item.getProductName()).thenReturn("Product");
        when(item.getQuantity()).thenReturn(BigDecimal.TWO);
        when(item.getUnitPrice()).thenReturn(BigDecimal.TEN);
        when(item.getLineAmount()).thenReturn(new BigDecimal("18.00"));
        var payload = service.build("F", "id");
        assertEquals("Customer", payload.get("customerName"));
        assertEquals("SO-12", payload.get("orderNumber"));
        var row = (Map<?, ?>) ((List<?>) payload.get("items")).get(0);
        assertEquals("Product", row.get("name"));
        assertEquals("18.00", row.get("subtotal"));
        assertEquals("10", row.get("unitPrice"));
        PriceMaskResolver mask = mock(PriceMaskResolver.class);
        when(mask.shouldMaskPrice("auth", PriceSensitive.SALES)).thenReturn(true);
        new PrintController(mock(RestTemplate.class), "http://localhost", mask)
                .applyPriceMask(payload, "auth", "sales-order", true);
        assertEquals("—", payload.get("totalAmount"));
        assertEquals("—", row.get("unitPrice"));
        assertEquals("—", row.get("subtotal"));
        assertEquals("2", row.get("qty"));
    }

    @Test
    void propagatesRecordDenialAndRefusesEmptyOrders() {
        when(sales.getSalesOrderById("F", "hidden")).thenThrow(new BusinessException(403, "denied"));
        assertThrows(BusinessException.class, () -> service.build("F", "hidden"));
        SalesOrder empty = mock(SalesOrder.class);
        when(sales.getSalesOrderById("F", "empty")).thenReturn(empty);
        when(empty.getFactoryId()).thenReturn("F");
        assertThrows(BusinessException.class, () -> service.build("F", "empty"));
        verifyNoInteractions(factories);
    }
}

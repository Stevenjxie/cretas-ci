package com.cretas.aims.service.inventory;

import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactoryRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

@Service
@RequiredArgsConstructor
public class SalesOrderPrintPayloadService {
    private final SalesService sales;
    private final FactoryRepository factories;

    // Load lazy lines inside the read transaction. Only mutable, maskable values leave it.
    @Transactional(readOnly = true)
    public Map<String, Object> build(String factoryId, String id) {
        SalesOrder order = sales.getSalesOrderById(factoryId, id);
        if (factoryId == null || !factoryId.equals(order.getFactoryId())) {
            throw new BusinessException(403, "无权打印该销售订单");
        }
        if (order.getItems() == null || order.getItems().isEmpty()) {
            throw new BusinessException("销售订单缺少明细，无法打印");
        }
        Map<String, Object> p = new HashMap<>();
        p.put("factoryName", factories.findById(factoryId).map(Factory::getName).orElse(factoryId));
        p.put("orderNumber", Objects.toString(order.getOrderNumber(), id));
        p.put("orderDate", Objects.toString(order.getOrderDate(), "-"));
        p.put("customerName", Objects.toString(order.getCustomerName(), "-"));
        p.put("salesperson", Objects.toString(order.getSalesperson(), "-"));
        p.put("totalAmount", decimal(order.getTotalAmount()));
        p.put("items", order.getItems().stream().map(this::line).toList());
        return p;
    }

    private Map<String, Object> line(SalesOrderItem item) {
        Map<String, Object> row = new HashMap<>();
        row.put("name", Objects.toString(item.getProductName(), "-"));
        row.put("spec", Objects.toString(item.getSpecification(), "-"));
        row.put("qty", decimal(item.getQuantity()));
        row.put("unit", Objects.toString(item.getUnit(), "-"));
        row.put("unitPrice", decimal(item.getUnitPrice()));
        row.put("subtotal", decimal(item.getLineAmount()));
        return row;
    }

    private String decimal(BigDecimal value) {
        return value == null ? "-" : value.toPlainString();
    }
}

package com.cretas.aims.dto.inventory;

import com.cretas.aims.exception.BusinessException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

public final class OrderLineQuantity {
    public static final String ORDER_MINIMUM = "0.01";
    public static final String ORDER_MINIMUM_MESSAGE = "数量不得小于 " + ORDER_MINIMUM;
    public static final String POSITIVE_MESSAGE = "请购行数量必须大于 0";
    private static final BigDecimal ORDER_MINIMUM_VALUE = new BigDecimal(ORDER_MINIMUM);

    private OrderLineQuantity() {}

    public static <T> void requireOrderQuantities(List<T> items, Function<T, BigDecimal> quantity) {
        if (items == null) return;
        for (int index = 0; index < items.size(); index++) {
            T item = items.get(index);
            BigDecimal value = item == null ? null : quantity.apply(item);
            if (value == null || value.compareTo(ORDER_MINIMUM_VALUE) < 0) {
                throw invalidQuantity(index, "items", ORDER_MINIMUM_MESSAGE);
            }
        }
    }

    public static int firstInvalidRequisitionQuantity(List<Map<String, Object>> items) {
        if (items == null) return -1;
        for (int index = 0; index < items.size(); index++) {
            Map<String, Object> item = items.get(index);
            Object quantity = item == null ? null : item.get("quantity");
            if (quantity == null) return index;
            try {
                if (new BigDecimal(quantity.toString()).signum() <= 0) return index;
            } catch (NumberFormatException ignored) {
                return index;
            }
        }
        return -1;
    }

    public static void requireRequisitionQuantities(List<Map<String, Object>> items) {
        int index = firstInvalidRequisitionQuantity(items);
        if (index >= 0) throw invalidQuantity(index, "requestedItems", POSITIVE_MESSAGE);
    }

    private static BusinessException invalidQuantity(int index, String field, String reason) {
        return new BusinessException(400, "第 " + (index + 1) + " 行：" + reason)
                .withHintTarget(field + "[" + index + "].quantity");
    }
}

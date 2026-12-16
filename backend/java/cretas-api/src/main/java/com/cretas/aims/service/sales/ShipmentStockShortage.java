package com.cretas.aims.service.sales;

import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.service.inventory.FgQuantityUnitConverter;
import com.cretas.aims.service.unit.UnitDisplayNames;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collection;
import com.cretas.aims.repository.ProductTypeRepository;

/** Formats stock conflicts with the current shipment's identity and its frozen packaging. */
public final class ShipmentStockShortage {
    private static final int MAX_BATCHES = 3;

    private ShipmentStockShortage() {
    }

    public static String message(String factoryId, ProductTypeRepository products, String key, SalesOrder order, SalesDeliveryRecord delivery,
                                 SalesDeliveryItem item, Collection<String> batchNumbers,
                                 BigDecimal missing, String unit, BigDecimal gramsPerUnit) {
        String orderNumber = order == null ? null : order.getOrderNumber();
        if (absent(orderNumber) && delivery != null) {
            orderNumber = delivery.getOrderNumber();
        }
        String document;
        if (absent(orderNumber)) {
            String deliveryNumber = delivery == null ? null : delivery.getDeliveryNumber();
            document = absent(deliveryNumber) ? ErrorMessages.text("inventory.shipmentMissingDocument")
                    : ErrorMessages.text("inventory.shipmentDeliveryNumber", "deliveryNumber", deliveryNumber);
        } else {
            document = ErrorMessages.text("inventory.shipmentOrderNumber", "orderNumber", orderNumber);
        }
        String product = item.getProductName();
        if (absent(product) || product.trim().equals(item.getProductTypeId())) {
            product = !absent(item.getProductTypeId()) && products != null
                    ? products.findByIdAndFactoryId(item.getProductTypeId(), factoryId)
                            .map(p -> p.getName()).filter(name -> !absent(name)).orElse(null)
                    : null;
            if (absent(product)) product = ErrorMessages.text("inventory.shipmentUnknownProduct");
        }
        var batches = batchNumbers.stream().filter(number -> !absent(number)).distinct().toList();
        String batchList = batches.isEmpty() ? ErrorMessages.text("inventory.shipmentNoEligibleBatch")
                : String.join(ErrorMessages.text("locale.separator"), batches.stream().limit(MAX_BATCHES).toList());
        if (batches.size() > MAX_BATCHES) {
            batchList = ErrorMessages.text("inventory.shipmentMoreBatches", "batches", batchList,
                    "count", String.valueOf(batches.size()));
        }
        return ErrorMessages.text(key, "document", document, "product", product,
                "batches", batchList, "missing", quantity(missing, unit, item, gramsPerUnit));
    }

    private static String quantity(BigDecimal missing, String unit, SalesDeliveryItem item, BigDecimal gramsPerUnit) {
        String nativeLabel = numeric(missing) + (absent(unit)
                ? ErrorMessages.text("inventory.shipmentUnknownUnit") : " " + UnitDisplayNames.display(unit));
        String carton = item.getPackagingUnit();
        String baseUnit = item.getPackagingBaseUnit();
        BigDecimal factor = item.getPackagingFactor();
        if (!"箱".equals(UnitContractServiceImpl.crossLanguageCode(carton))
                || !FgQuantityUnitConverter.hasPackagingSpec(carton, baseUnit, factor)) {
            return nativeLabel;
        }
        BigDecimal cartons = FgQuantityUnitConverter.convertWithPackaging(
                missing, unit, carton, gramsPerUnit, carton, baseUnit, factor, carton, baseUnit, factor);
        BigDecimal kilograms = FgQuantityUnitConverter.convertWithPackaging(
                missing, unit, "kg", gramsPerUnit, carton, baseUnit, factor, null, null, null);
        if (cartons == null || kilograms == null) {
            return nativeLabel;
        }
        String packageLabel = numeric(cartons) + " " + UnitDisplayNames.display(carton);
        String massLabel = numeric(kilograms) + "kg";
        String canonicalUnit = UnitContractServiceImpl.crossLanguageCode(unit);
        if ("箱".equals(canonicalUnit) || "kg".equals(canonicalUnit)) {
            return packageLabel + " / " + massLabel;
        }
        return nativeLabel + " / " + packageLabel + " / " + massLabel;
    }

    private static String numeric(BigDecimal value) {
        // Bound repeating fractional conversions without rounding a positive shortage down to zero.
        BigDecimal rounded = value.setScale(Math.min(value.scale(), 8), RoundingMode.HALF_UP);
        return (rounded.signum() == 0 ? value : rounded).stripTrailingZeros().toPlainString();
    }

    private static boolean absent(String value) {
        return value == null || value.isBlank();
    }
}

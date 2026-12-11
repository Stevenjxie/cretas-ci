package com.cretas.aims.service.inventory;

import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.lineage.BatchLineageEdge;
import com.cretas.aims.repository.lineage.BatchLineageEdgeRepository;
import com.cretas.aims.service.unit.UnitContractService;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;

import static com.cretas.aims.service.lineage.LineageEdgeRecorder.EDGE_FINISHED_TO_SHIPMENT;
import static com.cretas.aims.service.lineage.LineageEdgeRecorder.NODE_FINISHED_BATCH;
import static com.cretas.aims.service.lineage.LineageEdgeRecorder.NODE_SHIPMENT_RECORD;

/** A shipped package is convertible only using the corresponding delivery line's snapshot. */
public final class ShipmentStockUnitConversion {
    private ShipmentStockUnitConversion() { }

    public static BigDecimal factor(String factoryId, UnitContractService units, SalesDeliveryItem line,
                                    String quantityUnit, String stockUnit) {
        String base = canonical(factoryId, units, stockUnit);
        String from = canonical(factoryId, units, quantityUnit);
        if (base == null || from == null) return null;
        if (base.equals(from)) return BigDecimal.ONE;
        if (!from.equals(canonical(factoryId, units, line.getPackagingUnit()))
                || !from.equals(canonical(factoryId, units, line.getUnit()))
                || !base.equals(canonical(factoryId, units, line.getPackagingBaseUnit()))) return null;
        BigDecimal factor = line.getPackagingFactor();
        return factor != null && factor.signum() > 0 ? factor : null;
    }

    public static BigDecimal salesQuantityPerStockUnit(BigDecimal allocated, BigDecimal shippedStock) {
        return allocated.divide(shippedStock, MathContext.DECIMAL128);
    }

    public static boolean hasOtherShippedBatch(String factoryId, BatchLineageEdgeRepository lineage,
                                               SalesDeliveryItem line, String batchId) {
        return lineage.findByFactoryIdAndTargetIdAndTargetType(factoryId, line.getDeliveryRecordId(), NODE_SHIPMENT_RECORD)
                .stream().anyMatch(edge -> isShipmentDeduction(edge, line) && !batchId.equals(edge.getSourceId()));
    }

    public static BigDecimal shippedStockQuantity(String factoryId, UnitContractService units,
            BatchLineageEdgeRepository lineage, SalesDeliveryItem line, String batchId, String stockUnit,
            BigDecimal allocated, BigDecimal factor) {
        if (allocated == null || factor == null || lineage == null) return null;
        var actual = lineage.findMatchingEdges(factoryId, EDGE_FINISHED_TO_SHIPMENT, NODE_FINISHED_BATCH,
                        batchId, NODE_SHIPMENT_RECORD, line.getDeliveryRecordId()).stream()
                .filter(edge -> isShipmentDeduction(edge, line))
                .toList();
        BigDecimal quantity;
        if (actual.isEmpty()) {
            quantity = allocated.multiply(factor).setScale(4, RoundingMode.HALF_UP);
        } else {
            var edge = actual.getFirst();
            String canonicalStock = canonical(factoryId, units, stockUnit);
            if (actual.size() != 1 || canonicalStock == null
                    || !canonicalStock.equals(canonical(factoryId, units, edge.getUnit()))) return null;
            quantity = edge.getQuantityUsed();
        }
        return quantity != null && quantity.signum() > 0 ? quantity : null;
    }

    private static boolean isShipmentDeduction(BatchLineageEdge edge, SalesDeliveryItem line) {
        return EDGE_FINISHED_TO_SHIPMENT.equals(edge.getEdgeType()) && NODE_FINISHED_BATCH.equals(edge.getSourceType())
                && edge.getDeletedAt() == null && edge.getMeta() != null
                && "SALES_DELIVERY_RECORD".equals(edge.getMeta().get("shipmentCarrier"))
                && "SALES_DELIVERY_SHIPMENT".equals(edge.getMeta().get("origin"))
                && line.getId().toString().equals(String.valueOf(edge.getMeta().get("deliveryItemId")));
    }

    private static String canonical(String factoryId, UnitContractService units, String unit) {
        if (unit == null || unit.isBlank()) return null;
        String code = units == null ? unit : units.storageUnit(factoryId, unit);
        return code != null && !code.isBlank() ? code : null;
    }
}

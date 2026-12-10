package com.cretas.aims.service.inventory.impl;

import com.cretas.aims.dto.inventory.InventoryLedgerLineDTO.WarehouseStock;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.repository.FactoryFeatureConfigRepository;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;

@Component
@RequiredArgsConstructor
class WarehouseLedgerStockPolicy {
    private static final int DEFAULT_STALE_DAYS = 90;
    private final EntityManager em;
    private final FactoryFeatureConfigRepository factoryConfig;

    StockRead load(String factoryId, String warehouseId) {
        LocalDate today = LocalDate.now();
        int staleDays = factoryConfig.findByFactoryIdAndModuleIdAndDeletedAtIsNull(factoryId, "inventory")
                .map(row -> row.getConfig().get("warehouseStaleDays"))
                .map(WarehouseLedgerStockPolicy::parseDays)
                .orElse(DEFAULT_STALE_DAYS);

        var available = quantities("""
                SELECT b.materialTypeId, SUM(b.receiptQuantity - b.usedQuantity - b.reservedQuantity)
                FROM MaterialBatch b
                WHERE b.factoryId = :factoryId AND b.warehouseId = :warehouseId AND b.deletedAt IS NULL
                  AND b.status = 'AVAILABLE' AND (b.expireDate IS NULL OR b.expireDate >= CURRENT_DATE)
                  AND b.receiptQuantity > b.usedQuantity + b.reservedQuantity
                GROUP BY b.materialTypeId
                """, factoryId, warehouseId);
        var inTransit = quantities("""
                SELECT i.materialTypeId, SUM(i.quantity - COALESCE(i.receivedQuantity, 0))
                FROM InternalTransferItem i JOIN i.transfer t
                WHERE t.targetFactoryId = :factoryId AND t.targetWarehouseId = :warehouseId
                  AND t.status IN ('SHIPPED', 'RECEIVED') AND i.deletedAt IS NULL AND t.deletedAt IS NULL
                  AND i.itemType IN ('RAW_MATERIAL', 'PACKAGING_MATERIAL')
                  AND i.quantity > COALESCE(i.receivedQuantity, 0)
                GROUP BY i.materialTypeId
                """, factoryId, warehouseId);
        Map<String, LocalDate> lastOutbound = new HashMap<>();
        readLatestOutbound("""
                SELECT b.materialTypeId, MAX(COALESCE(c.consumedAt, c.consumptionTime))
                FROM MaterialConsumption c, MaterialBatch b
                WHERE c.factoryId = :factoryId AND b.factoryId = c.factoryId AND b.id = c.batchId
                  AND b.warehouseId = :warehouseId AND c.deletedAt IS NULL
                  AND c.quantity > 0 AND (c.sourceType IS NULL OR c.sourceType <> 'TRANSFER_IN')
                  AND COALESCE(c.consumedAt, c.consumptionTime) < :tomorrow
                GROUP BY b.materialTypeId
                """, factoryId, warehouseId, today, lastOutbound);
        readLatestOutbound("""
                SELECT i.materialTypeId, MAX(m.createdAt)
                FROM WarehouseTransferMovement m, InternalTransferItem i, InternalTransfer t, MaterialBatch b
                WHERE m.factoryId = :factoryId AND b.factoryId = m.factoryId AND b.id = m.sourceBatchId
                  AND b.warehouseId = :warehouseId AND m.kind = 'DISPATCH' AND m.quantity > 0
                  AND m.transferItemId = i.id AND m.transferId = t.id AND i.transferId = t.id
                  AND t.sourceFactoryId = m.factoryId AND t.status IN ('SHIPPED', 'RECEIVED', 'CONFIRMED')
                  AND m.deletedAt IS NULL AND i.deletedAt IS NULL AND t.deletedAt IS NULL
                  AND m.createdAt < :tomorrow
                GROUP BY i.materialTypeId
                """, factoryId, warehouseId, today, lastOutbound);

        return new StockRead(today, staleDays, available, inTransit, lastOutbound);
    }

    private Map<String, BigDecimal> quantities(String hql, String factoryId, String warehouseId) {
        Map<String, BigDecimal> quantities = new HashMap<>();
        for (Object[] row : em.createQuery(hql, Object[].class).setParameter("factoryId", factoryId)
                .setParameter("warehouseId", warehouseId).getResultList()) {
            quantities.put((String) row[0], (BigDecimal) row[1]);
        }
        return quantities;
    }

    private void readLatestOutbound(String hql, String factoryId, String warehouseId, LocalDate today,
                                    Map<String, LocalDate> dates) {
        for (Object[] row : em.createQuery(hql, Object[].class).setParameter("factoryId", factoryId)
                .setParameter("warehouseId", warehouseId).setParameter("tomorrow", today.plusDays(1).atStartOfDay())
                .getResultList()) {
            LocalDate date = ((LocalDateTime) row[1]).toLocalDate();
            dates.merge((String) row[0], date, (first, second) -> first.isAfter(second) ? first : second);
        }
    }

    private static int parseDays(Object value) {
        try {
            int days = Integer.parseInt(value.toString());
            return days > 0 ? days : DEFAULT_STALE_DAYS;
        } catch (NumberFormatException ignored) {
            return DEFAULT_STALE_DAYS;
        }
    }

    record StockRead(LocalDate today, int staleDays, Map<String, BigDecimal> available,
                     Map<String, BigDecimal> inTransit, Map<String, LocalDate> lastOutbound) {
        WarehouseStock forMaterial(RawMaterialType material) {
            String id = material.getId();
            BigDecimal availableQty = available.getOrDefault(id, BigDecimal.ZERO);
            BigDecimal inTransitQty = inTransit.getOrDefault(id, BigDecimal.ZERO);
            LocalDate last = lastOutbound.get(id);
            Boolean stale = availableQty.signum() <= 0 ? Boolean.FALSE
                    : last == null ? null : Boolean.valueOf(ChronoUnit.DAYS.between(last, today) >= staleDays);
            BigDecimal safety = material.getMinStock();
            BigDecimal suggestion = safety == null ? null
                    : safety.subtract(availableQty.add(inTransitQty)).max(BigDecimal.ZERO);
            return new WarehouseStock(staleDays, last, stale, availableQty, inTransitQty, safety, suggestion);
        }
    }
}

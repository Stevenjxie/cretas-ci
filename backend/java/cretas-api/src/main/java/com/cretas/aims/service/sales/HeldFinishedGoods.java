package com.cretas.aims.service.sales;

import com.cretas.aims.entity.enums.CustomerStockFulfillmentMode;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.inventory.FgReservationLedgerService;
import com.cretas.aims.service.unit.UnitDisplayNames;

import java.util.ArrayList;
import java.util.List;
import com.cretas.aims.dto.inventory.HeldBatchNotice;

/** Read-only shortage explanation. Held quantities are physical balances in batch units, never picks. */
public final class HeldFinishedGoods {
    private HeldFinishedGoods() {}

    private static final List<String> STATUSES = List.of(FinishedGoodsBatch.Status.PENDING_INSPECTION,
            FinishedGoodsBatch.Status.FROZEN, FinishedGoodsBatch.Status.DEFECTIVE);

    public static boolean isHeld(FinishedGoodsBatch batch) {
        return batch != null && batch.getStatus() != null && STATUSES.contains(batch.getStatus());
    }

    public static HeldBatchNotice notice(FinishedGoodsBatch batch) {
        return new HeldBatchNotice(batch.getId(), batch.getBatchNumber(), batch.getStatus(),
                batch.physicalBalance(), batch.getUnit(), describe(batch), null);
    }

    public static String text(List<HeldBatchNotice> notices) {
        return notices.stream().map(HeldBatchNotice::reason).collect(java.util.stream.Collectors.joining(" "));
    }

    public static List<HeldBatchNotice> explain(FinishedGoodsBatchRepository batches, WarehouseResolver warehouses,
                                 FgReservationLedgerService ledger, String factoryId, SalesOrder order,
                                 String productTypeId, String sourceCode) {
        var scope = warehouses.salesShipmentWarehouseIds(factoryId, sourceCode);
        if (scope.isEmpty()) return List.of();
        var reasons = new ArrayList<HeldBatchNotice>();
        for (String status : STATUSES) {
            for (var batch : batches.findByFactoryIdAndProductTypeIdAndStatus(factoryId, productTypeId, status)) {
                if (batch.getWarehouseId() == null || !scope.contains(batch.getWarehouseId())
                        || batch.physicalBalance().signum() <= 0) continue;
                boolean prestocked = SalesFinishedGoodsOwnershipGuard.requiresCustomerOwnedStock(order)
                        && order.getCustomerStockFulfillmentMode() == CustomerStockFulfillmentMode.PRESTOCKED;
                boolean reserved = prestocked && ledger.getActiveReservedForOrderAndBatch(
                        order.getId(), batch.getId()).signum() > 0;
                try {
                    SalesFinishedGoodsOwnershipGuard.assertBatchAllowed(order, batch, reserved, "finishedGoodsBatchId");
                } catch (BusinessException outsideOrder) {
                    continue;
                }
                reasons.add(notice(batch));
            }
        }
        return List.copyOf(reasons);
    }

    public static String label(FinishedGoodsBatch batch) {
        String unit = batch.getUnit();
        if (unit == null || unit.isBlank()) unit = ErrorMessages.text("inventory.shipmentUnknownUnit");
        else if ("zh-CN".equals(RequestLocaleContext.currentLanguage())) unit = UnitDisplayNames.display(unit);
        return ErrorMessages.text("inventory.heldBatch", "batch", batch.getBatchNumber(),
                "qty", batch.physicalBalance().stripTrailingZeros().toPlainString(), "unit", unit);
    }

    public static String describe(FinishedGoodsBatch batch) {
        String key = switch (batch.getStatus()) {
            case FinishedGoodsBatch.Status.PENDING_INSPECTION -> "inventory.heldPending";
            case FinishedGoodsBatch.Status.FROZEN -> "inventory.heldFrozen";
            case FinishedGoodsBatch.Status.DEFECTIVE -> "inventory.heldQuarantine";
            default -> throw new IllegalArgumentException("Unexpected held status");
        };
        return ErrorMessages.text(key, "stock", label(batch));
    }

    /** Preserve the existing saleability refusal, including its semantic code and navigation metadata. */
    public static void assertSaleable(FinishedGoodsBatch batch, String target) {
        try {
            FinishedGoodsBatchSaleabilityGuard.assertSaleable(batch, target);
        } catch (BusinessException refusal) {
            if (batch.getStatus() == null || !STATUSES.contains(batch.getStatus())) throw refusal;
            var result = new BusinessException(refusal.getCode(), describe(batch))
                    .withCode(refusal.getErrorCode()).withSeverity(refusal.getSeverity())
                    .withHint(ErrorMessages.text("inventory.shipmentHeldBatchesSkippedHint")).withHintTarget(target);
            refusal.getDiagnoses().forEach(result::withDiagnosis);
            throw result.withHeldBatches(List.of(notice(batch)));
        }
    }
}

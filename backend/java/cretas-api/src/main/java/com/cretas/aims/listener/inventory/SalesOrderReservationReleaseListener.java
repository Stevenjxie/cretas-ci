package com.cretas.aims.listener.inventory;

import com.cretas.aims.event.SalesOrderCancelledEvent;
import com.cretas.aims.service.asyncops.AsyncTaskFailureLedger;
import com.cretas.aims.service.inventory.FgReservationLedgerService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * SO 取消 → 释放该 SO 的全部成品预留台账 (根治"取消不释放预留 → 永久孤儿")。
 *
 * <p>2026-07-06: 旧 {@code cancelOrder} 只翻订单状态 + 作废凭证, 从不释放
 * {@code finished_goods_batches.reserved_quantity} 里该 SO 占用的预留 → 预留成为孤儿,
 * 永久压低 available (F006 的 76 即此类残留)。本 listener 在取消事务<b>提交后</b>
 * (AFTER_COMMIT) 在异步线程的独立事务中释放该 SO 的全部 ACTIVE 台账行,
 * 并相应削减各批次 reserved。
 *
 * <p>与 {@code SalesOrderVoucherListener.onSalesOrderCancelled} 同 event、同 AFTER_COMMIT /
 * 异步模式, 但独立 bean —— 预留释放失败绝不影响凭证作废, 反之亦然。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SalesOrderReservationReleaseListener {

    private final FgReservationLedgerService reservationLedgerService;
    private final AsyncTaskFailureLedger asyncTaskFailureLedger;

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onSalesOrderCancelled(SalesOrderCancelledEvent event) {
        try {
            java.math.BigDecimal released =
                    reservationLedgerService.releaseAllForOrder(event.getFactoryId(), event.getSalesOrderId());
            if (released != null && released.signum() > 0) {
                log.info("✅ SO {} 取消 → 释放成品预留 {}", event.getSalesOrderId(), released);
            } else {
                log.debug("SO {} 取消, 无 ACTIVE 成品预留需释放", event.getSalesOrderId());
            }
        } catch (Exception e) {
            // 清扫事务已经回滚，失败台账独立提交。
            log.error("SO {} 取消 → 释放预留失败: {}", event.getSalesOrderId(), e.getMessage(), e);
            asyncTaskFailureLedger.record(
                    SalesOrderReservationReleaseListener.class.getName() + ".onSalesOrderCancelled",
                    event.getFactoryId(), event.getSalesOrderId(), e,
                    "订单已取消，成品预留仍待释放。可重试 POST /api/mobile/{factoryId}/async-failures/"
                            + "sales-order-reservation-release/{salesOrderId}/retry；确认释放后标记本条已处理。");
        }
    }
}

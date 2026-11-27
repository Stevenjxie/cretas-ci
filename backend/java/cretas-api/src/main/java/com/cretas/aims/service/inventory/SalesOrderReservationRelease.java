package com.cretas.aims.service.inventory;

import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.service.asyncops.AsyncTaskFailureLedger;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

/** Shared release and failure tracking for cancellation events, retries and reconciliation. */
@Slf4j
@Service
@RequiredArgsConstructor
public class SalesOrderReservationRelease {

    private static final int MAX_ATTEMPTS = 3;
    // Keep the original signature so existing OPEN rows can be resolved by a retry.
    private static final String METHOD = "com.cretas.aims.listener.inventory."
            + "SalesOrderReservationReleaseListener.onSalesOrderCancelled";
    private static final String RETRY_HINT = "订单已取消，成品预留仍待释放。可重试 POST "
            + "/api/mobile/{factoryId}/async-failures/sales-order-reservation-release/{salesOrderId}/retry";

    private final FgReservationLedgerService reservations;
    private final AsyncTaskFailureLedger failures;

    public BigDecimal release(String factoryId, String orderId) {
        BigDecimal released = reservations.releaseAllForOrder(factoryId, orderId);
        resolveFailure(factoryId, orderId);
        return released;
    }

    public void releaseAfterCancellation(String factoryId, String orderId) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                reservations.releaseAfterCancellation(factoryId, orderId);
                resolveFailure(factoryId, orderId);
                return;
            } catch (BusinessException failure) {
                if (attempt == MAX_ATTEMPTS
                        || !FinishedGoodsReservationLock.CODE_BUSY.equals(failure.getErrorCode())) {
                    throw failure;
                }
                log.debug("订单预留释放等锁超时，准备重试: SO={}, attempt={}", orderId, attempt);
            }
        }
    }

    private void resolveFailure(String factoryId, String orderId) {
        // Stock has committed. A bookkeeping error should not undo recovery or be recorded as a stock failure.
        try {
            failures.resolveOpenForBusiness(METHOD, factoryId, orderId,
                    "system", "已确认取消订单无待释放预留");
        } catch (Exception failure) {
            log.error("成品预留已处理，关闭异步失败记录失败 factory={} order={}", factoryId, orderId, failure);
        }
    }

    public void recordFailure(String factoryId, String orderId, Exception failure) {
        log.error("取消订单预留释放失败 factory={} order={}", factoryId, orderId, failure);
        try {
            failures.record(METHOD, factoryId, orderId, failure, RETRY_HINT);
        } catch (Exception ledgerFailure) {
            log.error("ASYNC_FAILURE_LEDGER_WRITE_FAILED method={} factory={} businessKey={}",
                    METHOD, factoryId, orderId, ledgerFailure);
        }
    }
}

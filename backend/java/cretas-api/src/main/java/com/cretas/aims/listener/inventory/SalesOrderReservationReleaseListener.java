package com.cretas.aims.listener.inventory;

import com.cretas.aims.event.SalesOrderCancelledEvent;
import com.cretas.aims.service.inventory.SalesOrderReservationRelease;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** Enqueues reservation release only once the cancellation commits. */
@Component
public class SalesOrderReservationReleaseListener {

    private final SalesOrderReservationRelease release;
    private final Executor executor;

    public SalesOrderReservationReleaseListener(SalesOrderReservationRelease release,
                                                @Qualifier("taskExecutor") Executor executor) {
        this.release = release;
        this.executor = executor;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onSalesOrderCancelled(SalesOrderCancelledEvent event) {
        submitRelease(event.getFactoryId(), event.getSalesOrderId());
    }

    public boolean submitRelease(String factoryId, String orderId) {
        try {
            executor.execute(() -> {
                try {
                    release.releaseAfterCancellation(factoryId, orderId);
                } catch (Exception failure) {
                    release.recordFailure(factoryId, orderId, failure);
                }
            });
            return true;
        } catch (RejectedExecutionException failure) {
            // Submission happens after commit. Record in a new transaction on the caller's thread.
            release.recordFailure(factoryId, orderId, failure);
            return false;
        }
    }
}

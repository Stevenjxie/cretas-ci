package com.cretas.aims.scheduler;

import com.cretas.aims.service.inventory.SalesOrderReservationRelease;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

@Slf4j
@Component
@RequiredArgsConstructor
public class SalesOrderReservationSweepScheduler {

    private final JdbcTemplate jdbc;
    private final SalesOrderReservationRelease release;

    @Value("${cretas.inventory.reservation-sweep.grace-minutes:10}")
    private int graceMinutes;

    @Scheduled(cron = "${cretas.inventory.reservation-sweep.cron:0 */2 * * * ?}")
    @SchedulerLock(name = "SalesOrderReservationSweepScheduler.sweep",
            lockAtMostFor = "PT1H", lockAtLeastFor = "PT1M")
    public void scheduledSweep() {
        // Cancellation updates updated_at in the same write. Any later edit only delays eligibility.
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(Math.max(0, graceMinutes));
        int released = 0;
        int orderFailures = 0;
        int scanFailures = 0;
        try {
            // Include inactive factories, which can still have stock reservations.
            for (String factoryId : jdbc.queryForList("SELECT id FROM factories ORDER BY id", String.class)) {
                try {
                    for (String orderId : jdbc.queryForList("""
                            SELECT o.id FROM sales_orders o
                            WHERE o.factory_id = ? AND o.status = 'CANCELLED'
                              AND o.deleted_at IS NULL AND o.updated_at < ?
                              AND EXISTS (
                                  SELECT 1 FROM fg_reservation_ledger l
                                  WHERE l.factory_id = o.factory_id AND l.sales_order_id = o.id
                                    AND l.status = 'ACTIVE' AND l.deleted_at IS NULL
                              )
                            """, String.class, factoryId, cutoff)) {
                        try {
                            if (release.release(factoryId, orderId).signum() > 0) {
                                released++;
                            }
                        } catch (Exception failure) {
                            orderFailures++;
                            release.recordFailure(factoryId, orderId, failure);
                        }
                    }
                } catch (Exception failure) {
                    scanFailures++;
                    log.error("取消订单预留对账无法扫描工厂 factory={}", factoryId, failure);
                }
            }
        } catch (Exception failure) {
            scanFailures++;
            log.error("取消订单预留对账无法读取工厂列表", failure);
        } finally {
            log.info("SALES_ORDER_RESERVATION_SWEEP released={} orderFailures={} scanFailures={}",
                    released, orderFailures, scanFailures);
        }
    }
}

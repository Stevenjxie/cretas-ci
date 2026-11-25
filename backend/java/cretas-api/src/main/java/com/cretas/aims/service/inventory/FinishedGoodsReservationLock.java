package com.cretas.aims.service.inventory;

import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;

/**
 * Coordinates inventory reservation with transactions that acquire batches in
 * their business order (including transactions interleaving raw and WIP rows).
 * Take this before the order, delivery, plan or inventory locks. Reservations
 * still serialize against one another on the exact ordered candidate rows.
 *
 * <p>Every wait is bounded. The bound only covers these advisory locks: the
 * caller's own {@code lock_timeout} is put back once they are held, so later row
 * locks behave as before. A timeout aborts the PostgreSQL transaction and marks the
 * Spring transaction rollback-only, hence nothing the caller wrote can commit.
 */
@Component
@RequiredArgsConstructor
public class FinishedGoodsReservationLock {
    private static final String GROUP = "fg-reservation:group";
    private static final String FACTORY_PREFIX = "fg-reservation:factory:";
    private static final String LOCK_NOT_AVAILABLE = "55P03";
    public static final String CODE_BUSY = "INVENTORY_OPERATION_BUSY";

    private final JdbcTemplate jdbc;

    @Value("${cretas.sales.cross-factory.enabled:false}")
    private boolean crossFactoryEnabled;

    /** Someone is waiting for the answer: give up early and ask them to retry. */
    @Value("${cretas.inventory.reservation-lock.write-timeout:15s}")
    private Duration writeTimeout = Duration.ofSeconds(15);

    /** Event-driven work has no user to retry it, so it waits much longer before its failure is recorded. */
    @Value("${cretas.inventory.reservation-lock.background-timeout:120s}")
    private Duration backgroundTimeout = Duration.ofSeconds(120);

    @PostConstruct
    void requireBoundedWaits() {
        // PostgreSQL reads lock_timeout = 0 as "wait forever".
        if (writeTimeout.toMillis() <= 0 || backgroundTimeout.toMillis() <= 0) {
            throw new IllegalStateException("cretas.inventory.reservation-lock timeouts must be positive");
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void beforeReservation(String factoryId) {
        // Group-pool reservations can touch any factory. The exclusive group
        // lock also coordinates with physical writes in other JVMs.
        acquire(factoryId, crossFactoryEnabled, true, backgroundTimeout);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void beforeMultiBatchWrite(String factoryId) {
        acquire(factoryId, false, false, writeTimeout);
    }

    /** Same exclusive admission for work that runs after the user's transaction has committed. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void beforeBackgroundMultiBatchWrite(String factoryId) {
        acquire(factoryId, false, false, backgroundTimeout);
    }

    private void acquire(String factoryId, boolean groupExclusive, boolean factoryShared, Duration timeout) {
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            if ("H2".equals(connection.getMetaData().getDatabaseProductName())) {
                // Embedded JPA test contexts have no PostgreSQL advisory locks.
                return null;
            }
            String callerTimeout = lockTimeout(connection);
            long deadline = System.nanoTime() + timeout.toNanos();
            try {
                lock(connection, GROUP, !groupExclusive, deadline);
                if (!groupExclusive) {
                    lock(connection, FACTORY_PREFIX + factoryId, factoryShared, deadline);
                }
            } catch (SQLException failure) {
                if (LOCK_NOT_AVAILABLE.equals(failure.getSQLState())) {
                    throw new BusinessException(409, ErrorMessages.text("inventory.operationBusy"), failure)
                            .withCode(CODE_BUSY)
                            .withHint(ErrorMessages.text("inventory.operationBusyHint"));
                }
                throw failure;
            }
            setLocalLockTimeout(connection, callerTimeout);
            return null;
        });
    }

    private void lock(Connection connection, String key, boolean shared, long deadline) throws SQLException {
        // Both locks share one budget; never 0, which would mean no limit.
        long remaining = Math.max(1, Duration.ofNanos(deadline - System.nanoTime()).toMillis());
        setLocalLockTimeout(connection, remaining + "ms");
        String sql = shared
                ? "SELECT pg_advisory_xact_lock_shared(hashtextextended(?, 0))"
                : "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))";
        try (var statement = connection.prepareStatement(sql)) {
            statement.setString(1, key);
            statement.execute();
        }
    }

    private String lockTimeout(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
             var result = statement.executeQuery("SHOW lock_timeout")) {
            result.next();
            return result.getString(1);
        }
    }

    private void setLocalLockTimeout(Connection connection, String value) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT set_config('lock_timeout', ?, true)")) {
            statement.setString(1, value);
            statement.execute();
        }
    }
}

package com.cretas.aims.service.inventory.impl;

import com.cretas.aims.entity.enums.ReturnType;
import com.cretas.aims.entity.inventory.ReturnOrder;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class ReturnOrderNumberPostgresContractTest {
    @Test
    void retryKeepsThePostgresTransactionUsableAfterAConcurrentNumberCollision() throws Exception {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        String user = System.getenv("CRETAS_WORKFLOW_PG_USER");
        String password = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
        String schema = "return_number_" + UUID.randomUUID().toString().replace("-", "");
        String prefix = "RT-SAL-20260101-";
        try (Connection first = DriverManager.getConnection(url, user, password)) {
            try (var statement = first.createStatement()) {
                statement.execute("CREATE SCHEMA " + schema);
            }
            first.setSchema(schema);
            try {
                createReturnTable(first);
                first.setAutoCommit(false);
                String firstId = ReturnOrderDraftWriter.insert(first, draft(), prefix);
                assertThat(numberFor(first, firstId)).isEqualTo(prefix + "0001");

                AtomicInteger secondPid = new AtomicInteger();
                CountDownLatch secondConnected = new CountDownLatch(1);
                ExecutorService executor = Executors.newSingleThreadExecutor();
                try {
                    var second = executor.submit(() -> {
                        try (Connection connection = DriverManager.getConnection(url, user, password)) {
                            connection.setSchema(schema);
                            connection.setAutoCommit(false);
                            secondPid.set(backendPid(connection));
                            secondConnected.countDown();
                            String id = ReturnOrderDraftWriter.insert(connection, draft(), prefix);
                            String number = numberFor(connection, id);
                            connection.commit();
                            return number;
                        }
                    });
                    assertThat(secondConnected.await(10, TimeUnit.SECONDS)).isTrue();
                    assertThat(waitForNumberLock(first, secondPid.get())).isTrue();
                    first.commit();
                    assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(prefix + "0002");
                } finally {
                    first.rollback();
                    executor.shutdownNow();
                    assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
                }

                try (var update = first.prepareStatement("UPDATE return_orders SET deleted_at = current_timestamp"
                        + " WHERE factory_id = ? AND return_number = ?")) {
                    update.setString(1, "TEST-FACTORY");
                    update.setString(2, prefix + "0002");
                    assertThat(update.executeUpdate()).isEqualTo(1);
                }
                assertThat(numberFor(first, ReturnOrderDraftWriter.insert(first, draft(), prefix)))
                        .isEqualTo(prefix + "0003");
                ReturnOrder otherFactory = draft();
                otherFactory.setFactoryId("SECOND-FACTORY");
                assertThat(numberFor(first, ReturnOrderDraftWriter.insert(first, otherFactory, prefix)))
                        .isEqualTo(prefix + "0001");
                first.commit();
            } finally {
                first.setAutoCommit(true);
                try (var statement = first.createStatement()) {
                    statement.execute("DROP SCHEMA " + schema + " CASCADE");
                }
            }
        }
    }

    private static ReturnOrder draft() {
        ReturnOrder draft = new ReturnOrder();
        draft.setFactoryId("TEST-FACTORY");
        draft.setReturnType(ReturnType.SALES_RETURN);
        draft.setCounterpartyId("TEST-CUSTOMER");
        draft.setReturnDate(LocalDate.of(2026, 1, 1));
        draft.setCreatedBy(1L);
        return draft;
    }

    private static void createReturnTable(Connection connection) throws Exception {
        try (var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE return_orders (id varchar(191) PRIMARY KEY, factory_id varchar(191) NOT NULL,
                        return_number varchar(50) NOT NULL, return_type varchar(32), status varchar(32),
                        counterparty_id varchar(191), source_order_id varchar(191), return_date date,
                        reason text, remark text, with_goods boolean, created_by bigint, total_amount numeric,
                        tax_amount numeric, vflag varchar(20), version bigint, created_at timestamp,
                        updated_at timestamp, deleted_at timestamp)
                    """);
            String migration = new ClassPathResource("db/flyway/V20261130_20__return_order_number_unique.sql")
                    .getContentAsString(StandardCharsets.UTF_8);
            statement.execute(migration);
        }
    }

    private static String numberFor(Connection connection, String id) throws SQLException {
        try (var query = connection.prepareStatement("SELECT return_number FROM return_orders WHERE id = ?")) {
            query.setString(1, id);
            try (var results = query.executeQuery()) {
                assertThat(results.next()).isTrue();
                return results.getString(1);
            }
        }
    }

    private static int backendPid(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); var row = statement.executeQuery("SELECT pg_backend_pid()")) {
            row.next();
            return row.getInt(1);
        }
    }

    private static boolean waitForNumberLock(Connection first, int secondPid) throws Exception {
        try (var query = first.prepareStatement("SELECT pg_backend_pid() = ANY(pg_blocking_pids(?))")) {
            query.setInt(1, secondPid);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            do {
                try (var blocked = query.executeQuery()) {
                    if (blocked.next() && blocked.getBoolean(1)) {
                        return true;
                    }
                }
                Thread.sleep(25);
            } while (System.nanoTime() < deadline);
            return false;
        }
    }
}

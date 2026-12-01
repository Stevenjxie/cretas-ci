package com.cretas.aims.service.inventory.impl;

import com.cretas.aims.entity.inventory.ReturnOrder;
import com.cretas.aims.exception.BusinessException;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.UUID;

final class ReturnOrderDraftWriter {
    private static final int MAX_ATTEMPTS = 8;
    private static final String UNIQUE_VIOLATION = "23505";

    private ReturnOrderDraftWriter() {
    }

    static String insert(Connection connection, ReturnOrder order, String prefix) throws SQLException {
        String id = order.getId() != null ? order.getId() : UUID.randomUUID().toString();
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            long sequence = findLastSequence(connection, order.getFactoryId(), prefix) + 1;
            String number = prefix + String.format(Locale.ROOT, "%04d", sequence);
            var savepoint = connection.setSavepoint();
            try {
                insertDraft(connection, order, id, number);
                connection.releaseSavepoint(savepoint);
                return id;
            } catch (SQLException failure) {
                connection.rollback(savepoint);
                connection.releaseSavepoint(savepoint);
                // A different integrity error (including a deterministic id collision) still
                // belongs to the owning business transaction and must keep its original cause.
                if (!UNIQUE_VIOLATION.equals(failure.getSQLState())
                        || !numberExists(connection, order.getFactoryId(), number)
                        || idExists(connection, order.getFactoryId(), id)) {
                    throw failure;
                }
            }
        }
        throw new BusinessException(409, "退货单编号正在分配，请重试").withCode("RETURN_ORDER_NUMBER_BUSY");
    }

    private static long findLastSequence(Connection connection, String factoryId, String prefix) throws SQLException {
        // Include soft-deleted and legacy rows. The unique key protects their numbers too.
        String sql = "SELECT return_number FROM return_orders WHERE factory_id = ? AND return_number LIKE ?";
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, factoryId);
            query.setString(2, prefix + "%");
            try (var results = query.executeQuery()) {
                long last = 0;
                while (results.next()) {
                    String suffix = results.getString(1).substring(prefix.length());
                    if (!suffix.isEmpty() && suffix.length() <= 18 && suffix.chars().allMatch(c -> c >= '0' && c <= '9')) {
                        last = Math.max(last, Long.parseLong(suffix));
                    }
                }
                return last;
            }
        }
    }

    private static void insertDraft(Connection connection, ReturnOrder order, String id, String number) throws SQLException {
        // JDBC keeps the Hibernate transaction usable when PostgreSQL rejects a concurrent number.
        // The caller loads this row as a managed entity before creating any dependent rows.
        String sql = """
                INSERT INTO return_orders (id, factory_id, return_number, return_type, status,
                    counterparty_id, source_order_id, return_date, reason, remark, with_goods,
                    created_by, total_amount, tax_amount, vflag, version, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?)
                """;
        try (PreparedStatement insert = connection.prepareStatement(sql)) {
            insert.setString(1, id);
            insert.setString(2, order.getFactoryId());
            insert.setString(3, number);
            insert.setString(4, order.getReturnType().name());
            insert.setString(5, order.getStatus().name());
            insert.setString(6, order.getCounterpartyId());
            insert.setString(7, order.getSourceOrderId());
            insert.setObject(8, order.getReturnDate());
            insert.setString(9, order.getReason());
            insert.setString(10, order.getRemark());
            insert.setBoolean(11, order.getWithGoods());
            insert.setObject(12, order.getCreatedBy());
            insert.setBigDecimal(13, order.getTotalAmount());
            insert.setBigDecimal(14, order.getTaxAmount());
            insert.setString(15, order.getVflag().name());
            LocalDateTime now = LocalDateTime.now();
            insert.setObject(16, now);
            insert.setObject(17, now);
            insert.executeUpdate();
        }
    }

    private static boolean numberExists(Connection connection, String factoryId, String number) throws SQLException {
        try (var query = connection.prepareStatement("SELECT 1 FROM return_orders WHERE factory_id = ? AND return_number = ?")) {
            query.setString(1, factoryId);
            query.setString(2, number);
            try (var results = query.executeQuery()) {
                return results.next();
            }
        }
    }

    private static boolean idExists(Connection connection, String factoryId, String id) throws SQLException {
        try (var query = connection.prepareStatement("SELECT 1 FROM return_orders WHERE factory_id = ? AND id = ?")) {
            query.setString(1, factoryId);
            query.setString(2, id);
            try (var results = query.executeQuery()) {
                return results.next();
            }
        }
    }
}

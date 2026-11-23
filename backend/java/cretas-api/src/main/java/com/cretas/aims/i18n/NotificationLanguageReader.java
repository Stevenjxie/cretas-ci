package com.cretas.aims.i18n;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.stereotype.Component;

import java.sql.SQLException;

/** Reads committed language preferences on a small pool dedicated to notification rendering. */
@Component
class NotificationLanguageReader {
    private static final long ACQUIRE_TIMEOUT_MS = 250;
    private static final String FACTORY_LANGUAGE = """
            SELECT language FROM factory_settings WHERE factory_id = ? AND deleted_at IS NULL
            """;
    private static final String USER_AND_FACTORY_LANGUAGE = """
            SELECT (SELECT preferred_language FROM users
                    WHERE id = ? AND factory_id = ? AND deleted_at IS NULL),
                   (%s)
            """.formatted(FACTORY_LANGUAGE);

    private final HikariDataSource dataSource;

    NotificationLanguageReader(@Qualifier("primaryDataSourceProperties") DataSourceProperties properties) {
        dataSource = properties.initializeDataSourceBuilder().type(HikariDataSource.class).build();
        dataSource.setPoolName("notification-language");
        dataSource.setMaximumPoolSize(2);
        dataSource.setMinimumIdle(0);
        dataSource.setReadOnly(true);
        dataSource.setConnectionTimeout(ACQUIRE_TIMEOUT_MS);
        dataSource.setValidationTimeout(ACQUIRE_TIMEOUT_MS);
        dataSource.setInitializationFailTimeout(-1);
        if ("org.postgresql.Driver".equals(properties.determineDriverClassName())) {
            dataSource.setConnectionInitSql("SET statement_timeout = '250ms'");
            dataSource.addDataSourceProperty("readOnlyMode", "always");
            dataSource.addDataSourceProperty("connectTimeout", "1");
            dataSource.addDataSourceProperty("socketTimeout", "1");
        }
    }

    Languages read(String factoryId, Long userId) throws SQLException {
        String query = userId == null ? FACTORY_LANGUAGE : USER_AND_FACTORY_LANGUAGE;
        // Direct JDBC keeps the loan outside the caller's Spring transaction synchronization.
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement(query)) {
            statement.setQueryTimeout(1);
            if (userId == null) {
                statement.setString(1, factoryId);
            } else {
                statement.setLong(1, userId);
                statement.setString(2, factoryId);
                statement.setString(3, factoryId);
            }
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) return new Languages(null, null);
                return userId == null ? new Languages(null, rows.getString(1))
                        : new Languages(rows.getString(1), rows.getString(2));
            }
        }
    }

    @PreDestroy
    void close() {
        dataSource.close();
    }

    record Languages(String personal, String factory) {}
}

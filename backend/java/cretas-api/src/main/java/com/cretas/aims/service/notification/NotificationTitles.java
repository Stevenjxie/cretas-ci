package com.cretas.aims.service.notification;

import com.cretas.aims.entity.Notification;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;

/** Fits newly generated notifications into both historical notifications.title schemas. */
@Component
public final class NotificationTitles {
    private static final int LEGACY_WIDTH = 200;
    private final JdbcTemplate jdbc;
    private volatile int columnWidth;

    public NotificationTitles(@Qualifier("primaryDataSource") DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    public Notification fitForInsert(Notification notification) {
        String title = notification.getTitle();
        if (title == null) return notification;
        int length = title.codePointCount(0, title.length());
        if (length <= LEGACY_WIDTH) return notification;
        int width = columnWidth;
        if (width == 0) width = loadColumnWidth();
        if (length <= width) {
            return notification;
        }
        int limit = title.offsetByCodePoints(0, width);
        if (title.substring(limit).chars().allMatch(c -> c == ' ')) {
            // PostgreSQL ignores ASCII padding beyond the VARCHAR width.
            notification.setTitle(title.substring(0, limit));
            return notification;
        }
        // Catalogs put business identifiers such as the cold-chain equipment code before the free-text name.
        notification.setTitle(title.substring(0, title.offsetByCodePoints(0, width - 1)) + "…");
        String body = notification.getContent();
        notification.setContent(body == null || body.isEmpty() ? title : body + "\n\n" + title);
        return notification;
    }

    private synchronized int loadColumnWidth() {
        if (columnWidth == 0) {
            // Resolve the actual schema on the same transaction connection used by the insert.
            int width = jdbc.query("SELECT title FROM notifications WHERE 1 = 0", rows -> {
                return rows.getMetaData().getPrecision(1);
            });
            columnWidth = width > 0 ? width : Integer.MAX_VALUE;
        }
        return columnWidth;
    }
}

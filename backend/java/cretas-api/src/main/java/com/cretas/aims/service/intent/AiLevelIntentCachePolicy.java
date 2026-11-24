package com.cretas.aims.service.intent;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** The Java LRU predates level selection. An enrolled tenant always reaches the authoritative resolver. */
@Service
@Slf4j
public class AiLevelIntentCachePolicy {
    private static final int MAX_ENROLLMENTS = 10_000;
    private static final Duration STALE_AFTER = Duration.ofSeconds(60);
    private final ObjectProvider<DataSource> smartbi;
    private final long started = System.nanoTime();
    private volatile Set<String> factories = Set.of();
    private Instant lastSuccessAt;
    private long lastSuccessTick;
    private boolean stale;

    public AiLevelIntentCachePolicy(@Qualifier("smartbiPostgresDataSource") ObjectProvider<DataSource> smartbi) {
        this.smartbi = smartbi;
    }

    public boolean bypassLegacyCache(String factoryId) {
        return factoryId != null && factories.contains(factoryId);
    }

    @Scheduled(fixedDelayString = "PT15S")
    void refresh() {
        var lookup = new FutureTask<>(this::readEnrollments);
        Thread.startVirtualThread(lookup);
        try {
            factories = lookup.get(2, TimeUnit.SECONDS);
            lastSuccessAt = Instant.now();
            lastSuccessTick = System.nanoTime();
            stale = false;
            log.info("AI enrollment snapshot refreshed last_success={} count={}", lastSuccessAt, factories.size());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | ExecutionException e) {
            log.debug("AI enrollment refresh failed ({})", e.getClass().getSimpleName());
        } finally {
            lookup.cancel(true);
            long age = System.nanoTime() - (lastSuccessAt == null ? started : lastSuccessTick);
            if (age >= STALE_AFTER.toNanos() && !stale) {
                stale = true;
                log.warn("AI enrollment snapshot stale age_seconds={} last_success={}",
                        TimeUnit.NANOSECONDS.toSeconds(age), lastSuccessAt);
            }
        }
    }

    private Set<String> readEnrollments() throws SQLException {
        var dataSource = smartbi.getIfAvailable();
        if (dataSource == null) {
            throw new SQLException("SmartBI datasource unavailable");
        }
        try (var connection = dataSource.getConnection();
             var query = connection.prepareStatement("SELECT factory_id FROM smartbi_ai_level_enrollments()")) {
            query.setQueryTimeout(1);
            Set<String> result = new HashSet<>();
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    result.add(rows.getString(1));
                    if (result.size() > MAX_ENROLLMENTS) {
                        throw new SQLException("AI enrollment snapshot limit exceeded");
                    }
                }
            }
            return Set.copyOf(result);
        }
    }
}

package com.cretas.aims.repository.alerts;

import com.cretas.aims.entity.alerts.AlertEvent;
import com.cretas.aims.entity.alerts.AlertEventStatus;
import com.cretas.aims.entity.alerts.AlertSeverity;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B470: the real Hibernate derived query behind ack/resolve. (id, factory) is the only lookup key,
 * so another factory's event id comes back empty. Same PG-only gate as the other repository
 * query-validation tests (CRETAS_WORKFLOW_PG_URL + CRETAS_WORKFLOW_PG_VERIFY=true).
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
class AlertEventFactoryLookupContractTest {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = System.getenv("CRETAS_WORKFLOW_PG_URL");
        boolean hasUrl = url != null && !url.isBlank();
        boolean verify = "true".equals(System.getenv("CRETAS_WORKFLOW_PG_VERIFY"));
        if (hasUrl != verify) {
            throw new IllegalStateException("CRETAS_WORKFLOW_PG_URL and CRETAS_WORKFLOW_PG_VERIFY=true must be set together");
        }
        if (hasUrl) {
            String bound = com.cretas.aims.integration.DisposablePostgresTargetGuard.requireSafeUrl(url)
                    + "?stringtype=unspecified";
            registry.add("spring.datasource.url", () -> bound);
            registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
            registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci"));
            registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
            registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
            registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
            registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");
        }
    }

    @Autowired TestEntityManager entityManager;
    @Autowired AlertEventRepository events;

    @Test
    @EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
    void findByIdAndFactoryIdOnlyReturnsTheOwningFactorysEvent() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String mine = "FA-" + suffix, other = "FB-" + suffix;
        AlertEvent theirs = entityManager.persistAndFlush(AlertEvent.builder()
                .ruleId(UUID.randomUUID()).factoryId(other).status(AlertEventStatus.OPEN)
                .severity(AlertSeverity.MID).message("m").build());
        AlertEvent own = entityManager.persistAndFlush(AlertEvent.builder()
                .ruleId(UUID.randomUUID()).factoryId(mine).status(AlertEventStatus.OPEN)
                .severity(AlertSeverity.MID).message("m").build());
        entityManager.clear();

        assertThat(events.findByIdAndFactoryId(own.getId(), mine)).isPresent();
        assertThat(events.findByIdAndFactoryId(theirs.getId(), mine)).isEmpty();
        assertThat(events.findByIdAndFactoryId(theirs.getId(), other)).isPresent();
    }
}

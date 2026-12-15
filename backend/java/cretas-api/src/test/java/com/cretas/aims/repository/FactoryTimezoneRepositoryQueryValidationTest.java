package com.cretas.aims.repository;

import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.service.inventory.TradeJpaFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(showSql = false, properties = "spring.flyway.enabled=false")
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
class FactoryTimezoneRepositoryQueryValidationTest {
    @Autowired EntityManager em;
    @Autowired FactoryTimezoneRepository zones;

    @Test
    void returnsOnlyTheRequestedFactoryTimezone() {
        TradeJpaFixtures.createFactoryUser(em, "TZ-A");
        TradeJpaFixtures.createFactoryUser(em, "TZ-B");
        em.persist(FactorySettings.builder().factoryId("TZ-A").timezone("America/Vancouver").build());
        em.persist(FactorySettings.builder().factoryId("TZ-B").timezone("Asia/Shanghai").build());
        em.flush();
        em.clear();
        assertThat(zones.findTimezoneByFactoryId("TZ-A")).contains("America/Vancouver");
        assertThat(zones.findTimezoneByFactoryId("TZ-B")).contains("Asia/Shanghai");
        assertThat(zones.findTimezoneByFactoryId("TZ-C")).isEmpty();
    }
}

package com.cretas.aims.repository;

import com.cretas.aims.dto.production.ProductionSettlementRequest;
import com.cretas.aims.entity.ProductionSettlementConsumption;
import jakarta.persistence.EntityManager;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real Hibernate startup/query parsing gate for production-settlement consumption rows.
 *
 * <p>{@link #findByFactoryIdAndProductionPlanIdInAndDeletedAtIsNull} backs
 * {@code CustomerSuppliedSettlementCoverageGuard}'s cross-plan cumulative-consumption
 * check (缺陷 48) — a derived (JPQL) query, so it is not caught by the compiler and must be
 * validated against a real JPA metamodel here.</p>
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
class ProductionSettlementConsumptionRepositoryQueryValidationTest {

    @Autowired
    ProductionSettlementConsumptionRepository repository;

    @Autowired
    EntityManager em;

    @Test
    void consumptionRequestRejectsPrecisionLoss() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            var line = new ProductionSettlementRequest.ConsumptionLine();
            line.setQuantity(new BigDecimal("0.126001"));
            assertThat(validator.validate(line)).isEmpty();
            line.setQuantity(new BigDecimal("0.1260001"));
            assertThat(validator.validate(line)).hasSize(1);
        }
    }

    @Test
    void quantityAndStockSnapshotRoundTripAtSixDecimals() {
        var line = new ProductionSettlementConsumption();
        line.setFactoryId("F-QTY");
        line.setProductionPlanId("P-QTY");
        line.setSettlementId("S-QTY");
        line.setSourceType("RAW_MATERIAL");
        line.setQuantity(new BigDecimal("0.126001"));
        line.setAvailableBefore(new BigDecimal("10000000000.000001"));
        repository.saveAndFlush(line);
        em.clear();
        var stored = repository.findById(line.getId()).orElseThrow();
        assertThat(stored.getQuantity()).isEqualByComparingTo(line.getQuantity());
        assertThat(stored.getAvailableBefore()).isEqualByComparingTo(line.getAvailableBefore());
    }

    @Test
    @Transactional
    void derivedFindersBootAgainstRealJpaContext() {
        assertThat(repository.findBySettlementIdAndDeletedAtIsNull("SETTLEMENT-NOT-FOUND"))
                .isEmpty();
        assertThat(repository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                        "F-JPA-SETTLEMENT-CONSUMPTION", "PLAN-NOT-FOUND"))
                .isEmpty();
        assertThat(repository.findByFactoryIdAndProductionPlanIdInAndDeletedAtIsNull(
                        "F-JPA-SETTLEMENT-CONSUMPTION", List.of("PLAN-NOT-FOUND-1", "PLAN-NOT-FOUND-2")))
                .isEmpty();
    }
}

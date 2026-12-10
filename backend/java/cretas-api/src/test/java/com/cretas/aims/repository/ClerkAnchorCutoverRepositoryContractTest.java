package com.cretas.aims.repository;

import com.cretas.aims.entity.ProductionPlan;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@TestPropertySource(properties = "spring.datasource.url=jdbc:h2:mem:anchor_cutover_b583;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=MONTH,YEAR,VALUE")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ClerkAnchorCutoverRepositoryContractTest {
    @Autowired private ProductionPlanRepository plans;
    @Autowired private JdbcTemplate jdbc;

    @Test void deletedPlansWithUnknownCreationTimeRemainPossibleLegacyWriters() {
        jdbc.execute("SET REFERENTIAL_INTEGRITY FALSE");
        // 隔离 H2 库允许构造历史异常形态，不改共享 testdb 和生产 schema。
        jdbc.execute("ALTER TABLE production_plans ALTER COLUMN created_at DROP NOT NULL");
        var cutover = LocalDateTime.of(2026, 12, 2, 12, 0);
        insert("F", "ABCDEFGH-null", null);
        insert("F", "ABCDEFGH-before", cutover.minusDays(1));
        insert("F", "ABCDEFGH-equal", cutover);
        insert("F", "ABCDEFGH-after", cutover.plusDays(1));
        insert("OTHER", "ABCDEFGH-other", null);
        assertThat(plans.countDeletedByFactoryIdAndIdHead8CreatedBefore("F", "ABCDEFGH", cutover)).isEqualTo(3);
    }

    private void insert(String factory, String id, LocalDateTime created) {
        var plan = new ProductionPlan();
        plan.setId(id); plan.setFactoryId(factory); plan.setPlanNumber(id);
        plan.setProductTypeId("PT"); plan.setPlannedQuantity(BigDecimal.ONE);
        plan.setPlannedUnit("kg"); plan.setCreatedBy(1L);
        plans.saveAndFlush(plan);
        jdbc.update("UPDATE production_plans SET created_at = ?, deleted_at = CURRENT_TIMESTAMP WHERE id = ?",
                created == null ? null : Timestamp.valueOf(created), id);
    }
}

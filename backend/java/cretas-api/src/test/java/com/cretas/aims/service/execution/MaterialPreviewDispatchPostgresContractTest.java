package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchConsumeTool;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchReserveTool;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.*;
import com.cretas.aims.service.PreviewTokenService;
import com.cretas.aims.service.impl.PreviewTokenServiceImpl;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = MaterialPreviewDispatchPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified",
        "spring.datasource.hikari.maximum-pool-size=6"
})
@Transactional
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class MaterialPreviewDispatchPostgresContractTest {

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import(PreviewTokenServiceImpl.class)
    static class Runtime { }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password",
                () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }


    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager em;
    @Autowired MaterialBatchRepository stocks;
    @Autowired MaterialConsumptionRepository consumption;
    @Autowired ProductionPlanBatchUsageRepository usages;
    @Autowired PreviewTokenService tokens;

    @Test
    void reserveThenConsume() {
        // Plan, actor and type are test doubles. Stock, usages, consumption and token transitions are real.
        jdbc.execute("set local session_replication_role = replica");
        var stock = new MaterialBatch();
        stock.setId("B");
        stock.setBatchNumber("LOT-798");
        stock.setFactoryId("F006");
        stock.setWarehouseId("W");
        stock.setMaterialTypeId("M");
        stock.setReceiptDate(LocalDate.now());
        stock.setCreatedBy(42L);
        stock.setQuantityUnit("kg");
        stock.setReceiptQuantity(BigDecimal.TEN);
        stock.setUnitPrice(BigDecimal.ONE);
        em.persist(stock);
        assertStock(0, 0, 0);
        execute(new MaterialBatchReserveTool(), 3, 0, 0);
        assertStock(3, 0, 0);
        execute(new MaterialBatchConsumeTool(), 2, 3, 0);
        assertStock(1, 2, 1);
        var plan = usages.findByProductionPlanIdAndMaterialBatchId("P", "B").orElseThrow();
        assertThat(plan.getReservedQuantity()).isEqualByComparingTo("1");
        assertThat(plan.getUsedQuantity()).isEqualByComparingTo("2");
    }

    private void execute(ToolExecutor tool, int quantity, int reserved, int used) {
        var fixture = new MaterialPreviewDispatchContractTest();
        fixture.setUp();
        fixture.wireDatabase(tool, stocks, consumption, usages, tokens);
        var params = Map.<String, Object>of("batchId", "B", "productionPlanId", "P", "quantity", quantity);
        var result = fixture.call(tool, true, params);
        assertThat(result.getStatus()).as(result.getMessage()).isEqualTo("PREVIEW");
        assertStock(reserved, used, 0);
        var action = result.getConfirmableAction();
        var proof = new com.cretas.aims.ai.tool.gateway.ConfirmationProof(
                action.getConfirmToken(), action.getCommandDigest(), action.getExpiresAt());
        var confirmed = fixture.confirm(proof);
        assertThat(confirmed.getStatus()).as(confirmed.getMessage()).isEqualTo("SUCCESS");
        assertThat(fixture.confirm(proof).getStatus()).isNotEqualTo("SUCCESS");
    }

    private void assertStock(int reserved, int used, int rows) {
        em.flush();
        em.clear();
        var persisted = stocks.findByIdAndFactoryId("B", "F006").orElseThrow();
        assertThat(persisted.getReservedQuantity()).isEqualByComparingTo(BigDecimal.valueOf(reserved));
        assertThat(persisted.getUsedQuantity()).isEqualByComparingTo(BigDecimal.valueOf(used));
        assertThat(persisted.getCurrentQuantity()).isEqualByComparingTo(BigDecimal.valueOf(10 - reserved - used));
        assertThat(consumption.count()).isEqualTo(rows);
        assertThat(usages.count()).isEqualTo(reserved == 0 ? 0 : 1);
    }
}

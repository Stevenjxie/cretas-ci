package com.cretas.aims.integration;

import com.cretas.aims.dto.yield.OrderCostBreakdownDTO;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.service.processsecret.ProcessSecretCostMask;
import com.cretas.aims.service.yield.OrderCostBreakdownService;
import com.cretas.aims.service.yield.costview.ByproductAnalysisPolicyService;
import com.cretas.aims.service.yield.costview.ByproductAnalysisPolicyService.Policy;
import com.cretas.aims.service.yield.costview.ByproductAnalysisPolicyService.Update;
import com.cretas.aims.service.yield.costview.ByproductCostAllocation.Inputs;
import com.cretas.aims.service.yield.costview.ByproductCostAllocation.MeasuredByproduct;
import com.cretas.aims.service.yield.costview.ByproductCostAllocation.Weight;
import com.cretas.aims.service.yield.costview.ProductCostViewService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static com.cretas.aims.service.yield.costview.ByproductAnalysisPolicyService.Mode.NONE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class ByproductAnalysisPolicyPostgresContractTest {
    @Test
    void realMigrationAndVersionedReadbackReproduceTheOriginalAnalysis() {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        String user = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci");
        String password = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
        var admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        String schema = "s5_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        try {
            var dataSource = new DriverManagerDataSource(url, user, password);
            dataSource.setSchema(schema);
            var jdbc = new JdbcTemplate(dataSource);
            jdbc.execute("CREATE TABLE factories (id VARCHAR(255) PRIMARY KEY)");
            jdbc.update("INSERT INTO factories(id) VALUES ('F1'), ('F2')");
            new ResourceDatabasePopulator(new ClassPathResource(
                    "db/flyway/V20261127_41__factory_byproduct_analysis_policy.sql")).execute(dataSource);
            var policies = new ByproductAnalysisPolicyService(jdbc);
            var transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));

            assertThat(policies.resolve("F1", null).mode()).isEqualTo(NONE);
            Policy first = transactions.execute(tx -> policies.save("F1", new Update(0L, "WEIGHT", null)));
            var breakdown = mock(OrderCostBreakdownService.class);
            when(breakdown.computeForAnalysis("F1", "o1", false, false)).thenReturn(OrderCostBreakdownDTO.builder()
                    .hasData(true).productTypeId("P1").totalCost(new BigDecimal("120.00"))
                    .analysisInputs(new Inputs(new Weight(new BigDecimal("8"), null),
                            List.of(new MeasuredByproduct("trim", new Weight(new BigDecimal("4"), null))))).build());
            var service = new ProductCostViewService(null, breakdown, mock(ProcessSecretCostMask.class));
            var initial = service.byproductAllocation("F1", "o1", false, first, false);
            assertThat(initial.mainCost()).isEqualByComparingTo("80");

            Policy second = transactions.execute(tx -> policies.save("F1",
                    new Update(first.version(), "FIXED_RATIO", new BigDecimal("75"))));
            assertThat(second.version()).isEqualTo(2);
            assertThat(second.effectiveAt()).isAfterOrEqualTo(first.effectiveAt());
            assertThat(service.byproductAllocation("F1", "o1", false, policies.resolve("F1", null), false)
                    .mainCost()).isEqualByComparingTo("90");
            assertThat(service.byproductAllocation("F1", "o1", false, policies.resolve("F1", first.version()), false))
                    .isEqualTo(initial);
            assertThat(policies.history("F1")).extracting(Policy::version).containsExactly(2L, 1L, 0L);
            assertThat(policies.history("F2")).extracting(Policy::version).containsExactly(0L);
            assertThatThrownBy(() -> policies.resolve("F2", first.version()))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("版本");
            assertThatThrownBy(() -> transactions.execute(tx -> policies.save("F1", new Update(1L, "NONE", null))))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("更新");
            assertThatThrownBy(() -> transactions.execute(tx -> policies.save("F1",
                    new Update(2L, "FIXED_RATIO", new BigDecimal("100.001")))))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("无效");
            assertThat(policies.history("F1")).hasSize(3);
        } finally {
            admin.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }
}

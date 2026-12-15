package com.cretas.aims.service.impl;

import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_URL", matches = ".+")
class SalesAmountPermissionPostgresContractTest {
    @Test
    void freshDefaultsAndFactoryOverridesAreIndependentSnapshots() throws Exception {
        String url = System.getenv("CRETAS_WORKFLOW_PG_URL");
        assertThat(url).matches("jdbc:postgresql://(127\\.0\\.0\\.1|localhost):[0-9]+/[a-zA-Z0-9_]*test(\\?.*)?");
        var dir = Path.of("src/main/resources/db/flyway");
        var migration = Files.readString(dir.resolve("V20261215_6793__sales_amount_view_permission.sql"));
        try (var conn = DriverManager.getConnection(url,
                System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci"),
                System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
             var sql = conn.createStatement()) {
            conn.setAutoCommit(false);
            var schema = "amount_" + UUID.randomUUID().toString().replace("-", "");
            sql.execute("CREATE SCHEMA " + schema);
            sql.execute("SET LOCAL search_path TO " + schema);
            sql.execute(Files.readString(dir.resolve("V20260823_01__thresholds_hub.sql")));
            sql.execute(migration);
            try (var rs = sql.executeQuery("SELECT threshold_value FROM factory_thresholds WHERE "
                    + "threshold_key='sales.permission.amount_view' AND factory_id='*'")) {
                assertThat(rs.next()).isTrue();
                var resolver = mock(ThresholdResolverService.class);
                when(resolver.getString("F", ThresholdKeys.SALES_PERMISSION_AMOUNT_VIEW, null))
                        .thenReturn(rs.getString(1));
                var service = new PermissionServiceImpl();
                ReflectionTestUtils.setField(service, "thresholdResolver", resolver);
                var prices = new PriceVisibility(service);
                for (var role : FactoryUserRole.values()) {
                    User user = new User();
                    user.setFactoryId("F");
                    user.setRoleCode(role.name());
                    assertThat(prices.canView(user, PriceSensitive.SALES)).as(role.name())
                            .isEqualTo(service.hasPermission(user, "procurement:price:view"));
                }
                assertThat(rs.next()).isFalse();
            }
            sql.execute("""
                    INSERT INTO factory_thresholds
                      (factory_id,threshold_key,category,value_type,threshold_value,default_value)
                    VALUES ('A','procurement.permission.price_view','SALES','STRING','viewer',''),
                           ('B','procurement.permission.price_view','SALES','STRING','',''),
                           ('C','procurement.permission.price_view_users','SALES','STRING','9','')
                    """);
            sql.execute(migration);
            sql.execute("UPDATE factory_thresholds SET threshold_value='dispatcher' WHERE factory_id='A' "
                    + "AND threshold_key='procurement.permission.price_view'");
            sql.execute(migration);
            try (var rs = sql.executeQuery("SELECT string_agg(factory_id || '=' || threshold_value, ',' ORDER BY factory_id) "
                    + "FROM factory_thresholds WHERE threshold_key LIKE 'sales.permission.amount_view%' AND factory_id <> '*'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("A=viewer,B=");
            }
            conn.rollback();
        }
    }
}

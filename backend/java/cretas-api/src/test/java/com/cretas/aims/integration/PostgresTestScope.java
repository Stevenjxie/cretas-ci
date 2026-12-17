package com.cretas.aims.integration;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.support.DefaultSingletonBeanRegistry;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.TestExecutionListener;
import org.springframework.test.context.MergedContextConfiguration;
import org.springframework.test.context.ContextCustomizer;
import org.springframework.test.context.ContextCustomizerFactory;
import org.springframework.test.context.ContextConfigurationAttributes;

/** One owner per Spring context, including contexts rebuilt after cache eviction. */
public final class PostgresTestScope implements AutoCloseable {
    @Retention(RetentionPolicy.RUNTIME)
    public @interface RequiresPublic {}

    private final String base;
    private final String name;
    private final boolean database;

    public PostgresTestScope(boolean database) {
        base = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        this.database = database;
        name = "cretas_workflow_verify_" + UUID.randomUUID().toString().replace("-", "");
        execute(database ? "CREATE DATABASE " + name : "CREATE SCHEMA " + name);
    }

    public String url() {
        return database ? base.substring(0, base.lastIndexOf('/') + 1) + name
                : base + "?currentSchema=" + name;
    }

    private void execute(String sql) {
        try (var connection = DriverManager.getConnection(base, System.getenv("CRETAS_WORKFLOW_PG_USER"),
                System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
             var statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException(sql, e);
        }
    }

    @Override
    public void close() {
        execute(database ? "DROP DATABASE " + name + " WITH (FORCE)" : "DROP SCHEMA " + name + " CASCADE");
    }

    public static final class Factory implements ContextCustomizerFactory {
        @Override
        public ContextCustomizer createContextCustomizer(Class<?> testClass,
                List<ContextConfigurationAttributes> attributes) {
            if (!"true".equals(System.getenv("CRETAS_WORKFLOW_PG_VERIFY"))) {
                return null;
            }
            return testClass.isAnnotationPresent(RequiresPublic.class) ? Mode.DATABASE : Mode.SCHEMA;
        }
    }

    // Spring's configurable-object aspect is JVM-wide. Otherwise a later slice without
    // auditing can capture the previous context's handler just before cache eviction.
    public static final class AuditingCleanup implements TestExecutionListener {
        @Override
        public void afterTestClass(TestContext test) {
            if ("true".equals(System.getenv("CRETAS_WORKFLOW_PG_VERIFY"))
                    && test.hasApplicationContext()
                    && test.getApplicationContext().containsBean("jpaAuditingHandler")) {
                test.markApplicationContextDirty(DirtiesContext.HierarchyMode.CURRENT_LEVEL);
            }
        }
    }

    // Run after DynamicPropertySource, before DataSource and Hibernate are instantiated.
    private enum Mode implements ContextCustomizer {
        SCHEMA, DATABASE;

        @Override
        public void customizeContext(ConfigurableApplicationContext context,
                MergedContextConfiguration config) {
            context.addBeanFactoryPostProcessor(factory -> {
                var env = context.getEnvironment();
                String url = env.getProperty("spring.datasource.url", "");
                String base = System.getenv("CRETAS_WORKFLOW_PG_URL");
                if (base == null || !(url.equals(base) || url.startsWith(base + "?"))) {
                    return;
                }
                // Respect fixtures that already provision their own namespace.
                if (url.toLowerCase(Locale.ROOT).contains("currentschema=")
                        || env.containsProperty("spring.jpa.properties.hibernate.default_schema")
                        || env.containsProperty("spring.datasource.hikari.schema")
                        || env.getProperty("spring.datasource.hikari.connection-init-sql", "")
                                .toLowerCase(Locale.ROOT).contains("search_path")) {
                    return;
                }
                var scope = new PostgresTestScope(this == DATABASE);
                // Register first so reverse destruction closes Hibernate and the pool before cleanup.
                ((DefaultSingletonBeanRegistry) factory).registerDisposableBean("postgresTestScope", scope::close);
                String query = url.substring(base.length());
                if (!scope.database && !query.isEmpty()) {
                    query = "&" + query.substring(1);
                }
                // Let Hibernate inherit JDBC currentSchema. Explicit default_schema would
                // qualify UPDATEs and change conflict detection and lock-wait assertions.
                env.getPropertySources().addFirst(new MapPropertySource("postgresTestScope",
                        Map.of("spring.datasource.url", scope.url() + query)));
            });
        }
    }
}

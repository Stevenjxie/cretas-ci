package com.cretas.aims.repository.inventory;

import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.testutil.FactoryCatalogJpaFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@DataJpaTest(showSql = false, properties = {"spring.jpa.hibernate.ddl-auto=create",
        "spring.flyway.enabled=false", "spring.sql.init.mode=never"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_URL", matches = ".+")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PlanFinishedGoodsLockPostgresContractTest {
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        String user = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci");
        String password = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
        // The seed transaction must commit, so isolate it from other tests in the shard.
        String schema = "plan_lock_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(new DriverManagerDataSource(url, user, password)).execute("CREATE SCHEMA " + schema);
        registry.add("spring.datasource.url", () -> url + "?stringtype=unspecified&currentSchema=" + schema);
        registry.add("spring.datasource.username", () -> user);
        registry.add("spring.datasource.password", () -> password);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager em;
    @Autowired FinishedGoodsBatchRepository goods;

    @Test
    void samePlanWaitsForCommitWhileAnotherPlanInTheFactoryIsAvailable() throws Exception {
        tx.executeWithoutResult(status -> {
            FactoryCatalogJpaFixtures.seed(em);
            em.persist(batch("PLAN-A"));
            em.persist(batch("PLAN-B"));
        });

        var release = new CountDownLatch(1);
        var locked = new CompletableFuture<Integer>();
        var contending = new CompletableFuture<Integer>();
        var workers = Executors.newFixedThreadPool(2);
        try {
            var holder = CompletableFuture.runAsync(() -> tx.executeWithoutResult(status -> {
                lock("PLAN-A");
                locked.complete(pid());
                try {
                    assertThat(release.await(15, SECONDS)).as("release of transaction A").isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }), workers);
            holder.whenComplete((ignored, error) -> {
                if (error != null) locked.completeExceptionally(error);
            });
            int a = locked.get(5, SECONDS);
            var waiter = CompletableFuture.supplyAsync(() -> tx.execute(status -> {
                jdbc.execute("SET LOCAL lock_timeout = '2s'");
                lock("PLAN-B");
                jdbc.execute("SET LOCAL lock_timeout = '10s'");
                contending.complete(pid());
                return lock("PLAN-A");
            }), workers);
            waiter.whenComplete((ignored, error) -> {
                if (error != null) contending.completeExceptionally(error);
            });
            int b = contending.get(5, SECONDS);
            assertThat(b).isNotEqualTo(a);
            // A delayed worker or pool checkout must never count as a row-lock wait.
            await().atMost(4, SECONDS).until(() -> waiter.isDone() ||
                    jdbc.queryForObject("SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class, a, b));
            if (waiter.isDone()) {
                throw new AssertionError("same plan returned before A released its lock, wait_ns=" + waiter.join());
            }
            release.countDown();
            holder.get(5, SECONDS);
            assertThat(waiter.get(5, SECONDS)).isPositive();
        } finally {
            release.countDown();
            workers.shutdown();
            if (!workers.awaitTermination(12, SECONDS)) {
                workers.shutdownNow();
            }
        }
    }

    private int pid() {
        return jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
    }

    private long lock(String plan) {
        long start = System.nanoTime();
        var rows = goods.findByFactoryIdAndProductionPlanIdForUpdate("F006", plan);
        long elapsed = System.nanoTime() - start;
        System.out.printf("B785 plan=%s wait_ms=%d%n", plan, NANOSECONDS.toMillis(elapsed));
        assertThat(rows).extracting(FinishedGoodsBatch::getId).containsExactly("FG-" + plan);
        return elapsed;
    }

    private static FinishedGoodsBatch batch(String plan) {
        var row = new FinishedGoodsBatch();
        row.setId("FG-" + plan);
        row.setFactoryId("F006");
        row.setBatchNumber(row.getId());
        row.setProductTypeId("SKU-A");
        row.setProducedQuantity(BigDecimal.ONE);
        row.setShippedQuantity(BigDecimal.ZERO);
        row.setReservedQuantity(BigDecimal.ZERO);
        row.setUnit("kg");
        row.setWarehouseId("WH-LOCK");
        row.setProductionPlanId(plan);
        row.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
        return row;
    }
}

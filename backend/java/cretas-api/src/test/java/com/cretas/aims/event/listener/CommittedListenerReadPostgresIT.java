package com.cretas.aims.event.listener;

import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.entity.rd.ProductSample;
import com.cretas.aims.entity.rd.QuotationTask;
import com.cretas.aims.event.ProductionCostUpdatedEvent;
import com.cretas.aims.event.SampleApprovedEvent;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository;
import com.cretas.aims.repository.rd.ProductSampleRepository;
import com.cretas.aims.repository.rd.QuotationTaskRepository;
import com.cretas.aims.service.bom.BomRecipeService;
import com.cretas.aims.service.notification.NotificationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class CommittedListenerReadPostgresIT {
    private static final String FACTORY = "listener-test";
    private static final String BEFORE = "before";
    private static final String COMMITTED = "committed";
    private static final BigDecimal COST = new BigDecimal("12.34");

    @Test
    void sampleApprovalCreatesQuotationWithTheCommittedProductType() {
        try (var fixture = new Fixture()) {
            var samples = mock(ProductSampleRepository.class);
            when(samples.findById("sample")).thenAnswer(invocation -> {
                var sample = new ProductSample();
                sample.setId("sample");
                sample.setFactoryId(FACTORY);
                sample.setProductTypeId(fixture.listenerRead());
                return Optional.of(sample);
            });
            var quotations = mock(QuotationTaskRepository.class);
            when(quotations.save(any(QuotationTask.class))).thenAnswer(invocation -> {
                QuotationTask task = invocation.getArgument(0);
                fixture.recordEffect(task.getProductTypeId());
                return task;
            });
            fixture.context.registerBean(SampleApprovedEventListener.class, () -> new SampleApprovedEventListener(
                    samples, quotations, mock(BomRecipeService.class), mock(RawMaterialTypeRepository.class),
                    mock(NotificationService.class)));
            fixture.context.refresh();

            fixture.assertAfterCommit(new SampleApprovedEvent(this, FACTORY, "sample", "sample", 7L), COMMITTED);
        }
    }

    @Test
    void costBackfillFollowsTheCommittedBatchPlan() {
        try (var fixture = new Fixture()) {
            var batches = mock(ProductionBatchRepository.class);
            when(batches.findById(1L)).thenAnswer(invocation -> Optional.of(
                    ProductionBatch.builder().productionPlanId(fixture.listenerRead()).build()));
            var plans = mock(ProductionPlanRepository.class);
            when(plans.findById(COMMITTED)).thenAnswer(invocation -> {
                var plan = new ProductionPlan();
                plan.setSourceOrderId("sales-order");
                return Optional.of(plan);
            });
            var items = mock(SalesOrderItemRepository.class);
            var item = new SalesOrderItem();
            item.setProductTypeId("product");
            when(items.findBySalesOrderId("sales-order")).thenReturn(List.of(item));
            when(items.save(any(SalesOrderItem.class))).thenAnswer(invocation -> {
                SalesOrderItem saved = invocation.getArgument(0);
                fixture.recordEffect(saved.getCostUnitPrice().toPlainString());
                return saved;
            });
            fixture.context.registerBean(OrderCostBackfillListener.class,
                    () -> new OrderCostBackfillListener(batches, plans, items));
            fixture.context.refresh();

            fixture.assertAfterCommit(new ProductionCostUpdatedEvent(this, FACTORY, 1L, "product", COST, COST),
                    COST.toPlainString());
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableAsync
    @EnableTransactionManagement
    static class ListenerConfig {
    }

    /** Spring dispatch and transactions are real. Repository adapters use a small, isolated PG table. */
    private static final class Fixture implements AutoCloseable {
        private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        private final ThreadPoolTaskExecutor worker = new ThreadPoolTaskExecutor();
        private final JdbcTemplate jdbc;
        private final TransactionTemplate publisher;
        private final com.cretas.aims.integration.PostgresTestScope scope =
                new com.cretas.aims.integration.PostgresTestScope(false);
        private final String table = "listener_read_" + UUID.randomUUID().toString().replace("-", "");
        private final Thread publisherThread = Thread.currentThread();
        private final ConcurrentLinkedQueue<String> listenerReads = new ConcurrentLinkedQueue<>();

        Fixture() {
            var dataSource = new DriverManagerDataSource(
                    scope.url(),
                    System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci"),
                    System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
            jdbc = new JdbcTemplate(dataSource);
            var manager = new DataSourceTransactionManager(dataSource);
            publisher = new TransactionTemplate(manager);
            jdbc.execute("CREATE TABLE " + table + " (kind text PRIMARY KEY, value text)");
            jdbc.update("INSERT INTO " + table + " VALUES ('publisher', ?), ('listener', NULL)", BEFORE);
            context.register(ListenerConfig.class);
            context.registerBean("primaryTransactionManager", DataSourceTransactionManager.class, () -> manager);
            context.registerBean("taskExecutor", ThreadPoolTaskExecutor.class, () -> worker);
        }

        String listenerRead() {
            assertThat(Thread.currentThread()).isNotSameAs(publisherThread);
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            String value = readValue("publisher");
            listenerReads.add(value);
            return value;
        }

        void recordEffect(String value) {
            jdbc.update("UPDATE " + table + " SET value = ? WHERE kind = 'listener'", value);
        }

        void assertAfterCommit(ApplicationEvent event, String expected) {
            publisher.executeWithoutResult(tx -> {
                publishWhileUncommitted(event);
                tx.setRollbackOnly();
            });
            assertThat(readValue("publisher")).isEqualTo(BEFORE);
            assertThat(readValue("listener")).isNull();

            publisher.executeWithoutResult(tx -> publishWhileUncommitted(event));
            drainWorker();
            assertThat(listenerReads).containsExactly(COMMITTED);
            assertThat(readValue("listener")).isEqualTo(expected);
        }

        private void publishWhileUncommitted(ApplicationEvent event) {
            jdbc.update("UPDATE " + table + " SET value = ? WHERE kind = 'publisher'", COMMITTED);
            context.publishEvent(event);
            drainWorker();
            assertThat(listenerReads).isEmpty();
        }

        private String readValue(String kind) {
            return jdbc.queryForObject("SELECT value FROM " + table + " WHERE kind = ?", String.class, kind);
        }

        private void drainWorker() {
            try {
                // Single worker: every task submitted by publishEvent has completed before this marker.
                worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for listener", interrupted);
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
                throw new AssertionError("Listener worker did not drain", failure);
            }
        }

        @Override
        public void close() {
            try {
                context.close();
            } finally {
                scope.close();
            }
        }
    }
}

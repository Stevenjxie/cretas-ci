package com.cretas.aims.integration;

import com.cretas.aims.entity.enums.InvoiceStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.finance.InvoiceRecord;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.InvoiceRecordRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.service.OssService;
import org.springframework.mock.web.MockMultipartFile;
import static org.mockito.Mockito.*;
import com.cretas.aims.service.finance.InvoiceService;
import com.cretas.aims.service.finance.impl.InvoiceServiceImpl;
import java.math.BigDecimal;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

@DataJpaTest(showSql = false, properties = {"spring.jpa.hibernate.ddl-auto=create",
        "spring.flyway.enabled=false", "spring.sql.init.mode=never",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EntityScan("com.cretas.aims.entity")
@EnableJpaRepositories("com.cretas.aims.repository")
@Import(InvoiceServiceImpl.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class InvoiceIssueConcurrencyPostgresContractTest {
    private static final String SCHEMA = "finance_" + UUID.randomUUID().toString().replace("-", "");
    private static final String FACTORY = "QA-FIN";

    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired SalesOrderRepository orders;
    @org.springframework.boot.test.mock.mockito.SpyBean InvoiceRecordRepository invoices;
    @MockBean com.cretas.aims.service.finance.FinanceRowScopeQuery scope;
    @Autowired InvoiceService invoiceService;
    @MockBean OssService oss;
    private String orderId;

    private static String url() {
        return DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
    }

    private static void schemaSql(String sql) throws Exception {
        try (var connection = DriverManager.getConnection(url(), System.getenv("CRETAS_WORKFLOW_PG_USER"),
                System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
             var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        schemaSql("CREATE SCHEMA " + SCHEMA);
        registry.add("spring.datasource.url", () -> url() + (url().contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA);
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
    }

    @AfterAll
    static void cleanup() throws Exception {
        schemaSql("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    @BeforeEach
    void seedOrder() {
        orderId = tx.execute(status -> {
            jdbc.execute("set local session_replication_role = replica");
            jdbc.update("insert into customers(id, factory_id, code, customer_code, name, is_active, created_by, version, created_at, updated_at) "
                    + "values ('QA-C','QA-FIN','QA-C','QA-C','测试客户',true,11,0,now(),now()) on conflict (id) do nothing");
            SalesOrder order = new SalesOrder();
            order.setFactoryId(FACTORY);
            order.setOrderNumber(UUID.randomUUID().toString());
            order.setCreatedBy(11L);
            order.setCustomerId("QA-C");
            order.setOrderDate(LocalDate.now());
            order.setStatus(SalesOrderStatus.FINANCE_APPROVED);
            order.setTotalAmount(BigDecimal.valueOf(95));
            order.setDiscountAmount(BigDecimal.valueOf(5));
            order.setTaxAmount(BigDecimal.TEN);
            return orders.saveAndFlush(order).getId();
        });
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private String invoice(InvoiceStatus status) {
        InvoiceRecord invoice = new InvoiceRecord();
        invoice.setFactoryId(FACTORY);
        invoice.setInvoiceNumber(UUID.randomUUID().toString());
        invoice.setSalesOrderId(orderId);
        invoice.setAmount(BigDecimal.TEN);
        invoice.setTotalAmount(BigDecimal.TEN);
        invoice.setStatus(status);
        return invoices.saveAndFlush(invoice).getId();
    }

    private final MockMultipartFile pdf = new MockMultipartFile("pdf", "invoice.pdf", "application/pdf", new byte[]{1});

    @Test
    void sameOrder() throws Exception {
        String first = invoice(InvoiceStatus.APPROVED);
        String second = invoice(InvoiceStatus.APPROVED);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { await(start); return invoiceService.issueInvoice(FACTORY, first, pdf, 11L); });
            var b = pool.submit(() -> { await(start); return invoiceService.issueInvoice(FACTORY, second, pdf, 22L); });
            tx.executeWithoutResult(status -> {
                orders.findByIdAndFactoryIdForUpdate(orderId, FACTORY).orElseThrow();
                start.countDown();
                // PG may queue the second waiter behind the first tuple lock waiter.
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < until) {
                    if (jdbc.queryForObject("""
                            with recursive waiting(pid) as (
                              select pg_backend_pid() union
                              select a.pid from pg_stat_activity a join waiting w on w.pid = any(pg_blocking_pids(a.pid))
                            ) select count(*) from waiting
                            """, Integer.class) >= 3) return;
                    java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
                }
                throw new AssertionError("Both issuers must wait on the held order");
            });
            assertThat(a.get().getStatus()).isEqualTo(InvoiceStatus.ISSUED);
            assertThat(b.get().getStatus()).isEqualTo(InvoiceStatus.ISSUED);
        }
        assertThat(invoices.sumIssuedAmountBySalesOrderId(orderId)).isEqualByComparingTo("20");
        assertThat(orders.findById(orderId).orElseThrow().getInvoicedAmount()).isEqualByComparingTo("20");
    }

    @Test
    void issuesTaxInclusiveInvoiceAbovePreTaxOrderTotal() {
        SalesOrder order = orders.findById(orderId).orElseThrow();
        order.setTotalAmount(new BigDecimal("35.00"));
        order.setDiscountAmount(BigDecimal.ZERO);
        order.setTaxAmount(new BigDecimal("4.55"));
        orders.saveAndFlush(order);
        String id = invoice(InvoiceStatus.APPROVED);
        InvoiceRecord approved = invoices.findById(id).orElseThrow();
        approved.setAmount(order.getTotalAmount());
        approved.setTaxAmount(order.getTaxAmount());
        approved.setTotalAmount(approved.getAmount().add(approved.getTaxAmount()));
        invoices.saveAndFlush(approved);

        invoiceService.issueInvoice(FACTORY, id, pdf, 11L);

        assertThat(invoices.findById(id).orElseThrow().getStatus()).isEqualTo(InvoiceStatus.ISSUED);
        assertThat(invoices.sumIssuedAmountBySalesOrderId(orderId)).isEqualByComparingTo("39.55");
        SalesOrder updated = orders.findById(orderId).orElseThrow();
        assertThat(updated.getInvoicedAmount()).isEqualByComparingTo("39.55");
        assertThat(updated.getInvoiceStatus()).isEqualTo("FULLY_INVOICED");
    }

    @Test
    void slowUpload() throws Exception {
        String id = invoice(InvoiceStatus.APPROVED);
        String other = invoice(InvoiceStatus.REQUESTED);
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        when(oss.uploadInvoicePdf(pdf, FACTORY, id)).thenAnswer(call -> {
            entered.countDown();
            await(resume);
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager
                    .isActualTransactionActive()).isFalse();
            return "late.pdf";
        });
        try (var pool = Executors.newSingleThreadExecutor()) {
            var late = pool.submit(() -> catchThrowable(() -> invoiceService.issueInvoice(FACTORY, id, pdf, 11L)));
            try {
                await(entered);
                assertThat(invoiceService.approveInvoice(FACTORY, other, 22L, null).getStatus())
                        .isEqualTo(InvoiceStatus.APPROVED);
                tx.executeWithoutResult(status -> {
                    jdbc.execute("set local lock_timeout = '1s'");
                    orders.findByIdAndFactoryIdForUpdate(orderId, FACTORY).orElseThrow();
                    var changed = invoices.findByIdAndFactoryIdForUpdate(id, FACTORY).orElseThrow();
                    changed.setStatus(InvoiceStatus.REJECTED);
                });
            } finally {
                resume.countDown();
            }
            assertThat(late.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("REJECTED");
        }
        assertThat(invoices.findById(id).orElseThrow().getInvoicePdfUrl()).isNull();
    }

    @Test
    void lockTimeout() throws Exception {
        String id = invoice(InvoiceStatus.REQUESTED);
        try (var pool = Executors.newSingleThreadExecutor()) {
            tx.executeWithoutResult(status -> {
                invoices.findByIdAndFactoryIdForUpdate(id, FACTORY).orElseThrow();
                var result = pool.submit(() -> catchThrowable(() -> invoiceService.approveInvoice(FACTORY, id, 22L, null)));
                try {
                    Throwable error = result.get(6, TimeUnit.SECONDS);
                    assertThat(error).isInstanceOf(BusinessException.class).hasMessageContaining("等待锁超时");
                    assertThat(((BusinessException) error).getCode()).isEqualTo(409);
                } catch (Exception e) {
                    throw new AssertionError("Expected bounded lock wait", e);
                }
            });
        }
    }

    @Test
    void permissionFirst() {
        String id = invoice(InvoiceStatus.REQUESTED);
        doThrow(new BusinessException(403, "拒绝访问")).when(scope).requireSalesOrderOwner(FACTORY, orderId);
        for (Runnable action : java.util.List.<Runnable>of(
                () -> invoiceService.approveInvoice(FACTORY, id, 11L, null),
                () -> invoiceService.rejectInvoice(FACTORY, id, 11L, null),
                () -> invoiceService.issueInvoice(FACTORY, id, pdf, 11L))) {
            assertThat(catchThrowable(action::run)).isInstanceOf(BusinessException.class).hasMessage("拒绝访问");
        }
        verify(invoices, never()).findByIdAndFactoryIdForUpdate(any(), any());
        verifyNoInteractions(oss);
    }
}

package com.cretas.aims.integration;

import com.cretas.aims.entity.enums.InvoiceStatus;
import com.cretas.aims.entity.enums.PaymentMethod;
import com.cretas.aims.entity.enums.PaymentRecordStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.finance.InvoiceRecord;
import com.cretas.aims.entity.finance.PaymentRecord;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.InvoiceRecordRepository;
import com.cretas.aims.repository.PaymentRecordRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.service.OssService;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.finance.FinancePaymentReferenceLock;
import com.cretas.aims.service.finance.impl.ArApServiceImpl;
import org.springframework.mock.web.MockMultipartFile;
import static org.mockito.Mockito.*;
import com.cretas.aims.service.finance.InvoiceService;
import com.cretas.aims.service.finance.PaymentRecordService;
import com.cretas.aims.service.finance.impl.InvoiceServiceImpl;
import com.cretas.aims.service.finance.impl.PaymentRecordServiceImpl;
import java.math.BigDecimal;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.time.LocalDateTime;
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
@Import({ArApServiceImpl.class, FinancePaymentReferenceLock.class, InvoiceServiceImpl.class, PaymentRecordServiceImpl.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class FinanceConcurrencyPostgresContractTest {
    private static final String SCHEMA = "finance_" + UUID.randomUUID().toString().replace("-", "");
    private static final String FACTORY = "QA-FIN";
    private static final String LIMIT = "收款金额超过该订单待收余额，请调低";

    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired SalesOrderRepository orders;
    @Autowired InvoiceRecordRepository invoices;
    @Autowired PaymentRecordRepository records;
    @Autowired InvoiceService invoiceService;
    @Autowired PaymentRecordService payments;
    @Autowired ArApService arAp;
    @Autowired com.cretas.aims.repository.finance.ArApTransactionRepository ledger;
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

    // Hold the first write uncommitted until PG confirms that the other transaction is waiting.
    // Without SELECT FOR UPDATE the second reviewer reads REQUESTED and blocks only at UPDATE.
    private Throwable overlap(Runnable first, Runnable second) throws Exception {
        var ready = new CountDownLatch(1);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var result = pool.submit(() -> catchThrowable(() -> tx.executeWithoutResult(status -> {
                jdbc.execute("set local lock_timeout = '15s'");
                ready.countDown();
                await(start);
                second.run();
            })));
            try {
                tx.executeWithoutResult(status -> {
                    await(ready);
                    first.run();
                    invoices.flush();
                    start.countDown();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (System.nanoTime() < deadline) {
                        if (Boolean.TRUE.equals(jdbc.queryForObject(
                                "select exists(select from pg_stat_activity where pg_backend_pid() = any(pg_blocking_pids(pid)))",
                                Boolean.class))) return;
                        if (result.isDone()) break;
                        java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
                    }
                    throw new AssertionError("No overlapping PostgreSQL lock wait");
                });
            } finally {
                start.countDown();
            }
            return result.get(20, TimeUnit.SECONDS);
        }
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

    @Test
    void onlyFirstReviewerCanReject() throws Exception {
        String id = invoice(InvoiceStatus.REQUESTED);
        Throwable loser = overlap(() -> invoiceService.rejectInvoice(FACTORY, id, 11L, "first"),
                () -> invoiceService.rejectInvoice(FACTORY, id, 22L, "second"));
        InvoiceRecord saved = invoices.findById(id).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(InvoiceStatus.REJECTED);
        assertThat(saved.getReviewedBy()).isEqualTo(11L);
        assertThat(loser).isInstanceOf(IllegalStateException.class).hasMessageContaining("只能驳回");
    }

    @Test
    void onlyFirstIssuerCommitsAndRetrySkipsUpload() throws Exception {
        String id = invoice(InvoiceStatus.APPROVED);
        var pdf = new MockMultipartFile("pdf", "first.pdf", "application/pdf", new byte[]{1});
        var late = new MockMultipartFile("pdf", "second.pdf", "application/pdf", new byte[]{2});
        var uploading = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        when(oss.uploadInvoicePdf(pdf, FACTORY, id)).thenReturn("qa/first.pdf");
        when(oss.uploadInvoicePdf(late, FACTORY, id)).thenAnswer(call -> {
            uploading.countDown();
            await(resume);
            return "qa/second.pdf";
        });
        try (var pool = Executors.newSingleThreadExecutor()) {
            var loser = pool.submit(() -> catchThrowable(() -> invoiceService.issueInvoice(FACTORY, id, late, 22L)));
            try {
                await(uploading);
                invoiceService.issueInvoice(FACTORY, id, pdf, 11L);
            } finally {
                resume.countDown();
            }
            assertThat(loser.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("ISSUED");
        }
        assertThat(catchThrowable(() -> invoiceService.issueInvoice(FACTORY, id, pdf, 11L)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("ISSUED");
        assertThat(invoices.findById(id).orElseThrow().getInvoicePdfUrl()).isEqualTo("qa/first.pdf");
        assertThat(orders.findById(orderId).orElseThrow().getInvoicedAmount()).isEqualByComparingTo("10");
        verify(oss).uploadInvoicePdf(pdf, FACTORY, id);
        verify(oss).uploadInvoicePdf(late, FACTORY, id);
    }

    @Test
    void onlyFirstReviewerCanApprove() throws Exception {
        String id = invoice(InvoiceStatus.REQUESTED);
        Throwable loser = overlap(() -> invoiceService.approveInvoice(FACTORY, id, 11L, "first"),
                () -> invoiceService.approveInvoice(FACTORY, id, 22L, "second"));
        InvoiceRecord saved = invoices.findById(id).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(InvoiceStatus.APPROVED);
        assertThat(saved.getReviewedBy()).as("second failure = %s", loser).isEqualTo(11L);
        assertThat(loser).isInstanceOf(IllegalStateException.class)
                .hasMessage("只能审核状态为REQUESTED的开票申请, 当前: APPROVED");
    }

    private void cache(int amount) {
        jdbc.update("update sales_orders set paid_amount=? where id=?", amount, orderId);
    }

    @Test
    void fullQuickReceiptBlocksRegistration() {
        arAp.recordArPayment(FACTORY, "QA-C", orderId, BigDecimal.valueOf(100),
                PaymentMethod.BANK_TRANSFER, null, 11L, "快速收款");
        assertThat(orders.findById(orderId).orElseThrow().getPaidAmount()).isEqualByComparingTo("100");
        assertLimit(catchThrowable(() -> pay(1)));
        cache(0);
        assertLimit(catchThrowable(() -> pay(1)));
        assertThat(records.countLiveBySalesOrder(FACTORY, orderId)).isZero();
    }

    @Test
    void cachedOnlyReservesBalanceAfterMigration() throws Exception {
        cache(30);
        migrate();
        received("30", 1);
        assertLimit(catchThrowable(() -> pay(71)));
        assertThat(catchThrowable(() -> pay(70))).isNull();
    }

    @Test
    void verifiedWithOwnLedgerCountsOnce() {
        payments.verifyPayment(FACTORY, pay(30).getId(), 22L);
        assertThat(jdbc.queryForObject("select sum(abs(amount)) from ar_ap_transactions where factory_id=? "
                + "and sales_order_id=? and transaction_type='AR_PAYMENT'", BigDecimal.class, FACTORY, orderId))
                .isEqualByComparingTo("30");
        assertLimit(catchThrowable(() -> pay(71)));
        assertThat(catchThrowable(() -> pay(70))).isNull();
    }

    private PaymentRecord pay(int amount) {
        return payments.recordPayment(FACTORY, orderId, BigDecimal.valueOf(amount), PaymentMethod.BANK_TRANSFER,
                LocalDate.now(), null, null, 11L, null);
    }

    private void assertLimit(Throwable failure) {
        assertThat(failure).isInstanceOf(BusinessException.class).hasMessage(LIMIT);
        assertThat(((BusinessException) failure).getCode()).isEqualTo(409);
    }

    @Test
    void sequentialSameAmountHitsBalanceBeforeDuplicate() {
        assertThat(pay(60).getStatus()).isEqualTo(PaymentRecordStatus.PENDING);
        assertLimit(catchThrowable(() -> pay(60)));
        assertThat(records.countLiveBySalesOrder(FACTORY, orderId)).isOne();
    }

    @Test
    void concurrentSameAmountHitsBalanceBeforeDuplicate() throws Exception {
        assertLimit(overlap(() -> pay(60), () -> pay(60)));
        assertThat(records.countLiveBySalesOrder(FACTORY, orderId)).isOne();
    }

    @Test
    void concurrentDifferentAmountsCannotOverbook() throws Exception {
        assertLimit(overlap(() -> pay(60), () -> pay(55)));
        assertThat(records.countLiveBySalesOrder(FACTORY, orderId)).isOne();
    }

    @Test
    void onlyLiveClaimsConsumeCapacityAndExactFitIsAllowed() {
        PaymentRecord rejected = pay(21);
        rejected.setStatus(PaymentRecordStatus.REJECTED);
        records.saveAndFlush(rejected);
        PaymentRecord deleted = pay(22);
        deleted.setDeletedAt(LocalDateTime.now());
        records.saveAndFlush(deleted);
        assertThat(pay(60).getStatus()).isEqualTo(PaymentRecordStatus.PENDING);
        assertThat(pay(40).getStatus()).isEqualTo(PaymentRecordStatus.PENDING);
        assertThat(records.countLiveBySalesOrder(FACTORY, orderId)).isEqualTo(2);
        assertLimit(catchThrowable(() -> pay(1)));
    }

    @Test
    void verifiedAndPendingCountTogether() {
        PaymentRecord verified = pay(30);
        payments.verifyPayment(FACTORY, verified.getId(), 22L);
        pay(50);
        assertLimit(catchThrowable(() -> pay(21)));
        pay(20);
    }

    private void quick(int amount) {
        arAp.recordArPayment(FACTORY, "QA-C", orderId, BigDecimal.valueOf(amount),
                PaymentMethod.BANK_TRANSFER, null, 11L, "快速收款");
    }

    private void received(String sum, int rows) {
        assertThat(orders.findById(orderId).orElseThrow().getPaidAmount()).isEqualByComparingTo(sum);
        assertThat(jdbc.queryForObject("select count(*) from ar_ap_transactions where factory_id=? "
                + "and sales_order_id=? and transaction_type='AR_PAYMENT' and deleted_at is null",
                Integer.class, FACTORY, orderId)).isEqualTo(rows);
    }

    @Test
    void mixedReceiptsSettle() {
        quick(40);
        payments.verifyPayment(FACTORY, pay(60).getId(), 22L);
        received("100", 2);
        assertThat(orders.findById(orderId).orElseThrow().getSettlementFlag()).isTrue();
    }

    @Test
    void retryHasOneLinkedReceipt() {
        String id = pay(35).getId();
        payments.verifyPayment(FACTORY, id, 22L);
        assertThat(catchThrowable(() -> payments.verifyPayment(FACTORY, id, 22L)))
                .isInstanceOf(IllegalStateException.class);
        received("35", 1);
        assertThat(jdbc.queryForObject("select count(*) from ar_ap_transactions where factory_id=? "
                + "and sales_order_id=? and source_type='PAYMENT_RECORD' and source_id=?",
                Integer.class, FACTORY, orderId, id)).isOne();
    }

    @Test
    void legacyVerificationKeepsOwnerAndIsNotPostedTwice() throws Exception {
        var record = payments.verifyPayment(FACTORY, pay(35).getId(), 22L);
        String id = jdbc.queryForObject("select id from ar_ap_transactions where sales_order_id=?", String.class, orderId);
        jdbc.update("update ar_ap_transactions set source_type=null,source_id=null where id=?", id);
        cache(0);
        migrate();
        migrate();
        received("35", 1);
        assertThat(ledger.findById(id).orElseThrow().getSourceId()).isEqualTo(record.getId());
        assertThat(ledger.verifiedReceiptOwner(FACTORY, id)).isEqualTo(11L);
        jdbc.update("update ar_ap_transactions set source_id='wrong' where id=?", id);
        assertThat(ledger.verifiedReceiptOwner(FACTORY, id)).isNull();
    }

    @Test
    void registrationLocksOutQuick() throws Exception {
        assertLimit(overlap(() -> pay(60), () -> quick(55)));
        assertThat(records.countLiveBySalesOrder(FACTORY, orderId)).isOne();
        assertThat(jdbc.queryForObject("select count(*) from ar_ap_transactions where sales_order_id=?",
                Integer.class, orderId)).isZero();
    }

    @Test
    void quickLocksOutQuick() throws Exception {
        assertLimit(overlap(() -> quick(60), () -> quick(55)));
        received("60", 1);
    }

    @Test
    void pendingReservesAgainstQuick() {
        pay(60);
        assertLimit(catchThrowable(() -> quick(41)));
        quick(40);
        received("40", 1);
    }

    private void credit(String type, int amount, String source, String salesOrder) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                insert into ar_ap_transactions(id,factory_id,transaction_number,transaction_type,counterparty_type,
                    counterparty_id,sales_order_id,amount,balance_after,transaction_date,approval_status,
                    self_approved,version,created_at,updated_at,source_type,source_id)
                values (?,'QA-FIN',?,?,'CUSTOMER','QA-C',?,?,0,current_date,'APPROVED',false,0,now(),now(),?,?)
                """, id, id, type, salesOrder, amount, source, orderId);
    }

    private void checkCredit() {
        assertLimit(catchThrowable(() -> pay(71)));
        assertLimit(catchThrowable(() -> quick(71)));
        quick(70);
        received("70", 1);
    }

    @Test
    void creditNoteReducesBalance() {
        credit("AR_CREDIT_NOTE", 30, null, orderId);
        checkCredit();
    }

    @Test
    void approvedAdjustmentReducesBalance() {
        credit("AR_ADJUSTMENT", -30, null, orderId);
        credit("AR_ADJUSTMENT", 10, null, orderId);
        // A cash refund and its reversal cancel each other, not a second return.
        credit("AR_REFUND", 10, "RETURN_REFUND", orderId);
        credit("AR_ADJUSTMENT", -10, "RETURN_REFUND_REVERSAL", orderId);
        checkCredit();
    }

    @Test
    void returnLinkedBySourceReducesBalance() {
        jdbc.update("""
                insert into return_orders(id,factory_id,return_number,return_type,status,counterparty_id,
                    source_order_id,return_date,tax_amount,with_goods,created_by,vflag,created_at,updated_at,version)
                values (?,'QA-FIN',?,'SALES_RETURN','DRAFT','QA-C',?,current_date,0,true,11,'UNCREATED',now(),now(),0)
                """, orderId, orderId, orderId);
        credit("AR_ADJUSTMENT", -30, "RETURN_ORDER", null);
        checkCredit();
    }

    private void migrate() throws Exception {
        jdbc.execute(java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/resources/db/flyway/V20261216_6795__order_receipt_ledger.sql")));
    }

    @Test
    void historicalDifferenceAndUnpostedVerificationAreBackfilledOnce() throws Exception {
        quick(10);
        PaymentRecord legacy = pay(20);
        legacy.setStatus(PaymentRecordStatus.VERIFIED);
        records.saveAndFlush(legacy);
        cache(55);
        received("55", 1);
        migrate();
        received("55", 3);
        migrate();
        received("55", 3);
        assertThat(jdbc.queryForObject("select amount from ar_ap_transactions where factory_id=? "
                + "and sales_order_id=? and remark='B795_HISTORICAL_BACKFILL'",
                BigDecimal.class, FACTORY, orderId)).isEqualByComparingTo("-25");
        assertThat(jdbc.queryForObject("select amount from ar_ap_transactions where factory_id=? "
                + "and sales_order_id=? and source_type='PAYMENT_RECORD' and source_id=?",
                BigDecimal.class, FACTORY, orderId, legacy.getId())).isEqualByComparingTo("-20");
    }

    @Test
    void duplicateSourceIsRejectedByDatabase() throws Exception {
        migrate();
        credit("AR_PAYMENT", -10, "PAYMENT_RECORD", orderId);
        assertThat(catchThrowable(() -> credit("AR_PAYMENT", -10, "PAYMENT_RECORD", orderId)))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
    }

    @Test
    void paidAmountHasOneWriter() throws Exception {
        var calls = java.util.regex.Pattern.compile("\\bsetPaidAmount\\s*\\(|::\\s*setPaidAmount\\b");
        try (var files = java.nio.file.Files.walk(java.nio.file.Path.of("src/main/java"))) {
            int count = 0;
            for (var file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String text = java.nio.file.Files.readString(file);
                var matcher = calls.matcher(text);
                while (matcher.find()) {
                    assertThat(file.getFileName().toString()).isEqualTo("ArApServiceImpl.java");
                    assertThat(text.substring(0, matcher.start()).substring(text.lastIndexOf("\n    private ", matcher.start())))
                            .startsWith("\n    private void recomputePaidAmount(").doesNotContain("\n    }");
                    count++;
                }
            }
            assertThat(count).isOne();
        }
    }
}

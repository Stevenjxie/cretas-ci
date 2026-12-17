package com.cretas.aims.service.finance;

import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.finance.ArApTransaction;
import com.cretas.aims.entity.finance.ArPostingPending;
import com.cretas.aims.entity.finance.ArPostingPendingStatus;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.NotificationTexts;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.finance.ArApTransactionRepository;
import com.cretas.aims.repository.finance.ArPostingPendingRepository;
import com.cretas.aims.service.notification.NotificationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B172 并发验证: 同一客户的两张发运单「同时」确认发货时, 两笔应收都必须挂上, 客户余额 = 两笔之和,
 * 不产生待补账、不发「挂账失败」告警。
 *
 * <p>缺陷(修前): 挂账要改客户余额, {@code Customer} 带 {@code @Version}。后提交的那笔挂账乐观锁失败,
 * {@code ArPostingPendingService} 把它当成「真正没挂上」落一条待补账并告警; 人工补账动作没有做,
 * 这笔应收就一直缺着。修复 = 并发类失败在全新事务里重试(挂账本身按发运单幂等)。
 *
 * <p>真实 Hibernate + 真实事务管理器 + 真实 {@code ArApServiceImpl}, 不是 Mockito 仓库。
 * 这里的「撞车」是确定性交错(甲读客户 → 乙读写并提交 → 甲写), 不依赖线程调度, H2 与 PG 语义一致;
 * 真线程抢同一行的用例在 PG 子类 {@code ArPostingConcurrentCustomerPostgresContractTest}。
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
@Import({ArPostingPendingService.class, com.cretas.aims.service.finance.impl.ArApServiceImpl.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DisplayName("发货挂账并发: 同一客户两张发运单同时挂账, 两笔都挂上且余额相加")
class ArPostingConcurrentCustomerContractTest {

    protected static final String F = "F-ARCC-1";
    protected static final String CUSTOMER_ID = "CUST-ARCC-1";
    protected static final BigDecimal OPENING = new BigDecimal("10.00");

    @Autowired protected ArPostingPendingService service;
    @Autowired protected ArPostingPendingRepository pendingRepo;
    @Autowired protected ArApTransactionRepository arRepo;
    @Autowired protected ArApService realArApService;
    @Autowired protected CustomerRepository customerRepo;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected PlatformTransactionManager tm;
    @MockBean protected FinanceRowScopeQuery rowScope;
    @MockBean protected AccountingPeriodService accountingPeriodService;
    @MockBean protected FinancePaymentReferenceLock paymentReferenceLock;
    @MockBean protected NotificationService notificationService;

    @BeforeEach
    void seed() {
        deleteRows();
        dropForeignKeyEnforcement();
        when(rowScope.creators(any())).thenReturn(null);
        Customer c = new Customer();
        c.setId(CUSTOMER_ID);
        c.setFactoryId(F);
        c.setCode("ARCC-1");
        c.setCustomerCode("ARCC-1");
        c.setName("并发挂账客户");
        c.setCreatedBy(1L);
        c.setCurrentBalance(OPENING);
        new TransactionTemplate(tm).executeWithoutResult(s -> customerRepo.saveAndFlush(c));
    }

    @AfterEach
    void clean() {
        deleteRows();
        if (!onPostgres()) {
            // H2 内存库被同一 JVM 里的其它测试类共用: 用完把外键检查开回去, 不改别人的前提
            jdbc.execute("SET REFERENTIAL_INTEGRITY TRUE");
        }
    }

    private void deleteRows() {
        jdbc.update("DELETE FROM ar_posting_pending WHERE factory_id = ?", F); // 实体禁止删除, 清理走 SQL
        jdbc.update("DELETE FROM ar_ap_transactions WHERE factory_id = ?", F);
        jdbc.update("DELETE FROM customers WHERE factory_id = ?", F);
    }

    private boolean onPostgres() {
        String product = jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<String>)
                con -> con.getMetaData().getDatabaseProductName());
        return product != null && product.toLowerCase().contains("postgres");
    }

    /** 本类只建客户/应收/待补账三张表的行, 不建工厂等父表行: 关掉外键约束(PG 测试库是一次性的, H2 用完开回)。 */
    private void dropForeignKeyEnforcement() {
        if (onPostgres()) {
            jdbc.execute("DO $$ DECLARE r record; BEGIN "
                    + "FOR r IN SELECT conrelid::regclass AS t, conname FROM pg_constraint "
                    + "WHERE contype = 'f' AND connamespace = current_schema()::regnamespace LOOP "
                    + "EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', r.t, r.conname); END LOOP; END $$");
        } else {
            jdbc.execute("SET REFERENTIAL_INTEGRITY FALSE");
        }
    }

    @Test
    @DisplayName("甲读到客户旧余额后乙先提交: 甲的挂账重试后挂上, 两笔应收金额各自正确, 余额 = 期初 + 两笔, 无待补账无告警")
    void staleCustomerCollisionIsRetriedAndBothReceivablesPost() throws Exception {
        AtomicInteger attemptsA = new AtomicInteger();
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            ship("DLV-A", "DN-A", new BigDecimal("100.00"), () -> {
                if (attemptsA.incrementAndGet() == 1) {
                    // 甲: 先在本事务里读到客户(版本/余额被本事务的持久化上下文钉住)
                    customerRepo.findByIdAndFactoryId(CUSTOMER_ID, F).orElseThrow();
                    // 乙: 另一个线程里完整走完一张发运单的挂账并提交(客户版本 +1, 余额 +23.45)
                    try {
                        other.submit(() -> ship("DLV-B", "DN-B", new BigDecimal("23.45"),
                                () -> post("DLV-B", new BigDecimal("23.45")))).get(30, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException("乙的挂账没有跑完", e);
                    }
                }
                return post("DLV-A", new BigDecimal("100.00"));
            });
        } finally {
            other.shutdownNow();
        }

        assertThat(attemptsA.get())
                .as("阳性对照: 甲第一次必须真的撞上乐观锁并重跑了一次(=2); 等于 1 说明没撞上, 本用例什么都没证明")
                .isEqualTo(2);
        assertThat(amountOf("DLV-A")).as("甲的应收金额").isEqualByComparingTo("100.00");
        assertThat(amountOf("DLV-B")).as("乙的应收金额").isEqualByComparingTo("23.45");
        assertThat(arRepo.findAll().stream().filter(t -> F.equals(t.getFactoryId())).count())
                .as("每张发运单恰好一笔应收").isEqualTo(2);
        assertThat(balance()).as("客户余额 = 期初 10.00 + 100.00 + 23.45").isEqualByComparingTo("133.45");
        assertThat(rows(ArPostingPendingStatus.PENDING)).as("撞车不是失败: 不留待补账").isEmpty();
        assertThat(rows(ArPostingPendingStatus.RESOLVED)).as("两张发运单的意图行都自动关闭").hasSize(2);
        NotificationTexts.verifyNoRoleNotification(notificationService);
    }

    @Test
    @DisplayName("阴性对照: 业务失败(非并发)不重试, 一次就落待补账并告警, 金额照记")
    void businessFailureIsNotRetried() {
        AtomicInteger attempts = new AtomicInteger();

        ship("DLV-BIZ", "DN-BIZ", new BigDecimal("55.50"), () -> {
            attempts.incrementAndGet();
            throw new BusinessException(403, "无权访问该销售订单的应收");
        });

        assertThat(attempts.get()).as("业务失败只尝试一次").isEqualTo(1);
        List<ArPostingPending> open = rows(ArPostingPendingStatus.PENDING);
        assertThat(open).hasSize(1);
        assertThat(open.get(0).getDeliveryId()).isEqualTo("DLV-BIZ");
        assertThat(open.get(0).getAmount()).isEqualByComparingTo("55.50");
        assertThat(open.get(0).getFailureReason()).contains("无权访问该销售订单的应收");
        assertThat(balance()).as("没挂上, 余额不动").isEqualByComparingTo("10.00");
        verify(notificationService, times(1)).notifyRole(eq(F), eq("finance_manager"), any());
    }

    @Test
    @DisplayName("重试用完仍冲突: 恰好尝试 POSTING_MAX_ATTEMPTS 次后落待补账并告警(不无限重试, 也不静默)")
    void exhaustedRetriesStillLandInPending() {
        AtomicInteger attempts = new AtomicInteger();

        ship("DLV-EXH", "DN-EXH", new BigDecimal("77.00"), () -> {
            attempts.incrementAndGet();
            throw new ObjectOptimisticLockingFailureException(Customer.class, CUSTOMER_ID);
        });

        assertThat(attempts.get()).isEqualTo(ArPostingPendingService.POSTING_MAX_ATTEMPTS);
        List<ArPostingPending> open = rows(ArPostingPendingStatus.PENDING);
        assertThat(open).hasSize(1);
        assertThat(open.get(0).getAmount()).isEqualByComparingTo("77.00");
        assertThat(open.get(0).getFailureReason()).contains("ObjectOptimisticLockingFailureException");
        assertThat(arRepo.findAll().stream().filter(t -> F.equals(t.getFactoryId())).count()).isZero();
        verify(notificationService, times(1)).notifyRole(eq(F), eq("finance_manager"), any());
    }

    // ---------------------------------------------------------------- helpers

    /** 「发货事务」: 事务内登记挂账, 挂账在提交后(afterCommit)的独立事务里跑, 与生产一致。 */
    protected void ship(String deliveryId, String deliveryNumber, BigDecimal amount, Supplier<?> poster) {
        new TransactionTemplate(tm).executeWithoutResult(s ->
                service.postAfterShipCommit(F, deliveryId, deliveryNumber, null, CUSTOMER_ID, 5L,
                        amount, 7L, null, poster));
    }

    /** 真实挂账动作(与 SalesServiceImpl#shipDelivery 里的 poster 同一个调用, 不关联销售订单)。 */
    protected ArApTransaction post(String deliveryId, BigDecimal amount) {
        ArApTransaction ar = realArApService.recordReceivableIfAbsent(F, CUSTOMER_ID, null,
                "SALES_DELIVERY", deliveryId, amount, LocalDate.now().plusDays(30), 7L, "B172 并发挂账");
        if (ar == null) {
            throw new IllegalStateException("自动挂账被跳过(未生成应收)");
        }
        return ar;
    }

    protected BigDecimal amountOf(String deliveryId) {
        return jdbc.queryForObject("SELECT amount FROM ar_ap_transactions WHERE factory_id = ? "
                        + "AND source_type = 'SALES_DELIVERY' AND source_id = ? AND deleted_at IS NULL",
                BigDecimal.class, F, deliveryId);
    }

    protected BigDecimal balance() {
        return jdbc.queryForObject("SELECT current_balance FROM customers WHERE id = ?",
                BigDecimal.class, CUSTOMER_ID);
    }

    protected List<ArPostingPending> rows(ArPostingPendingStatus status) {
        return pendingRepo.findAll().stream()
                .filter(r -> F.equals(r.getFactoryId()) && r.getStatus() == status).toList();
    }
}

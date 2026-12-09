package com.cretas.aims.service.finance;

import com.cretas.aims.entity.finance.ArPostingPendingStatus;
import com.cretas.aims.i18n.NotificationTexts;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B172 并发验证的真 PostgreSQL 版: 父类的全部用例在 PG 上重跑一遍, 另加真线程抢同一客户行的用例。
 *
 * <p>本机禁 Docker/WSL 跑不了, 由 java-gate 的 postgres-reversal-concurrency 分片执行
 * (清单 scripts/ci/java-gate-pg-tests.txt); 没有 CRETAS_WORKFLOW_PG_VERIFY=true 时整类跳过, 跳过不算通过。
 */
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@DisplayName("发货挂账并发(真 PostgreSQL): 同一客户多张发运单同时挂账")
class ArPostingConcurrentCustomerPostgresContractTest extends ArPostingConcurrentCustomerContractTest {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        if (!"true".equals(System.getenv("CRETAS_WORKFLOW_PG_VERIFY"))) {
            return; // 整类已被 @EnabledIfEnvironmentVariable 跳过; 不碰任何数据库
        }
        String bound = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"))
                + "?stringtype=unspecified";
        registry.add("spring.datasource.url", () -> bound);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username",
                () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci"));
        registry.add("spring.datasource.password",
                () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "10");
    }

    @Test
    @DisplayName("三个线程同时给同一客户挂三张发运单: 三笔应收金额各自正确, 余额 = 期初 + 三笔, 无待补账无告警")
    void threeThreadsPostingToOneCustomerAllLand() throws Exception {
        String[] deliveries = {"DLV-T1", "DLV-T2", "DLV-T3"};
        BigDecimal[] amounts = {new BigDecimal("100.00"), new BigDecimal("23.45"), new BigDecimal("0.01")};
        CyclicBarrier allHaveReadTheCustomer = new CyclicBarrier(deliveries.length);
        AtomicInteger totalAttempts = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(deliveries.length);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < deliveries.length; i++) {
                final String deliveryId = deliveries[i];
                final BigDecimal amount = amounts[i];
                futures.add(pool.submit(() -> {
                    AtomicInteger mine = new AtomicInteger();
                    ship(deliveryId, "DN-" + deliveryId, amount, () -> {
                        totalAttempts.incrementAndGet();
                        if (mine.incrementAndGet() == 1) {
                            // 第一次尝试: 三个事务都先读到同一版本的客户, 再一起往下写 —— 必有两个乐观锁失败
                            customerRepo.findByIdAndFactoryId(CUSTOMER_ID, F).orElseThrow();
                            try {
                                allHaveReadTheCustomer.await(20, TimeUnit.SECONDS);
                            } catch (Exception e) {
                                throw new IllegalStateException("三个挂账事务没有同时就位", e);
                            }
                        }
                        return post(deliveryId, amount);
                    });
                }));
            }
            for (Future<?> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(totalAttempts.get())
                .as("阳性对照: 三个事务读到同一版本, 至少两个要重跑(总尝试 >= 5); 等于 3 说明根本没撞上")
                .isGreaterThanOrEqualTo(5);
        for (int i = 0; i < deliveries.length; i++) {
            assertThat(amountOf(deliveries[i])).as(deliveries[i] + " 的应收金额").isEqualByComparingTo(amounts[i]);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_transactions WHERE factory_id = ?",
                Long.class, F)).as("每张发运单恰好一笔应收").isEqualTo(3L);
        assertThat(balance()).as("客户余额 = 10.00 + 100.00 + 23.45 + 0.01").isEqualByComparingTo("133.46");
        assertThat(rows(ArPostingPendingStatus.PENDING)).as("撞车不是失败: 不留待补账").isEmpty();
        assertThat(rows(ArPostingPendingStatus.RESOLVED)).hasSize(3);
        NotificationTexts.verifyNoRoleNotification(notificationService);
    }
}

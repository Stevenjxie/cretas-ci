package com.cretas.aims.config;

import com.cretas.aims.aspect.OsivSafeIsolationAspect;
import org.aspectj.lang.annotation.Aspect;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.AspectJExpressionPointcut;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 生产 = OSIV + Hikari autoCommit=false: 拦截器先用 OSIV 会话的连接做过不带事务的查询, 连接已处于 PG 事务中,
 * 之后 {@code @Transactional(isolation = ...)} 在 doBegin 里改隔离级别会抛
 * "Cannot change transaction isolation level in the middle of a transaction" -> 500。REQUIRES_NEW 也一样
 * (没有 Spring 事务可挂起, 照样复用 OSIV 连接; 11-07 同期需求统筹实际 500 过)。切片测试没有 OSIV, 照不出来。
 * 出过: #1532 同期需求统筹 (11-07), #2051 过程抽检列表 (11-23), #2372 质检记录列表 (11-28)。
 *
 * <p>现在由 {@link OsivSafeIsolationAspect} 统一处理: 没有外层事务时先摘下请求绑定的 EntityManager, 让事务在新连接上开。
 * 本闸保证每个声明隔离级别的方法都落在该切面的切点里 (接口上声明的、切点看不到的都会红), 运行时效果由
 * {@code TransactionIsolationUnderOsivPostgresContractTest} 在真 PG + OSIV 下逐个方法验证。
 */
class TransactionIsolationUnderOsivGuardTest {

    @Test
    void everyIsolationDeclarationIsCoveredByTheOsivAspect() {
        var scan = TransactionIsolationSites.scan();
        assertThat(scan.typesScanned()).as("INSTRUMENT DEAD: classpath scan found nothing").isGreaterThan(500);
        assertThat(scan.loadFailures()).as("扫描时加载失败的类不能静默跳过").isEmpty();

        Set<String> keys = new TreeSet<>();
        scan.sites().forEach(s -> keys.add(s.key()));
        assertThat(keys).as("positive control: 已知的隔离级别声明仍被扫到")
                .contains("PlanConcurrentReadinessService#read", "ArApServiceImpl#getStatement",
                        "InventoryLedgerSnapshotServiceImpl#repairMissingInventorySnapshots");
        assertThat(keys).as("质检记录列表不得再指定隔离级别 (11-28 500)")
                .doesNotContain("ProcessingServiceImpl#searchInspections");

        var pointcut = new AspectJExpressionPointcut();
        pointcut.setExpression(OsivSafeIsolationAspect.POINTCUT);
        List<String> uncovered = scan.sites().stream()
                .filter(s -> s.type().isInterface() || !pointcut.matches(s.method(), s.type()))
                .map(TransactionIsolationSites.Site::key).sorted().toList();
        assertThat(uncovered)
                .as("隔离级别必须直接写在 com.cretas.aims 的实现类方法或类上 (接口上的切面看不到, 生产 OSIV 下会 500)")
                .isEmpty();
    }

    @Test
    void aspectRunsOutsideTheTransactionInterceptor() {
        assertThat(OsivSafeIsolationAspect.class).hasAnnotation(Aspect.class).hasAnnotation(Component.class);
        Order order = OsivSafeIsolationAspect.class.getAnnotation(Order.class);
        assertThat(order).isNotNull();
        assertThat(order.value()).as("必须在事务拦截器外层, 否则事务已在 OSIV 连接上开过").isEqualTo(Ordered.HIGHEST_PRECEDENCE);
    }
}

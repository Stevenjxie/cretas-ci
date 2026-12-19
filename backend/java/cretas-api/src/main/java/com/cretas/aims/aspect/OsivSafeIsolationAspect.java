package com.cretas.aims.aspect;

import com.cretas.aims.service.reports.OperatingReportCollector;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.engine.spi.SessionImplementor;
import org.hibernate.resource.jdbc.internal.LogicalConnectionManagedImpl;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.aop.support.AopUtils;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionAttribute;
import org.springframework.transaction.interceptor.TransactionAttributeSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 让 {@code @Transactional(isolation = ...)} 在生产 OSIV 请求线程上能真正开出指定隔离级别的事务, 而不是 500。
 *
 * <p>生产 = OSIV + Hikari autoCommit=false + Hibernate DELAYED_ACQUISITION_AND_HOLD。请求进 controller 之前, 拦截器
 * (如 @RequireModule 走的 {@code UserModuleAccessRepository.findActive}, 一条不带事务的自定义查询) 已经用 OSIV 会话
 * 的连接查过库, 这条连接处于一个没提交的 PG 事务里。此时 Spring 还没有事务, 所以无论 REQUIRED 还是 REQUIRES_NEW
 * 都没东西可挂起, JpaTransactionManager 直接复用 OSIV 的 EntityManager 和它那条连接, 在 doBegin 里
 * {@code setTransactionIsolation} → PG 驱动抛 "Cannot change transaction isolation level in the middle of a
 * transaction" → CannotCreateTransactionException → 500 (11-07 同期需求统筹 #1532、11-28 质检记录列表 #2372)。
 * 会不会 500 取决于方法之前最后一次查库是不是带事务的, 换一个拦截器或参数求值顺序就会翻转, 不能逐个调用点去躲。
 *
 * <p>做法与 {@code FactoryFormalRuntimeReadback} 相同: 没有 Spring 事务、方法声明了隔离级别时, 先把请求绑定的
 * EntityManagerHolder 摘下, 事务管理器于是新开 EntityManager + 新连接 (空闲状态, 可以设隔离级别), 方法结束后原样
 * 挂回。效果等同于外层已有事务时 REQUIRES_NEW 的挂起。已有 Spring 事务时什么都不做 (REQUIRED 加入外层、
 * REQUIRES_NEW 由 Spring 自己挂起, 都不会 500)。
 *
 * <p>代价: 方法执行期间多占一条连接 (同 REQUIRES_NEW); 方法里读到的实体在方法返回后是脱管的, 返回值须是 DTO /
 * 无懒加载关联的实体。必须排在事务拦截器外层, 所以是最高优先级。
 */
@Aspect
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class OsivSafeIsolationAspect {

    /** 闸 {@code TransactionIsolationUnderOsivGuardTest} 用同一个表达式核对每个声明隔离级别的方法都被它覆盖。 */
    public static final String POINTCUT = "execution(* com.cretas.aims..*(..)) && "
            + "(@annotation(org.springframework.transaction.annotation.Transactional) "
            + "|| @within(org.springframework.transaction.annotation.Transactional))";

    private final TransactionAttributeSource attributes = new AnnotationTransactionAttributeSource(false);

    private final ObjectProvider<EntityManagerFactory> primary;

    public OsivSafeIsolationAspect(@Qualifier("primaryEntityManagerFactory") ObjectProvider<EntityManagerFactory> primary) {
        this.primary = primary;
    }

    @Around(POINTCUT)
    public Object beginOutsideTheRequestSession(ProceedingJoinPoint joinPoint) throws Throwable {
        if (joinPoint.getTarget() instanceof OperatingReportCollector
                && "collect".equals(joinPoint.getSignature().getName()) && declaresIsolation(joinPoint)) {
            return collectOutsideRequest(joinPoint);
        }
        if (TransactionSynchronizationManager.isActualTransactionActive() || !declaresIsolation(joinPoint)) {
            return joinPoint.proceed();
        }
        Map<Object, Object> detached = new LinkedHashMap<>();
        for (Map.Entry<Object, Object> resource : TransactionSynchronizationManager.getResourceMap().entrySet()) {
            if (resource.getKey() instanceof EntityManagerFactory && resource.getValue() instanceof EntityManagerHolder) {
                detached.put(resource.getKey(), resource.getValue());
            }
        }
        detached.keySet().forEach(TransactionSynchronizationManager::unbindResource);
        try {
            return joinPoint.proceed();
        } finally {
            detached.forEach(TransactionSynchronizationManager::bindResource);
        }
    }

    // Only the primary request session belongs to this collector. Another manager's
    // transaction must neither hide an idle OSIV session nor be suspended here.
    private Object collectOutsideRequest(ProceedingJoinPoint call) throws Throwable {
        var factory = primary.getObject();
        if (!(TransactionSynchronizationManager.getResource(factory) instanceof EntityManagerHolder holder)
                || holder.isSynchronizedWithTransaction()) {
            return call.proceed();
        }
        var em = holder.getEntityManager();
        if (em.getTransaction().isActive()) {
            return call.proceed(); // let REQUIRES_NEW suspend the real outer transaction
        }
        // The request EntityManager may itself be a Spring proxy.
        releaseReportConnection(em.unwrap(SessionImplementor.class));
        TransactionSynchronizationManager.unbindResource(factory);
        try {
            return call.proceed();
        } finally {
            TransactionSynchronizationManager.bindResource(factory, holder);
        }
    }

    private static void releaseReportConnection(SessionImplementor session) {
        // Return only a provider-owned connection after a completed read. Preserve
        // the persistence context, open cursors and any pending unit of work.
        var jdbc = session.getJdbcCoordinator().getLogicalConnection();
        if (jdbc instanceof LogicalConnectionManagedImpl && jdbc.isPhysicallyConnected()
                && !jdbc.getResourceRegistry().hasRegisteredResources() && !session.isDirty()) {
            jdbc.manualDisconnect();
        }
    }

    private boolean declaresIsolation(ProceedingJoinPoint joinPoint) {
        Method method = ((MethodSignature) joinPoint.getSignature()).getMethod();
        Class<?> target = joinPoint.getTarget() == null ? method.getDeclaringClass()
                : AopUtils.getTargetClass(joinPoint.getTarget());
        TransactionAttribute attribute = attributes.getTransactionAttribute(method, target);
        return attribute != null && attribute.getIsolationLevel() != TransactionDefinition.ISOLATION_DEFAULT;
    }
}

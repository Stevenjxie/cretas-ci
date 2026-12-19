package com.cretas.aims.integration;

import com.cretas.aims.aspect.OsivSafeIsolationAspect;
import com.cretas.aims.config.TransactionIsolationSites;
import com.cretas.aims.config.datasource.PrimaryDataSourceConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.Resource;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.Mockito;
import org.postgresql.core.BaseConnection;
import org.postgresql.core.TransactionState;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.orm.jpa.support.OpenEntityManagerInViewInterceptor;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.ConfigurableTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.ServletWebRequest;

import javax.sql.DataSource;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真 PG + 生产连接池 (Hikari autoCommit=false) + OSIV 会话: 每一个声明了隔离级别的事务方法 (由
 * {@link TransactionIsolationSites} 扫出, 新增的自动进来) 都在「拦截器已用同一条连接做过不带事务的查询」之后调用,
 * 断言事务真的以声明的隔离级别开在一条新连接上, 而不是 "Cannot change transaction isolation level in the middle
 * of a transaction" (生产 500)。方法体里的协作者是 mock, 方法体抛什么都无所谓, 要看的是事务开没开出来。
 *
 * <p>{@link #instrumentReproducesTheProductionFailure} 是阳性对照: 同一前提下不经切面直接开 REPEATABLE READ 必须失败,
 * 否则说明这个测试的前提没造出来。
 */
@SpringBootTest(classes = TransactionIsolationUnderOsivPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.sql.init.mode=never",
        "spring.jpa.hibernate.ddl-auto=none", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.connection.provider_disables_autocommit=true",
        "spring.main.allow-bean-definition-overriding=true"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class TransactionIsolationUnderOsivPostgresContractTest {
    private static final String SCHEMA = "isolation_osiv_" + UUID.randomUUID().toString().replace("-", "");
    private static final List<Begin> BEGINS = new CopyOnWriteArrayList<>();
    private static final TransactionIsolationSites.Scan SCAN = TransactionIsolationSites.scan();
    private static JdbcTemplate outside;

    record Begin(String isolation, boolean onRequestSession, boolean requestConnected, Throwable failure) {}

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({HibernateJpaAutoConfiguration.class, AopAutoConfiguration.class})
    @Import({PrimaryDataSourceConfig.class, OsivSafeIsolationAspect.class})
    static class Runtime {
        @Bean
        static PropertySourcesPlaceholderConfigurer lenientPlaceholders() {
            var configurer = new PropertySourcesPlaceholderConfigurer();
            configurer.setIgnoreUnresolvablePlaceholders(true);
            return configurer;
        }

        /** 把每个声明隔离级别的类注册成真 bean (走真实的事务代理 + 切面), 它缺的协作者一律补 mock。 */
        @Bean
        static BeanDefinitionRegistryPostProcessor isolationTargets() {
            return new BeanDefinitionRegistryPostProcessor() {
                @Override
                public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) {
                    for (Class<?> type : targetTypes()) {
                        registry.registerBeanDefinition("osivTarget" + type.getSimpleName(), new RootBeanDefinition(type));
                    }
                }

                @Override
                public void postProcessBeanFactory(ConfigurableListableBeanFactory factory) {
                    for (Class<?> type : targetTypes()) {
                        for (Class<?> dependency : dependencies(type)) {
                            if (factory.getBeanNamesForType(dependency, true, false).length == 0) {
                                factory.registerSingleton("osivMock" + dependency.getName(), Mockito.mock(dependency));
                            }
                        }
                    }
                }
            };
        }

        @Bean
        static BeanPostProcessor recordBegins(@Qualifier("primaryEntityManagerFactory") ObjectProvider<EntityManagerFactory> emf) {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (bean instanceof ConfigurableTransactionManager manager && bean instanceof PlatformTransactionManager) {
                        manager.addListener(new TransactionExecutionListener() {
                            @Override
                            public void afterBegin(TransactionExecution transaction, Throwable beginFailure) {
                                if (beginFailure != null) {
                                    BEGINS.add(new Begin(null, false, false, beginFailure));
                                    return;
                                }
                                EntityManager em = EntityManagerFactoryUtils.getTransactionalEntityManager(emf.getObject());
                                String isolation = em.unwrap(Session.class).doReturningWork(c -> {
                                    try (var st = c.createStatement(); var rs = st.executeQuery("SHOW transaction_isolation")) {
                                        rs.next();
                                        return rs.getString(1);
                                    }
                                });
                                var requestEm = REQUEST_SESSION.get();
                                boolean connected = requestEm != null && requestEm.unwrap(org.hibernate.engine.spi.SessionImplementor.class)
                                        .getJdbcCoordinator().getLogicalConnection().isPhysicallyConnected();
                                BEGINS.add(new Begin(isolation, em == requestEm, connected, null));
                            }
                        });
                    }
                    return bean;
                }
            };
        }
    }

    private static final ThreadLocal<EntityManager> REQUEST_SESSION = new ThreadLocal<>();

    private static List<Class<?>> targetTypes() {
        return SCAN.sites().stream().map(TransactionIsolationSites.Site::type)
                .filter(t -> !t.isInterface() && !Modifier.isAbstract(t.getModifiers())).distinct().toList();
    }

    private static Set<Class<?>> dependencies(Class<?> type) {
        Set<Class<?>> out = new LinkedHashSet<>();
        Constructor<?>[] constructors = type.getDeclaredConstructors();
        Constructor<?> chosen = constructors.length == 1 ? constructors[0] : Stream.of(constructors)
                .filter(c -> c.isAnnotationPresent(Autowired.class)).findFirst().orElse(null);
        if (chosen != null) out.addAll(List.of(chosen.getParameterTypes()));
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                Autowired autowired = f.getAnnotation(Autowired.class);
                if ((autowired != null && autowired.required()) || f.isAnnotationPresent(Resource.class)) out.add(f.getType());
            }
        }
        out.removeIf(t -> t.isPrimitive() || t.isArray() || t == String.class || ObjectProvider.class.isAssignableFrom(t)
                || Optional.class == t || Collection.class.isAssignableFrom(t) || Map.class.isAssignableFrom(t));
        return out;
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String base = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        String url = base + "?currentSchema=" + SCHEMA;
        String user = System.getenv("CRETAS_WORKFLOW_PG_USER");
        String password = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
        outside = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        outside.execute("CREATE SCHEMA " + SCHEMA);
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> user);
        registry.add("spring.datasource.password", () -> password);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @Autowired private ApplicationContext context;
    @Autowired private DataSource dataSource;
    @Autowired @Qualifier("primaryEntityManagerFactory") private EntityManagerFactory entityManagerFactory;
    @Autowired @Qualifier("primaryTransactionManager") private PlatformTransactionManager transactionManager;

    private OpenEntityManagerInViewInterceptor osiv;
    private ServletWebRequest request;

    /** 生产请求进 controller 前的样子: OSIV 会话已绑定, 它的连接做过一次不带事务的查询, 处于 PG 事务中。 */
    private EntityManagerHolder openRequestThatAlreadyQueried() {
        request = new ServletWebRequest(new MockHttpServletRequest());
        osiv = new OpenEntityManagerInViewInterceptor();
        osiv.setEntityManagerFactory(entityManagerFactory);
        osiv.preHandle(request);
        var holder = (EntityManagerHolder) TransactionSynchronizationManager.getResource(entityManagerFactory);
        assertThat(holder).isNotNull();
        REQUEST_SESSION.set(holder.getEntityManager());
        holder.getEntityManager().createNativeQuery("SELECT 1").getSingleResult();
        assertThat(((HikariDataSource) dataSource).isAutoCommit()).isFalse();
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(state(holder)).isEqualTo(TransactionState.OPEN);
        BEGINS.clear();
        return holder;
    }

    @AfterEach
    void closeRequest() {
        if (osiv != null) osiv.afterCompletion(request, null);
        osiv = null;
        REQUEST_SESSION.remove();
        BEGINS.clear();
    }

    @Test
    void instrumentReproducesTheProductionFailure() {
        openRequestThatAlreadyQueried();
        var template = new TransactionTemplate(transactionManager);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        template.setReadOnly(true);
        assertThatThrownBy(() -> template.execute(s -> 1))
                .isInstanceOf(CannotCreateTransactionException.class)
                // "Cannot change transaction isolation level in the middle of a transaction" (驱动按 JVM 语言翻译, 看 SQLState)
                .rootCause().isInstanceOfSatisfying(java.sql.SQLException.class,
                        e -> assertThat(e.getSQLState()).isEqualTo("25001"));
    }

    @Test
    void everyIsolationSiteIsExercised() {
        assertThat(SCAN.loadFailures()).isEmpty();
        assertThat(SCAN.sites()).extracting(TransactionIsolationSites.Site::key)
                .as("INSTRUMENT DEAD: the scan lost the known sites")
                .contains("ArApServiceImpl#getStatement", "InventoryLedgerSnapshotServiceImpl#repairMissingInventorySnapshots",
                        "OutsourceOrderExport#export", "PlanConcurrentReadinessService#read",
                        "OperatingReportCollector#collect", "ShortageAnalysisServiceImpl#analyzeForSalesOrder",
                        "SourceIndividualService#export", "CostLaborImportService#template",
                        "CostLaborImportService#confirm", "CostLaborReviewService#review",
                        "WarehouseLayoutController#saveLayout");
    }

    @TestFactory
    Stream<DynamicTest> isolationSitesBeginOnAFreshConnectionInsideAnOpenRequest() {
        return SCAN.sites().stream().filter(s -> !s.type().isInterface())
                .map(site -> DynamicTest.dynamicTest(site.key(), () -> {
                    // JUnit runs @AfterEach only once per factory, not per dynamic test.
                    try {
                        exercise(site);
                    } finally {
                        closeRequest();
                        assertThat(TransactionSynchronizationManager.hasResource(entityManagerFactory)).isFalse();
                    }
                }));
    }

    private void exercise(TransactionIsolationSites.Site site) throws Exception {
        EntityManagerHolder requestHolder = openRequestThatAlreadyQueried();
        Object bean = context.getBean(site.type());
        assertThat(AopUtils.isAopProxy(bean)).as("real transactional proxy").isTrue();
        Method method = site.method();
        method.setAccessible(true);
        Throwable bodyFailure = null;
        try {
            method.invoke(bean, arguments(method));
        } catch (InvocationTargetException e) {
            bodyFailure = e.getCause();
        }

        assertThat(BEGINS).as("%s: transaction was not begun (body failure: %s)", site.key(), bodyFailure).isNotEmpty();
        Begin begin = BEGINS.get(0);
        assertThat(begin.failure()).as("%s: begin failed (production 500)", site.key()).isNull();
        assertThat(begin.isolation()).as(site.key()).isEqualTo(expected(site.isolation()));
        assertThat(begin.onRequestSession()).as("%s must not run on the request-bound OSIV session", site.key()).isFalse();
        assertThat(bodyFailure).as(site.key()).isNotInstanceOf(CannotCreateTransactionException.class);
        assertThat(TransactionSynchronizationManager.getResource(entityManagerFactory))
                .as("%s: the request session is bound again afterwards", site.key()).isSameAs(requestHolder);
        if (site.key().equals("OperatingReportCollector#collect")) {
            assertThat(begin.requestConnected()).as("no second connection during collection").isFalse();
            EntityManager em = requestHolder.getEntityManager();
            var session = em.unwrap(org.hibernate.engine.spi.SessionImplementor.class);
            assertThat(session.getJdbcCoordinator().getLogicalConnection().isPhysicallyConnected())
                    .as("the report must return the idle OSIV connection").isFalse();
            assertThat(em.createNativeQuery("SELECT 1").getSingleResult()).isEqualTo(1);
        }
        assertThat(state(requestHolder)).as("%s: the request can still query", site.key())
                .isEqualTo(TransactionState.OPEN);
    }

    private void invokeReport() throws Exception {
        var site = SCAN.sites().stream().filter(s -> s.key().equals("OperatingReportCollector#collect"))
                .findFirst().orElseThrow();
        BEGINS.clear();
        try {
            site.method().invoke(context.getBean(site.type()), arguments(site.method()));
        } catch (InvocationTargetException e) {
            // Only transaction setup is under test. No report input is provided.
            assertThat(e.getCause()).isInstanceOf(NullPointerException.class);
        }
        assertThat(BEGINS).isNotEmpty();
        assertThat(BEGINS.get(0).isolation()).isEqualTo("repeatable read");
        assertThat(BEGINS.get(0).onRequestSession()).isFalse();
    }

    private void verifyRetained(EntityManagerHolder holder) throws Exception {
        var session = holder.getEntityManager().unwrap(Session.class);
        var before = session.doReturningWork(c -> c.unwrap(BaseConnection.class));
        invokeReport();
        assertThat(BEGINS.get(0).requestConnected()).isTrue();
        assertThat(TransactionSynchronizationManager.getResource(entityManagerFactory)).isSameAs(holder);
        BaseConnection after = session.doReturningWork(c -> c.unwrap(BaseConnection.class));
        assertThat(after).isSameAs(before);
    }

    @Test
    void reportKeepsPendingInsert() throws Exception {
        var holder = openRequestThatAlreadyQueried();
        var session = holder.getEntityManager().unwrap(Session.class);
        var pending = new com.cretas.aims.entity.Factory();
        pending.setId("IT-OSIV");
        pending.setName("Pending");
        session.persist(pending);
        assertThat(session.isDirty()).isTrue();
        verifyRetained(holder);
        assertThat(session.contains(pending)).isTrue();
        assertThat(session.isDirty()).isTrue();
    }

    @Test
    void reportKeepsCursorUsable() throws Exception {
        var holder = openRequestThatAlreadyQueried();
        try (var stream = holder.getEntityManager().createNativeQuery("SELECT generate_series(1, 3)").getResultStream()) {
            var cursor = stream.iterator();
            assertThat(cursor.next()).isEqualTo(1);
            verifyRetained(holder);
            assertThat(cursor.next()).isEqualTo(2);
        }
    }

    @Test
    void reportWithoutRequestDoesNotLeaveASession() throws Exception {
        invokeReport();
        assertThat(TransactionSynchronizationManager.hasResource(entityManagerFactory)).isFalse();
    }

    @Test
    void reportReleasesIdlePrimaryEvenInsideAnotherManagersTransaction() {
        var requestHolder = openRequestThatAlreadyQueried();
        var secondary = outside.getDataSource();
        var otherManager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(secondary);
        new TransactionTemplate(otherManager).executeWithoutResult(status -> {
            Long xid = outside.queryForObject("SELECT txid_current()", Long.class);
            var binding = TransactionSynchronizationManager.getResource(secondary);
            assertThat(binding).isNotNull();
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            try {
                invokeReport();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            assertThat(BEGINS.get(0).requestConnected()).isFalse();
            assertThat(TransactionSynchronizationManager.getResource(entityManagerFactory)).isSameAs(requestHolder);
            assertThat(TransactionSynchronizationManager.getResource(secondary)).isSameAs(binding);
            assertThat(outside.queryForObject("SELECT txid_current()", Long.class)).isEqualTo(xid);
            status.setRollbackOnly();
        });
        assertThat(TransactionSynchronizationManager.hasResource(secondary)).isFalse();
        assertThat(requestHolder.getEntityManager().createNativeQuery("SELECT 1").getSingleResult()).isEqualTo(1);
    }

    @Test
    void reportResumesTheSameOuterTransaction() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            var outer = EntityManagerFactoryUtils.getTransactionalEntityManager(entityManagerFactory);
            Object xid = outer.createNativeQuery("SELECT txid_current()").getSingleResult();
            try {
                invokeReport();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            assertThat(EntityManagerFactoryUtils.getTransactionalEntityManager(entityManagerFactory)).isSameAs(outer);
            assertThat(outer.createNativeQuery("SELECT txid_current()").getSingleResult()).isEqualTo(xid);
            status.setRollbackOnly();
        });
    }

    private static String expected(int isolation) {
        return switch (isolation) {
            case TransactionDefinition.ISOLATION_READ_COMMITTED -> "read committed";
            case TransactionDefinition.ISOLATION_REPEATABLE_READ -> "repeatable read";
            case TransactionDefinition.ISOLATION_SERIALIZABLE -> "serializable";
            default -> "read uncommitted";
        };
    }

    private static Object[] arguments(Method method) {
        List<Object> args = new ArrayList<>();
        for (Class<?> t : method.getParameterTypes()) args.add(sample(t));
        return args.toArray();
    }

    private static Object sample(Class<?> t) {
        if (t == String.class) return "IT-OSIV";
        if (t == boolean.class || t == Boolean.class) return false;
        if (t == int.class || t == Integer.class) return 1;
        if (t == long.class || t == Long.class) return 1L;
        if (t == double.class || t == Double.class) return 1d;
        if (t == BigDecimal.class) return BigDecimal.ONE;
        if (t == LocalDate.class) return LocalDate.of(2026, 11, 1);
        if (t == LocalDateTime.class) return LocalDateTime.of(2026, 11, 1, 0, 0);
        if (t == Instant.class) return Instant.parse("2026-11-01T00:00:00Z");
        if (t.isEnum()) return t.getEnumConstants()[0];
        if (List.class.isAssignableFrom(t) || t == Collection.class) return List.of();
        if (Set.class.isAssignableFrom(t)) return Set.of();
        if (Map.class.isAssignableFrom(t)) return Map.of();
        if (t.isPrimitive() || t.isRecord() || Modifier.isFinal(t.getModifiers())) return null;
        return Mockito.mock(t);
    }

    private static TransactionState state(EntityManagerHolder holder) {
        return holder.getEntityManager().unwrap(Session.class).doReturningWork(
                connection -> connection.unwrap(BaseConnection.class).getTransactionState());
    }
}

package com.cretas.aims.integration;

import com.cretas.aims.config.datasource.PrimaryDataSourceConfig;
import com.cretas.aims.dto.quality.ProcessCheckResponse;
import com.cretas.aims.repository.ProcessingStageRecordRepository;
import com.cretas.aims.repository.UserModuleAccessRepository;
import com.cretas.aims.service.processsecret.ProcessSecretAggregateExclusions;
import com.cretas.aims.service.quality.ProcessCheckService;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import org.aopalliance.intercept.MethodInterceptor;
import org.hibernate.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.core.BaseConnection;
import org.postgresql.core.TransactionState;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.orm.jpa.support.OpenEntityManagerInViewInterceptor;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.ServletWebRequest;

import javax.sql.DataSource;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * 线上形态: 生产的 {@link PrimaryDataSourceConfig} (Hikari autoCommit=false) + OSIV 会话。进入 controller 前
 * ModuleEnabledInterceptor 已经用 findActive 让同一条连接处于 PG 事务中, 之后服务再开事务时不能改隔离级别。
 * 上线前的切片测试都没有 OSIV, 照不出来。
 */
@SpringBootTest(classes = ProcessCheckOpenSessionPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.sql.init.mode=never",
        "spring.jpa.hibernate.ddl-auto=none", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.connection.provider_disables_autocommit=true"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class ProcessCheckOpenSessionPostgresContractTest {
    private static final String FACTORY = "IT-PROCESS-QC-OSIV";
    private static final String SCHEMA = "process_check_osiv_" + UUID.randomUUID().toString().replace("-", "");
    /** 在「条数」与「列表」两条语句之间执行, 用另一条连接提交, 制造并发变化。 */
    private static final AtomicReference<Runnable> BETWEEN_COUNT_AND_LIST = new AtomicReference<>();
    /** 独立连接 (autocommit), 只用于准备数据和制造并发变化。 */
    private static JdbcTemplate outside;

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(HibernateJpaAutoConfiguration.class)
    @Import({PrimaryDataSourceConfig.class, ProcessCheckService.class})
    static class Runtime {
        @Bean
        static BeanPostProcessor afterCountHook() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (!(bean instanceof ProcessingStageRecordRepository)) return bean;
                    ProxyFactory factory = new ProxyFactory(bean);
                    factory.addAdvice((MethodInterceptor) invocation -> {
                        Object value = invocation.proceed();
                        Runnable change = "countProcessChecks".equals(invocation.getMethod().getName())
                                ? BETWEEN_COUNT_AND_LIST.getAndSet(null) : null;
                        if (change != null) change.run();
                        return value;
                    });
                    return factory.getProxy();
                }
            };
        }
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

    @Autowired private DataSource dataSource;
    @Autowired private EntityManagerFactory entityManagerFactory;
    @Autowired private UserModuleAccessRepository moduleAccess;
    @Autowired private ProcessCheckService service;
    @MockBean private ProcessSecretAggregateExclusions aggregateExclusions;

    private OpenEntityManagerInViewInterceptor osiv;
    private ServletWebRequest request;

    @BeforeEach
    void openRequest() {
        outside.execute("""
                CREATE TABLE processing_stage_records (
                    id bigint PRIMARY KEY, factory_id text NOT NULL, production_batch_id bigint NOT NULL,
                    stage_type text NOT NULL, stage_name text, start_time timestamp,
                    created_at timestamp NOT NULL DEFAULT now(), deleted_at timestamp,
                    operator_name text, input_weight numeric(12,3), output_weight numeric(12,3),
                    pass_count int, fail_count int, product_temperature numeric(5,2), notes text);
                CREATE TABLE production_batches (
                    id bigint PRIMARY KEY, factory_id text NOT NULL, batch_number text NOT NULL,
                    product_type_id text NOT NULL, product_name text, production_plan_id text, deleted_at timestamp);
                CREATE TABLE product_types (id text PRIMARY KEY, factory_id text NOT NULL,
                    name text NOT NULL, deleted_at timestamp);
                CREATE TABLE user_module_access (id text PRIMARY KEY, factory_id text, user_id text,
                    module_code text, access_type text, granted_by text, remark text,
                    created_at timestamp, updated_at timestamp, deleted_at timestamp);
                """);
        outside.update("INSERT INTO production_batches (id, factory_id, batch_number, product_type_id) "
                + "VALUES (1, ?, 'LOT-1', 'P1')", FACTORY);
        when(aggregateExclusions.forCurrentCaller(anyString(), anyString()))
                .thenReturn(ProcessSecretAggregateExclusions.Scope.EMPTY);

        request = new ServletWebRequest(new MockHttpServletRequest());
        osiv = new OpenEntityManagerInViewInterceptor();
        osiv.setEntityManagerFactory(entityManagerFactory);
        osiv.preHandle(request);
        moduleAccess.findActive(FACTORY, "1", "quality_inspection");
    }

    @AfterEach
    void closeRequest() {
        BETWEEN_COUNT_AND_LIST.set(null);
        osiv.afterCompletion(request, null);
        outside.execute("DROP SCHEMA " + SCHEMA + " CASCADE; CREATE SCHEMA " + SCHEMA);
    }

    @Test
    void readsInsideTheRequestWhoseInterceptorAlreadyQueried() {
        // 前提成立才有意义: 生产连接池、连接已在 PG 事务中、但 Spring 还没有事务。
        assertThat(((HikariDataSource) dataSource).isAutoCommit()).isFalse();
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(requestConnectionState()).isEqualTo(TransactionState.OPEN);
        check(11);
        check(12);

        ProcessCheckResponse page = list(1, 20);

        assertThat(page.records().getContent()).extracting(ProcessCheckResponse.Row::id).containsExactly(12L, 11L);
        assertThat(page.records().getTotalElements()).isEqualTo(2);
        assertThat(total(page)).isEqualTo(2);
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
    }

    @Test
    void rowsAddedBetweenCountAndListNeverExceedTheReportedTotal() {
        check(11);
        check(12);
        BETWEEN_COUNT_AND_LIST.set(() -> check(13));

        ProcessCheckResponse page = list(1, 20);

        assertThat(BETWEEN_COUNT_AND_LIST.get()).as("INSTRUMENT DEAD: hook did not run").isNull();
        assertThat(page.records().getTotalElements()).isEqualTo(2);
        assertThat(total(page)).isEqualTo(2);
        assertThat(page.records().getContent()).extracting(ProcessCheckResponse.Row::id).containsExactly(13L, 12L);
        assertThat(list(1, 20).records().getTotalElements()).as("the concurrent row was committed").isEqualTo(3);
    }

    @Test
    void rowsRemovedBetweenCountAndListLeaveAValidEmptyPage() {
        check(11);
        check(12);
        check(13);
        BETWEEN_COUNT_AND_LIST.set(() -> outside.update(
                "UPDATE processing_stage_records SET deleted_at = now() WHERE id <> 13"));

        ProcessCheckResponse page = list(2, 2);

        assertThat(BETWEEN_COUNT_AND_LIST.get()).as("INSTRUMENT DEAD: hook did not run").isNull();
        assertThat(page.records().getContent()).isEmpty();
        assertThat(page.records().getTotalElements()).isEqualTo(3);
        assertThat(page.records().getTotalPages()).isEqualTo(2);
        assertThat(list(1, 2).records().getTotalElements()).as("the concurrent delete was committed").isEqualTo(1);
    }

    private ProcessCheckResponse list(int page, int size) {
        return service.list(FACTORY, null, null, null, null, null, page, size);
    }

    private static long total(ProcessCheckResponse page) {
        return page.typeCounts().stream().mapToLong(ProcessCheckResponse.TypeCount::count).sum();
    }

    private TransactionState requestConnectionState() {
        var holder = (EntityManagerHolder) TransactionSynchronizationManager.getResource(entityManagerFactory);
        assertThat(holder).isNotNull();
        return holder.getEntityManager().unwrap(Session.class).doReturningWork(
                connection -> connection.unwrap(BaseConnection.class).getTransactionState());
    }

    private static void check(long id) {
        outside.update("""
                INSERT INTO processing_stage_records (id, factory_id, production_batch_id, stage_type, start_time)
                VALUES (?, ?, 1, 'WEIGHT_CHECK', timestamp '2026-11-22 08:00:00' + ? * interval '1 minute')
                """, id, FACTORY, id);
    }
}

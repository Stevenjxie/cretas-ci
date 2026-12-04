package com.cretas.aims.service.execution;

import com.cretas.aims.repository.conversation.ConversationSessionRepository;
import com.cretas.aims.service.secrecy.FactorySecrecyConfig;
import com.cretas.aims.entity.conversation.ConversationSession;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronization;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class ConversationSummaryPostgresContractTest {
    @Configuration
    @EnableTransactionManagement
    static class Config {
        @Bean(destroyMethod = "close") HikariDataSource dataSource() {
            HikariConfig c = new HikariConfig();
            c.setJdbcUrl(DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL")));
            c.setUsername(System.getenv("CRETAS_WORKFLOW_PG_USER"));
            c.setPassword(System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
            c.setMaximumPoolSize(2); c.setConnectionTimeout(3000);
            return new HikariDataSource(c);
        }
        @Bean PlatformTransactionManager transactionManager(HikariDataSource ds) { return new DataSourceTransactionManager(ds); }
        @Bean JdbcTemplate jdbc(HikariDataSource ds) { return new JdbcTemplate(ds); }
        @Bean Failure failure(JdbcTemplate jdbc) { return new Failure(jdbc); }
        @Bean ConversationSessionRepository sessions() { return mock(ConversationSessionRepository.class); }
        @Bean FactorySecrecyConfig secrecy() { return mock(FactorySecrecyConfig.class); }
        @Bean WriteConversationAdmission admission() { return mock(WriteConversationAdmission.class); }
        @Bean ConversationTaskStateService service(ConversationSessionRepository sessions) {
            return new ConversationTaskStateService(sessions);
        }
    }
    static class Failure {
        final JdbcTemplate jdbc;
        final AtomicInteger rolledBack = new AtomicInteger();
        Failure(JdbcTemplate jdbc) { this.jdbc = jdbc; }
        @Transactional public void fail() {
            jdbc.queryForObject("SELECT 1", Integer.class);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCompletion(int status) {
                    if (status == STATUS_ROLLED_BACK) rolledBack.incrementAndGet();
                }
            });
            throw new IllegalStateException("private payload");
        }
        @Transactional public void read() { jdbc.queryForObject("SELECT 1", Integer.class); }
        public int rollbackCount() { return rolledBack.get(); }
    }
    @Test void failureRollsBackBeforeCallerReceivesEmptySummary() {
        try (var ctx = new AnnotationConfigApplicationContext(Config.class)) {
            var service = ctx.getBean(ConversationTaskStateService.class);
            ReflectionTestUtils.setField(service, "enabled", true);
            var repo = ctx.getBean(ConversationSessionRepository.class);
            var failure = ctx.getBean(Failure.class);
            when(repo.findSuspendedByFactoryAndUser(anyString(), anyLong())).thenAnswer(i -> { failure.fail(); return List.of(); });
            assertThat(service.summary("F006", 1L, null)).isEmpty();
            assertThat(failure.rollbackCount()).isEqualTo(1);
            failure.read();
            assertThat(ctx.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections()).isZero();
        }
    }
    @Test void secrecyFailureWithholdsNumbers() {
        try (var ctx = new AnnotationConfigApplicationContext(Config.class)) {
            var service = ctx.getBean(ConversationTaskStateService.class);
            ReflectionTestUtils.setField(service, "enabled", true);
            when(ctx.getBean(FactorySecrecyConfig.class).isOn(anyString(), any())).thenThrow(new IllegalStateException("secret"));
            var session = mock(ConversationSession.class);
            when(session.isParameterCollectionMode()).thenReturn(true);
            when(session.getStatus()).thenReturn(ConversationSession.SessionStatus.ACTIVE);
            when(session.getKnownIntentCode()).thenReturn("INVENTORY_QUERY");
            when(session.getCollectedParameters()).thenReturn(Map.of("quantity", "123"));
            when(ctx.getBean(ConversationSessionRepository.class).findBySessionIdAndFactoryIdAndUserId(anyString(), anyString(), anyLong()))
                    .thenReturn(java.util.Optional.of(session));
            when(ctx.getBean(ConversationSessionRepository.class).findSuspendedByFactoryAndUser(anyString(), anyLong())).thenReturn(List.of());
            assertThat(service.summary("F006", 1L, "session").toString()).contains("已填").doesNotContain("123");
        }
    }
    @Test void failedSummaryStillReachesSseRecognition() throws Exception {
        try (var ctx = new AnnotationConfigApplicationContext(Config.class)) {
            var summary = ctx.getBean(ConversationTaskStateService.class);
            ReflectionTestUtils.setField(summary, "enabled", true);
            var failure = ctx.getBean(Failure.class);
            when(ctx.getBean(ConversationSessionRepository.class).findSuspendedByFactoryAndUser(anyString(), anyLong()))
                    .thenAnswer(i -> {
                        if (java.util.Arrays.stream(Thread.currentThread().getStackTrace())
                                .anyMatch(frame -> frame.getMethodName().equals("summaryInTransaction"))) failure.fail();
                        return List.of();
                    });
            var harness = new SseStreamingServiceExplicitIntentAndPermissionTest.Harness();
            ReflectionTestUtils.setField(harness.service, "taskStateService", summary);
            var cache = mock(com.cretas.aims.service.SemanticCacheService.class);
            when(cache.queryCache(anyString(), anyString())).thenReturn(com.cretas.aims.dto.cache.SemanticCacheHit.miss(0L));
            ReflectionTestUtils.setField(harness.service, "semanticCacheService", cache);
            try (var actor = com.cretas.aims.security.AuthenticatedActor.trustedAsyncScope(
                    new com.cretas.aims.security.AuthenticatedActor(com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER,
                            7L, "F001", "factory_super_admin"))) {
                harness.executeIgnoringResult(IntentExecuteRequest.builder().userInput("查询库存").build());
            }
            verify(harness.aiIntentService).recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), anyLong(), anyString(), any(), any(), any(), any());
            assertThat(failure.rollbackCount()).isEqualTo(1);
        }
    }
    @Test void concurrentSummariesDoNotHoldSummaryConnectionsDuringSecrecyRead() throws Exception {
        try (var ctx = new AnnotationConfigApplicationContext(Config.class)) {
            var service = ctx.getBean(ConversationTaskStateService.class);
            ReflectionTestUtils.setField(service, "enabled", true);
            var secrecy = ctx.getBean(FactorySecrecyConfig.class);
            var failure = ctx.getBean(Failure.class);
            var barrier = new CyclicBarrier(4);
            when(secrecy.isOn(anyString(), any())).thenAnswer(i -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                barrier.await(10, TimeUnit.SECONDS); failure.read(); return true;
            });
            var repo = ctx.getBean(ConversationSessionRepository.class);
            when(repo.findSuspendedByFactoryAndUser(anyString(), anyLong())).thenReturn(List.of());
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                var futures = new java.util.ArrayList<Future<Map<String,Object>>>();
                for (int i = 0; i < 4; i++) futures.add(pool.submit(() -> service.summary("F006", 1L, null)));
                for (var f : futures) assertThat(f.get(15, TimeUnit.SECONDS)).isNotNull();
            } finally { pool.shutdownNow(); }
            assertThat(ctx.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections()).isZero();
        }
    }
}

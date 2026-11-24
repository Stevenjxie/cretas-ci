package com.cretas.aims.service.impl;

import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.learning.LearnedExpression;
import com.cretas.aims.entity.learning.LearnedExpression.SourceType;
import com.cretas.aims.entity.learning.LearningSuggestion;
import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.learning.LearnedExpressionRepository;
import com.cretas.aims.repository.learning.LearningSuggestionRepository;
import com.cretas.aims.repository.learning.CrossFactoryKnowledgeAdoptionRepository;
import com.cretas.aims.service.consent.ProcessSecretSampleFilter;
import com.cretas.aims.service.consent.TrainingConsentService;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.DriverManager;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.ArgumentMatchers.eq;

@DataJpaTest(showSql = false, properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop", "spring.flyway.enabled=false"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = LearnedExpressionReviewRepositoryQueryValidationTest.JpaConfig.class)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class LearnedExpressionReviewRepositoryQueryValidationTest {
    private static final String FACTORY = "F-EXPR-TEST";
    private static final String INTENT = "WORK_PROCESS_TASK_COMPLETE";
    private static final String SCHEMA = "expr_review_" + UUID.randomUUID().toString().replace("-", "");

    @Configuration(proxyBeanMethods = false)
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories(basePackageClasses = LearnedExpressionRepository.class)
    static class JpaConfig {}

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) throws Exception {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        String user = System.getenv("CRETAS_WORKFLOW_PG_USER");
        String password = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + SCHEMA);
        }
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> user);
        registry.add("spring.datasource.password", () -> password);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.hikari.connection-init-sql", () -> "SET search_path TO " + SCHEMA);
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
    }

    @Autowired LearnedExpressionRepository expressions;
    @Autowired TestEntityManager em;
    private ExpressionLearningServiceImpl service;
    private AIIntentConfig reviewIntent;
    private TrainingConsentService consent;
    private ProcessSecretSampleFilter filter;

    @BeforeEach
    void setUp() {
        consent = mock(TrainingConsentService.class);
        when(consent.status(FACTORY)).thenReturn(TrainingConsentService.Status.AUTHORIZED);
        filter = mock(ProcessSecretSampleFilter.class);
        when(filter.checkTrainingSample(anyString(), anyString(), any(String[].class)))
                .thenReturn(ProcessSecretSampleFilter.SampleVerdict.CLEAR);
        when(filter.checkSharedContent(anyString(), any(String[].class)))
                .thenReturn(ProcessSecretSampleFilter.SampleVerdict.CLEAR);
        service = new ExpressionLearningServiceImpl(expressions, null, null, null, null, consent, filter);
        var config = mock(IntentConfigManagementService.class);
        reviewIntent = new AIIntentConfig();
        reviewIntent.setToolName("work_process_task_complete");
        reviewIntent.setBusinessType("FACTORY");
        when(config.getIntentConfigByCode(FACTORY, INTENT)).thenReturn(reviewIntent);
        when(config.getIntentConfigByCode(FACTORY, "OTHER_REVIEWED_INTENT")).thenReturn(reviewIntent);
        when(config.resolveBusinessDomain(FACTORY)).thenReturn("FACTORY");
        ReflectionTestUtils.setField(service, "intentConfigService", config);
    }

    @Test
    void exactLookupKeepsManualAndVerifiedRowsAndRejectsLegacyUnreviewedRows() {
        insert("legacy null review", FACTORY, SourceType.SEMANTIC_HIGH, true, null);
        insert("legacy false review", FACTORY, SourceType.USER_FEEDBACK, true, false);
        insert("verified but disabled", FACTORY, SourceType.SEMANTIC_HIGH, false, true);
        insert("verified other factory", "F-OTHER", SourceType.SEMANTIC_HIGH, true, true);
        insert("verified global automatic", null, SourceType.SEMANTIC_HIGH, true, true);
        insert("verified factory example", FACTORY, SourceType.SEMANTIC_HIGH, true, true);
        insert("manual example with a long exact utterance", FACTORY, SourceType.MANUAL, true, false);
        insert("global manual example", null, SourceType.MANUAL, true, false);
        em.flush();
        // Preserve a legacy SQL NULL even on schemas whose entity callback supplies defaults.
        em.getEntityManager().createQuery("update LearnedExpression e set e.isVerified = null "
                + "where e.expression = 'legacy null review'").executeUpdate();
        em.clear();

        for (String text : new String[]{"legacy null review", "legacy false review",
                "verified but disabled", "verified other factory"}) {
            assertThat(expressions.findByExpressionHash(LearnedExpression.computeHash(text), FACTORY)).isEmpty();
            assertThat(service.matchExactExpression(FACTORY, text)).isEmpty();
        }
        assertThat(service.matchExactExpression(FACTORY, "verified global automatic")).isEmpty();
        assertThat(service.matchExactExpression(FACTORY, "verified factory example")).isPresent();
        assertThat(service.matchExactExpression(FACTORY, "global manual example")).isPresent();
        assertThat(service.matchExactExpression(FACTORY, "  MANUAL EXAMPLE WITH A LONG EXACT UTTERANCE  ")).isPresent();
        assertThat(service.matchExactExpression(FACTORY, "manual example with a long exact utterance!")).isEmpty();
    }

    @Test
    void automaticWriterStagesRepeatedProposalsUntilExplicitReview() {
        String text = "record two cases completed";
        String id = service.learnExpression(FACTORY, INTENT, text, 0.99, SourceType.LLM_FALLBACK).getId();
        for (int times = 0; times < 3; times++) {
            em.flush();
            em.clear();
            service.learnExpression(FACTORY, INTENT, text, 0.99, SourceType.LLM_FALLBACK);
        }
        em.flush();
        em.clear();
        var pending = expressions.findById(id).orElseThrow();
        assertThat(pending.getProposalCount()).isEqualTo(4);
        assertThat(pending.getIsActive()).isFalse();
        assertThat(pending.getIsVerified()).isFalse();
        assertThat(service.matchExactExpression(FACTORY, text)).isEmpty();

        assertThat(service.verifyExpression(id, true)).isTrue();
        em.clear();
        assertThat(service.matchExactExpression(FACTORY, text)).isPresent();
        assertThat(service.verifyExpression(id, false)).isTrue();
        em.clear();
        assertThat(service.matchExactExpression(FACTORY, text)).isEmpty();
    }

    @Test
    void manualReviewAdmitsTheStagedSentenceForTheSameIntent() {
        String text = "submit the completed production count";
        var pending = service.learnExpression(FACTORY, INTENT, text, 0.99, SourceType.USER_FEEDBACK);
        em.flush();
        em.clear();
        assertThat(service.matchExactExpression(FACTORY, text)).isEmpty();

        var reviewed = service.learnExpression(FACTORY, INTENT, text, 0.85, SourceType.MANUAL);
        em.flush();
        em.clear();
        assertThat(reviewed.getId()).isEqualTo(pending.getId());
        assertThat(reviewed.getSourceType()).isEqualTo(SourceType.MANUAL);
        assertThat(reviewed.getIsVerified()).isTrue();
        assertThat(service.matchExactExpression(FACTORY, text)).isPresent();

        String disabled = "manually disabled example";
        insert(disabled, FACTORY, SourceType.MANUAL, false, false);
        em.flush();
        em.clear();
        service.learnExpression(FACTORY, INTENT, disabled, 0.85, SourceType.MANUAL);
        em.flush();
        em.clear();
        assertThat(service.matchExactExpression(FACTORY, disabled)).isEmpty();
    }

    @Test
    void reviewerReproducesFirstProposedIntentBlockingCorrectedMapping() {
        String text = "提交本班已完成工序的产量";
        String wrong = "LEGACY_WRONG_INTENT";
        String id = service.learnExpression(FACTORY, wrong, text, 0.99, SourceType.LLM_RERANKING).getId();
        em.flush();
        em.clear();
        service.learnExpression(FACTORY, INTENT, text, 0.99, SourceType.USER_FEEDBACK);
        em.flush();
        em.clear();
        assertThat(expressions.findById(id).orElseThrow().getIntentCode()).isEqualTo(wrong);
        assertThat(service.matchExactExpression(FACTORY, text)).isEmpty();

        var approved = service.learnExpression(FACTORY, INTENT, text, 0.85, SourceType.MANUAL);
        assertThat(approved).isNotNull();
        assertThat(approved.getId()).isEqualTo(id);
        em.flush();
        em.clear();
        var reviewed = expressions.findById(id).orElseThrow();
        assertThat(reviewed.getProposalCount()).isEqualTo(2);
        assertThat(reviewed.getIsVerified()).isTrue();
        assertThat(reviewed.getSourceType()).isEqualTo(SourceType.MANUAL);
        assertThat(service.learnExpression(FACTORY, "OTHER_REVIEWED_INTENT", text, 0.85, SourceType.MANUAL)).isNull();
        assertThat(service.matchExactExpression(FACTORY, text))
                .get().extracting(match -> match.getIntentCode()).isEqualTo(INTENT);
        assertThat(service.matchExactExpression("F-OTHER", text)).isEmpty();
    }

    @Test
    void reviewerReproducesStarSeedExcludedByHashLookup() {
        String text = "既有星号工厂的人工种子表达";
        insert(text, "*", SourceType.MANUAL, true, false);
        em.flush();
        em.clear();
        assertThat(expressions.findByExpressionHash(LearnedExpression.computeHash(text), "*")).hasSize(1);
        assertThat(service.matchExactExpression(FACTORY, text)).isEmpty();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = LearningSuggestion.SuggestionType.class,
            names = {"NEW_EXPRESSION", "NEW_KEYWORD"})
    void approvedFactorySuggestionPublishesOnlyToItsFactory(LearningSuggestion.SuggestionType type) {
        var suggestions = mock(LearningSuggestionRepository.class);
        var adoption = mock(CrossFactoryKnowledgeAdoptionRepository.class);
        var approvals = new ActiveLearningServiceImpl(null, null, null, adoption, null, null, null,
                suggestions, null, consent, filter, null, null, service);
        var knowledge = new IntentKnowledgeBase();
        String phrase = "登记本班实际完成的工序数量";
        var suggestion = LearningSuggestion.builder().id(17L).factoryId(FACTORY).intentCode(INTENT)
                .suggestionType(type).content(phrase).status(LearningSuggestion.SuggestionStatus.PENDING).build();
        when(suggestions.findById(17L)).thenReturn(Optional.of(suggestion));

        approvals.applySuggestion(FACTORY, 17L, "reviewer");
        assertThat(service.matchExactExpression(FACTORY, phrase)).isEmpty();
        suggestion.setStatus(LearningSuggestion.SuggestionStatus.APPROVED);
        approvals.applySuggestion(FACTORY, 17L, "reviewer");
        em.flush();
        em.clear();

        verify(suggestions).applySuggestion(eq(17L), eq("reviewer"), any(), any());
        assertThat(service.matchExactExpression(FACTORY, phrase)).isPresent();
        assertThat(expressions.findByExpressionHash(LearnedExpression.computeHash(phrase), FACTORY))
                .singleElement().satisfies(row -> {
                    assertThat(row.getFactoryId()).isEqualTo(FACTORY);
                    assertThat(row.getIsVerified()).isTrue();
                });
        assertThat(service.matchExactExpression("F-OTHER", phrase)).isEmpty();
        assertThat(service.matchExactExpression(null, phrase)).isEmpty();
        assertThat(knowledge.matchPhrase(phrase, "FACTORY")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
            "true, RESTAURANT, tool, false", "false, RESTAURANT, tool, false",
            "true, FACTORY, '', false", "false, FACTORY, '', false",
            "true, FACTORY, tool, true", "false, FACTORY, tool, true"
    })
    void verificationChecksLegacyActiveAndPendingRows(boolean active, String domain, String tool, boolean approved) {
        reviewIntent.setBusinessType(domain);
        reviewIntent.setToolName(tool);
        String text = "从审核入口确认的报工原句";
        String id = insert(text, FACTORY, SourceType.SEMANTIC_HIGH, active, false).getId();
        em.flush();
        em.clear();
        assertThat(service.matchExactExpression(FACTORY, text)).isEmpty();
        assertThat(service.verifyExpression(id, true)).isEqualTo(approved);
        em.clear();
        var persisted = expressions.findById(id).orElseThrow();
        assertThat(persisted.getIsVerified()).isEqualTo(approved);
        assertThat(persisted.getIsActive()).isEqualTo(active || approved);
        assertThat(service.matchExactExpression(FACTORY, text).isPresent()).isEqualTo(approved);
    }

    private LearnedExpression insert(String text, String factory, SourceType source, boolean active, Boolean verified) {
        return expressions.save(LearnedExpression.builder().factoryId(factory).intentCode(INTENT)
                .expression(text).expressionHash(LearnedExpression.computeHash(text))
                .sourceType(source).isActive(active).isVerified(verified).build());
    }
}

package com.cretas.aims.service.impl;

import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.learning.LearnedExpression;
import com.cretas.aims.repository.learning.LearnedExpressionRepository;
import com.cretas.aims.repository.learning.TrainingSampleRepository;
import com.cretas.aims.service.EmbeddingClient;
import com.cretas.aims.service.IntentEmbeddingCacheService;
import com.cretas.aims.service.RequestScopedEmbeddingCache;
import com.cretas.aims.service.impl.ExpressionLearningServiceImpl;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Nested;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 自动学习写入、重提议和显式审核资格的回归测试。 */
class FlywheelTieringV2Test {

    private LearnedExpressionRepository repo;
    private IntentConfigManagementService configService;
    private ExpressionLearningServiceImpl service;

    private static final String FACTORY_ID   = "F001";
    private static final String INTENT_CODE  = "INVENTORY_QUERY";
    private static final String EXPRESSION   = "查一下库存";

    private static com.cretas.aims.service.consent.ProcessSecretSampleFilter clearFilter() {
        com.cretas.aims.service.consent.ProcessSecretSampleFilter f =
                mock(com.cretas.aims.service.consent.ProcessSecretSampleFilter.class);
        when(f.checkTrainingSample(anyString(), anyString(), org.mockito.ArgumentMatchers.any(String[].class)))
                .thenReturn(com.cretas.aims.service.consent.ProcessSecretSampleFilter.SampleVerdict.CLEAR);
        return f;
    }

    @BeforeEach
    void setUp() {
        repo = mock(LearnedExpressionRepository.class);
        // 训练授权 / 保密产品判断 (2026-10-29 起 learnExpression 先过这道闸, 未注入就不学):
        // 这里给「已授权、不提保密产品」, 让分层 / 重提议逻辑照常被测; 闸本身见 ExpressionLearningProcessSecretContractTest
        com.cretas.aims.service.consent.TrainingConsentService consent =
                mock(com.cretas.aims.service.consent.TrainingConsentService.class);
        when(consent.status(anyString()))
                .thenReturn(com.cretas.aims.service.consent.TrainingConsentService.Status.AUTHORIZED);
        // Other deps: null — tiering/proposal logic doesn't touch them
        service = new ExpressionLearningServiceImpl(
                repo,
                null,    // TrainingSampleRepository — not needed for tiering tests
                null,    // EmbeddingClient
                null,    // RequestScopedEmbeddingCache
                null,    // IntentEmbeddingCacheService
                consent, // TrainingConsentService
                clearFilter() // 不提保密产品
        );

        configService = mock(IntentConfigManagementService.class);
        AIIntentConfig validCfg = new AIIntentConfig();
        validCfg.setIntentCode(INTENT_CODE);
        validCfg.setToolName("inventory_query");    // non-blank → Guard B passes
        validCfg.setBusinessType("FACTORY");        // FACTORY intent on FACTORY domain → Guard C passes
        when(configService.getIntentConfigByCode(anyString(), anyString())).thenReturn(validCfg);
        when(configService.resolveBusinessDomain(anyString())).thenReturn("FACTORY");
        ReflectionTestUtils.setField(service, "intentConfigService", configService);

        // Default: no existing row (fresh insert path)
        when(repo.findOneByHashAndFactory(anyString(), anyString())).thenReturn(Optional.empty());
        when(repo.save(any(LearnedExpression.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    // =====================================================================
    // 1. 自动来源的新行保持待审
    // =====================================================================

    @Nested
    class TieringOnWrite {

        @Test
        void highConf_writesPendingRow() {
            LearnedExpression result = service.learnExpression(
                    FACTORY_ID, INTENT_CODE, EXPRESSION, 0.95,
                    LearnedExpression.SourceType.LLM_FALLBACK);

            assertThat(result).isNotNull();
            assertThat(result.getIsActive()).isFalse();
            assertThat(result.getProposalCount()).isEqualTo(1);
        }

        @Test
        void confidencePointNine_writesPendingRow() {
            LearnedExpression result = service.learnExpression(
                    FACTORY_ID, INTENT_CODE, EXPRESSION, 0.90,
                    LearnedExpression.SourceType.SEMANTIC_HIGH);

            assertThat(result).isNotNull();
            assertThat(result.getIsActive()).isFalse();
        }

        @Test
        void midConf_writesStagedRow() {
            LearnedExpression result = service.learnExpression(
                    FACTORY_ID, INTENT_CODE, EXPRESSION, 0.80,
                    LearnedExpression.SourceType.LLM_FALLBACK);

            assertThat(result).isNotNull();
            assertThat(result.getIsActive()).isFalse();
            assertThat(result.getProposalCount()).isEqualTo(1);
        }

        @Test
        void justBelowBoundary_writesStagedRow() {
            LearnedExpression result = service.learnExpression(
                    FACTORY_ID, INTENT_CODE, EXPRESSION, 0.89,
                    LearnedExpression.SourceType.LLM_RERANKING);

            assertThat(result).isNotNull();
            assertThat(result.getIsActive()).isFalse();
        }

        @Test
        void existingActiveRow_returnsNull() {
            LearnedExpression activeRow = buildRow(true, 1);
            String hash = LearnedExpression.computeHash(EXPRESSION.toLowerCase().trim());
            when(repo.findOneByHashAndFactory(eq(hash), eq(FACTORY_ID)))
                    .thenReturn(Optional.of(activeRow));

            LearnedExpression result = service.learnExpression(
                    FACTORY_ID, INTENT_CODE, EXPRESSION, 0.95,
                    LearnedExpression.SourceType.LLM_FALLBACK);

            assertThat(result).isNull();
            verify(repo, never()).save(any());
        }
    }

    // =====================================================================
    // 2. 重提议只记录计数
    // =====================================================================

    @Nested
    class PromotePath {

        @Test
        void secondProposal_incrementsCount_staysStaged() {
            LearnedExpression staged = buildRow(false, 1);
            String hash = LearnedExpression.computeHash(EXPRESSION.toLowerCase().trim());
            when(repo.findOneByHashAndFactory(eq(hash), eq(FACTORY_ID)))
                    .thenReturn(Optional.of(staged));

            service.learnExpression(FACTORY_ID, INTENT_CODE, EXPRESSION, 0.80,
                    LearnedExpression.SourceType.LLM_FALLBACK);

            // Verify save was called with proposalCount=2, is_active still false
            verify(repo).save(argThat(row ->
                    row.getProposalCount() == 2
                    && Boolean.FALSE.equals(row.getIsActive())
            ));
        }

        @Test
        void thirdProposal_staysPending() {
            LearnedExpression staged = buildRow(false, 2);
            String hash = LearnedExpression.computeHash(EXPRESSION.toLowerCase().trim());
            when(repo.findOneByHashAndFactory(eq(hash), eq(FACTORY_ID)))
                    .thenReturn(Optional.of(staged));

            service.learnExpression(FACTORY_ID, INTENT_CODE, EXPRESSION, 0.80,
                    LearnedExpression.SourceType.LLM_FALLBACK);

            // Record the proposal and keep the row pending.
            verify(repo).save(argThat(row ->
                    row.getProposalCount() == 3
                    && Boolean.FALSE.equals(row.getIsActive())
            ));
        }

        @Test
        void thirdProposal_minConf_staysPending() {
            LearnedExpression staged = buildRow(false, 2);
            String hash = LearnedExpression.computeHash(EXPRESSION.toLowerCase().trim());
            when(repo.findOneByHashAndFactory(eq(hash), eq(FACTORY_ID)))
                    .thenReturn(Optional.of(staged));

            service.learnExpression(FACTORY_ID, INTENT_CODE, EXPRESSION, 0.70,
                    LearnedExpression.SourceType.LLM_FALLBACK);

            verify(repo).save(argThat(row -> Boolean.FALSE.equals(row.getIsActive())));
        }

        @Test
        void directCall_thirdProposal_staysPending() {
            LearnedExpression staged = buildRow(false, 2);

            LearnedExpression result = service.recordRepeatedProposal(staged);

            assertThat(result.getProposalCount()).isEqualTo(3);
            assertThat(result.getIsActive()).isFalse();
            assertThat(result.getLastProposedAt()).isNotNull();
        }

        @Test
        void directCall_belowThreshold_staysStaged() {
            LearnedExpression staged = buildRow(false, 1);

            LearnedExpression result = service.recordRepeatedProposal(staged);

            assertThat(result.getProposalCount()).isEqualTo(2);
            assertThat(result.getIsActive()).isFalse();
        }
    }

    // =====================================================================
    // 3. 低置信度重提议
    // =====================================================================

    @Nested
    class ConfidenceGuard {

        @Test
        void thirdProposalLowConf_doesNotPromote() {
            LearnedExpression staged = buildRow(false, 2);
            when(repo.findOneByHashAndFactory(anyString(), eq(FACTORY_ID))).thenReturn(Optional.of(staged));

            LearnedExpression result = service.learnExpression(
                    FACTORY_ID, INTENT_CODE, EXPRESSION, 0.69, LearnedExpression.SourceType.LLM_FALLBACK);

            assertThat(result.getProposalCount()).isEqualTo(3);
            assertThat(result.getIsActive()).isFalse();  // NOT promoted
        }

        @Test
        void manyProposalsVeryLowConf_neverPromotes() {
            LearnedExpression staged = buildRow(false, 10);
            when(repo.findOneByHashAndFactory(anyString(), eq(FACTORY_ID))).thenReturn(Optional.of(staged));

            LearnedExpression result = service.learnExpression(
                    FACTORY_ID, INTENT_CODE, EXPRESSION, 0.50, LearnedExpression.SourceType.LLM_FALLBACK);

            assertThat(result.getProposalCount()).isEqualTo(11);
            assertThat(result.getIsActive()).isFalse();
        }
    }

    // =====================================================================
    // 4. 旧行的 NULL 状态随重提议保留
    // =====================================================================

    @Nested
    class DormantRevival {

        @Test
        void dormantRow_thirdProposal_staysDormant() {
            LearnedExpression dormant = buildRow(null, 2);

            LearnedExpression result = service.recordRepeatedProposal(dormant);

            assertThat(result.getProposalCount()).isEqualTo(3);
            assertThat(result.getIsActive()).isNull();
        }

        @Test
        void dormantRow_secondProposal_staysDormant() {
            LearnedExpression dormant = buildRow(null, 1);

            LearnedExpression result = service.recordRepeatedProposal(dormant);

            assertThat(result.getProposalCount()).isEqualTo(2);
            assertThat(result.getIsActive()).isNull();  // null stays null until promote
        }

        @Test
        void learnExpression_dormantRow_triggersReproposal() {
            LearnedExpression dormant = buildRow(null, 2);
            String hash = LearnedExpression.computeHash(EXPRESSION.toLowerCase().trim());
            when(repo.findOneByHashAndFactory(eq(hash), eq(FACTORY_ID)))
                    .thenReturn(Optional.of(dormant));

            service.learnExpression(FACTORY_ID, INTENT_CODE, EXPRESSION, 0.80,
                    LearnedExpression.SourceType.LLM_FALLBACK);

            // Third proposal keeps the original dormant state.
            verify(repo).save(argThat(row ->
                    row.getProposalCount() == 3
                    && row.getIsActive() == null
            ));
        }
    }

    // =====================================================================
    // 5. #553 Promote 守卫 — 跨域/NULL-tool 遗留行不得 promote
    // =====================================================================

    @Nested
    class PromoteGuard {

        @Test
        void crossDomainIntent_thirdProposal_doesNotPromote() {
            // Arrange: intent is RESTAURANT-only, but factory domain is FACTORY (non-restaurant)
            AIIntentConfig restaurantCfg = new AIIntentConfig();
            restaurantCfg.setIntentCode("RESTAURANT_PEAK_HOURS");
            restaurantCfg.setToolName("restaurant_peak_hours_query");
            restaurantCfg.setBusinessType("RESTAURANT");         // 餐饮专属
            when(configService.getIntentConfigByCode(eq(FACTORY_ID), eq("RESTAURANT_PEAK_HOURS")))
                    .thenReturn(restaurantCfg);
            when(configService.resolveBusinessDomain(eq(FACTORY_ID))).thenReturn("FACTORY");

            LearnedExpression dormant = buildRowForIntent("RESTAURANT_PEAK_HOURS", null, 2);

            // Act
            LearnedExpression result = service.recordRepeatedProposal(dormant);

            // Assert: proposalCount incremented but NOT promoted (cross-domain guard blocks)
            assertThat(result.getProposalCount()).isEqualTo(3);
            assertThat(result.getIsActive()).isNull();
            assertThat(service.isPromoteAllowedByGuard("RESTAURANT_PEAK_HOURS", FACTORY_ID)).isFalse();
        }

        @Test
        void nullToolIntent_thirdProposal_doesNotPromote() {
            // Arrange: cfg exists but tool_name is null (legacy orphan intent)
            AIIntentConfig orphanCfg = new AIIntentConfig();
            orphanCfg.setIntentCode("ORPHAN_INTENT");
            orphanCfg.setToolName(null);                        // NULL tool_name → Guard B blocks
            orphanCfg.setBusinessType("COMMON");
            when(configService.getIntentConfigByCode(eq(FACTORY_ID), eq("ORPHAN_INTENT")))
                    .thenReturn(orphanCfg);
            when(configService.resolveBusinessDomain(eq(FACTORY_ID))).thenReturn("FACTORY");

            LearnedExpression staged = buildRowForIntent("ORPHAN_INTENT", false, 2);

            // Act
            LearnedExpression result = service.recordRepeatedProposal(staged);

            // Assert: NOT promoted; stays staged
            assertThat(result.getProposalCount()).isEqualTo(3);
            assertThat(result.getIsActive()).isFalse();
            assertThat(service.isPromoteAllowedByGuard("ORPHAN_INTENT", FACTORY_ID)).isFalse();
        }

        @Test
        void compatibleIntent_isEligibleForExplicitApproval() {
            // Arrange: factory intent on factory domain — should be allowed through guards
            // (uses the default setUp configService mock which already returns FACTORY/non-null tool)
            LearnedExpression staged = buildRow(false, 2);  // uses default INTENT_CODE

            // Act
            LearnedExpression result = service.recordRepeatedProposal(staged);

            // An eligible intent still requires explicit approval.
            assertThat(service.isPromoteAllowedByGuard(INTENT_CODE, FACTORY_ID)).isTrue();
            assertThat(result.getProposalCount()).isEqualTo(3);
            assertThat(result.getIsActive()).isFalse();
        }
    }

    // =====================================================================
    // Helper
    // =====================================================================

    /** Build a minimal LearnedExpression with given is_active and proposalCount. */
    private static LearnedExpression buildRow(Boolean isActive, int proposalCount) {
        return buildRowForIntent(INTENT_CODE, isActive, proposalCount);
    }

    /** Build a minimal LearnedExpression with a custom intentCode (for guard tests). */
    private static LearnedExpression buildRowForIntent(String intentCode, Boolean isActive, int proposalCount) {
        String normalized = EXPRESSION.toLowerCase().trim();
        return LearnedExpression.builder()
                .id(java.util.UUID.randomUUID().toString())
                .factoryId(FACTORY_ID)
                .intentCode(intentCode)
                .expression(normalized)
                .expressionHash(LearnedExpression.computeHash(normalized))
                .sourceType(LearnedExpression.SourceType.LLM_FALLBACK)
                .confidence(java.math.BigDecimal.valueOf(0.80))
                .hitCount(0)
                .isVerified(false)
                .isActive(isActive)
                .proposalCount(proposalCount)
                .build();
    }
}

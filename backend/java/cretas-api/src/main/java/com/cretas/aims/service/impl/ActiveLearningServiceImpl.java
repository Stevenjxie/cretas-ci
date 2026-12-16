package com.cretas.aims.service.impl;

import static com.cretas.aims.utils.IntentLogPrivacy.intentInputSummary;

import com.cretas.aims.entity.intent.IntentMatchRecord;
import com.cretas.aims.entity.learning.*;
import com.cretas.aims.repository.IntentMatchRecordRepository;
import com.cretas.aims.repository.learning.*;
import com.cretas.aims.service.ActiveLearningService;
import com.cretas.aims.service.ExpressionLearningService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.cretas.aims.service.consent.TrainingConsentService;
import com.cretas.aims.service.consent.TrainingSampleHoldStore;
import com.cretas.aims.service.consent.TrainingSampleRules;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Active Learning Service Implementation
 *
 * Implements comprehensive active learning system for AI intent recognition:
 * - Collects low confidence samples for analysis
 * - Clusters similar inputs to discover patterns
 * - Tracks intent transitions for confidence calibration
 * - Manages cross-factory knowledge sharing
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2026-01-24
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ActiveLearningServiceImpl implements ActiveLearningService {

    private final ActiveLearningSampleRepository sampleRepository;
    private final IntentTransitionMatrixRepository transitionRepository;
    private final CrossFactoryKnowledgeRepository knowledgeRepository;
    private final CrossFactoryKnowledgeAdoptionRepository adoptionRepository;
    private final LearningTaskRepository taskRepository;
    private final ModelPerformanceLogRepository performanceRepository;
    private final AnnotationQueueRepository annotationRepository;
    private final LearningSuggestionRepository suggestionRepository;
    private final SampleClusterRepository clusterRepository;
    private final TrainingConsentService trainingConsentService;
    private final com.cretas.aims.service.consent.ProcessSecretSampleFilter processSecretSampleFilter;
    private final IntentMatchRecordRepository matchRecordRepository;
    private final ObjectMapper objectMapper;
    private final ExpressionLearningService expressionLearningService;

    /** 挂起待重判的样本写这里 (必需: 没有它 HELD 的样本只能丢); 手工 new 出来的测试实例为 null。 */
    @org.springframework.beans.factory.annotation.Autowired
    private TrainingSampleHoldStore holdStore;

    @Value("${cretas.ai.active-learning.confidence-threshold:0.7}")
    private BigDecimal confidenceThreshold;

    @Value("${cretas.ai.active-learning.min-cluster-size:5}")
    private int minClusterSize;

    @Value("${cretas.ai.active-learning.transition-smoothing:1.0}")
    private double laplaceSmoothingAlpha;

    // ==================== Sample Collection ====================

    /**
     * 不开事务 (待办第 10 条): 授权、本厂名单在写入<b>之前</b>判完 (以前在事务里判, 名单缓存未命中时一次收样本占两个连接);
     * 写入是去重查询 + 一条 save, 各自走仓库的事务。保密判断覆盖要存的全部文本: 原话、归一化原话、命中关键词、
     * 候选意图 (待办第 10 条: matchedKeywords / topCandidates 以前没过名单)。
     */
    @Override
    public ActiveLearningSample collectSample(
            String factoryId,
            Long userId,
            String userInput,
            String normalizedInput,
            String matchedIntentCode,
            BigDecimal confidenceScore,
            String matchMethod,
            String topCandidates,
            String matchedKeywords,
            String sourceRecordId) {

        // Only collect low confidence samples
        if (confidenceScore != null && confidenceScore.compareTo(confidenceThreshold) >= 0) {
            return null;
        }

        // 训练规则 (2026-10-24 / 10-29 选 A): 配方 / 工艺参数词带具体数值的原话不存; 未授权工厂脱敏后存。
        // 该厂「训练数据过滤」(d) 关着时不按这些词拦 (#1400); 工资 / 考勤词 + 数值这里照样拦, 人名 / 客户名下面
        // checkTrainingSample 照样拦 (隐私, 不归 d 管); 训练授权照常判。
        // topCandidates 不走工资规则: 里面的数字是候选意图的分数, 不是工资
        boolean trainingFilterOff = processSecretSampleFilter.trainingFilterOff(factoryId);
        if (TrainingSampleRules.utteranceBlocked(userInput, trainingFilterOff)
                || TrainingSampleRules.utteranceBlocked(normalizedInput, trainingFilterOff)
                || TrainingSampleRules.utteranceHasPayValue(matchedKeywords)) {
            return null;
        }
        TrainingConsentService.Status status = trainingConsentService.status(factoryId);
        if (!status.storable()) {
            return null;
        }
        // 隐私条款第六条 + 本厂人员 / 客户: 名单查不出来时按上次成功的名单判, 判过的挂起待重判 (HELD);
        // 连上次的都没有 (UNVERIFIED) 不存。都不抛
        com.cretas.aims.service.consent.ProcessSecretSampleFilter.SampleVerdict verdict =
                processSecretSampleFilter.checkTrainingSample("active_learning", factoryId,
                        userInput, normalizedInput, matchedKeywords, topCandidates);
        if (verdict == com.cretas.aims.service.consent.ProcessSecretSampleFilter.SampleVerdict.HELD) {
            if (holdStore != null) {
                // 原文 (复审 N3): 重判用原文; 放行时本方法再按当时的授权脱敏
                holdStore.holdActiveLearning(factoryId, new TrainingSampleHoldStore.ActiveLearningSampleData(
                        userId, userInput, normalizedInput, matchedIntentCode, confidenceScore, matchMethod,
                        topCandidates, matchedKeywords, sourceRecordId));
            }
            return null;
        }
        if (verdict != com.cretas.aims.service.consent.ProcessSecretSampleFilter.SampleVerdict.CLEAR) {
            return null;
        }
        if (status != TrainingConsentService.Status.AUTHORIZED) {
            userInput = TrainingSampleRules.maskNumbers(userInput);
            normalizedInput = TrainingSampleRules.maskNumbers(normalizedInput);
            matchedKeywords = TrainingSampleRules.maskNumbers(matchedKeywords);
        }

        // Check if already collected
        if (sourceRecordId != null && sampleRepository.existsBySourceRecordId(sourceRecordId)) {
            log.debug("Sample already exists for record: {}", sourceRecordId);
            return null;
        }

        ActiveLearningSample sample = ActiveLearningSample.builder()
                .factoryId(factoryId)
                .userId(userId)
                .userInput(userInput)
                .normalizedInput(normalizedInput)
                .matchedIntentCode(matchedIntentCode)
                .confidenceScore(confidenceScore != null ? confidenceScore : BigDecimal.ZERO)
                .matchMethod(matchMethod)
                .topCandidates(topCandidates)
                .matchedKeywords(matchedKeywords)
                .sourceRecordId(sourceRecordId)
                .learningStatus(ActiveLearningSample.LearningStatus.PENDING)
                .build();

        sample = sampleRepository.save(sample);
        log.info("Collected low confidence sample: factory={}, confidence={}, input={}",
                factoryId, confidenceScore, intentInputSummary(userInput));

        return sample;
    }

    @Override
    public List<ActiveLearningSample> getPendingSamples(String factoryId, int limit) {
        return sampleRepository.findPendingForClustering(factoryId, PageRequest.of(0, limit));
    }

    // ==================== Sample Clustering ====================

    @Override
    @Transactional
    public int clusterSamples(String factoryId) {
        log.info("Starting sample clustering for factory: {}", factoryId);

        List<ActiveLearningSample> pendingSamples = sampleRepository
                .findPendingForClustering(factoryId, PageRequest.of(0, 500));

        if (pendingSamples.size() < minClusterSize) {
            log.info("Not enough samples for clustering: {} < {}", pendingSamples.size(), minClusterSize);
            return 0;
        }

        // Simple text-based clustering using Jaccard similarity
        // In production, use embedding-based clustering
        Map<String, List<ActiveLearningSample>> clusters = performSimpleClustering(pendingSamples);

        int clusterCount = 0;
        for (Map.Entry<String, List<ActiveLearningSample>> entry : clusters.entrySet()) {
            List<ActiveLearningSample> clusterSamples = entry.getValue();
            if (clusterSamples.size() < minClusterSize) {
                continue;
            }

            String clusterId = "cluster_" + factoryId + "_" + System.currentTimeMillis() + "_" + clusterCount;
            String representativeSample = findRepresentativeSample(clusterSamples);

            // Create cluster record
            SampleCluster cluster = SampleCluster.createNew(
                    factoryId, clusterId, representativeSample, clusterSamples.size());

            // Calculate cluster statistics
            BigDecimal avgConfidence = calculateAverageConfidence(clusterSamples);
            Map<String, Integer> intentDistribution = calculateIntentDistribution(clusterSamples);
            String dominantIntent = findDominantIntent(intentDistribution);
            BigDecimal dominantRatio = calculateDominantRatio(intentDistribution, clusterSamples.size());

            cluster.setAvgConfidence(avgConfidence);
            cluster.setDominantIntentCode(dominantIntent);
            cluster.setDominantIntentRatio(dominantRatio);
            cluster.setIntentDistribution(toJson(intentDistribution));
            cluster.setCommonKeywords(extractCommonKeywords(clusterSamples));

            clusterRepository.save(cluster);

            // Update samples with cluster assignment
            List<Long> sampleIds = clusterSamples.stream()
                    .map(ActiveLearningSample::getId)
                    .collect(Collectors.toList());
            sampleRepository.updateClusterAssignment(
                    sampleIds, clusterId, representativeSample, LocalDateTime.now());

            clusterCount++;
            log.info("Created cluster: id={}, size={}, avgConfidence={}, dominantIntent={}",
                    clusterId, clusterSamples.size(), avgConfidence, dominantIntent);
        }

        log.info("Clustering complete: {} clusters created from {} samples",
                clusterCount, pendingSamples.size());
        return clusterCount;
    }

    @Override
    @Transactional
    public List<LearningSuggestion> analyzeClustersAndGenerateSuggestions(
            String factoryId, int minClusterSize) {

        List<SampleCluster> clusters = clusterRepository
                .findSignificantClusters(factoryId, minClusterSize);

        List<LearningSuggestion> suggestions = new ArrayList<>();

        for (SampleCluster cluster : clusters) {
            // Generate suggestions based on cluster characteristics
            if (cluster.hasClearDominantIntent(0.7)) {
                // Cluster has clear intent - suggest new keyword/expression
                LearningSuggestion suggestion = generateKeywordSuggestion(cluster);
                if (suggestion != null && !isDuplicateSuggestion(suggestion)) {
                    suggestions.add(suggestionRepository.save(suggestion));
                }
            } else if (cluster.isAmbiguous(0.5)) {
                // Ambiguous cluster - may need new intent or clarification
                LearningSuggestion suggestion = generateNewIntentSuggestion(cluster);
                if (suggestion != null && !isDuplicateSuggestion(suggestion)) {
                    suggestions.add(suggestionRepository.save(suggestion));
                }
            }

            // Mark cluster as analyzed
            cluster.markAnalyzed();
            clusterRepository.save(cluster);
        }

        log.info("Generated {} suggestions from {} clusters for factory {}",
                suggestions.size(), clusters.size(), factoryId);
        return suggestions;
    }

    // ==================== Intent Transition ====================

    @Override
    @Transactional
    public void recordIntentTransition(
            String factoryId,
            String fromIntentCode,
            String toIntentCode) {

        if (fromIntentCode == null || toIntentCode == null) {
            return;
        }

        LocalDate windowStart = LocalDate.now().withDayOfMonth(1); // Monthly window
        LocalDate windowEnd = windowStart.plusMonths(1);

        Optional<IntentTransitionMatrix> existing = transitionRepository
                .findByFactoryIdAndFromIntentCodeAndToIntentCodeAndWindowStart(
                        factoryId, fromIntentCode, toIntentCode, windowStart);

        if (existing.isPresent()) {
            transitionRepository.incrementTransitionCount(
                    factoryId, fromIntentCode, toIntentCode, windowStart);
        } else {
            IntentTransitionMatrix newTransition = IntentTransitionMatrix.createNew(
                    factoryId, fromIntentCode, toIntentCode, windowStart, windowEnd);
            transitionRepository.save(newTransition);
        }

        log.debug("Recorded transition: {} -> {} for factory {}", fromIntentCode, toIntentCode, factoryId);
    }

    @Override
    @Transactional
    public void updateTransitionMatrix(String factoryId, LocalDate windowStart) {
        log.info("Updating transition matrix for factory: {}, window: {}", factoryId, windowStart);

        // Get all distinct source intents
        List<String> sourceIntents = transitionRepository.findDistinctSourceIntents(factoryId, windowStart);

        // Get vocabulary size for Laplace smoothing
        Set<String> allIntents = new HashSet<>(sourceIntents);
        allIntents.addAll(transitionRepository.findDistinctTargetIntents(factoryId, windowStart));
        int vocabularySize = Math.max(allIntents.size(), 1);

        // Update total counts and probabilities for each source intent
        for (String fromIntent : sourceIntents) {
            Integer totalCount = transitionRepository.getTotalTransitionsFrom(
                    factoryId, fromIntent, windowStart);
            if (totalCount == null) totalCount = 0;

            transitionRepository.updateTotalFromCount(factoryId, fromIntent, totalCount, windowStart);

            // Recalculate probabilities for all transitions from this intent
            List<IntentTransitionMatrix> transitions = transitionRepository
                    .findByFactoryIdAndFromIntentCodeAndWindowStart(factoryId, fromIntent, windowStart);

            for (IntentTransitionMatrix transition : transitions) {
                transition.calculateProbability(vocabularySize);
                transitionRepository.save(transition);
            }
        }

        log.info("Transition matrix updated: {} source intents, {} vocabulary size",
                sourceIntents.size(), vocabularySize);
    }

    @Override
    public BigDecimal getTransitionProbability(
            String factoryId,
            String fromIntentCode,
            String toIntentCode) {

        LocalDate windowStart = LocalDate.now().withDayOfMonth(1);

        return transitionRepository
                .findByFactoryIdAndFromIntentCodeAndToIntentCodeAndWindowStart(
                        factoryId, fromIntentCode, toIntentCode, windowStart)
                .map(IntentTransitionMatrix::getTransitionProbability)
                .orElse(BigDecimal.ZERO);
    }

    @Override
    public List<Map.Entry<String, BigDecimal>> getMostLikelyNextIntents(
            String factoryId,
            String fromIntentCode,
            int topN) {

        LocalDate windowStart = LocalDate.now().withDayOfMonth(1);

        List<IntentTransitionMatrix> transitions = transitionRepository
                .findMostLikelyNextIntents(factoryId, fromIntentCode, windowStart);

        return transitions.stream()
                .limit(topN)
                .map(t -> Map.entry(t.getToIntentCode(), t.getTransitionProbability()))
                .collect(Collectors.toList());
    }

    @Override
    public BigDecimal calibrateConfidenceWithTransition(
            String factoryId,
            String previousIntent,
            String currentIntent,
            BigDecimal originalConfidence) {

        if (previousIntent == null || originalConfidence == null) {
            return originalConfidence;
        }

        BigDecimal transitionProb = getTransitionProbability(factoryId, previousIntent, currentIntent);

        // Bayesian update: combine original confidence with transition probability
        // P(intent|input,context) = P(intent|input) * P(intent|previous) / Z
        // Simplified: weighted average with transition as a boost/penalty
        double original = originalConfidence.doubleValue();
        double transition = transitionProb.doubleValue();

        // Weight transition probability as 20% of the final score
        double calibrated = original * 0.8 + transition * 0.2;

        // Ensure bounds
        calibrated = Math.max(0, Math.min(1, calibrated));

        return BigDecimal.valueOf(calibrated).setScale(4, RoundingMode.HALF_UP);
    }

    // ==================== Cross-Factory Knowledge ====================

    @Override
    @Transactional
    public CrossFactoryKnowledge registerKnowledge(
            String factoryId,
            CrossFactoryKnowledge.KnowledgeType knowledgeType,
            String intentCode,
            String content) {
        // 工厂之间不共享学到的说法 (Steve 2026-10-22: 工厂自己产生的说法不跨厂; 系统预置的全局词保留)。2026-10-22 线上计数: GLOBAL/PROMOTED 关键词 0、跨厂知识 0、采用记录 0, 无存量需清理。
        throw new com.cretas.aims.exception.BusinessException(410, "跨工厂知识共享已停用，工厂学到的说法只在本厂使用")
                .withHint("如需在本厂使用，请在本厂的意图配置里维护");
    }

    /** 已停用的跨厂登记实现, 保留以便评审后恢复; 不可达。 */
    @SuppressWarnings("unused")
    private CrossFactoryKnowledge registerKnowledgeDisabled(
            String factoryId,
            CrossFactoryKnowledge.KnowledgeType knowledgeType,
            String intentCode,
            String content) {

        CrossFactoryKnowledge knowledge = CrossFactoryKnowledge.builder()
                .knowledgeType(knowledgeType)
                .intentCode(intentCode)
                .content(content)
                .sourceFactoryId(factoryId)
                .promotionStatus(CrossFactoryKnowledge.PromotionStatus.LOCAL)
                .build();

        // Calculate hash before saving
        knowledge.setContentHash(knowledge.calculateContentHash());

        // Check for existing
        Optional<CrossFactoryKnowledge> existing = knowledgeRepository
                .findByKnowledgeTypeAndIntentCodeAndContentHash(
                        knowledgeType, intentCode, knowledge.getContentHash());

        if (existing.isPresent()) {
            CrossFactoryKnowledge existingKnowledge = existing.get();
            existingKnowledge.incrementAdoption();
            return knowledgeRepository.save(existingKnowledge);
        }

        knowledge = knowledgeRepository.save(knowledge);

        // Create self-adoption for source factory
        CrossFactoryKnowledgeAdoption adoption = CrossFactoryKnowledgeAdoption.createNew(
                knowledge.getId(), factoryId);
        adoptionRepository.save(adoption);

        log.info("Registered new knowledge: type={}, intent={}, content={}",
                knowledgeType, intentCode, truncate(content, 50));
        return knowledge;
    }

    @Override
    @Transactional
    public void recordKnowledgeFeedback(Long knowledgeId, String factoryId, boolean isPositive) {
        // 只有采用了这条知识的工厂才能给它打分 (复审 Low 2, 2026-10-29): 以前任何工厂按 ID 都能改全局知识的评分
        Optional<CrossFactoryKnowledgeAdoption> adoption = factoryId == null ? Optional.empty()
                : adoptionRepository.findByKnowledgeIdAndFactoryId(knowledgeId, factoryId);
        // 没采用和不存在给同一个 404 (复审 L5: 不让人借回应区分「别厂有这条知识」)
        if (adoption.isEmpty()) {
            log.warn("Knowledge feedback refused: factory {} has not adopted knowledge {}", factoryId, knowledgeId);
            throw new com.cretas.aims.exception.BusinessException(404, KNOWLEDGE_NOT_FOUND);
        }
        // Update global knowledge
        CrossFactoryKnowledge knowledge = knowledgeRepository.findById(knowledgeId).orElse(null);
        if (knowledge == null) {
            throw new com.cretas.aims.exception.BusinessException(404, KNOWLEDGE_NOT_FOUND);
        }

        if (isPositive) {
            knowledge.recordPositiveFeedback();
        } else {
            knowledge.recordNegativeFeedback();
        }
        knowledgeRepository.save(knowledge);

        // Update factory-level adoption
        CrossFactoryKnowledgeAdoption record = adoption.get();
        if (isPositive) {
            record.recordPositiveFeedback();
        } else {
            record.recordNegativeFeedback();
        }
        adoptionRepository.save(record);
    }

    @Override
    @Transactional
    public int promoteKnowledgeToGlobal(BigDecimal minEffectiveness, int minAdoptions) {
        // 跨工厂知识共享已停用 (登记 / 列出 / 采用都关了): 定时任务照样调这里, 晋升同样不做
        if (!CROSS_FACTORY_KNOWLEDGE_ENABLED) {
            log.info("跨工厂知识共享已停用: 本轮不晋升全局知识");
            return 0;
        }
        List<CrossFactoryKnowledge> candidates = knowledgeRepository
                .findPromotionCandidates(minEffectiveness, minAdoptions);

        int promoted = 0;
        for (CrossFactoryKnowledge knowledge : candidates) {
            if (!promotableToGlobal(knowledge)) {
                continue;
            }
            knowledge.promoteToGlobal();
            knowledgeRepository.save(knowledge);
            promoted++;
            log.info("Promoted knowledge to global: id={}, type={}, intent={}",
                    knowledge.getId(), knowledge.getKnowledgeType(), knowledge.getIntentCode());
        }

        return promoted;
    }

    @Override
    @Transactional
    public CrossFactoryKnowledgeAdoption adoptKnowledge(String factoryId, Long knowledgeId) {
        // 跨工厂知识共享已停用: 不能采用别的工厂贡献的知识
        if (!CROSS_FACTORY_KNOWLEDGE_ENABLED) {
            throw new com.cretas.aims.exception.BusinessException(410, "跨工厂知识共享已停用")
                    .withHint("工厂学到的说法只在本厂使用");
        }
        // Check if already adopted
        if (adoptionRepository.existsByKnowledgeIdAndFactoryIdAndIsActiveTrue(knowledgeId, factoryId)) {
            return adoptionRepository.findByKnowledgeIdAndFactoryId(knowledgeId, factoryId).orElse(null);
        }

        CrossFactoryKnowledgeAdoption adoption = CrossFactoryKnowledgeAdoption.createNew(knowledgeId, factoryId);
        adoption = adoptionRepository.save(adoption);

        // Increment adoption count on knowledge
        knowledgeRepository.incrementAdoptionCount(knowledgeId);

        log.info("Factory {} adopted knowledge {}", factoryId, knowledgeId);
        return adoption;
    }

    @Override
    public List<CrossFactoryKnowledge> getAvailableGlobalKnowledge(String factoryId) {
        if (!CROSS_FACTORY_KNOWLEDGE_ENABLED) {
            return List.of();
        }
        return knowledgeRepository.findNotAdoptedByFactory(factoryId);
    }

    /**
     * 晋升为全局前的保密检查 (恢复跨厂共享时也生效): 内容提到任何一家工厂的工艺保密产品名就不晋升;
     * 判断不了 (未注入 / 查库出错) 也不晋升 (Steve 2026-10-29: 保密内容不许被学走、在别的工厂复现)。
     */
    boolean promotableToGlobal(CrossFactoryKnowledge knowledge) {
        return knowledge != null && !namesAnyProtectedProduct(knowledge.getContent());
    }

    /** 学习建议 (新关键词 / 新说法) 不能应用的原因 (只有类别, 不含原文); 能应用返回 null。 */
    String suggestionNotApplicable(String factoryId, String content) {
        if (com.cretas.aims.service.consent.LearningContentRules.isGlobalFactory(factoryId)) {
            return "suggestion has no factory (would become a global MANUAL expression)";
        }
        if (!com.cretas.aims.service.consent.LearningContentRules.factoryLearnable(
                trainingConsentService, processSecretSampleFilter, factoryId, content)) {
            return "factory learning rules (consent / process-secret / blocked content)";
        }
        if (namesAnyProtectedProduct(content)) {
            return "content names a process-secret product";
        }
        return null;
    }

    /**
     * 文本提到任何一家工厂的保密词, 或无法判断 → true (调用方据此不写全局 / 共享短语表)。走过滤器挂起调用方事务的
     * {@code checkSharedContent}: 所有工厂的保密词、不看任何保密开关 (第五轮复审); 查库失败不把调用方事务标成只能回滚
     * (待办第 8 条)。
     */
    boolean namesAnyProtectedProduct(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        if (processSecretSampleFilter == null) {
            return true;
        }
        return processSecretSampleFilter.checkSharedContent("global_knowledge", text, text.toLowerCase().trim())
                != com.cretas.aims.service.consent.ProcessSecretSampleFilter.SampleVerdict.CLEAR;
    }

    static final String KNOWLEDGE_NOT_FOUND = "知识不存在";

    /** 跨工厂知识共享 (登记 / 列出 / 采用) 已停用; 要恢复必须改这里并重新评审数据边界。 */
    static final boolean CROSS_FACTORY_KNOWLEDGE_ENABLED = false;

    @Override
    public Map<String, BigDecimal> evaluateKeywordEffectiveness(String factoryId) {
        List<CrossFactoryKnowledgeAdoption> adoptions = adoptionRepository.findByFactoryIdAndIsActiveTrue(factoryId);

        Map<String, BigDecimal> effectiveness = new HashMap<>();
        for (CrossFactoryKnowledgeAdoption adoption : adoptions) {
            CrossFactoryKnowledge knowledge = adoption.getKnowledge();
            if (knowledge != null && knowledge.getKnowledgeType() == CrossFactoryKnowledge.KnowledgeType.KEYWORD) {
                effectiveness.put(knowledge.getContent(),
                        adoption.getLocalEffectivenessScore() != null
                                ? adoption.getLocalEffectivenessScore()
                                : knowledge.getEffectivenessScore());
            }
        }
        return effectiveness;
    }

    // ==================== Learning Suggestions ====================

    @Override
    public List<LearningSuggestion> getPendingSuggestions(String factoryId, int limit) {
        return suggestionRepository.findPendingForReview(
                factoryId, LocalDateTime.now(), PageRequest.of(0, limit));
    }

    @Override
    @Transactional
    public void approveSuggestion(String factoryId, Long suggestionId, String reviewer, String notes) {
        requireOwnSuggestion(factoryId, suggestionId);
        approveSuggestion(suggestionId, reviewer, notes);
    }

    @Override
    @Transactional
    public void rejectSuggestion(String factoryId, Long suggestionId, String reviewer, String notes) {
        requireOwnSuggestion(factoryId, suggestionId);
        rejectSuggestion(suggestionId, reviewer, notes);
    }

    @Override
    @Transactional
    public void applySuggestion(String factoryId, Long suggestionId, String applier) {
        requireOwnSuggestion(factoryId, suggestionId);
        applySuggestion(suggestionId, applier);
    }

    /** 建议必须属于路径上的工厂; 别厂 / 不存在 / 没有工厂的建议一律 404 (复审 M-B)。 */
    void requireOwnSuggestion(String factoryId, Long suggestionId) {
        boolean own = factoryId != null && !factoryId.isBlank() && suggestionId != null
                && suggestionRepository.findById(suggestionId)
                        .map(s -> factoryId.equals(s.getFactoryId())).orElse(false);
        if (!own) {
            throw new com.cretas.aims.exception.BusinessException(404, "学习建议不存在");
        }
    }

    @Override
    @Transactional
    public void approveSuggestion(Long suggestionId, String reviewer, String notes) {
        suggestionRepository.approveSuggestion(
                suggestionId, reviewer, LocalDateTime.now(), notes);
        log.info("Suggestion {} approved by {}", suggestionId, reviewer);
    }

    @Override
    @Transactional
    public void rejectSuggestion(Long suggestionId, String reviewer, String notes) {
        suggestionRepository.rejectSuggestion(
                suggestionId, reviewer, LocalDateTime.now(), notes);
        log.info("Suggestion {} rejected by {}: {}", suggestionId, reviewer, notes);
    }

    @Override
    @Transactional
    public void applySuggestion(Long suggestionId, String applier) {
        LearningSuggestion suggestion = suggestionRepository.findById(suggestionId).orElse(null);
        if (suggestion == null || suggestion.getStatus() != LearningSuggestion.SuggestionStatus.APPROVED) {
            log.warn("Cannot apply suggestion {}: not found or not approved", suggestionId);
            return;
        }

        // Wave-10: 使用实际关键词有效性评估替代硬编码值
        Map<String, BigDecimal> effectiveness = evaluateKeywordEffectiveness(suggestion.getFactoryId());
        BigDecimal effectivenessBefore = effectiveness.getOrDefault(
                suggestion.getIntentCode(), BigDecimal.valueOf(0.5));

        String intentCode = suggestion.getIntentCode();
        String content = suggestion.getContent();
        LearningSuggestion.SuggestionType type = suggestion.getSuggestionType();

        log.info("Applying suggestion {}: type={}, intent={}, content={}",
                suggestionId, type, intentCode, truncate(content, 80));

        boolean applied = false;

        // 获批说法只写入建议所属工厂的表达表。
        if (type == LearningSuggestion.SuggestionType.NEW_KEYWORD
                || type == LearningSuggestion.SuggestionType.NEW_EXPRESSION) {
            String reason = suggestionNotApplicable(suggestion.getFactoryId(), content);
            if (reason != null) {
                log.warn("Suggestion {} not applied: {}", suggestionId, reason);
                return;
            }
        }

        switch (type) {
            case NEW_KEYWORD, NEW_EXPRESSION:
                applied = applyOwnFactoryExpression(suggestion);
                break;

            case MERGE_INTENT:
                // Merge intent requires human review and manual execution
                log.info("MERGE_INTENT suggestion {} marked for manual review (intent={})",
                        suggestionId, intentCode);
                applied = false;
                break;

            case NEW_INTENT:
                // New intent creation requires human review
                log.info("NEW_INTENT suggestion {} requires manual creation (content={})",
                        suggestionId, truncate(content, 80));
                applied = false;
                break;

            case SPLIT_INTENT:
                log.info("SPLIT_INTENT suggestion {} requires manual execution (intent={})",
                        suggestionId, intentCode);
                applied = false;
                break;

            case DEPRECATE_KEYWORD:
                log.info("DEPRECATE_KEYWORD suggestion {} logged for review: intent={}, keyword={}",
                        suggestionId, intentCode, content);
                applied = false;
                break;

            case UPDATE_WEIGHT:
                log.info("UPDATE_WEIGHT suggestion {} logged for review: intent={}, content={}",
                        suggestionId, intentCode, truncate(content, 80));
                applied = false;
                break;

            default:
                log.warn("Unknown suggestion type {} for suggestion {}", type, suggestionId);
                applied = false;
                break;
        }

        if (applied) {
            suggestionRepository.applySuggestion(
                    suggestionId, applier, LocalDateTime.now(), effectivenessBefore);
            log.info("Suggestion {} applied successfully by {}: type={}, intent={}, content={}",
                    suggestionId, applier, type, intentCode, truncate(content, 50));
        } else {
            log.info("Suggestion {} not auto-applied (type={}, requires manual action)",
                    suggestionId, type);
        }
    }

    private boolean applyOwnFactoryExpression(LearningSuggestion suggestion) {
        String intentCode = suggestion.getIntentCode();
        String expression = suggestion.getContent();
        if (intentCode == null || intentCode.isBlank() || expression == null || expression.isBlank()) {
            return false;
        }
        LearnedExpression learned = expressionLearningService.learnExpression(
                suggestion.getFactoryId(), intentCode, expression, 0.85, LearnedExpression.SourceType.MANUAL);
        return learned != null;
    }

    @Override
    public List<LearningSuggestion> getPendingSuggestionsForApply(String factoryId) {
        return suggestionRepository.findByFactoryIdAndStatusOrderByPriorityDesc(
                factoryId,
                LearningSuggestion.SuggestionStatus.APPROVED,
                PageRequest.of(0, 100)
        ).getContent();
    }

    // ==================== Model Performance ====================

    @Override
    @Transactional
    public void logModelPerformance(String factoryId, ModelPerformanceLog.PeriodType periodType) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime periodStart = calculatePeriodStart(now, periodType);
        LocalDateTime periodEnd = calculatePeriodEnd(periodStart, periodType);

        // Check if already logged
        if (performanceRepository.existsByFactoryIdAndPeriodTypeAndPeriodStart(
                factoryId, periodType, periodStart)) {
            return;
        }

        // Get statistics from IntentMatchRecord
        long totalRequests = matchRecordRepository.countTotalRequests(factoryId, periodStart, periodEnd);
        long matchedRequests = matchRecordRepository.countMatchedRequests(factoryId, periodStart, periodEnd);
        long llmFallbackCount = matchRecordRepository.countLlmFallbackRequests(factoryId, periodStart, periodEnd);
        BigDecimal avgConfidence = matchRecordRepository.calculateAverageConfidence(factoryId, periodStart);

        ModelPerformanceLog log = ModelPerformanceLog.createForPeriod(
                factoryId, periodType, periodStart, periodEnd);

        log.setTotalRequests(totalRequests);
        log.setMatchedRequests(matchedRequests);
        log.setLlmFallbackCount(llmFallbackCount);
        log.setAvgConfidence(avgConfidence);
        log.setUnmatchedCount(totalRequests - matchedRequests);

        // Calculate accuracy from user feedback if available
        // This would need additional queries to IntentMatchRecord

        performanceRepository.save(log);
    }

    @Override
    public List<ModelPerformanceLog> getPerformanceTrend(
            String factoryId,
            ModelPerformanceLog.PeriodType periodType,
            int days) {

        LocalDateTime startDate = LocalDateTime.now().minusDays(days);
        LocalDateTime endDate = LocalDateTime.now();

        return performanceRepository.findByFactoryIdAndPeriodTypeAndPeriodStartBetweenOrderByPeriodStartAsc(
                factoryId, periodType, startDate, endDate);
    }

    @Override
    public boolean isPerformanceDegrading(String factoryId, double threshold) {
        List<ModelPerformanceLog> recentLogs = getPerformanceTrend(
                factoryId, ModelPerformanceLog.PeriodType.DAILY, 7);

        if (recentLogs.size() < 2) {
            return false;
        }

        ModelPerformanceLog latest = recentLogs.get(recentLogs.size() - 1);
        ModelPerformanceLog previous = recentLogs.get(recentLogs.size() - 2);

        return latest.isPerformanceDegraded(previous, threshold);
    }

    // ==================== Annotation Queue ====================

    @Override
    @Transactional
    public AnnotationQueue addToAnnotationQueue(ActiveLearningSample sample) {
        if (annotationRepository.existsBySampleId(sample.getId())) {
            return null;
        }

        AnnotationQueue annotation = AnnotationQueue.fromSample(sample);
        return annotationRepository.save(annotation);
    }

    @Override
    @Transactional
    public List<AnnotationQueue> assignAnnotations(String factoryId, String annotator, int count) {
        List<AnnotationQueue> pending = annotationRepository.findPendingForAssignment(
                factoryId, PageRequest.of(0, count));

        if (pending.isEmpty()) {
            return Collections.emptyList();
        }

        List<Long> ids = pending.stream().map(AnnotationQueue::getId).collect(Collectors.toList());
        LocalDateTime dueDate = LocalDateTime.now().plusDays(3);

        // 领取时间截到毫秒: 回读时按它精确匹配 (库里时间精度不到纳秒)
        LocalDateTime assignedAt = LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        int claimed = annotationRepository.assignToAnnotator(ids, annotator, assignedAt, dueDate);
        if (claimed == 0) {
            return Collections.emptyList();
        }
        // 只回这一次真正领到的、本厂的那几条 (复审 M1/M2, 2026-10-29): 以前按标注人名字回「他名下所有已分配的」,
        // 不分工厂; 上一版在内存里改实体再返回, 提交时会把并发被别人领走的行写回成自己的。
        // 现在 UPDATE 只领还是 PENDING 的、执行后清空上下文, 再按 (本厂, 这批 ID, 本人, 本次领取时间) 回读。
        return annotationRepository.findByIdInAndFactoryIdAndAssignedToAndAssignedAt(
                ids, factoryId, annotator, assignedAt);
    }

    @Override
    @Transactional
    public void completeAnnotation(String factoryId, Long annotationId, String intentCode,
                                   String annotator, String notes) {
        // 按 (标注 ID, 路径工厂) 改, 别厂的标注 404 (复审 M4, 2026-10-29)
        int updated = factoryId == null || factoryId.isBlank() ? 0 : annotationRepository.completeAnnotation(
                annotationId, factoryId, intentCode, annotator, LocalDateTime.now(), notes);
        if (updated == 0) {
            throw new com.cretas.aims.exception.BusinessException(404, "标注任务不存在");
        }
        log.info("Annotation {} completed by {}: intent={}", annotationId, annotator, intentCode);
    }

    // ==================== Cleanup Tasks ====================

    @Override
    @Transactional
    public int cleanupOldData(int retentionDays) {
        LocalDateTime cutoffDate = LocalDateTime.now().minusDays(retentionDays);

        int deleted = 0;
        deleted += sampleRepository.deleteOldSamples(cutoffDate);
        deleted += clusterRepository.deleteOldClusters(cutoffDate);
        deleted += annotationRepository.deleteOldCompletedItems(cutoffDate);
        deleted += taskRepository.deleteOldCompletedTasks(cutoffDate);

        log.info("Cleanup completed: {} records deleted (retention: {} days)", deleted, retentionDays);
        return deleted;
    }

    @Override
    @Transactional
    public int expireOldSuggestions() {
        return suggestionRepository.expireSuggestions(LocalDateTime.now());
    }

    // ==================== Helper Methods ====================

    private Map<String, List<ActiveLearningSample>> performSimpleClustering(
            List<ActiveLearningSample> samples) {
        // Simple clustering based on normalized input similarity
        // In production, use embedding-based clustering (K-means, DBSCAN)
        Map<String, List<ActiveLearningSample>> clusters = new HashMap<>();

        for (ActiveLearningSample sample : samples) {
            String key = generateClusterKey(sample);
            clusters.computeIfAbsent(key, k -> new ArrayList<>()).add(sample);
        }

        return clusters;
    }

    private String generateClusterKey(ActiveLearningSample sample) {
        // Wave-10: 使用字符级前缀替代空格分词 (中文无空格分隔)
        String input = sample.getNormalizedInput() != null
                ? sample.getNormalizedInput() : sample.getUserInput();
        // 取前6个字符作为聚类前缀 (中文2-3个词的长度)
        String prefix = input.length() > 6 ? input.substring(0, 6) : input;
        return (sample.getMatchedIntentCode() != null ? sample.getMatchedIntentCode() : "UNKNOWN")
                + "_" + prefix.hashCode();
    }

    private String findRepresentativeSample(List<ActiveLearningSample> samples) {
        // Return the sample closest to average length
        int avgLength = (int) samples.stream()
                .mapToInt(s -> s.getUserInput().length())
                .average()
                .orElse(0);

        return samples.stream()
                .min(Comparator.comparingInt(s -> Math.abs(s.getUserInput().length() - avgLength)))
                .map(ActiveLearningSample::getUserInput)
                .orElse("");
    }

    private BigDecimal calculateAverageConfidence(List<ActiveLearningSample> samples) {
        return samples.stream()
                .map(ActiveLearningSample::getConfidenceScore)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .divide(BigDecimal.valueOf(samples.size()), 4, RoundingMode.HALF_UP);
    }

    private Map<String, Integer> calculateIntentDistribution(List<ActiveLearningSample> samples) {
        return samples.stream()
                .filter(s -> s.getMatchedIntentCode() != null)
                .collect(Collectors.groupingBy(
                        ActiveLearningSample::getMatchedIntentCode,
                        Collectors.collectingAndThen(Collectors.counting(), Long::intValue)));
    }

    private String findDominantIntent(Map<String, Integer> distribution) {
        return distribution.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse(null);
    }

    private BigDecimal calculateDominantRatio(Map<String, Integer> distribution, int totalSize) {
        int maxCount = distribution.values().stream().max(Integer::compareTo).orElse(0);
        if (totalSize == 0) return BigDecimal.ZERO;
        return BigDecimal.valueOf((double) maxCount / totalSize).setScale(4, RoundingMode.HALF_UP);
    }

    private String extractCommonKeywords(List<ActiveLearningSample> samples) {
        // Extract common words from inputs
        Map<String, Integer> wordCounts = new HashMap<>();
        for (ActiveLearningSample sample : samples) {
            String input = sample.getNormalizedInput() != null
                    ? sample.getNormalizedInput() : sample.getUserInput();
            for (String word : input.split("\\s+")) {
                if (word.length() >= 2) {
                    wordCounts.merge(word.toLowerCase(), 1, Integer::sum);
                }
            }
        }

        List<String> commonWords = wordCounts.entrySet().stream()
                .filter(e -> e.getValue() >= samples.size() / 2)
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(10)
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());

        return toJson(commonWords);
    }

    private LearningSuggestion generateKeywordSuggestion(SampleCluster cluster) {
        if (cluster.getDominantIntentCode() == null || cluster.getSuggestedKeywords() == null) {
            return null;
        }

        // Get first suggested keyword
        List<String> keywords = fromJson(cluster.getSuggestedKeywords(), List.class);
        if (keywords == null || keywords.isEmpty()) {
            keywords = fromJson(cluster.getCommonKeywords(), List.class);
        }
        if (keywords == null || keywords.isEmpty()) {
            return null;
        }

        String keyword = keywords.get(0);
        return LearningSuggestion.createKeywordSuggestion(
                cluster.getFactoryId(),
                cluster.getDominantIntentCode(),
                keyword,
                "Discovered from cluster: " + cluster.getClusterId(),
                cluster.getSampleCount(),
                cluster.getAvgConfidence());
    }

    private LearningSuggestion generateNewIntentSuggestion(SampleCluster cluster) {
        return LearningSuggestion.builder()
                .factoryId(cluster.getFactoryId())
                .suggestionType(LearningSuggestion.SuggestionType.NEW_INTENT)
                .content(cluster.getRepresentativeSample())
                .description("Ambiguous cluster may need new intent")
                .reason("Cluster " + cluster.getClusterId() + " has no clear dominant intent")
                .clusterId(cluster.getClusterId())
                .clusterSize(cluster.getSampleCount())
                .sampleCount(cluster.getSampleCount())
                .confidenceScore(cluster.getAvgConfidence())
                .build();
    }

    private boolean isDuplicateSuggestion(LearningSuggestion suggestion) {
        return suggestionRepository.existsSimilarSuggestion(
                suggestion.getFactoryId(),
                suggestion.getSuggestionType(),
                suggestion.getIntentCode(),
                suggestion.getContent());
    }

    private LocalDateTime calculatePeriodStart(LocalDateTime now, ModelPerformanceLog.PeriodType periodType) {
        switch (periodType) {
            case HOURLY:
                return now.withMinute(0).withSecond(0).withNano(0);
            case DAILY:
                return now.toLocalDate().atStartOfDay();
            case WEEKLY:
                return now.toLocalDate().minusDays(now.getDayOfWeek().getValue() - 1).atStartOfDay();
            case MONTHLY:
                return now.toLocalDate().withDayOfMonth(1).atStartOfDay();
            default:
                return now.toLocalDate().atStartOfDay();
        }
    }

    private LocalDateTime calculatePeriodEnd(LocalDateTime start, ModelPerformanceLog.PeriodType periodType) {
        switch (periodType) {
            case HOURLY:
                return start.plusHours(1);
            case DAILY:
                return start.plusDays(1);
            case WEEKLY:
                return start.plusWeeks(1);
            case MONTHLY:
                return start.plusMonths(1);
            default:
                return start.plusDays(1);
        }
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (JsonProcessingException e) {
            return "[]";
        }
    }

    private <T> T fromJson(String json, Class<T> type) {
        if (json == null || json.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private String truncate(String str, int maxLength) {
        if (str == null) return "";
        return str.length() <= maxLength ? str : str.substring(0, maxLength) + "...";
    }
}
